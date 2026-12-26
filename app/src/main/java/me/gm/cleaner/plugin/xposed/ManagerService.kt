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
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo

import android.database.Cursor
import android.database.MatrixCursor
import android.os.*
import androidx.room.Room
import androidx.room.RoomDatabase
import me.gm.cleaner.plugin.BuildConfig
import me.gm.cleaner.plugin.IManagerService
import me.gm.cleaner.plugin.IMediaChangeObserver
import me.gm.cleaner.plugin.dao.MIGRATION_1_4
import me.gm.cleaner.plugin.dao.MIGRATION_2_4
import me.gm.cleaner.plugin.dao.MIGRATION_3_4
import me.gm.cleaner.plugin.dao.MediaProviderRecord
import me.gm.cleaner.plugin.dao.MediaProviderRecordDao
import me.gm.cleaner.plugin.dao.MediaProviderRecordDatabase
import me.gm.cleaner.plugin.model.ParceledListSlice
import me.gm.cleaner.plugin.model.SpIdentifiers
import me.gm.cleaner.plugin.model.Templates
import me.gm.cleaner.plugin.recording.RecordBuffer
import me.gm.cleaner.plugin.recording.RecordPolicy
import me.gm.cleaner.plugin.recording.RecordWriter
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.hooker.FuseEventBridge
import me.gm.cleaner.plugin.xposed.hooker.QueryCircuitBreaker
import me.gm.cleaner.plugin.xposed.hooker.ScanQueryClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

class ManagerService : IManagerService.Stub() {
    lateinit var classLoader: ClassLoader

    lateinit var context: Context
        private set
    private lateinit var database: MediaProviderRecordDatabase
    lateinit var dao: MediaProviderRecordDao
        private set
    private val observers = RemoteCallbackList<IMediaChangeObserver>()
    val rootSp by lazy { JsonFileSpImpl(File(context.filesDir, "root")) }
    val ruleSp by lazy { TemplatesJsonFileSpImpl(File(context.filesDir, "rule")) }

    /**
     * 按包查询熔断：某个应用查询频率异常时，本模块只为它保留过滤下推，跳过记录等代价大的部分。
     * 阈值/冷却都来自 root 配置（见 [applyCircuitBreakerPreferences]）。
     */
    internal val queryCircuitBreaker = QueryCircuitBreaker()

    // 远程配置 —— 只读，优先级最低
    private var remoteSp: JsonFileSpImpl? = null

    /** 远程模板快照的唯一持有者：拉取、推送、磁盘重读都经由它提交 */
    private var remoteConfigStore: RemoteConfigStore? = null
    private var remoteConfigFetcher: RemoteConfigFetcher? = null
    private var configSubscriptionManager: ConfigSubscriptionManager? = null

    private var appUid: Int = -1

    /** [isSystemPackage] 的按包缓存：模板过滤在每次查询/readdir 的热路径上，不宜每次跨进程问 PackageManager */
    private val systemAppCache = ConcurrentHashMap<String, Boolean>()

    /**
     * 用量记录的唯一写者：SQL 打开/迁移/写入/清理/关闭都在它自己的 worker 线程上，
     * hook 只把记录交给它的有界缓冲（见 [RecordBuffer]）。
     */
    private var recordWriter: RecordWriter? = null

    /** hook 侧是否应当记录：写者可用且用量记录开关打开。 */
    val recordingEnabled: Boolean get() = recordWriter?.enabled == true

    /**
     * 扫描路径改写开关（FUSE-EVENTS.md v5 的 P2a，默认开启）。
     *
     * 关掉后 `scan_file` 一律原样透传；配置损坏时按默认值（开）处理 —— 不能让手改坏的 JSON
     * 把扫描改写永久关死，那样只能靠清数据恢复。
     */
    val scanRedirectEnabled: Boolean get() = try {
        rootSp.getBoolean(SCAN_REDIRECT_PREFERENCE_KEY, true)
    } catch (t: Throwable) {
        L.e("ManagerService", "Invalid '$SCAN_REDIRECT_PREFERENCE_KEY' preference, using default", t)
        true
    }

    /**
     * FUSE 扫描查询通道（P2b）的客户端：每 generation 一个，带熔断与统计。
     *
     * 放在服务里是因为它要跨 hook 调用共享熔断状态；通道本身是每线程一条连接（native 侧），
     * 这里只做「能不能问、问到了怎么解释」。
     */
    val scanQuery = ScanQueryClient()

    /** 设置页/诊断用的通道状态（JSON）：可用性、冷却剩余、各类计数。 */
    fun scanQueryStatusJson(): String = scanQuery.statusJson()

    /**
     * FUSE 事件补扫开关（P3，默认开启）。
     *
     * 与 [scanRedirectEnabled] 是**两个**开关：扫描改写决定「应用自己扫的时候怎么翻路径」，
     * 事件补扫决定「应用不扫的时候我们要不要替它扫」。关掉任何一个都不再订阅事件通道。
     */
    val fuseEventScanEnabled: Boolean get() = try {
        rootSp.getBoolean(FUSE_EVENT_SCAN_PREFERENCE_KEY, true)
    } catch (t: Throwable) {
        L.e("ManagerService", "Invalid '$FUSE_EVENT_SCAN_PREFERENCE_KEY' preference, using default", t)
        true
    }

    /**
     * 是否把 injector 的 GLOBAL_INJECT 同步到全局模板（默认开启）。
     *
     * 关掉后全局模板的注入状态以模板自身配置为准，两侧可以分别调。
     */
    private fun syncGlobalInjectEnabled(): Boolean = try {
        rootSp.getBoolean(SYNC_GLOBAL_INJECT_PREFERENCE_KEY, true)
    } catch (t: Throwable) {
        L.e("ManagerService", "Invalid '$SYNC_GLOBAL_INJECT_PREFERENCE_KEY' preference, using default", t)
        true
    }

    /**
     * 事件补扫（P3）：订阅 \`nsp_fs_events\`，把 \`write_done\` 变成延迟扫描。
     * 只依赖 context 和 scanQuery。
     */
    private var fuseEvents: FuseEventBridge? = null

    /** 设置页/诊断用的事件通道状态（JSON）。 */
    fun fuseEventStatusJson(): String = fuseEvents?.statusJson() ?: "{}"

    /** 开关变化时立即生效（不需要重启 MediaProvider）。 */
    fun applyFuseEventPreference() {
        fuseEvents?.applyPreference()
    }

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
            // v1/v2 直接跳到 v4：不建索引、不批量删旧日志（旧表交给 RecordStore 的有界清理）
            .addMigrations(MIGRATION_1_4, MIGRATION_2_4, MIGRATION_3_4)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()
        dao = database.mediaProviderRecordDao()

        // 用量记录写者：首次打开数据库（含迁移）也在它自己的 worker 线程上完成
        recordWriter = RecordWriter(
            database,
            context.getDatabasePath(MEDIA_PROVIDER_USAGE_RECORD_DATABASE_NAME),
            usageRecordPreferenceEnabled(),
            ::dispatchMediaChangeInternal,
        )

        // 「同步全局注入」是本地策略，必须在第一次拉取/推送合并之前生效
        RemoteConfigFetcher.setFollowGlobalInject(syncGlobalInjectEnabled())

        // 初始化远程配置
        initRemoteConfig()

        // 熔断配置来自 root 偏好；缺失或损坏时用默认值（阈值 0 = 关闭熔断）
        applyCircuitBreakerPreferences()

        // 事件补扫（P3）：订阅失败只是没有加速器，扫描改写（P2a/P2b）照常工作
        runCatching {
            fuseEvents = FuseEventBridge(
                context = context,
                queryClient = scanQuery,
                templates = { ruleSp.templates },
                enabled = { fuseEventScanEnabled && scanRedirectEnabled },
            )
            fuseEvents?.start()
        }.onFailure {
            runCatching { fuseEvents?.stop() }
            fuseEvents = null
            L.e("ManagerService", "Failed to start fuse event bridge", it)
        }
    }

    /** 与 R.string.usage_record_key 保持一致。 */
    private fun usageRecordPreferenceEnabled(): Boolean = try {
        rootSp.getBoolean(USAGE_RECORD_PREFERENCE_KEY, true)
    } catch (t: Throwable) {
        // 手改过的 JSON 值（类型不对）不能让 MediaProvider 起不来，退回默认值
        L.e("ManagerService", "Invalid '$USAGE_RECORD_PREFERENCE_KEY' preference, using default", t)
        true
    }
    
    /**
     * Clean up resources when service is being destroyed.
     * Should be called from Xposed hook when MediaProvider is shutting down.
     */
    fun onDestroy() = close()

    /**
     * 释放资源。记录写者会先在它自己的线程上收尾（未落盘的诊断数据可以丢，
     * 但 SQL 关闭必须在同一个线程上），然后才断开观察者与远程配置。
     */
    fun close() {
        // 事件补扫：先停订阅线程，再关数据库（扫描会写媒体库，不该在 close 之后还在跑）
        runCatching { fuseEvents?.stop() }
        fuseEvents = null

        val writer = recordWriter
        recordWriter = null
        // 写者接管数据库之前若初始化中断，由这里释放数据库。
        if (writer != null) writer.close() else if (::database.isInitialized) database.close()

        // 清理远程配置重试线程
        remoteConfigFetcher?.stop()

        // 停止订阅
        configSubscriptionManager?.stop()

        remoteConfigStore?.onSnapshotChanged = null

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
        val sp = RemoteTemplatesFileSp(remoteFile).also { sp ->
            sp.read()
            RemoteConfigLogBuffer.log("remoteSp initialized, size=${sp.file.length()}")
        }
        remoteSp = sp

        val store = RemoteConfigStore(RemoteTemplatesStorage(sp))
        remoteConfigStore = store
        // 冷启动把模板与 STATIC 开关一起装回来，不用等第一次 STATIC 才补齐
        store.restoreFromDisk()
        RemoteConfigLogBuffer.log(
            "Remote snapshot restored: v=${store.version}, templates=${store.templates.size}, " +
                "switchesKnown=${store.switches != null}, skipSystemApps=${store.skipSystemApps}"
        )

        // 拉取、推送、磁盘重读都只经由 store 替换快照，替换后统一从这里重建 hook 侧模板，
        // 避免「UI 显示新规则、hook 仍用旧规则」
        store.onSnapshotChanged = { refreshTemplates() }

        remoteConfigFetcher = RemoteConfigFetcher(store)

        // 初始合并：让 hookers 能看到已缓存的远程模板（包含空清空场景）
        refreshTemplates()

        // 创建订阅管理器；是否自动启动由用户设置 remote_auto_sync 决定（默认关闭）
        configSubscriptionManager = ConfigSubscriptionManager(store)
        if (remoteAutoSyncEnabled()) {
            RemoteConfigLogBuffer.log("Auto sync enabled, starting subscription")
            configSubscriptionManager?.start()
        } else {
            RemoteConfigLogBuffer.log("Auto sync disabled, subscription not started")
        }
    }

    /**
     * 远程配置自动同步开关（root 偏好 remote_auto_sync，默认关闭）。
     *
     * 手改过的 JSON 值（类型不对）不能让 MediaProvider 起不来，退回默认值。
     */
    private fun remoteAutoSyncEnabled(): Boolean = try {
        rootSp.getBoolean(REMOTE_AUTO_SYNC_PREFERENCE_KEY, false)
    } catch (t: Throwable) {
        L.e("ManagerService", "Invalid '$REMOTE_AUTO_SYNC_PREFERENCE_KEY' preference, using default", t)
        false
    }

    /**
     * 用户改完自动同步开关后立刻生效：开启则启动订阅，关闭则停止订阅。
     * 订阅更新回调只刷新模板缓存，停止不会丢失已拉取的远程配置（仍在 rule_remote）。
     */
    private fun applyRemoteAutoSyncPreference() {
        val manager = configSubscriptionManager ?: return
        if (remoteAutoSyncEnabled()) {
            if (!manager.isSubscribed) {
                RemoteConfigLogBuffer.log("Auto sync turned on, starting subscription")
                manager.start()
            }
        } else {
            if (manager.isSubscribed) {
                RemoteConfigLogBuffer.log("Auto sync turned off, stopping subscription")
            }
            manager.stop()
        }
    }

    /**
     * 用「本地 + 最新远程模板」重建 hook 侧使用的 [Templates] 实例。
     *
     * 这是模板热更新的唯一入口：本地写入、手动拉取、订阅推送、后台重试
     * 成功/失败、缓存恢复与损坏清理都走这里，保证 UI 与 hook 看到的规则一致。
     * 重建（而不是 clearCache）可以保证正在执行的拦截拿到的是同一份快照。
     *
     * 读远程模板与赋值必须是一步：两处并发刷新时，先取到旧快照的那一次可能后赋值，
     * 把新提交的模板盖回去。快照提交本身在 [RemoteConfigStore] 的锁里、并且是在锁内
     * 回调这里，所以按提交顺序串行执行就能让最后一次提交最终生效（锁序只有 store → 此处，
     * 本方法不再回头拿 store 的锁）。
     */
    @Synchronized
    private fun refreshTemplates() {
        val store = remoteConfigStore
        ruleSp.templates = Templates(
            ruleSp.read(),
            remoteValues = store?.templates ?: emptyList(),
            skipSystemApps = store?.skipSystemApps ?: false,
            systemAppLookup = ::isSystemPackage,
            // 只保留本用户的段（工作资料/应用分身同名包各一段）；用户号未知时不裁剪
            processUserId = if (appUid >= 0) appUid / PER_USER_UID_RANGE else null,
        )
    }

    /**
     * 包名 → 是否系统应用。
     *
     * SKIP_SYSTEM_APPS 的语义在 injector 侧是「不注入系统应用」，因此这里要按与它一致的
     * 口径判定：预装应用（FLAG_SYSTEM）与系统应用的更新（FLAG_UPDATED_SYSTEM_APP）。
     * 查询结果按包名缓存——这个判定在每次 readdir / 查询的模板过滤里都要走，而
     * PackageManager 调用是跨进程的；解析不到（已卸载、包管理器异常）按非系统应用处理，
     * 宁可多套一层模板，也不把普通应用的规则丢掉。
     */
    private fun isSystemPackage(packageName: String): Boolean {
        systemAppCache[packageName]?.let { return it }
        val isSystem = try {
            val flags = context.packageManager.getApplicationInfo(packageName, 0).flags
            flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        } catch (t: Throwable) {
            false
        }
        systemAppCache[packageName] = isSystem
        return isSystem
    }

    /**
     * 模板 JSON 的身份键：模板名 + 用户号，与运行时 [Templates] 的身份键同口径。
     *
     * 缺 user_id（旧发布端发布的段、管理端新建的本地模板）按全用户段计，用
     * [Templates.ALL_USERS_USER_ID] 表示：显式 user 0 与「没写用户」是两种语义，不能合并成
     * 同一个键——否则工作资料里同名同包的两段会互相顶掉。
     */
    private fun templateKey(obj: JSONObject): String {
        val name = templateNameOf(obj)
        val raw = obj.opt("user_id")
        val userId = when {
            raw == null || raw == JSONObject.NULL -> Templates.ALL_USERS_USER_ID
            raw is Number -> raw.toInt()
            else -> raw.toString().trim().toIntOrNull() ?: Templates.ALL_USERS_USER_ID
        }
        return "$name#$userId"
    }

    /**
     * 模板名（[TemplateCompat] 的键名别名一起认）。
     *
     * 只用 template_name 取值时，历史版本用 name 写下的段落会被当成「没有名字」而在合并里
     * 整条丢掉——用户一保存，这些段就从本地文件里消失了。
     */
    private fun templateNameOf(obj: JSONObject): String =
        obj.optString("template_name").ifEmpty { obj.optString("name") }

    /**
     * 合并本地配置与远程配置，返回 JSON 字符串。
     *
     * 合并规则（优先级：远程 > 本地）：
     * 1. 以远程模板为基座——远程段是注入器发布的同一份真值，FUSE 已按它裁决
     * 2. 本地模板只在远程没有同键段（名 + 用户号）时补充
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

        // 建立「名 + 用户号」→ 本地模板 的索引
        val localByKey = mutableMapOf<String, JSONObject>()
        for (i in 0 until localArray.length()) {
            val obj = localArray.optJSONObject(i) ?: continue
            if (templateNameOf(obj).isEmpty()) continue
            localByKey[templateKey(obj)] = obj
        }

        // 构建合并结果：远程段为准，本地只在没有同键段时补充
        val merged = JSONArray()

        for (i in 0 until remoteArray.length()) {
            val remoteObj = remoteArray.optJSONObject(i) ?: continue
            if (templateNameOf(remoteObj).isEmpty()) continue
            merged.put(remoteObj)
            localByKey.remove(templateKey(remoteObj))
        }

        // 追加仅在本地存在的模板
        for (entry in localByKey) {
            merged.put(entry.value)
        }

        return merged.toString()
    }

    /**
     * 查询采样票据：同一「包 + 媒体集合 + 过滤状态 + 分钟窗口」只采一次明细，
     * 其余命中只累加事件计数（见 [RecordBuffer]）。
     */
    fun queryRecordTicket(packageName: String, table: Int, filtered: Boolean): RecordBuffer.Ticket? =
        recordWriter?.query(packageName, table, filtered, System.currentTimeMillis())

    /**
     * Insert record asynchronously to avoid blocking MediaProvider thread.
     * Records go through the bounded buffer of [RecordWriter] and are batched by its worker.
     */
    fun insertRecordAsync(record: MediaProviderRecord, ticket: RecordBuffer.Ticket? = null) {
        recordWriter?.offer(record, ticket)
    }

    /**
     * Insert multiple records asynchronously.
     */
    fun insertRecordsAsync(records: List<MediaProviderRecord>) {
        records.forEach { insertRecordAsync(it) }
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
        // appUid 由 MediaProvider 的 Context 查询得到，和此处的 PackageManager 属于同一用户。
        // 让系统自己解包，避免依赖 Android 17 起变化的 IPackageManager 返回类型。
        if (userId == appUid / PER_USER_UID_RANGE) {
            return ParceledListSlice(context.packageManager.getInstalledPackages(flags))
        }

        // 公开接口不能指定用户，跨用户请求仍须传入原始 userId。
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
        return ParceledListSlice(unpackPackageList(parceledListSlice))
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

    /**
     * 远程模板的数组原文（不含版本化封装）。
     *
     * 磁盘上的远程配置是 `{"schema":…,"content":{"body":"[…]"},"switches":…}` 这样的文档，
     * 整份文本不是模板数组：把它当 JSONArray 解析会抛异常，合并时远程段就整段消失，
     * 应用列表的规则数、编辑与移除、备份、写入过滤会一起失真。
     * 优先取已经装进内存的快照（它保存的就是解码后的数组原文），没有快照时再解码磁盘文档。
     */
    private fun remoteTemplatesJson(): String? =
        remoteConfigStore?.content ?: remoteSp?.read()?.let { text ->
            try {
                RemoteConfigSnapshot.decode(text)?.content
            } catch (e: Exception) {
                L.e("ManagerService", "remote snapshot decode failed", e)
                null
            }
        }

    override fun readSp(who: Int): String? {
        enforceCallerPermission()
        return when (who) {
            SpIdentifiers.ROOT_PREFERENCES -> rootSp.read()
            SpIdentifiers.TEMPLATE_PREFERENCES -> {
                val local = ruleSp.read()
                val remote = remoteTemplatesJson()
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
                applyRemoteAutoSyncPreference()
                applyFuseEventPreference()
                // 同步全局注入是本地开关，下一次拉取要按新值决定是否改写模板
                RemoteConfigFetcher.setFollowGlobalInject(syncGlobalInjectEnabled())
                // 关闭用量记录时同时作废正在收集的采样，并等当前这批写入结束
                recordWriter?.setEnabled(usageRecordPreferenceEnabled())
            }
            SpIdentifiers.TEMPLATE_PREFERENCES -> {
                // 过滤：只将本地模板写入 rule 文件，远程模板保留在远程文档里
                val remoteJson = remoteTemplatesJson()
                val filtered = if (!remoteJson.isNullOrBlank()) {
                    val localBefore = ruleSp.read()
                    // 键是「名 + 用户号」：只按名字过滤会把工作资料里同名的一段连带挡掉
                    val remoteKeys = try {
                        val arr = JSONArray(remoteJson)
                        (0 until arr.length()).map { templateKey(arr.getJSONObject(it)) }.toSet()
                    } catch (_: Exception) { emptySet<String>() }
                    val localKeysBefore = try {
                        val arr = JSONArray(localBefore ?: "[]")
                        (0 until arr.length()).map { templateKey(arr.getJSONObject(it)) }.toSet()
                    } catch (_: Exception) { emptySet<String>() }
                    val remoteOnly = remoteKeys - localKeysBefore
                    if (remoteOnly.isNotEmpty()) {
                        try {
                            val incoming = JSONArray(what)
                            val filtered = JSONArray()
                            for (i in 0 until incoming.length()) {
                                val obj = incoming.getJSONObject(i)
                                if (templateKey(obj) !in remoteOnly) {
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

    /**
     * 远程模板数组原文。
     *
     * 返回的是快照里的模板数组，不是文件原文 —— rule_remote 存的是带版本信息的文档，
     * 调用方按模板数组解析。
     */
    override fun readRemoteSp(): String? {
        enforceCallerPermission()
        return remoteConfigStore?.content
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

        val store = remoteConfigStore
        RemoteConfigLogBuffer.log("Snapshot before pull: ${store?.templates?.size ?: 0} templates, " +
                "v=${store?.version ?: 0}, error=${fetcher.lastError}")
        val success = fetcher.pull()
        if (success) {
            // 拉取成功后重建合并视图（store 回调也会触发一次，这里保证手动路径一定刷新）
            RemoteConfigLogBuffer.log("Pull succeeded, refreshing merged templates")
            refreshTemplates()
            RemoteConfigLogBuffer.log("Merged config will include ${store?.templates?.size ?: 0} remote templates")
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

    /**
     * 从磁盘重读全部持久化状态并重建模板。
     *
     * 设置（root）、本地模板（rule）与远程缓存（rule_remote）都在内存里留了一份解析结果或原始内容，
     * 外部删除或改写文件不会自己传导进来，必须显式重读。设置先重读并立刻套用，
     * 否则订阅、熔断、事件补扫等仍按旧值走；模板重读之后再统一重建合并视图。
     * 远程缓存文件是远程配置的唯一持久化来源，文件缺失即等于没有远程配置，
     * 订阅侧快照（refreshTemplates 优先读它）必须一起清，否则仍会拿到旧模板。
     * 自动同步开启时再向 injector 拉一次，保证与最新广播一致。
     */
    override fun reloadFromDisk(): Boolean {
        enforceCallerPermission()
        RemoteConfigLogBuffer.log("=== reloadFromDisk called from client ===")

        rootSp.reload()
        RemoteConfigFetcher.setFollowGlobalInject(syncGlobalInjectEnabled())
        applyCircuitBreakerPreferences()
        applyRemoteAutoSyncPreference()
        applyFuseEventPreference()
        recordWriter?.setEnabled(usageRecordPreferenceEnabled())
        RemoteConfigLogBuffer.log("Root preferences reloaded, auto sync: ${remoteAutoSyncEnabled()}")

        ruleSp.reload()
        systemAppCache.clear()
        RemoteConfigLogBuffer.log("Local templates reloaded: ${ruleSp.templates.values.size}")

        val store = remoteConfigStore
        if (store == null) {
            RemoteConfigLogBuffer.log("ERROR: remoteConfigStore not initialized")
            refreshTemplates()
            return false
        }

        val loadedFromFile = store.reloadFromDisk()
        refreshTemplates()
        RemoteConfigLogBuffer.log(
            "Reloaded from cache: $loadedFromFile, version=${store.version}, templates=${store.templates.size}"
        )

        if (remoteAutoSyncEnabled()) {
            RemoteConfigLogBuffer.log("Auto sync enabled, pulling after reload")
            triggerRemotePull()
        }
        return true
    }

    override fun getRemoteConfigStatus(): String? {
        enforceCallerPermission()
        val store = remoteConfigStore
            ?: return """{"lastPull":0,"error":"not initialized","templateCount":0}"""
        val fetcher = remoteConfigFetcher
        val subscribed = configSubscriptionManager?.isSubscribed == true
        val status = JSONObject().apply {
            put("lastPull", store.version)
            put("error", fetcher?.lastError ?: ConfigSubscriptionManager.lastError ?: JSONObject.NULL)
            put("templateCount", store.templates.size)
            put("logCount", RemoteConfigLogBuffer.size())
            put("isRetrying", fetcher?.isRetrying ?: false)
            put("isSubscribed", subscribed)
            put("subscribeStatus", ConfigSubscriptionManager.subscribeStatus)
            put("autoSync", remoteAutoSyncEnabled())
            put("skipSystemApps", store.skipSystemApps)
            // 开关值是否已知：冷启动恢复出来的快照带上一轮读到的 STATIC 开关
            put("switchesKnown", store.switches != null)
            put("followGlobalInject", RemoteConfigFetcher.followGlobalInject)
            put("lastStartError", ConfigSubscriptionManager.lastStartError ?: JSONObject.NULL)
        }
        return status.toString()
    }

    override fun getRemoteConfigLogs(): String? {
        enforceCallerPermission()
        return RemoteConfigLogBuffer.toJson(100)
    }

    override fun getScanQueryStatus(): String {
        enforceCallerPermission()
        return scanQueryStatusJson()
    }

    override fun getFuseEventStatus(): String {
        enforceCallerPermission()
        return fuseEventStatusJson()
    }

    /**
     * 清空用量记录。
     *
     * 不再走 Room 的 clearAllTables()：那会整表删除并重建，旧实现还会把整库回收的代价
     * 带进 MediaProvider 的 Binder 调用。现在只落一个持久的 id 截止点（立刻不可见），
     * 物理删除由写者的有界维护任务慢慢回收（见 RecordStore）。
     */
    override fun clearAllTables() {
        enforceCallerPermission()
        checkNotNull(recordWriter) { "Record writer unavailable" }.clear()
    }

    /**
     * 客户端（本模块 UI）按时间范围读取用量记录。
     *
     * 写者还没就绪时直接返回空结果：读路径不能替写者去打开/迁移数据库。
     */
    @Suppress("WrongConstant") // Values are validated by the client-query protocol before this call.
    fun loadRecords(start: Long, end: Long, operations: IntArray): Cursor {
        if (recordWriter?.ready != true) return MatrixCursor(EMPTY_RECORD_COLUMNS)
        return dao.loadForTimeMillis(
            maxOf(start, System.currentTimeMillis() - RecordPolicy.RETENTION_MS), end, operations,
        )
    }

    override fun packageUsageTimes(operation: Int, packageNames: List<String>): Int {
        enforceCallerPermission()
        if (recordWriter?.ready != true) return 0
        return dao.packageUsageTimes(
            operation,
            packageNames.toTypedArray(),
            System.currentTimeMillis() - RecordPolicy.RETENTION_MS,
        )
    }

    /**
     * 用量记录存储状态（JSON）。
     *
     * [RecordWriter.statusJson] 由写者线程在每次维护后更新，这里只是读一个 volatile 字段，
     * 不会碰数据库，可以安全地被 UI 反复轮询。
     */
    override fun getRecordStorageStatus(): String {
        enforceCallerPermission()
        return recordWriter?.statusJson ?: "{\"state\":\"starting\"}"
    }

    override fun registerMediaChangeObserver(observer: IMediaChangeObserver) {
        enforceCallerPermission()
        observers.register(observer)
    }

    override fun unregisterMediaChangeObserver(observer: IMediaChangeObserver) {
        enforceCallerPermission()
        observers.unregister(observer)
    }

    /**
     * 请求一次「用量记录已变化」通知。
     *
     * 去抖与串行化交给 RecordWriter.signalChange（写者线程上执行，2 秒窗口合并），
     * hook 线程不再自己维护 Handler 定时器。
     */
    fun dispatchMediaChange() {
        recordWriter?.signalChange()
    }

    private fun dispatchMediaChangeInternal() {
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

        /** 与 R.string.usage_record_key 一致（translatable=false）；见 usageRecordPreferenceEnabled。 */
        private const val USAGE_RECORD_PREFERENCE_KEY = "usage_record"

        /** 远程配置自动同步开关（可选开启，默认关闭）；见 remoteAutoSyncEnabled。 */
        const val REMOTE_AUTO_SYNC_PREFERENCE_KEY = "remote_auto_sync"

        /** 扫描路径改写开关（默认开启）；见 [scanRedirectEnabled]。 */
        const val SCAN_REDIRECT_PREFERENCE_KEY = "scan_redirect"

        /** FUSE 事件补扫开关（默认开启）；见 [fuseEventScanEnabled]。 */
        const val FUSE_EVENT_SCAN_PREFERENCE_KEY = "fuse_event_scan"

        /** 「同步全局注入」开关（默认开启）；见 [syncGlobalInjectEnabled]。 */
        const val SYNC_GLOBAL_INJECT_PREFERENCE_KEY = "sync_global_inject"

        /** 一个用户占用的 UID 区间；uid 除以它就是用户号。 */
        private const val PER_USER_UID_RANGE = 100000

        /** 写者未就绪时返回的空游标列（MediaProviderRecord.convert 只要求 count==0）。 */
        private val EMPTY_RECORD_COLUMNS = arrayOf("id")
    }
}

/** Android 17 的 PackageInfoList 从父类继承 getList()，不能只找本类声明的方法。 */
internal fun unpackPackageList(slice: Any?): List<PackageInfo> {
    if (slice == null) return emptyList()
    val getList = slice.javaClass.getMethod("getList").apply { isAccessible = true }
    return (getList.invoke(slice) as List<*>).filterIsInstance<PackageInfo>()
}

/**
 * 远程配置缓存文件（rule_remote）。
 *
 * 文件内容是 [RemoteConfigSnapshot] 的版本化文档（形如 {"schema":1,"content":{...}}）；
 * 早期版本往里直接写模板数组，遇到这种文件仍要能读，清空缓存也要能写空内容。
 */
private class RemoteTemplatesFileSp(src: File) : JsonFileSpImpl(src) {
    override fun validateContent(what: String) {
        if (what.isBlank()) return
        if (what.trimStart().startsWith("[")) JSONArray(what) else JSONObject(what)
    }
}

/** [RemoteConfigStorage] 的持久化实现：整体替换文件内容，读取走 [JsonFileSpImpl] 的内容缓存 */
private class RemoteTemplatesStorage(private val sp: JsonFileSpImpl) : RemoteConfigStorage {
    override fun read(): String? = sp.read()

    override fun write(content: String) {
        sp.write(content)
    }

    override fun invalidate() {
        sp.invalidateCache()
    }
}
