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

package me.gm.cleaner.plugin.xposed

import android.content.Context
import android.content.pm.PackageInfo
import android.content.res.Resources
import android.os.*
import androidx.room.Room
import me.gm.cleaner.plugin.BuildConfig
import me.gm.cleaner.plugin.IManagerService
import me.gm.cleaner.plugin.IMediaChangeObserver
import me.gm.cleaner.plugin.R
import me.gm.cleaner.plugin.dao.MIGRATION_1_2
import me.gm.cleaner.plugin.dao.MIGRATION_2_3
import me.gm.cleaner.plugin.dao.MediaProviderRecord
import me.gm.cleaner.plugin.dao.MediaProviderRecordDao
import me.gm.cleaner.plugin.dao.MediaProviderRecordDatabase
import me.gm.cleaner.plugin.model.ParceledListSlice
import me.gm.cleaner.plugin.model.SpIdentifiers
import me.gm.cleaner.plugin.model.Templates
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.hooker.QueryCircuitBreaker
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

class ManagerService : IManagerService.Stub() {
    lateinit var classLoader: ClassLoader
    lateinit var resources: Resources
    lateinit var context: Context
        private set
    private lateinit var database: MediaProviderRecordDatabase
    lateinit var dao: MediaProviderRecordDao
        private set
    private val observers = RemoteCallbackList<IMediaChangeObserver>()
    val rootSp by lazy { JsonFileSpImpl(File(context.filesDir, "root")) }
    val ruleSp by lazy { TemplatesJsonFileSpImpl(File(context.filesDir, "rule")) }

    /**
     * 按包查询熔断：某个应用查询频率异常时，本模块不再为它付出 hook 代价。
     * 阈值/冷却都来自 root 配置（见 [applyCircuitBreakerPreferences]）。
     */
    internal val queryCircuitBreaker = QueryCircuitBreaker()

    // 远程配置 —— 只读，优先级最低
    private var remoteSp: JsonFileSpImpl? = null
    private var remoteConfigFetcher: RemoteConfigFetcher? = null
    private var configSubscriptionManager: ConfigSubscriptionManager? = null

    private var appUid: Int = -1

    // Async database write mechanism
    private val recordQueue = ArrayDeque<MediaProviderRecord>()
    private val recordQueueLock = Any()
    private val droppedRecordCount = AtomicLong(0)
    private var writeHandler: Handler? = null
    private var handlerThread: HandlerThread? = null
    private val hasPendingWrite = AtomicBoolean(false)

    // ==================== 查询熔断配置 ====================

    /**
     * 把 root 偏好里的熔断配置应用到 [queryCircuitBreaker]。
     *
     * 只改这两个字段，不重建实例：正在计数的窗口不该因为改配置而被清空。
     * 手改过的 JSON 值不能让 MediaProvider 崩溃 —— 类型不对或超出范围都退回默认值。
     */
    private fun applyCircuitBreakerPreferences() {
        val breaker = queryCircuitBreaker
        breaker.thresholdPerWindow = rootIntPreference(
            QueryCircuitBreaker.PREFERENCE_THRESHOLD_KEY,
            QueryCircuitBreaker.DEFAULT_THRESHOLD_PER_MINUTE,
        ).coerceAtLeast(0)
        breaker.cooldownMillis = rootIntPreference(
            QueryCircuitBreaker.PREFERENCE_COOLDOWN_SECONDS_KEY,
            (QueryCircuitBreaker.DEFAULT_COOLDOWN_MS / 1000L).toInt(),
        ).toLong().times(1000L).coerceIn(
            QueryCircuitBreaker.MIN_COOLDOWN_MS,
            QueryCircuitBreaker.MAX_COOLDOWN_MS,
        )
    }

    private fun rootIntPreference(key: String, default: Int): Int = try {
        rootSp.getInt(key, default)
    } catch (t: Throwable) {
        L.e("ManagerService", "Invalid root preference '$key', using default $default", t)
        default
    }

    private fun enforceCallerPermission() {
        val callingUid = Binder.getCallingUid()
        if (callingUid != appUid && callingUid != Process.SYSTEM_UID) {
            throw SecurityException("Unauthorized caller: uid=$callingUid")
        }
    }

    fun onCreate(context: Context) {
        this.context = context
        appUid = context.packageManager.getPackageUid(BuildConfig.APPLICATION_ID, 0)
        database = Room
            .databaseBuilder(
                context,
                MediaProviderRecordDatabase::class.java,
                MEDIA_PROVIDER_USAGE_RECORD_DATABASE_NAME
            )
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .build()
        dao = database.mediaProviderRecordDao()
        
        // Initialize async write handler
        handlerThread = HandlerThread("MediaRecordWriter").also { it.start() }
        writeHandler = object : Handler(handlerThread!!.looper) {
            override fun handleMessage(msg: Message) {
                if (msg.what == MSG_WRITE_RECORDS) {
                    flushRecordQueue()
                }
            }
        }

        // 初始化远程配置
        initRemoteConfig()
        writeHandler?.post { pruneOldRecords() }

        // 熔断配置来自 root 偏好；缺失或损坏时用默认值（阈值 0 = 关闭熔断）
        applyCircuitBreakerPreferences()
    }
    
    /**
     * Clean up resources when service is being destroyed.
     * Should be called from Xposed hook when MediaProvider is shutting down.
     */
    fun onDestroy() {
        // Flush remaining records before shutdown
        flushRecordQueueSync()

        // Remove pending dispatch callbacks
        writeHandler?.removeCallbacksAndMessages(null)
        dispatchScheduled = false
        
        writeHandler = null
        handlerThread?.quitSafely()
        handlerThread = null

        database.close()
        
        // 清理远程配置重试线程
        remoteConfigFetcher?.stop()

        // 停止订阅
        configSubscriptionManager?.stop()

        // Clear observers
        observers.kill()
    }

    // ==================== 远程配置 ====================

    /**
     * 初始化远程配置子系统。
     * 创建独立文件用于持久化远程配置，从文件恢复已拉取内容。
     */
    private fun initRemoteConfig() {
        RemoteConfigLogBuffer.log("=== initRemoteConfig ===")
        val remoteFile = File(context.filesDir, "rule_remote")
        RemoteConfigLogBuffer.log("Remote config file: ${remoteFile.absolutePath}")
        remoteSp = RemoteTemplatesFileSp(remoteFile).also { sp ->
            sp.read()
            RemoteConfigLogBuffer.log("remoteSp initialized, size=${sp.file.length()}")
        }
        val fetcher = RemoteConfigFetcher(remoteFile, remoteSp!!).also {
            it.restoreFromFile()
        }
        remoteConfigFetcher = fetcher

        RemoteConfigLogBuffer.log("RemoteConfig initialized, cached templates: ${fetcher.cachedTemplates.size}")

        // 后台重试 / 缓存恢复 / 损坏清理都会改动 cachedTemplates，
        // 统一回调重建 hook 侧模板，避免「UI 显示新规则、hook 仍用旧规则」
        fetcher.onTemplatesChanged = { refreshTemplates() }

        // 初始合并：让 hookers 能看到已缓存的远程模板（包含空清空场景）
        refreshTemplates()

        // 启动订阅（JNI 可用时自动启用，免手动拉取）
        configSubscriptionManager = ConfigSubscriptionManager(remoteFile) {
            remoteSp?.invalidateCache()
            // 订阅更新时同步远程模板到 ruleSp.templates，供 hookers 使用
            refreshTemplates()
        }.also { it.start() }
    }

    /**
     * 用「本地 + 最新远程模板」重建 hook 侧使用的 [Templates] 实例。
     *
     * 这是模板热更新的唯一入口：本地写入、手动拉取、订阅推送、后台重试
     * 成功/失败、缓存恢复与损坏清理都走这里，保证 UI 与 hook 看到的规则一致。
     * 重建（而不是 clearCache）可以保证正在执行的拦截拿到的是同一份快照。
     */
    private fun refreshTemplates() {
        val remoteValues = if (configSubscriptionManager?.isSubscribed == true) {
            ConfigSubscriptionManager.cachedTemplates
        } else {
            remoteConfigFetcher?.cachedTemplates ?: ConfigSubscriptionManager.cachedTemplates
        }
        ruleSp.templates = Templates(ruleSp.read(), remoteValues = remoteValues)
    }

    /**
     * 合并本地配置与远程配置，返回 JSON 字符串。
     *
     * 合并规则（优先级：本地 > 远程）：
     * 1. 以远程模板为基座
     * 2. 本地模板覆盖同名模板（template_name 作为合并键）
     * 3. 仅存在于本地的模板追加到末尾
     */
    private fun mergeTemplates(localJson: String?, remoteJson: String?): String {
        // 没有远程配置时直接返回本地
        if (remoteJson.isNullOrBlank()) return localJson ?: "[]"

        val localArray = try {
            JSONArray(localJson ?: "[]")
        } catch (e: Exception) {
            JSONArray()
        }
        val remoteArray = try {
            JSONArray(remoteJson)
        } catch (e: Exception) {
            JSONArray()
        }

        // 建立 template_name → 本地模板 的索引
        val localByName = mutableMapOf<String, JSONObject>()
        for (i in 0 until localArray.length()) {
            val obj = localArray.optJSONObject(i) ?: continue
            val name = obj.optString("template_name")
            if (name.isNotEmpty()) localByName[name] = obj
        }

        // 构建合并结果：以远程为基，同名的被本地覆盖
        val merged = JSONArray()

        for (i in 0 until remoteArray.length()) {
            val remoteObj = remoteArray.optJSONObject(i) ?: continue
            val name = remoteObj.optString("template_name")
            if (name.isEmpty()) continue

            if (localByName.containsKey(name)) {
                // 本地存在同名模板 → 用本地方覆盖远程
                merged.put(localByName[name]!!)
                localByName.remove(name)
            } else {
                // 仅远程 → 直接使用
                merged.put(remoteObj)
            }
        }

        // 追加仅在本地存在的模板
        for (entry in localByName) {
            merged.put(entry.value)
        }

        return merged.toString()
    }
    
    /**
     * Insert record asynchronously to avoid blocking MediaProvider thread.
     * Records are batched and written in background thread.
     */
    fun insertRecordAsync(record: MediaProviderRecord) {
        if (enqueueRecord(record)) scheduleFlush()
    }
    
    /**
     * Insert multiple records asynchronously.
     */
    fun insertRecordsAsync(records: List<MediaProviderRecord>) {
        var enqueued = false
        records.forEach { enqueued = enqueueRecord(it) || enqueued }
        if (enqueued) scheduleFlush()
    }

    private fun enqueueRecord(record: MediaProviderRecord): Boolean {
        if (writeHandler == null) return false
        synchronized(recordQueueLock) {
            if (recordQueue.size >= MAX_QUEUED_RECORDS) {
                val dropped = droppedRecordCount.incrementAndGet()
                if (dropped == 1L || dropped % DROPPED_RECORD_LOG_INTERVAL == 0L) {
                    L.w(
                        "ManagerService",
                        "Dropped $dropped usage records because the writer queue is full",
                    )
                }
                return false
            }
            recordQueue.offerLast(record)
        }
        return true
    }

    private fun drainRecordBatch(): List<MediaProviderRecord> = synchronized(recordQueueLock) {
        buildList(minOf(recordQueue.size, MAX_BATCH_SIZE)) {
            while (size < MAX_BATCH_SIZE) {
                add(recordQueue.pollFirst() ?: break)
            }
        }
    }

    private fun hasQueuedRecords(): Boolean = synchronized(recordQueueLock) {
        recordQueue.isNotEmpty()
    }
    
    private fun scheduleFlush() {
        if (hasPendingWrite.compareAndSet(false, true)) {
            writeHandler?.sendEmptyMessageDelayed(MSG_WRITE_RECORDS, WRITE_DELAY_MS)
        }
    }
    
    private fun flushRecordQueue() {
        hasPendingWrite.set(false)
        val batch = drainRecordBatch()
        
        var persisted = false
        if (batch.isNotEmpty()) {
            try {
                if (batch.size == 1) {
                    dao.insert(batch[0])
                } else {
                    dao.insertAll(batch)
                }
                persisted = true
            } catch (e: Exception) {
                L.e("Failed to persist usage record batch", e)
            }
        }
        
        // If there are more records, schedule another flush
        if (hasQueuedRecords()) {
            scheduleFlush()
        }
        
        // Dispatch media change after write
        if (persisted) {
            dispatchMediaChange()
        }
        maybePruneOldRecords()
    }
    
    /**
     * Synchronously flush all remaining records in the queue.
     * Used during shutdown to ensure no records are lost.
     */
    private fun flushRecordQueueSync() {
        while (hasQueuedRecords()) {
            val batch = drainRecordBatch()
            
            if (batch.isNotEmpty()) {
                try {
                    if (batch.size == 1) {
                        dao.insert(batch[0])
                    } else {
                        dao.insertAll(batch)
                    }
                } catch (e: Exception) {
                    L.e("Failed to flush usage records", e)
                }
            } else {
                break
            }
        }
    }

    private val packageManagerService: IInterface by lazy {
        val smClass = Class.forName("android.os.ServiceManager", false, classLoader)
        val getService = smClass.getDeclaredMethod("getService", String::class.java)
        getService.isAccessible = true
        val binder = getService.invoke(null, "package") as IBinder
        val pmsClass = Class.forName("android.content.pm.IPackageManager\$Stub", false, classLoader)
        val asInterface = pmsClass.getDeclaredMethod("asInterface", IBinder::class.java)
        asInterface.isAccessible = true
        asInterface.invoke(null, binder) as IInterface
    }

    override fun getModuleVersion() = BuildConfig.VERSION_CODE

    override fun getInstalledPackages(userId: Int, flags: Int): ParceledListSlice<PackageInfo> {
        enforceCallerPermission()
        val getInstalledMethod = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManagerService.javaClass
                .getDeclaredMethod("getInstalledPackages", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        } else {
            packageManagerService.javaClass
                .getDeclaredMethod("getInstalledPackages", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        }
        getInstalledMethod.isAccessible = true
        val flagsArg: Any = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) flags.toLong() else flags
        val parceledListSlice = getInstalledMethod.invoke(
            packageManagerService,
            flagsArg,
            userId
        )
        val getListMethod = parceledListSlice.javaClass
            .getDeclaredMethod("getList")
            .also { it.isAccessible = true }
        val list = (getListMethod.invoke(parceledListSlice) as? List<*>)
            ?.filterIsInstance<PackageInfo>()
            .orEmpty()
        return ParceledListSlice(list)
    }

    override fun getPackageInfo(packageName: String, flags: Int, userId: Int): PackageInfo? {
        enforceCallerPermission()
        val getPkgInfoMethod = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManagerService.javaClass
                .getDeclaredMethod("getPackageInfo", String::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        } else {
            packageManagerService.javaClass
                .getDeclaredMethod("getPackageInfo", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        }
        getPkgInfoMethod.isAccessible = true
        val flagsArg: Any = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) flags.toLong() else flags
        return getPkgInfoMethod.invoke(
            packageManagerService,
            packageName,
            flagsArg,
            userId
        ) as? PackageInfo
    }

    override fun readSp(who: Int): String? {
        enforceCallerPermission()
        return when (who) {
            SpIdentifiers.ROOT_PREFERENCES -> rootSp.read()
            SpIdentifiers.TEMPLATE_PREFERENCES -> {
                val local = ruleSp.read()
                val remote = remoteSp?.read()
                if (remote.isNullOrBlank()) local else mergeTemplates(local, remote)
            }
            SpIdentifiers.REMOTE_PREFERENCES -> remoteSp?.read()
            else -> null
        }
    }

    override fun writeSp(who: Int, what: String) {
        enforceCallerPermission()
        when (who) {
            SpIdentifiers.ROOT_PREFERENCES -> {
                rootSp.write(what)
                // 设置页改完立刻生效，不必等 MediaProvider 重启
                applyCircuitBreakerPreferences()
            }
            SpIdentifiers.TEMPLATE_PREFERENCES -> {
                // 过滤：只将本地模板写入 rule 文件，远程模板保留在 rule_remote
                val remoteJson = remoteSp?.read()
                val filtered = if (!remoteJson.isNullOrBlank()) {
                    val localBefore = ruleSp.read()
                    val remoteNames = try {
                        val arr = JSONArray(remoteJson)
                        (0 until arr.length()).map { arr.getJSONObject(it).optString("template_name") }
                            .filter { it.isNotEmpty() }.toSet()
                    } catch (_: Exception) { emptySet<String>() }
                    val localNamesBefore = try {
                        val arr = JSONArray(localBefore ?: "[]")
                        (0 until arr.length()).map { arr.getJSONObject(it).optString("template_name") }
                            .filter { it.isNotEmpty() }.toSet()
                    } catch (_: Exception) { emptySet<String>() }
                    val remoteOnly = remoteNames - localNamesBefore
                    if (remoteOnly.isNotEmpty()) {
                        try {
                            val incoming = JSONArray(what)
                            val filtered = JSONArray()
                            for (i in 0 until incoming.length()) {
                                val obj = incoming.getJSONObject(i)
                                if (obj.optString("template_name") !in remoteOnly) {
                                    filtered.put(obj)
                                }
                            }
                            filtered.toString()
                        } catch (_: Exception) { what }
                    } else what
                } else what
                ruleSp.write(filtered)
                // 本地写入后重建 ruleSp.templates，保留远程合并
                refreshTemplates()
            }
            SpIdentifiers.REMOTE_PREFERENCES -> {
                // 远程配置只读，静默忽略写入
                me.gm.cleaner.plugin.util.L.d("ManagerService", "writeSp(REMOTE) ignored — read-only")
            }
        }
    }

    // ----- 远程配置接口 -----

    override fun readRuleSp(): String? {
        enforceCallerPermission()
        return ruleSp.read()
    }

    override fun readRemoteSp(): String? {
        enforceCallerPermission()
        return remoteSp?.read()
    }

    override fun writeRemoteSp(what: String) {
        enforceCallerPermission()
        // 远程配置只读，静默忽略
        me.gm.cleaner.plugin.util.L.d("ManagerService", "writeRemoteSp ignored — read-only")
    }

    override fun triggerRemotePull(): Boolean {
        enforceCallerPermission()
        RemoteConfigLogBuffer.log("=== triggerRemotePull called from client ===")
        val fetcher = remoteConfigFetcher
        if (fetcher == null) {
            RemoteConfigLogBuffer.log("ERROR: remoteConfigFetcher not initialized")
            return false
        }

        val subscribed = configSubscriptionManager?.isSubscribed == true
        if (subscribed) {
            RemoteConfigLogBuffer.log("Subscribed mode: will re-subscribe after pull")
            configSubscriptionManager?.stop()
        }

        RemoteConfigLogBuffer.log("Cached before pull: ${fetcher.cachedTemplates.size} templates, " +
                "lastPull=${fetcher.lastPullTimestamp}, error=${fetcher.lastError}")
        val success = fetcher.pull()
        if (success) {
            // 拉取成功后重建合并视图（fetcher 回调也会触发一次，这里保证手动路径一定刷新）
            RemoteConfigLogBuffer.log("Pull succeeded, refreshing merged templates")
            remoteSp?.invalidateCache()
            refreshTemplates()
            RemoteConfigLogBuffer.log("Merged config will include ${fetcher.cachedTemplates.size} remote templates")
        } else {
            RemoteConfigLogBuffer.log("Pull failed, retry scheduled automatically")
        }

        // 订阅模式：拉取后重新订阅，刷新推送通道
        if (subscribed) {
            RemoteConfigLogBuffer.log("Re-subscribing after manual pull")
            configSubscriptionManager?.start()
        }

        RemoteConfigLogBuffer.log("=== triggerRemotePull end → $success ===")
        return success
    }

    override fun getRemoteConfigStatus(): String? {
        enforceCallerPermission()
        val fetcher = remoteConfigFetcher ?: return """{"lastPull":0,"error":"not initialized","templateCount":0}"""
        val subscribed = configSubscriptionManager?.isSubscribed == true
        val status = JSONObject().apply {
            put("lastPull", if (subscribed) ConfigSubscriptionManager.lastPullTimestamp
                           else fetcher.lastPullTimestamp)
            put("error", if (subscribed) ConfigSubscriptionManager.lastError
                         else fetcher.lastError ?: JSONObject.NULL)
            put("templateCount", if (subscribed) ConfigSubscriptionManager.cachedTemplates.size
                                 else fetcher.cachedTemplates.size)
            put("logCount", RemoteConfigLogBuffer.size())
            put("isRetrying", fetcher.isRetrying)
            put("isSubscribed", subscribed)
            put("subscribeStatus", ConfigSubscriptionManager.subscribeStatus)
            put("lastStartError", ConfigSubscriptionManager.lastStartError ?: JSONObject.NULL)
        }
        return status.toString()
    }

    override fun getRemoteConfigLogs(): String? {
        enforceCallerPermission()
        return RemoteConfigLogBuffer.toJson(100)
    }

    override fun clearAllTables() {
        enforceCallerPermission()
        val handler = writeHandler
        if (handler == null || Looper.myLooper() == handler.looper) {
            clearRecordsInternal()
            return
        }
        val latch = CountDownLatch(1)
        handler.post {
            try {
                clearRecordsInternal()
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(CLEAR_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw IllegalStateException("Timed out clearing usage records")
        }
    }

    override fun packageUsageTimes(operation: Int, packageNames: List<String>): Int {
        enforceCallerPermission()
        return dao.packageUsageTimes(operation, packageNames.toTypedArray())
    }

    override fun registerMediaChangeObserver(observer: IMediaChangeObserver) {
        enforceCallerPermission()
        observers.register(observer)
    }

    override fun unregisterMediaChangeObserver(observer: IMediaChangeObserver) {
        enforceCallerPermission()
        observers.unregister(observer)
    }

    private var lastDispatchTime = 0L
    private var dispatchScheduled = false

    /**
     * Dispatch media change with debouncing to avoid excessive notifications.
     * Multiple calls within 500ms will be coalesced into a single notification.
     * Uses a scheduled approach to batch multiple rapid changes.
     */
    @Synchronized
    fun dispatchMediaChange() {
        val now = SystemClock.uptimeMillis()
        
        // If we're within the debounce window, schedule a delayed dispatch
        if (now - lastDispatchTime < DEBOUNCE_INTERVAL_MS) {
            if (!dispatchScheduled) {
                dispatchScheduled = true
                writeHandler?.postDelayed({
                    dispatchMediaChangeInternal()
                }, DEBOUNCE_INTERVAL_MS - (now - lastDispatchTime))
            }
            return
        }
        
        // Otherwise, dispatch immediately
        dispatchMediaChangeInternal()
    }

    private fun clearRecordsInternal() {
        writeHandler?.removeMessages(MSG_WRITE_RECORDS)
        synchronized(recordQueueLock) { recordQueue.clear() }
        hasPendingWrite.set(false)
        database.clearAllTables()
        dispatchMediaChange()
    }

    private var lastPruneTime = 0L

    private fun maybePruneOldRecords() {
        val now = System.currentTimeMillis()
        if (now - lastPruneTime >= PRUNE_INTERVAL_MS) pruneOldRecords(now)
    }

    private fun pruneOldRecords(now: Long = System.currentTimeMillis()) {
        try {
            val deleted = dao.deleteOlderThan(now - RECORD_RETENTION_MS)
            lastPruneTime = now
            if (deleted > 0) dispatchMediaChange()
        } catch (e: Exception) {
            L.e("Failed to prune old usage records", e)
        }
    }
    
    private fun dispatchMediaChangeInternal() {
        val now = SystemClock.uptimeMillis()
        lastDispatchTime = now
        dispatchScheduled = false
        
        var i = observers.beginBroadcast()
        while (i > 0) {
            i--
            val observer = observers.getBroadcastItem(i)
            if (observer != null) {
                try {
                    observer.onChange()
                } catch (ignored: RemoteException) {
                }
            }
        }
        observers.finishBroadcast()
    }

    companion object {
        const val MEDIA_PROVIDER_USAGE_RECORD_DATABASE_NAME = "media_provider.db"

        private const val MSG_WRITE_RECORDS = 1
        private const val WRITE_DELAY_MS = 100L // Batch writes within 100ms
        private const val MAX_BATCH_SIZE = 50
        private const val MAX_QUEUED_RECORDS = 500
        private const val DROPPED_RECORD_LOG_INTERVAL = 100L
        private const val DEBOUNCE_INTERVAL_MS = 500L // Debounce interval for media change notifications
        private const val CLEAR_TIMEOUT_SECONDS = 5L
        private const val PRUNE_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val RECORD_RETENTION_MS = 90L * 24L * 60L * 60L * 1000L
    }
}

/**
 * 远程配置缓存文件（rule_remote）。
 *
 * 文件内容是模板 JSON **数组**（形如 [{...}, {...}]），而 [JsonFileSpImpl] 默认用
 * JSONObject(what) 校验，写入数组必抛 JSONException —— 结果是远程配置既落不了盘、
 * 也无法在损坏时清空。这里改成按数组校验，并允许写入空内容（清空缓存）。
 */
private class RemoteTemplatesFileSp(src: File) : JsonFileSpImpl(src) {
    override fun validateContent(what: String) {
        if (what.isBlank()) return
        JSONArray(what)
    }
}
