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

import me.gm.cleaner.plugin.model.TemplateCompat
import me.gm.cleaner.plugin.util.L
import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 远程配置拉取器 —— 从 injector 进程获取配置广播。
 *
 * 通过 JNI ([NativeConfigBridge]) 直连 injector 的 UDS 广播服务
 * (SOCK_DGRAM, 抽象命名空间 `nsp_config_broadcast`)，发送 GET 命令
 * 获取 JSON 模板配置。
 *
 * 拉到的内容不在这里落地：[RemoteConfigStore.offer] 负责比较版本并一次性替换
 * 内存与磁盘，拉取路径因此不会覆盖推送落地的新快照。
 *
 * @param store 远程配置快照的唯一持有者
 */
internal class RemoteConfigFetcher(
    private val store: RemoteConfigStore,
) {
    companion object {
        /** 拉取失败后重试间隔（毫秒） */
        private const val RETRY_INTERVAL_MS = 5000L
        /** 最大连续重试次数，超过后暂停直到下次手动拉取 */
        private const val MAX_RETRIES = 10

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
         * 是否把 injector 的 GLOBAL_INJECT 同步到全局模板（本地开关，默认开）。
         *
         * 关掉后全局模板的注入状态以模板自身配置为准，两侧可以分别调。
         */
        @Volatile
        private var followGlobalInjectEnabled = true

        /** 是否用 GLOBAL_INJECT 覆盖全局模板；跟着本地「同步全局注入」开关走 */
        val followGlobalInject: Boolean get() = followGlobalInjectEnabled

        internal fun setFollowGlobalInject(enabled: Boolean) {
            followGlobalInjectEnabled = enabled
        }

        /**
         * 读 injector 的全局开关（STATIC 载荷里的 `global.switches`）。
         *
         * 一次请求取齐 global_inject 与 skip_system_apps；取不到（JNI 未加载、injector
         * 不在、旧广播没有 switches）返回 null，调用方保留上一次读到的值。
         */
        internal fun fetchGlobalSwitches(): TemplateCompat.GlobalSwitches? =
            TemplateCompat.switchesFromStatic(fetchSwitchesPayload()).takeUnless {
                // 载荷里没有 switches 时得到的「两个都未知」不是一个读数：把它当成有效值交给
                // 快照，会把已知的 ON/OFF 覆盖成未知
                it.globalInject == null && it.skipSystemApps == null
            }
    }

    /** 上次拉取遇到的错误信息 */
    @Volatile
    var lastError: String? = null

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
     * @return true 表示拉取成功（内容比现有快照旧、被 [RemoteConfigStore] 丢弃也算成功：
     *         链路是通的，只是手上的快照更新）。
     */
    @Synchronized
    fun pull(): Boolean {
        // 版本时间取请求发起时刻：响应在途期间到达的推送比它新，不该被这次拉取盖掉
        val requestedAt = System.currentTimeMillis()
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
        // 这次读不到开关就沿用快照里的值，不让「读不到」把已知的 ON 退回 false
        val switches = fetchGlobalSwitches()
        // 本地关掉「同步全局注入」时不去覆盖模板：全局模板用自己配置里的值。
        // 这一轮没读到 GLOBAL_INJECT 时沿用上一次读到的值，否则模板里的注入状态与
        // injector 侧对不上（开关是 ON，模板却被当成未同步）
        val globalInject = if (followGlobalInject) {
            switches?.globalInject ?: store.switches?.globalInject
        } else {
            null
        }
        RemoteConfigLogBuffer.log(
            "Global inject switch: ${if (globalInject == null) "unavailable" else if (globalInject) "ON" else "OFF"}" +
                ", skip system apps: ${switches?.skipSystemApps ?: store.switches?.skipSystemApps}" +
                ", follow: $followGlobalInject"
        )
        return processResponse(requestedAt, TemplateCompat.applyGlobalInject(response, globalInject), switches)
    }

    private fun processResponse(
        requestedAt: Long,
        body: String,
        switches: TemplateCompat.GlobalSwitches?,
    ): Boolean {
        RemoteConfigLogBuffer.log("Response received, ${body.length} chars")
        return when (store.offer(RemoteConfigStore.SOURCE_PULL, body, switches, requestedAt)) {
            RemoteConfigStore.Result.ACCEPTED -> {
                lastError = null
                retryCount = 0
                cancelRetry()
                RemoteConfigLogBuffer.log("=== Pull SUCCESS (${store.templates.size} templates) ===")
                true
            }

            RemoteConfigStore.Result.STALE -> {
                lastError = null
                retryCount = 0
                cancelRetry()
                RemoteConfigLogBuffer.log("=== Pull done, newer snapshot kept (v=${store.version}) ===")
                true
            }

            RemoteConfigStore.Result.REJECTED -> {
                val msg = "JSON parse failed: preview: ${body.take(200)}"
                lastError = msg
                RemoteConfigLogBuffer.log("ERROR: $msg")
                scheduleRetry()
                false
            }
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
}
