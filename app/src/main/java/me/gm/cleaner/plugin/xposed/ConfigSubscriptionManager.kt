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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 配置变更订阅管理器。
 *
 * 启动后通过 JNI 与 injector 建立长连接，每次收到配置推送时把内容交给
 * [RemoteConfigStore.offer]：由它比较版本、决定是否替换内存与磁盘快照，
 * 并在替换后统一通知上层刷新。推送与拉取因此不会各自写一半、互相覆盖。
 *
 * 订阅活跃时（[isSubscribed]==true）禁用手动拉取。
 */
internal class ConfigSubscriptionManager(
    private val store: RemoteConfigStore,
) {
    @Volatile
    var isSubscribed: Boolean = false
        private set

    private var job: Job? = null

    fun start() {
        lastStartError = null
        // 主动清理旧订阅，确保服务端不会被无效占用
        if (job != null) {
            NativeConfigBridge.nativeStopSubscribe()
            job?.cancel()
            job = null
        }
        if (!NativeConfigBridge.ensureLoaded()) {
            lastStartError = "JNI not loaded"
            return
        }

        val myGen = ++subscribeGen
        job = CoroutineScope(Dispatchers.IO).launch {
            // 自动重连循环：nativeSubscribeConfig 返回后自动重新订阅，
            // 直到被外部 stop() 取消（job.cancel → isActive=false）
            while (myGen == subscribeGen && isActive) {
                RemoteConfigLogBuffer.log("=== Subscribe start ===")
                subscribeStatus = "starting"
                // 协程启动即标记已订阅，不等首次回调
                isSubscribed = true
                try {
                    NativeConfigBridge.nativeSubscribeConfig(object : OnConfigUpdateListener {
                        override fun onConfigUpdate(json: String) {
                            val receivedAt = System.currentTimeMillis()
                            try {
                                subscribeStatus = "active"
                                RemoteConfigLogBuffer.log("Subscribe received: $json")
                                // 推送载荷与 GET 一样不带全局开关，按 STATIC 的当前值补齐
                                val switches = RemoteConfigFetcher.fetchGlobalSwitches()
                                // 本地关掉「同步全局注入」时保留推送里的原值。
                                // 这一轮没读到开关就沿用快照里的值：读不到不等于 ON，缺了这一步
                                // 推送正文会按默认值补齐，与已知的 OFF 快照对不上
                                val injectOverride = if (RemoteConfigFetcher.followGlobalInject) {
                                    switches?.globalInject ?: store.switches?.globalInject
                                } else {
                                    null
                                }
                                val body = TemplateCompat.applyGlobalInject(json, injectOverride)
                                when (store.offer(
                                    RemoteConfigStore.SOURCE_PUSH, body, switches, receivedAt
                                )) {
                                    RemoteConfigStore.Result.ACCEPTED -> {
                                        lastError = null
                                        isSubscribed = true
                                        RemoteConfigLogBuffer.log("=== Subscribe update processed ===")
                                    }

                                    RemoteConfigStore.Result.STALE ->
                                        RemoteConfigLogBuffer.log("Subscribe payload older than snapshot, ignored")

                                    RemoteConfigStore.Result.REJECTED -> {
                                        lastError = "Subscribe parse rejected"
                                        RemoteConfigLogBuffer.log("Subscribe payload rejected")
                                    }
                                }
                            } catch (e: Exception) {
                                RemoteConfigLogBuffer.log("Subscribe parse error: ${e.message}")
                                lastError = "Subscribe parse: ${e.message}"
                            }
                        }

                        override fun onError(message: String) {
                            RemoteConfigLogBuffer.log("Subscribe error: $message")
                            lastError = message
                            // 连接性错误（超时重连等）不置 false，订阅仍然活跃
                            if (!message.startsWith("injector disconnected")) {
                                isSubscribed = false
                            }
                        }
                    })
                } catch (e: Exception) {
                    RemoteConfigLogBuffer.log("Subscribe threw: ${e.message}")
                    lastError = "Subscribe threw: ${e.message}"
                }
                // 仅当没有新订阅启动时才重置状态并延迟重试，避免空转
                if (myGen == subscribeGen && isActive) {
                    isSubscribed = false
                    subscribeStatus = "failed"
                    RemoteConfigLogBuffer.log("=== Subscribe ended, auto-reconnect in 3s ===")
                    delay(3000)
                }
            }
            // 退出循环（被 stop() 取消或被新 start() 取代）
            isSubscribed = false
            subscribeStatus = "failed"
            RemoteConfigLogBuffer.log("=== Subscribe stopped ===")
        }
    }

    fun stop() {
        if (!NativeConfigBridge.ensureLoaded()) {
            job?.cancel()
            job = null
            isSubscribed = false
            return
        }
        NativeConfigBridge.nativeStopSubscribe()
        job?.cancel()
        job = null
        isSubscribed = false
    }

    /**
     * 停止当前订阅并重新启动。
     * 用于手动拉取后刷新推送通道。
     */
    fun restart() {
        stop()
        start()
    }

    companion object {
        /** 推送通道上的错误（连接断开、解析被拒）；模板内容本身由 [RemoteConfigStore] 持有 */
        @Volatile
        var lastError: String? = null
            private set
        @Volatile
        var lastStartError: String? = null    // 上次 start() 失败原因
        @Volatile
        var subscribeStatus: String = "idle"  // idle | starting | active | failed
        @Volatile
        var subscribeGen: Int = 0            // 代数计数器，防旧协程覆盖新订阅状态
    }
}
