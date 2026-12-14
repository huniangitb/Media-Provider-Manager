/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package me.gm.cleaner.plugin.xposed.hooker

import android.content.Context
import android.os.Build
import android.provider.MediaStore
import me.gm.cleaner.plugin.model.FuseEvent
import me.gm.cleaner.plugin.model.ScanDebouncer
import me.gm.cleaner.plugin.model.ScanTranslation
import me.gm.cleaner.plugin.model.Templates
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.NativeEventBridge
import me.gm.cleaner.plugin.xposed.OnFuseEventListener
import me.gm.cleaner.plugin.xposed.util.FileUtils
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * 事件补扫（FUSE-EVENTS.md v5 §5 的 P3）。
 *
 * 为什么需要它：`scan_file` 改写（P2a/P2b）只在**应用自己发起扫描**时生效。截图相册、
 * 下载器、相机等不少应用写完文件就不扫描了，媒体库要等 idle 维护（分钟级）才出现。
 * 这里订阅 daemon 的 `write_done`，把「谁刚写完哪个路径」变成一次延迟扫描。
 *
 * 三条线程分工（与文档的红线一致）：
 * - **订阅线程**：阻塞在 [NativeEventBridge.nativeSubscribeEvents]，崩了就退避重试；
 * - **解析线程**：只做「解析 → 失效缓存 → 入去抖队列」，绝不扫描；
 * - **扫描线程**：按父目录去抖（2s）批量扫描，全局限速 ≤4 次/秒。
 *
 * 扫描目标不是事件里的路径都照抄：先按 P2b 的 QUERY 翻译（缓存命中就不发通讯），
 * 只对「存在且可访问」的路径调用 `scan_file`，`denied`/`exists=0` 一律跳过 ——
 * 扫一条不存在的虚拟路径只会白跑一趟，还会在日志里制造噪声。
 */
class FuseEventBridge(
    private val context: Context,
    private val queryClient: ScanQueryClient,
    private val templates: () -> Templates,
    private val enabled: () -> Boolean,
    private val scanner: (String) -> Boolean = { scanPath(context, it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val debounceMs: Long = ScanDebouncer.DEBOUNCE_MS,
    private val minScanIntervalMs: Long = MIN_SCAN_INTERVAL_MS,
) : OnFuseEventListener {

    companion object {
        /** 全局扫描限速：≤4 次/秒（文档 §5 P3）。 */
        const val MIN_SCAN_INTERVAL_MS = 250L

        /**
         * 补扫线程的 QUERY 超时：比 binder 线程的 2ms 宽一个数量级。
         *
         * 2ms 是给 MediaProvider binder 线程的红线（那里卡住会拖死全系统媒体查询）；
         * 补扫跑在自己的线程上，首次查询还要建连（实测 ~1ms），2ms 会周期性把「能翻译」
         * 误判成「问不到」，结果是重定向文件扫了虚拟路径、相册里看不到。
         */
        const val SCAN_QUERY_TIMEOUT_MS = 10

        /** 事件队列：解析线程跟不上时丢最旧，绝不阻塞 native 回调。 */
        private const val EVENT_QUEUE_CAPACITY = 1024

        /** write_denied 的近期记录条数（UI/诊断用，不进数据库）。 */
        private const val MAX_DENIED_RECORDS = 16

        /** 心跳超时：daemon 每 5s ping 一次，15s 没有帧就当通道断了。 */
        private const val HEARTBEAT_TIMEOUT_MS = 15_000L

        /** 订阅线程的重试间隔（daemon 没起时不要忙等）。 */
        private const val SUBSCRIBE_RETRY_MS = 5_000L

        private const val WORKER_IDLE_WAIT_MS = 500L
        private const val STOP_TIMEOUT_MS = 500L

        /**
         * 真正触发扫描：`ContentResolver.call` 走的是和 `cmd content call` 相同的入口，
         * 由 MediaProvider 自己决定要不要入库。调用方是本进程（system 身份），
         * 因此不会被扫描改写 hook 二次拦截。
         */
        fun scanPath(context: Context, path: String): Boolean = try {
            ScanOrigin.suppressed {
                val isQ = Build.VERSION.SDK_INT == Build.VERSION_CODES.Q
                context.contentResolver.call(
                    MediaStore.AUTHORITY, "scan_file",
                    if (isQ) null else path,
                    if (isQ) ScanHooker.scanExtras(path) else null,
                ) != null
            }
        } catch (t: Throwable) {
            false
        }
    }

    // 旧线程可能卡在 ContentResolver.call 中超过 stop 的等待上限，不能复用队列与去抖状态。
    private inner class Workers : OnFuseEventListener {
        val debouncer = ScanDebouncer(debounceMs = debounceMs)
        val queue = ArrayBlockingQueue<ByteArray>(EVENT_QUEUE_CAPACITY)
        val lock = Object()
        val threads = listOf(
            Thread({ subscribeLoop() }, "mpm-fuse-subscribe"),
            Thread({ eventLoop() }, "mpm-fuse-events"),
            Thread({ scanLoop() }, "mpm-fuse-scan"),
        )
        val active: Boolean get() = workers === this

        /** 本轮的最后一帧时刻：旧的消费线程退出前后仍可能收到收尾帧，不能写进新一轮的状态 */
        @Volatile var lastFrameAt = 0L

        override fun onFuseEvent(frame: ByteArray) {
            if (!active) return
            if (!queue.offer(frame)) {
                queue.poll()
                queue.offer(frame)
                droppedCount.incrementAndGet()
            }
        }

        override fun onFuseEventError(message: String) {
            if (active) this@FuseEventBridge.onFuseEventError(message)
        }
    }

    @Volatile private var workers: Workers? = null
    @Volatile private var lastScanAt = 0L
    @Volatile private var lastError: String = ""

    private val eventCount = AtomicLong()
    private val writeDoneCount = AtomicLong()
    private val writeDeniedCount = AtomicLong()
    private val mediaRefreshCount = AtomicLong()
    private val pingCount = AtomicLong()
    private val droppedCount = AtomicLong()
    private val scanCount = AtomicLong()
    private val skipCount = AtomicLong()
    private val errorCount = AtomicLong()

    private val deniedRecords = ArrayDeque<String>()

    /** 最近一次 `write_done` 里被判为「不可见/不存在」而跳过的路径（诊断用）。 */
    fun recentDeniedJson(): String = synchronized(deniedRecords) {
        JSONObject().put("denied", org.json.JSONArray(deniedRecords.toList())).toString()
    }

    val isRunning: Boolean get() = workers != null

    @Synchronized
    fun start() {
        if (isRunning || !enabled()) return
        val next = Workers()
        workers = next
        try {
            next.threads.forEach { it.isDaemon = true; it.start() }
        } catch (t: Throwable) {
            stop()
            throw t
        }
    }

    @Synchronized
    fun stop() {
        val previous = workers ?: return
        workers = null
        // JNI 注册唤醒 fd 后会检查中断位，覆盖 stop 恰好发生在进入 native 之前的窗口。
        previous.threads.forEach { it.interrupt() }
        runCatching { NativeEventBridge.nativeStopEvents() }
        val deadline = System.nanoTime() + STOP_TIMEOUT_MS * 1_000_000L
        try {
            for (thread in previous.threads) {
                if (thread === Thread.currentThread()) continue
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0) break
                thread.join(remainingMs)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        previous.queue.clear()
        previous.debouncer.clear()
    }

    @Synchronized
    fun applyPreference() {
        if (enabled()) start() else stop()
    }

    override fun onFuseEvent(frame: ByteArray) {
        workers?.onFuseEvent(frame)
    }

    override fun onFuseEventError(message: String) {
        lastError = message
        errorCount.incrementAndGet()
        if (L.isDebug) L.d("FuseEvent", "native error: $message")
    }

    // ==================== 订阅线程 ====================

    private fun Workers.subscribeLoop() {
        while (active) {
            try {
                if (NativeEventBridge.ensureLoaded()) {
                    if (!active || Thread.currentThread().isInterrupted) return
                    NativeEventBridge.nativeSubscribeEvents(this)
                } else if (L.isDebug) {
                    L.d("FuseEvent", "libnsp_bridge unavailable, event channel skipped")
                }
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                errorCount.incrementAndGet()
                if (L.isDebug) L.d("FuseEvent", "subscribe failed: ${t.message}")
            }
            if (!active) break
            // native 因 socket 错误返回：退避后再订阅，绝不忙等
            try {
                Thread.sleep(SUBSCRIBE_RETRY_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    // ==================== 解析线程 ====================

    private fun Workers.eventLoop() {
        while (active) {
            val frame = try {
                queue.poll(1, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            val event = FuseEvent.parse(String(frame, Charsets.UTF_8))
            if (event == null) {
                errorCount.incrementAndGet()
                continue
            }
            try {
                handleEvent(event)
            } catch (t: Throwable) {
                // 一条坏事件不能把整个消费线程带走
                errorCount.incrementAndGet()
                if (L.isDebug) L.d("FuseEvent", "handle failed: ${t.message}")
            }
        }
    }

    private fun Workers.handleEvent(event: FuseEvent) {
        eventCount.incrementAndGet()
        lastFrameAt = clock()
        when {
            event.isPing -> {
                pingCount.incrementAndGet()
                if (event.dropped > 0) {
                    droppedCount.addAndGet(event.dropped.toLong())
                    if (L.isDebug) L.d("FuseEvent", "daemon dropped ${event.dropped} events")
                }
            }

            event.isWriteDenied -> {
                writeDeniedCount.incrementAndGet()
                recordDenied(event)
                event.spath?.let { queryClient.invalidate(it) }
            }

            event.isMediaRefresh -> {
                mediaRefreshCount.incrementAndGet()
                val path = event.spath ?: return
                // 与 write_done 一样先失效缓存：刷新请求后面紧跟的查询必须看到最新落点
                queryClient.invalidate(path)
                debouncer.offer(
                    ScanDebouncer.Request(
                        path = path,
                        uid = event.uid,
                        pkg = event.pkg,
                        urgent = true,
                    ),
                    clock(),
                )
                synchronized(lock) { lock.notifyAll() }
            }

            event.isWriteDone -> {
                writeDoneCount.incrementAndGet()
                val path = event.spath ?: return
                // 缓存失效必须发生在扫描之前：否则批量扫描会读到「刚写完之前」的旧结论
                queryClient.invalidate(path)
                event.srcSpath?.let { queryClient.invalidate(it) }
                debouncer.offer(
                    ScanDebouncer.Request(path = path, uid = event.uid, pkg = event.pkg),
                    clock(),
                )
                event.srcSpath?.let { src ->
                    // rename 的源路径已经不存在：扫它**真实所在的父目录**，让 MediaProvider 清掉旧行
                    // （重定向场景下父目录要按 QUERY 的权威翻译算，不能直接用视图父目录）
                    debouncer.offer(
                        ScanDebouncer.Request(
                            path = src,
                            uid = event.uid,
                            pkg = event.pkg,
                            scanParent = true,
                        ),
                        clock(),
                    )
                }
                synchronized(lock) { lock.notifyAll() }
            }
        }
    }

    private fun recordDenied(event: FuseEvent) {
        val record = JSONObject().apply {
            put("ts", event.ts)
            put("path", event.spath ?: event.vpath ?: "")
            put("errno", event.errno ?: "")
            put("pkg", event.pkg)
        }.toString()
        synchronized(deniedRecords) {
            deniedRecords.addLast(record)
            while (deniedRecords.size > MAX_DENIED_RECORDS) deniedRecords.removeFirst()
        }
    }

    // ==================== 扫描线程 ====================

    private fun Workers.scanLoop() {
        while (active) {
            val now = clock()
            val batch = debouncer.pollDue(now)
            if (batch != null) {
                scanBatch(batch)
                continue
            }
            val wait = debouncer.nextDueIn(now)
            val sleepMs = if (wait < 0) WORKER_IDLE_WAIT_MS else wait.coerceIn(1L, WORKER_IDLE_WAIT_MS)
            synchronized(lock) {
                try {
                    lock.wait(sleepMs)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun Workers.scanBatch(batch: ScanDebouncer.Batch) {
        val scannedParents = HashSet<String>()
        for (request in batch.requests) {
            if (!active) return
            if (request.scanParent) {
                scanParentOf(request, scannedParents)
                continue
            }
            val decision = try {
                translate(request)
            } catch (t: Throwable) {
                errorCount.incrementAndGet()
                continue
            }
            // 本地降级的原因带 fallback_local: 前缀，比较前先剥掉，否则该跳过的照样扫
            val reason = ScanTranslation.reasonCode(decision.reason)
            if (reason == ScanTranslation.REASON_DENIED ||
                reason == ScanTranslation.REASON_MISSING_TARGET
            ) {
                skipCount.incrementAndGet()
                if (L.isDebug) L.d("FuseEvent", "skip scan($reason): ${request.path}")
                continue
            }
            if (!throttle()) return
            val ok = scanner(decision.path)
            scanCount.incrementAndGet()
            if (!ok) {
                errorCount.incrementAndGet()
                if (L.isDebug) L.d("FuseEvent", "scan failed: ${decision.path}")
            } else if (L.isDebug) {
                L.d("FuseEvent", "scan(${decision.reason}): ${decision.path}")
            }
        }
    }

    /**
     * rename 的收尾：扫**真实目录**而不是文件。
     *
     * 路径先按 QUERY 翻译（缓存命中就不发通讯），然后取父目录扫描；MediaProvider 扫目录时会
     * 发现「旧文件已不存在」，从而删掉幽灵行、同时索引改名后的新文件。
     */
    private fun Workers.scanParentOf(request: ScanDebouncer.Request, scannedParents: MutableSet<String>) {
        val resolved = resolvePath(request)
        val dir = parentOf(resolved)
        if (!scannedParents.add(dir)) return
        // 源路径就在存储根下时，它的父目录是整个外置存储：扫它等于全盘重建索引，
        // 为清掉一条幽灵行付这个代价不划算，交给系统自己的目录扫描。
        if (isStorageRootOrAbove(dir)) {
            skipCount.incrementAndGet()
            if (L.isDebug) L.d("FuseEvent", "scan parent skipped, storage root: $dir")
            return
        }
        if (!throttle()) return
        val ok = scanner(dir)
        scanCount.incrementAndGet()
        if (!ok) {
            errorCount.incrementAndGet()
            if (L.isDebug) L.d("FuseEvent", "scan parent failed: $dir")
        } else if (L.isDebug) {
            L.d("FuseEvent", "scan parent(rename): $dir")
        }
    }

    /** 只求「这条路径的真实落点」，不管它存不存在（rename 的源路径必然不存在）。 */
    private fun resolvePath(request: ScanDebouncer.Request): String {
        if (request.uid >= 0) {
            val query = try {
                queryClient.query(request.path, request.uid, SCAN_QUERY_TIMEOUT_MS)
            } catch (t: Throwable) {
                null
            }
            val spath = query?.spath
            if (query != null && query.ok && !query.busy && !spath.isNullOrEmpty()) return spath
        }
        return try {
            val snapshot = templates()
            val applicable = snapshot.getApplicableTemplates(request.pkg)
            if (applicable.isEmpty()) {
                request.path
            } else {
                snapshot.ruleSnapshot(applicable, request.pkg).resolveRedirect(request.path)
            }
        } catch (t: Throwable) {
            request.path
        }
    }

    /** 全局限速：两次扫描之间至少 [minScanIntervalMs]。 */
    private fun Workers.throttle(): Boolean {
        if (!active) return false
        val now = clock()
        val wait = minScanIntervalMs - (now - lastScanAt)
        if (wait > 0) {
            try {
                Thread.sleep(wait)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        if (!active) return false
        lastScanAt = clock()
        return true
    }

    /**
     * 路径 → 扫描路径：先问 daemon（可命中缓存），失败才用本地规则。
     *
     * 与 P2a/P2b 的 [ScanTranslation] 决策表保持同一套语义：`denied` 与 `exists=0`
     * 都表示「扫了也不会有行」，调用方据此跳过。
     */
    private fun translate(request: ScanDebouncer.Request): ScanTranslation.Decision {
        val query = if (request.uid >= 0) {
            try {
                queryClient.query(request.path, request.uid, SCAN_QUERY_TIMEOUT_MS)
            } catch (t: Throwable) {
                null
            }
        } else {
            null
        }
        if (query != null && !query.busy) return ScanTranslation.decideWithQuery(request.path, query)

        val snapshot = try {
            templates()
        } catch (t: Throwable) {
            return ScanTranslation.Decision(request.path, false, ScanTranslation.REASON_PASSTHROUGH)
        }
        val applicable = snapshot.getApplicableTemplates(request.pkg)
        if (applicable.isEmpty()) {
            return ScanTranslation.Decision(request.path, false, ScanTranslation.REASON_PASSTHROUGH)
        }
        val rules = snapshot.ruleSnapshot(applicable, request.pkg)
        val readOnly = rules.isReadOnlyPath(request.path)
        val translated = rules.resolveRedirect(request.path)
        val targetExists = translated != request.path && !readOnly && File(translated).exists()
        return ScanTranslation.decide(request.path, translated, readOnly, targetExists).let {
            it.copy(reason = ScanTranslation.REASON_FALLBACK_LOCAL + ":" + it.reason)
        }
    }

    // ==================== 诊断 ====================

    fun statusJson(): String = JSONObject().apply {
        val current = workers
        put("running", current != null)
        put(
            "connected",
            current != null && current.lastFrameAt > 0 &&
                clock() - current.lastFrameAt <= HEARTBEAT_TIMEOUT_MS
        )
        put("events", eventCount.get())
        put("writeDone", writeDoneCount.get())
        put("writeDenied", writeDeniedCount.get())
        put("mediaRefresh", mediaRefreshCount.get())
        put("pings", pingCount.get())
        put("dropped", droppedCount.get())
        put("scans", scanCount.get())
        put("skipped", skipCount.get())
        put("errors", errorCount.get())
        put("queueDepth", current?.queue?.size ?: 0)
        put("pendingDirs", current?.debouncer?.pendingDirs() ?: 0)
        put("lastError", lastError)
        put("cache", JSONObject(queryClient.cache.statsJson()))
    }.toString()

    /** [path] 是外置存储根或它的上级目录（"/"、"/storage"、"/storage/emulated"） */
    private fun isStorageRootOrAbove(path: String): Boolean {
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        if (normalized == "/" || normalized == "/storage" || normalized == "/storage/emulated") {
            return true
        }
        val root = runCatching { FileUtils.externalStorageDirPath }
            .getOrNull()
            ?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        return normalized == root || root.startsWith("$normalized/")
    }

    private fun parentOf(path: String): String {
        val normalized = path.trimEnd('/')
        val index = normalized.lastIndexOf('/')
        return if (index <= 0) "/" else normalized.substring(0, index)
    }
}
