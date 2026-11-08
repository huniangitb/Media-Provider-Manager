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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 配置变更订阅管理器。
 *
 * 启动后通过 JNI 与 injector 建立长连接，每次收到配置推送时：
 * 1. 解析并转换 JSON（C 层已完成 hide_paths→filter_path 和字段剥离）
 * 2. 写入本地缓存文件
 * 3. 回调 [onConfigUpdated] 通知上层刷新
 *
 * 订阅活跃时（[isSubscribed]==true）禁用手动拉取。
 */
class ConfigSubscriptionManager(
    private val remoteFile: java.io.File,
    private val onConfigUpdated: () -> Unit,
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
                            try {
                                subscribeStatus = "active"
                                RemoteConfigLogBuffer.log("Subscribe received: $json")
                                // 推送载荷与 GET 一样不带全局开关，按 STATIC 的当前值补齐
                                val switches = RemoteConfigFetcher.fetchGlobalSwitches()
                                RemoteConfigFetcher.rememberGlobalSwitches(switches)
                                // 本地关掉「同步全局注入」时保留推送里的原值
                                val injectOverride =
                                    if (RemoteConfigFetcher.followGlobalInject) switches?.globalInject else null
                                val body = TemplateCompat.applyGlobalInject(json, injectOverride)
                                val parsed = TemplateCompat.parse(body)
                                RemoteConfigLogBuffer.log("Subscribe parsed ${parsed.size} templates")

                                remoteFile.parentFile?.mkdirs()
                                remoteFile.writeText(body)
                                RemoteConfigLogBuffer.log("Subscribe cache written: ${remoteFile.length()} bytes")

                                cachedContent = body
                                cachedTemplates = parsed
                                lastPullTimestamp = System.currentTimeMillis()
                                lastError = null
                                isSubscribed = true

                                RemoteConfigLogBuffer.log("=== Subscribe update processed ===")
                                onConfigUpdated()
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
        @Volatile
        var cachedContent: String? = null
            private set
        @Volatile
        var cachedTemplates: List<Template> = emptyList()
            private set
        @Volatile
        var lastPullTimestamp: Long = 0L
            private set
        @Volatile
        var lastError: String? = null
            private set
        @Volatile
        var lastStartError: String? = null    // 上次 start() 失败原因
        @Volatile
        var subscribeStatus: String = "idle"  // idle | starting | active | failed
        @Volatile
        var subscribeGen: Int = 0            // 代数计数器，防旧协程覆盖新订阅状态

        /**
         * 清空订阅侧缓存的模板。
         *
         * 订阅活跃时 refreshTemplates() 优先读这里的快照，缓存文件被删除或清空后
         * 两边必须一起清，否则界面与 hook 仍会拿到已不存在的远程配置。
         */
        fun clearCachedTemplates() {
            cachedContent = null
            cachedTemplates = emptyList()
            lastError = null
        }
    }
}
