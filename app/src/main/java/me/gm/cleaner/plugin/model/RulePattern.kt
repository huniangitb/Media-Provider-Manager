package me.gm.cleaner.plugin.model

import me.gm.cleaner.plugin.xposed.util.FileUtils

/**
 * 规则字符串的匹配语义，与框架侧 fw_rules.c 的判定保持一致。
 *
 * 配置里的规则不是字面前缀：HIDE / RO / ALLOW / REDIRECT 的路径都可以写成模式，框架用
 * `fnmatch(pattern, sub_path, 0)` 整体匹配（没有开 FNM_PATHNAME，因此 `*` 可以跨越 `/`），
 * 首字符 `?` 是项目自定义的「当前用户存储根」前缀，不是通配符。管理端如果只按字面
 * 前缀比较，模式规则会被当成一个不存在的目录：过滤、只读判定、重定向落点全都对不上。
 */
internal object RulePattern {

    /** 该规则串是否是模式（首字符 `?` 是存储根前缀，不算通配符） */
    fun isPattern(raw: String): Boolean {
        val body = if (raw.startsWith("?")) raw.substring(1) else raw
        return body.any { it == '*' || it == '?' || it == '[' || it == ']' }
    }

    /**
     * 模式中第一个通配符之前的字面长度。
     *
     * 重定向命中模式源时，框架按这个长度切出后缀再拼到落点上
     * （`/Download/<name>.mp3` 命中 `/Download/a.mp3` → 后缀 `a.mp3`），此处保持同一算法。
     */
    fun literalPrefixLength(raw: String): Int {
        val body = if (raw.startsWith("?")) raw.substring(1) else raw
        val index = body.indexOfFirst { it == '*' || it == '?' || it == '[' }
        return if (index < 0) body.length else index
    }

    /**
     * 编译成正则：`*` → `.*`（跨分隔符）、`?` → `.`、`[...]` 原样字符类、
     * 未闭合的 `[` 按字面量处理；其余字符转义。大小写不敏感，与 [FileUtils.contains] 一致。
     */
    fun toRegex(pattern: String): Regex {
        val body = if (pattern.startsWith("?")) pattern.substring(1) else pattern
        val sb = StringBuilder()
        var i = 0
        while (i < body.length) {
            val ch = body[i]
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '[' -> {
                    val close = body.indexOf(']', i + 1)
                    if (close < 0) {
                        sb.append("\\[")
                    } else {
                        val inner = body.substring(i + 1, close)
                        val negated = inner.startsWith("!") || inner.startsWith("^")
                        val chars = if (negated) inner.substring(1) else inner
                        sb.append('[')
                        if (negated) sb.append('^')
                        for (c in chars) {
                            if (c == '\\' || c == ']' || c == '^') sb.append('\\')
                            if (c == '[') sb.append("\\[") else sb.append(c)
                        }
                        sb.append(']')
                        i = close
                    }
                }
                else -> sb.append(Regex.escape(ch.toString()))
            }
            i++
        }
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }

    /**
     * 规则是否命中路径。
     *
     * @param resolved 已经解析成绝对路径的规则串（[Templates] 内部用 resolveRulePath 的结果）
     * @param path 绝对路径
     */
    fun matches(resolved: String, path: String): Boolean =
        if (isPattern(resolved)) {
            toRegex(resolved).matches(path)
        } else {
            FileUtils.contains(resolved, path)
        }
}
