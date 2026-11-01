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
 * `nsp_fs_events` 的回调接口（native 侧按名缓存方法 ID，R8 混淆也不会失效）。
 *
 * 回调发生在 native 的订阅线程上：实现方**只做入队**，不得在这里扫描或做 IO ——
 * 一旦阻塞，daemon 的 sendto 会 EAGAIN，事件被丢弃。
 */
interface OnFuseEventListener {
    /** 一帧 NDJSON（不含结尾换行）。按字节给：路径可能是任意 UTF-8。 */
    fun onFuseEvent(frame: ByteArray)

    /** 通道异常（订阅失败、socket 错误）：仅用于诊断日志。 */
    fun onFuseEventError(message: String)
}
