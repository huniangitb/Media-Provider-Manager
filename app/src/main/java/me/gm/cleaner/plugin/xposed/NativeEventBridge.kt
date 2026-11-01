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

/**
 * `nsp_fs_events` 订阅的 JNI 入口（FUSE-EVENTS.md v5 §3 的 P3）。
 *
 * [nativeSubscribeEvents] 是**阻塞**调用（内部 1s 一次的 poll 循环），必须跑在专用线程上；
 * 热加载后旧 .so 路径会失效（`UnsatisfiedLinkError`），所以每次进入都重新 [ensureLoaded]，
 * 失败按「没有事件通道」处理 —— 事件只是补扫的加速器，缺了不影响 P2a/P2b 的扫描改写。
 */
object NativeEventBridge {
    fun ensureLoaded(): Boolean = NativeConfigBridge.ensureLoaded()

    @JvmStatic
    external fun nativeSubscribeEvents(listener: OnFuseEventListener)

    @JvmStatic
    external fun nativeStopEvents()
}
