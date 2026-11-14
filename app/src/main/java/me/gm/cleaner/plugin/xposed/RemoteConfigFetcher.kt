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

import me.gm.cleaner.plugin.model.Template
import me.gm.cleaner.plugin.model.TemplateCompat
import me.gm.cleaner.plugin.util.L
import android.os.Handler
import android.os.HandlerThread
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 远程配置拉取器 —— 从 injector 进程获取配置广播。
 *
 * 通过 JNI ([NativeConfigBridge]) 直连 injector 的 UDS 广播服务
 * (SOCK_DGRAM, 抽象命名空间 `nsp_config_broadcast`)，发送 GET 命令
 * 获取 JSON 模板配置。
 *
 * 拉取后的 JSON 配置持久化到独立文件，进程重启后恢复。
 * 所有文件读写均通过 [remoteSp] 的 [@Synchronized] 方法进行，确保
 * 与 [JsonFileSpImpl] 的并发访问安全。
 * 该配置为只读，且优先级最低（本地同名模板覆盖远程）。
 *
 * @param remoteFile 远程配置持久化文件
 * @param remoteSp 共享的 [JsonFileSpImpl] 实例，用于同步文件 I/O
 */
class RemoteConfigFetcher(
    private val remoteFile: File,
    private val remoteSp: JsonFileSpImpl,
) {
    companion object {
        /** 拉取失败后重试间隔（毫秒） */
        private const val RETRY_INTERVAL_MS = 5000L
        /** 最大连续重试次数，超过后暂停直到下次手动拉取 */
        private const val MAX_RETRIES = 10

        /**
         * 读 injector 的全局注入开关（STATIC 载荷里的 `global.switches.global_inject`）。
         *
         * GET 的模板和订阅推送都不带这个开关，每拿到一份新配置都得单独问一次。
         * 取不到（JNI 未加载、injector 不在、旧广播没有 switches）时返回 null，
         * 调用方保持模板自带的值。
         */
        fun fetchGlobalInjectSwitch(): Boolean? =
            TemplateCompat.switchesFromStatic(fetchSwitchesPayload()).globalInject

        /**
         * 取只含开关的轻量载荷。
         *
         * SWITCHES 不带 app_rules（规则文件原文），响应小得多，配置接近单帧上限时
         * 才不至于整份 STATIC 被拒发。旧模块不认这条命令，会落到 GET 分支返回模板，
         * 所以拿到的载荷里没有 `"type":"switches"` 就回退 STATIC。
         */
        private fun fetchSwitchesPayload(): String? {
            if (!NativeConfigBridge.ensureLoaded()) return null
            val small = fetchOrNull("SWITCHES")
            if (small != null && small.contains("\"type\":\"switches\"")) return small
            return fetchOrNull("STATIC")
        }

        private fun fetchOrNull(cmd: String): String? = try {
            NativeConfigBridge.nativeFetchConfig(cmd)
        } catch (t: Throwable) {
            L.e("RemoteConfigFetcher", "$cmd fetch failed", t)
            null
        }

        /**
         * 最近一次从 STATIC 读到的 SKIP_SYSTEM_APPS。
         *
         * 它只出现在广播里（GET 的模板与订阅推送都不带），所以每拿到一份新配置都要随
         * STATIC 一起刷新。取值未知（旧模块、JNI 未加载）时保持上一次的值：读到 ON 才裁剪
         * 系统应用的通配模板，读不到时不改动 — 宁可少裁一层，也不把本可能生效的规则藏起来。
         */
        @Volatile
        private var skipSystemAppsEnabled = false

        /**
         * 是否把 injector 的 GLOBAL_INJECT 同步到全局模板（本地开关，默认开）。
         *
         * 关掉后全局模板的注入状态以模板自身配置为准，两侧可以分别调。
         */
        @Volatile
        private var followGlobalInjectEnabled = true

        /** 最近一次从 STATIC 读到的 GLOBAL_INJECT；未知时 false（不做收窄） */
        @Volatile
        private var globalInjectEnabled = false

        /**
         * SKIP_SYSTEM_APPS 的当前值。
         *
         * injector 侧它只收窄 GLOBAL_INJECT 的作用域（全局注入关掉时它不单独生效），
         * 这里同样要求全局注入成立；显式点名的应用段本来就不受它影响。
         * 未知（旧模块、JNI 未加载）时按 false 处理（见上）。
         */
        val skipSystemApps: Boolean get() = skipSystemAppsEnabled && globalInjectEnabled

        /** 是否用 GLOBAL_INJECT 覆盖全局模板；跟着本地「同步全局注入」开关走 */
        val followGlobalInject: Boolean get() = followGlobalInjectEnabled

        internal fun setFollowGlobalInject(enabled: Boolean) {
            followGlobalInjectEnabled = enabled
        }

        /**
         * 读 injector 的全局开关（STATIC 载荷里的 `global.switches`）。
         *
         * 一次请求取齐 global_inject 与 skip_system_apps；取不到（JNI 未加载、injector
         * 不在、旧广播没有 switches）返回 null，调用方保持原值。
         */
        internal fun fetchGlobalSwitches(): TemplateCompat.GlobalSwitches? =
            TemplateCompat.switchesFromStatic(fetchSwitchesPayload())

        /** 记住本次读到的开关；null 表示这次读不到，保持原值 */
        internal fun rememberGlobalSwitches(switches: TemplateCompat.GlobalSwitches?) {
            switches?.skipSystemApps?.let { skipSystemAppsEnabled = it }
            switches?.globalInject?.let { globalInjectEnabled = it }
        }
    }

    /** 上次成功拉取的时间戳（epoch millis） */
    @Volatile
    var lastPullTimestamp: Long = 0

    /** 上次拉取遇到的错误信息 */
    @Volatile
    var lastError: String? = null

    /** 远程配置文本缓存 */
    @Volatile
    var cachedContent: String? = null
        private set

    /** 远程模板列表（解析后缓存） */
    @Volatile
    var cachedTemplates: List<Template> = emptyList()
        private set

    /**
     * 模板变更回调。
     *
     * 后台重试、缓存恢复、损坏清理都会改动 [cachedTemplates]，通过该回调让
     * ManagerService 重建 hook 侧使用的 Templates 实例，避免出现
     * 「UI 显示新规则、hook 仍用旧规则」的不一致。
     */
    @Volatile
    var onTemplatesChanged: (() -> Unit)? = null

    private fun notifyTemplatesChanged() {
        val callback = onTemplatesChanged ?: return
        try {
            callback()
        } catch (t: Throwable) {
            L.e("RemoteConfigFetcher", "onTemplatesChanged failed", t)
        }
    }

    /** 是否正在后台重试 */
    @Volatile
    var isRetrying: Boolean = false
        private set

    private val retryScheduled = AtomicBoolean(false)
    private var retryCount = 0
    @Volatile
    private var stopped = false
    private var retryHandlerThread: HandlerThread? = null
    private var retryHandler: Handler? = null

    private fun ensureRetryHandler(): Handler {
        if (retryHandler == null) {
            retryHandlerThread = HandlerThread("RemoteConfigRetry").also { it.start() }
            retryHandler = Handler(retryHandlerThread!!.looper)
        }
        return retryHandler!!
    }

    /**
     * 主动触发远程拉取 —— 通过 JNI 直连 injector 的 UDS 获取配置。
     *
     * 若拉取失败，自动在后台每 [RETRY_INTERVAL_MS] 毫秒重试一次。
     * 成功拉取后自动取消待处理的重试。
     *
     * @return true 表示拉取成功；false 表示失败。
     */
    @Synchronized
    fun pull(): Boolean {
        RemoteConfigLogBuffer.log("=== Pull start ===")

        if (!NativeConfigBridge.ensureLoaded()) {
            val msg = "JNI not available"
            lastError = msg
            RemoteConfigLogBuffer.log("ERROR: $msg")
            scheduleRetry()
            return false
        }

        RemoteConfigLogBuffer.log("Trying JNI nativeFetchConfig...")
        val response = try {
            NativeConfigBridge.nativeFetchConfig("GET")
        } catch (e: Exception) {
            val msg = "JNI call threw: ${e.message}"
            lastError = msg
            RemoteConfigLogBuffer.log("ERROR: $msg")
            scheduleRetry()
            return false
        }
        if (response.isNullOrBlank()) {
            val msg = "JNI returned empty — injector 可能未运行、JSON 提取失败、或网络超时（详见 logcat）"
            lastError = msg
            RemoteConfigLogBuffer.log("ERROR: $msg")
            scheduleRetry()
            return false
        }

        RemoteConfigLogBuffer.log("JNI fetch succeeded, ${response.length} chars")
        val switches = fetchGlobalSwitches()
        rememberGlobalSwitches(switches)
        // 本地关掉「同步全局注入」时不去覆盖模板：全局模板用自己配置里的值
        val globalInject = if (followGlobalInject) switches?.globalInject else null
        RemoteConfigLogBuffer.log(
            "Global inject switch: ${if (globalInject == null) "unavailable" else if (globalInject) "ON" else "OFF"}" +
                ", skip system apps: ${switches?.skipSystemApps ?: skipSystemApps}" +
                ", follow: ${followGlobalInject}"
        )
        return processResponse(TemplateCompat.applyGlobalInject(response, globalInject))
    }

    @Synchronized
    private fun processResponse(response: String): Boolean {
        RemoteConfigLogBuffer.log("Response received, parsing templates array...")

        return try {
            RemoteConfigLogBuffer.log("Response length: ${response.length} chars")
            RemoteConfigLogBuffer.log("Response preview: ${response.take(200)}")

            // JNI 已转换字段：hide_paths → filter_path，已剥离 injector 内部字段；
            // TemplateCompat 再兜一层历史键名 / 缺省值，坏条目只跳过该条
            val parsed = TemplateCompat.parse(response)
            if (response.length <= 1000) {
                RemoteConfigLogBuffer.log("Full JSON: $response")
            } else {
                RemoteConfigLogBuffer.log("Parsed ${parsed.size} templates (JSON ${response.length} chars)")
            }

            RemoteConfigLogBuffer.log("Writing to cache file: ${remoteFile.absolutePath}")
            remoteFile.parentFile?.mkdirs()
            remoteSp.write(response)
            RemoteConfigLogBuffer.log("Cache file written: ${remoteFile.length()} bytes")

            cachedContent = response
            cachedTemplates = parsed
            lastPullTimestamp = System.currentTimeMillis()
            lastError = null
            retryCount = 0
            cancelRetry()
            notifyTemplatesChanged()

            RemoteConfigLogBuffer.log("=== Pull SUCCESS (${parsed.size} templates) ===")
            true
        } catch (e: Exception) {
            val preview = response.take(200)
            val msg = "JSON parse failed: ${e.javaClass.simpleName}: ${e.message} | preview: $preview"
            lastError = msg
            RemoteConfigLogBuffer.log("ERROR: $msg")

            // 清空损坏的缓存，避免后续 readRemoteSp()/restoreFromFile() 持续失败
            remoteSp.write("")
            cachedContent = null
            cachedTemplates = emptyList()
            notifyTemplatesChanged()
            RemoteConfigLogBuffer.log("CACHE CLEARED: corrupted content removed")

            scheduleRetry()
            false
        }
    }

    /**
     * 在后台调度一次重试，5 秒后执行。
     * 避免重复调度：若已有待处理的重试则跳过。
     * 超过 [MAX_RETRIES] 次连续失败后暂停重试。
     */
    private fun scheduleRetry() {
        if (stopped) return
        if (retryCount >= MAX_RETRIES) {
            RemoteConfigLogBuffer.log("Max retries ($MAX_RETRIES) reached, giving up until next manual pull")
            isRetrying = false
            return
        }
        if (!retryScheduled.compareAndSet(false, true)) {
            RemoteConfigLogBuffer.log("Retry already scheduled, skipping")
            return
        }
        retryCount++
        isRetrying = true
        RemoteConfigLogBuffer.log("Scheduling retry in ${RETRY_INTERVAL_MS}ms...")
        ensureRetryHandler().postDelayed({
            retryScheduled.set(false)
            RemoteConfigLogBuffer.log("=== Retry trigger ===")
            pull()
        }, RETRY_INTERVAL_MS)
    }

    /**
     * 取消所有待处理的重试。
     */
    @Synchronized
    fun cancelRetry() {
        if (retryScheduled.get()) {
            RemoteConfigLogBuffer.log("Cancelling pending retry")
        }
        retryScheduled.set(false)
        retryHandler?.removeCallbacksAndMessages(null)
        isRetrying = false
    }

    /**
     * 释放重试线程资源。当 [RemoteConfigFetcher] 不再需要时调用。
     */
    @Synchronized
    fun stop() {
        RemoteConfigLogBuffer.log("RemoteConfigFetcher stopping, cleaning up retry thread")
        stopped = true
        cancelRetry()
        retryHandlerThread?.quitSafely()
        retryHandlerThread = null
        retryHandler = null
    }

    /**
     * 从本地缓存文件恢复远程配置（进程重启后恢复持久化内容）。
     */
    fun restoreFromFile() {
        if (!remoteFile.exists()) {
            RemoteConfigLogBuffer.log("No cached remote config file found")
            return
        }
        RemoteConfigLogBuffer.log("Restoring from cache file: ${remoteFile.absolutePath}")
        val body: String = try {
            remoteSp.read() ?: ""
        } catch (e: Exception) {
            RemoteConfigLogBuffer.log("Cache read FAILED: ${e.javaClass.simpleName}: ${e.message}")
            remoteSp.write("")
            cachedContent = null
            cachedTemplates = emptyList()
            notifyTemplatesChanged()
            lastError = "本地缓存读取失败，已自动清除"
            return
        }
        RemoteConfigLogBuffer.log("Cache file size: ${body.length} chars")
        if (body.isBlank()) {
            RemoteConfigLogBuffer.log("Cache file is empty, skipping")
            return
        }
        try {
            val parsed = TemplateCompat.parse(body)
            RemoteConfigLogBuffer.log("Restored ${parsed.size} templates from cache")
            cachedContent = body
            cachedTemplates = parsed
            lastError = null
            notifyTemplatesChanged()
        } catch (e: Exception) {
            val preview = body.take(200)
            RemoteConfigLogBuffer.log("Cache restore FAILED: ${e.javaClass.simpleName}: ${e.message} | preview: $preview")
            L.e("RemoteConfigFetcher", "restore failed", e)
            // 清空损坏的缓存文件
            remoteSp.write("")
            cachedContent = null
            cachedTemplates = emptyList()
            notifyTemplatesChanged()
            lastError = "本地缓存损坏，已自动清除"
            RemoteConfigLogBuffer.log("Corrupted cache file cleared")
        }
    }

    /**
     * 重读本地缓存文件，让内存中的远程模板与磁盘内容一致。
     *
     * 与 [restoreFromFile] 的区别：文件被删除或内容为空时清空内存缓存，而不是保留旧值，
     * 供「缓存文件被清掉后立刻回到无远程配置」的刷新路径使用。
     *
     * @return true 表示从文件读到了模板；false 表示文件不存在或为空，缓存已清空。
     */
    @Synchronized
    fun reloadFromFile(): Boolean {
        RemoteConfigLogBuffer.log("=== Reload from cache file ===")
        remoteSp.invalidateCache()
        if (!remoteFile.exists()) {
            RemoteConfigLogBuffer.log("Cache file missing, clearing in-memory templates")
            clearCache()
            return false
        }
        val body: String = try {
            remoteSp.read() ?: ""
        } catch (e: Exception) {
            RemoteConfigLogBuffer.log("Cache read FAILED: ${e.javaClass.simpleName}: ${e.message}")
            clearCache()
            return false
        }
        RemoteConfigLogBuffer.log("Cache file size: ${body.length} chars")
        if (body.isBlank()) {
            RemoteConfigLogBuffer.log("Cache file is empty, clearing in-memory templates")
            clearCache()
            return false
        }
        return try {
            cachedContent = body
            cachedTemplates = TemplateCompat.parse(body)
            lastError = null
            notifyTemplatesChanged()
            RemoteConfigLogBuffer.log("Reloaded ${cachedTemplates.size} templates from cache")
            true
        } catch (e: Exception) {
            val preview = body.take(200)
            RemoteConfigLogBuffer.log(
                "Cache reload FAILED: ${e.javaClass.simpleName}: ${e.message} | preview: $preview"
            )
            L.e("RemoteConfigFetcher", "reload failed", e)
            // 损坏的内容留在文件里会让每次刷新都失败，按损坏缓存处理
            remoteSp.write("")
            clearCache()
            lastError = "本地缓存损坏，已自动清除"
            false
        }
    }

    private fun clearCache() {
        cachedContent = null
        cachedTemplates = emptyList()
        notifyTemplatesChanged()
    }
}
