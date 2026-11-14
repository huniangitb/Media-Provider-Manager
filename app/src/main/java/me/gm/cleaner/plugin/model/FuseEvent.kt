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
package me.gm.cleaner.plugin.model

import org.json.JSONObject

/**
 * `nsp_fs_events` 的一帧（FUSE-EVENTS.md v5 §3）。
 *
 * 事件是**事实**，不是指令：daemon 只告诉我们「谁往哪写完了」，扫不扫、扫哪里由 MPM 决定。
 * 四个 type 语义互斥：
 * - `write_done`：写已落盘，带 `spath`（存储视图路径，喂扫描的唯一正确路径域）与
 *   `rpath`（真实落盘路径，仅供诊断/对齐）；rename 另带 `src_spath`（源路径要清旧行）；
 * - `write_denied`：写被拒（RO/hide/ACL/容量），文件不存在，**不驱动扫描**，只做记录；
 * - `media_refresh`：daemon **主动**要求补一次媒体扫描（落点被改写的写操作、FTP 上传）。
 *   带 `reason`（redirect_write/ftp_upload）与 `media`（image/audio/video）；`spath` 是
 *   扫描目标，`rpath` 是真实落点（FUSE 未注入该进程时的回退）。与 `write_done` 的区别
 *   是语义而非字段：后者说"有人写了"，前者说"这个落点现在就要进媒体库"，因此不过去抖。
 * - `ping`：心跳（5s 一次），`dropped` 是**自上次心跳以来**环形队列丢弃的事件数。
 *
 * 解析失败返回 null：事件通道可以丢帧，但绝不能把坏帧当成写完成去扫。
 */
data class FuseEvent(
    val type: String,
    val seq: Long,
    val ts: Long,
    val uid: Int,
    val pkg: String,
    val op: String,
    val vpath: String?,
    val spath: String?,
    val rpath: String?,
    val srcVpath: String?,
    val srcSpath: String?,
    val errno: String?,
    val dropped: Int,
    val reason: String? = null,
    val media: String? = null,
) {
    val isPing: Boolean get() = type == TYPE_PING
    val isWriteDone: Boolean get() = type == TYPE_WRITE_DONE
    val isWriteDenied: Boolean get() = type == TYPE_WRITE_DENIED
    val isMediaRefresh: Boolean get() = type == TYPE_MEDIA_REFRESH

    companion object {
        const val TYPE_PING = "ping"
        const val TYPE_WRITE_DONE = "write_done"
        const val TYPE_WRITE_DENIED = "write_denied"
        const val TYPE_MEDIA_REFRESH = "media_refresh"

        fun parse(json: String?): FuseEvent? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = JSONObject(json)
                val type = o.optString("type", "")
                if (type.isEmpty()) return null
                val vpath = o.optString("vpath", "").takeIf { it.isNotEmpty() }
                val spath = o.optString("spath", "").takeIf { it.isNotEmpty() }
                /* 写事件的 spath 必须是 vpath 的落地路径：同一条事件里两者不自洽，
                   说明帧本身坏了（截断、拼错），拿去扫描会扫一条不存在的路径。 */
                if (type == "write_done" && vpath != null && spath != null && !spath.endsWith(vpath))
                    return null
                FuseEvent(
                    type = type,
                    seq = o.optLong("seq", 0L),
                    ts = o.optLong("ts", 0L),
                    uid = o.optInt("uid", -1),
                    pkg = o.optString("pkg", ""),
                    op = o.optString("op", ""),
                    vpath = vpath,
                    spath = spath,
                    rpath = o.optString("rpath", "").takeIf { it.isNotEmpty() },
                    srcVpath = o.optString("src_vpath", "").takeIf { it.isNotEmpty() },
                    srcSpath = o.optString("src_spath", "").takeIf { it.isNotEmpty() },
                    errno = o.optString("errno", "").takeIf { it.isNotEmpty() },
                    dropped = o.optInt("dropped", 0),
                    reason = o.optString("reason", "").takeIf { it.isNotEmpty() },
                    media = o.optString("media", "").takeIf { it.isNotEmpty() },
                )
            } catch (t: Throwable) {
                null
            }
        }
    }
}
