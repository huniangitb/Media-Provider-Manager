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

import me.gm.cleaner.plugin.model.FuseQueryResult
import me.gm.cleaner.plugin.model.ScanQueryCache
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.NativeQueryBridge
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * `nsp_fs_query` 客户端 + 熔断（FUSE-EVENTS.md v5 §4、§5 的 R1/R2）。
 *
 * 为什么要有熔断：QUERY 是在 MediaProvider 的 binder 线程上同步调用的。daemon 卡住时
 * 每次扫描都要白等一个超时（2ms），几十路并发就足以把 binder 线程池拖慢；连续失败到阈值后
 * 必须直接走本地规则，等冷却结束再试探恢复。
 *
 * 只把**超时/连不上/坏响应**算失败：`ok=0`、`denied=1`、`busy=1` 都是 daemon 正常作答，
 * 不能计入熔断（否则「没有规则的路径」会把通道熔断掉）。
 *
 * 命中 [ScanQueryCache] 时**完全不发起通讯**：一次保存会对同一路径反复 `scan_file`，而
 * 规则在秒级内不会变；写事件到达时由 [invalidate] 让对应路径立即失效。
 */
class ScanQueryClient(
    private val timeoutMs: Int = TIMEOUT_MS,
    private val failureThreshold: Int = FAILURE_THRESHOLD,
    private val cooldownMs: Long = COOLDOWN_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val transport: (spath: String, uid: Int, timeoutMs: Int) -> String? = DEFAULT_TRANSPORT,
    val cache: ScanQueryCache = ScanQueryCache(),
) {
    companion object {
        /** v5 §4：daemon 侧 p99 < 300µs，客户端给 2ms 总预算（含排队）。 */
        const val TIMEOUT_MS = 2

        /** 连续 5 次超时/失败即熔断（v5 R2）。 */
        const val FAILURE_THRESHOLD = 5

        /** 熔断冷却 30s，期间一律本地降级。 */
        const val COOLDOWN_MS = 30_000L

        private val DEFAULT_TRANSPORT: (String, Int, Int) -> String? = { spath, uid, timeout ->
            if (!NativeQueryBridge.ensureLoaded()) {
                null
            } else {
                try {
                    NativeQueryBridge.nativeQuery(spath, uid, timeout)
                } catch (t: Throwable) {
                    // 热加载后旧 .so 路径失效会抛 UnsatisfiedLinkError：按通道不可用处理
                    null
                }
            }
        }
    }

    private val lock = Any()

    /** 连续失败计数与熔断截止时间：只在 [lock] 内读写。 */
    private var consecutiveFailures = 0
    private var openUntilMs = 0L

    // 熔断前已发出的请求可能在冷却期间才返回，不能让旧答复重置新状态。
    private var generation = 0L
    private var queryCount = 0L
    private var answeredCount = 0L
    private var deniedCount = 0L
    private var busyCount = 0L
    private var failureCount = 0L
    private var lastReason: String = ""
    private val cacheHitCount = AtomicLong()

    /** 通道当前是否可用（熔断期内为 false）。 */
    val available: Boolean get() = synchronized(lock) { clock() >= openUntilMs }

    /**
     * 查询一条路径。返回 null 表示**通道不可用**（超时/连不上/坏响应/熔断中），
     * 调用方必须退回本地规则翻译；返回 `busy=true` 的结果同样应当降级。
     *
     * 缓存命中的结果不受熔断影响：那是**已经拿到的答案**，用它比降级更准。
     *
     * @param timeoutMs 超时预算。默认 [TIMEOUT_MS]（2ms）是给 MediaProvider **binder 线程**
     *   用的硬红线；模块自己的补扫线程不受那条红线约束，可以给宽一点（首次查询含建连，
     *   2ms 太紧会把「能翻译」误判成「问不到」）。
     */
    fun query(spath: String, uid: Int, timeoutMs: Int = this.timeoutMs): FuseQueryResult? {
        cache.get(spath, uid)?.let { cached ->
            cacheHitCount.incrementAndGet()
            return cached
        }
        val startedIn = synchronized(lock) {
            if (clock() < openUntilMs) return null
            queryCount++
            generation
        }
        val raw = try {
            transport(spath, uid, timeoutMs)
        } catch (t: Throwable) {
            null
        }
        if (raw == null) {
            onFailure(startedIn, "timeout")
            return null
        }
        val parsed = FuseQueryResult.parse(raw) ?: run {
            onFailure(startedIn, "bad_response")
            return null
        }
        onAnswered(startedIn, parsed)
        cache.put(spath, uid, parsed)
        return parsed
    }

    /** 写事件到达：让该路径的缓存立即作废（下一次查询回到 daemon）。 */
    fun invalidate(spath: String): Int = cache.invalidate(spath)

    /** 目录级失效（mkdir / rename 源目录）。 */
    fun invalidateTree(dir: String): Int = cache.invalidateTree(dir)

    private fun onFailure(startedIn: Long, kind: String) {
        synchronized(lock) {
            failureCount++
            if (startedIn != generation) return
            lastReason = kind
            if (++consecutiveFailures < failureThreshold) return
            generation++
            openUntilMs = clock() + cooldownMs
            consecutiveFailures = 0
        }
        L.w("ScanQuery", "channel unavailable ($kind) ${failureThreshold}x, degrading to local rules for ${cooldownMs}ms")
    }

    private fun onAnswered(startedIn: Long, result: FuseQueryResult) {
        synchronized(lock) {
            answeredCount++
            if (result.denied) deniedCount++
            if (result.busy) busyCount++
            if (startedIn != generation) return
            lastReason = result.reason
            consecutiveFailures = 0
            if (openUntilMs == 0L) return
            openUntilMs = 0L
        }
        L.w("ScanQuery", "channel recovered")
    }

    /** 设置页/诊断用的状态快照（JSON）。 */
    fun statusJson(): String = JSONObject().apply {
        synchronized(lock) {
            val now = clock()
            put("available", now >= openUntilMs)
            put("cooldownRemainingMs", (openUntilMs - now).coerceAtLeast(0L))
            put("queries", queryCount)
            put("answered", answeredCount)
            put("denied", deniedCount)
            put("busy", busyCount)
            put("failures", failureCount)
            put("lastReason", lastReason)
        }
        put("cacheHits", cacheHitCount.get())
        put("cache", JSONObject(cache.statsJson()))
    }.toString()
}
