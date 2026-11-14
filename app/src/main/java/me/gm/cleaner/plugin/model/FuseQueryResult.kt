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
 * `nsp_fs_query` 的一条响应（FUSE-EVENTS.md v5 §4）。
 *
 * 五类语义严格互斥，调用方按此顺序判断，任何混用都会导致「该扫的不扫 / 不该扫的扫进来」：
 * - `busy=1`：daemon 查询队列拥塞 → 走本地降级（**不是** ok=0）；
 * - `ok=0`：daemon 不认识该路径/无规则 → 原样透传；
 * - `denied=1`：该 uid 访问不到（RO/hide/isolation/sandbox）→ 不扫，只记录；
 * - `exists=0`：翻译成功但目标不存在 → 原样透传（不伪造成功）；
 * - `exists=1`：按 `spath` 扫描。
 *
 * [scope] / [rule] 是 daemon 的**归因**：这条结论由哪一级（app/cat/global）的哪一类规则
 * （allow/hide/ro/redirect/sandbox/isolation）给出。它不参与上面的判定顺序，只用来回答
 * 「这条路径是谁说了算」——`rule=allow` 表示 daemon 已经明确放行，本地规则不许再把它
 * 判成拒绝。旧 daemon 不带这两个字段时解析为空串，判定行为与之前完全一致。
 */
data class FuseQueryResult(
    val ok: Boolean,
    val exists: Boolean,
    val denied: Boolean,
    val busy: Boolean,
    val reason: String,
    val spath: String?,
    val rpath: String?,
    val scope: String = "",
    val rule: String = "",
) {
    companion object {
        /** 解析失败/空帧；返回 null 表示「这条响应不可用」，调用方应计入失败并降级。 */
        fun parse(json: String?): FuseQueryResult? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = JSONObject(json)
                FuseQueryResult(
                    ok = o.optInt("ok", 0) == 1,
                    exists = o.optInt("exists", 0) == 1,
                    denied = o.optInt("denied", 0) == 1,
                    busy = o.optInt("busy", 0) == 1,
                    reason = o.optString("reason", ""),
                    spath = o.optString("spath", "").takeIf { it.isNotEmpty() },
                    rpath = o.optString("rpath", "").takeIf { it.isNotEmpty() },
                    // 归因字段缺失（旧 daemon）时留空：调用方按"没有归因"处理，不猜
                    scope = o.optString("scope", ""),
                    rule = o.optString("rule", ""),
                )
            } catch (t: Throwable) {
                null
            }
        }
    }
}
