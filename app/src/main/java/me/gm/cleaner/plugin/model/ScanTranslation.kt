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

/**
 * 媒体扫描请求的路径改写决策。
 *
 * 背景（FUSE-EVENTS.md v5 的 P2a）：Fuse-Proxy 接管 FUSE 层后，应用保存完图片调用
 * scanFile(虚拟路径) 时，MediaProvider 视图里那条路径可能**不存在**（写被只读规则拒绝）
 * 或**文件在别处**（被重定向到真实目录）。此时把要扫的路径换成真实路径，媒体库才会立刻
 * 出现该文件，而不是等 idle 维护扫描（分钟~小时）。
 *
 * 这里只做决策、不碰 IO：[decide] 的入参全部由调用方提供（含目标是否存在），
 * 因此可以在 JVM 单测里把整张决策表跑一遍，不需要设备。
 */
object ScanTranslation {
    /** 直接按应用传入的路径扫描（无需改写）。 */
    const val REASON_PASSTHROUGH = "passthrough"

    /** 命中只读规则：写本来就该被拒，没有可扫的文件（RO 优先于 REDIRECT）。 */
    const val REASON_READ_ONLY = "ro"

    /** 命中了重定向，但目标路径不存在（应用可能只写了虚拟路径或文件已被移走）。 */
    const val REASON_MISSING_TARGET = "missing"

    /** 命中重定向且目标存在：扫描真实路径。 */
    const val REASON_REDIRECT = "redirect"

    /** 本次是本地规则降级的结果（前缀，后接具体原因，如 fallback_local:redirect）。 */
    const val REASON_FALLBACK_LOCAL = "fallback_local"

    /**
     * 去掉降级前缀，只留判定本身。
     *
     * 调用方比较原因（例如"跳过 denied / missing"）时必须用这个结果：带前缀的串与
     * 常量不相等，会让该跳过的路径照样送去扫描。
     */
    fun reasonCode(reason: String): String =
        if (reason.startsWith(REASON_FALLBACK_LOCAL + ":")) {
            reason.substring(REASON_FALLBACK_LOCAL.length + 1)
        } else {
            reason
        }

    /** daemon 明确表示「不认识该路径 / 无规则」（ok=0）。 */
    const val REASON_NO_RULE = "no_rule"

    /** daemon 判定该 uid 访问不到（RO / hide / isolation / sandbox）。 */
    const val REASON_DENIED = "denied"

    /** daemon 查询队列拥塞（busy=1），本次未作答。 */
    const val REASON_BUSY = "busy"

    /** 按 daemon 的权威翻译改写（spath 才是真实位置）。 */
    const val REASON_QUERY_REDIRECT = "query_redirect"

    /**
     * daemon 明确回了 allow（`rule=allow`）：路径按原样可见、可写，本地 RO/重定向规则
     * 不再参与。与 [REASON_PASSTHROUGH] 的区别是"有裁决"与"无规则"，统计与日志里要分开。
     */
    const val REASON_ALLOW = "allow"

    /** daemon 的归因里表示"显式放行"的规则名。 */
    const val RULE_ALLOW = "allow"

    /**
     * 改写决策。
     *
     * @param path 最终要扫描的路径
     * @param rewritten 是否改写了路径
     * @param reason 决策原因（日志/统计用，见上面的常量）
     */
    data class Decision(val path: String, val rewritten: Boolean, val reason: String)

    /**
     * 决策表（顺序即优先级）：
     * 1. 空路径：原样放行；
     * 2. 只读命中：原样放行（拒绝即无文件可扫，扫描只会把不该出现的行带进媒体库）；
     * 3. 未命中重定向（翻译结果为空或与入参相同）：原样放行；
     * 4. 目标不存在：原样放行（保持系统原有的「扫不到」行为，不伪造成功）；
     * 5. 其余：改写为真实路径。
     */
    fun decide(
        original: String,
        translated: String,
        readOnly: Boolean,
        targetExists: Boolean,
    ): Decision = when {
        original.isBlank() -> Decision(original, false, REASON_PASSTHROUGH)
        readOnly -> Decision(original, false, REASON_READ_ONLY)
        translated.isBlank() || translated == original ->
            Decision(original, false, REASON_PASSTHROUGH)

        !targetExists -> Decision(original, false, REASON_MISSING_TARGET)
        else -> Decision(translated, true, REASON_REDIRECT)
    }

    /**
     * 用 daemon 的权威结果决策（FUSE-EVENTS.md v5 §4 的响应表）。
     *
     * 注意 busy=1 不该走到这里 —— 调用方应当先降级到本地规则；这里保留分支只是防御，
     * 语义上「没有答案」绝不能当成「不需要改写」以外的任何东西。
     */
    fun decideWithQuery(original: String, query: FuseQueryResult): Decision = when {
        original.isBlank() -> Decision(original, false, REASON_PASSTHROUGH)
        query.busy -> Decision(original, false, REASON_BUSY)
        !query.ok -> Decision(original, false, REASON_NO_RULE)
        query.denied -> Decision(original, false, REASON_DENIED)
        !query.exists -> Decision(original, false, REASON_MISSING_TARGET)
        // 显式放行由 daemon 说了算：此时 spath 通常就等于入参，但语义不是"没规则"
        query.rule == RULE_ALLOW -> Decision(original, false, REASON_ALLOW)
        query.spath.isNullOrBlank() || query.spath == original ->
            Decision(original, false, REASON_PASSTHROUGH)

        else -> Decision(query.spath!!, true, REASON_QUERY_REDIRECT)
    }
}
