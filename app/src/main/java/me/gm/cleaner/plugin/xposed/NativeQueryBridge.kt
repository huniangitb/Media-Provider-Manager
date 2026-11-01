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
 * JNI 桥接：FUSE 扫描查询通道（`nsp_fs_query`）。
 *
 * native 实现在 `app/src/main/jni/nsp_bridge.c` 的 `nativeQuery`：AF_UNIX / SOCK_SEQPACKET、
 * 每线程一条连接、2ms 超时、失败指数退避。通道不可用（daemon 没起、开关关闭、白名单拒绝、
 * 超时）一律返回 null —— 调用方据此走本地规则降级，绝不阻塞扫描。
 */
object NativeQueryBridge {

    /** 与配置桥共用同一个 .so，加载逻辑也复用（热加载后旧路径失效时同样返回 false）。 */
    fun ensureLoaded(): Boolean = NativeConfigBridge.ensureLoaded()

    @JvmStatic
    external fun nativeQuery(spath: String, uid: Int, timeoutMs: Int): String?
}
