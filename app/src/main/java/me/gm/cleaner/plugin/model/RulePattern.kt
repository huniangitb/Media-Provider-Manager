package me.gm.cleaner.plugin.model

import me.gm.cleaner.plugin.xposed.util.FileUtils
import java.util.concurrent.ConcurrentHashMap

/**
 * 规则字符串的匹配语义，与框架侧 fw_rules.c 的判定保持一致。
 *
 * 配置里的规则不是字面前缀：HIDE / RO / ALLOW / REDIRECT 的路径都可以写成模式，框架用
 * `fnmatch(pattern, sub_path, 0)` 整体匹配（没有开 FNM_PATHNAME，因此 `*` 可以跨越 `/`），
 * 首字符 `?` 是项目自定义的「当前用户存储根」前缀，不是通配符。管理端如果只按字面
 * 前缀比较，模式规则会被当成一个不存在的目录：过滤、只读判定、重定向落点全都对不上。
 */
internal object RulePattern {

    // 模式规则在每次 insert/delete/query 匹配时都会走这里；同一条规则的配置串是固定的，
    // 没有理由在每次拦截里重新拼正则、重新编译。键随规则（含 $package 展开）增长，仍有上限兜底。
    private const val MAX_CACHE_SIZE = 1024
    private val regexCache = ConcurrentHashMap<String, Regex>()

    // 编译不出来的模式（字符类写成 [z-a] / [] 这类非法区间）单独记一份：
    // 同一条配置在每次求值时都会重走一遍编译，否则反复抛异常。
    private val invalidPatterns: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 配置整体替换时清空编译缓存；Regex 本身是纯函数结果，不清也不影响正确性。 */
    fun clearCache() {
        regexCache.clear()
        invalidPatterns.clear()
    }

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
        regexCache[pattern]?.let { return it }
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
        val compiled = Regex(sb.toString(), RegexOption.IGNORE_CASE)
        // 高速缓存命中率优先：溢出时直接返回本次编译结果，不整体清空让后续全部重新编译。
        if (regexCache.size < MAX_CACHE_SIZE) regexCache[pattern] = compiled
        return compiled
    }

    /**
     * 与 [toRegex] 同语义，但编译不出来的模式返回 null 而不抛异常。
     *
     * fnmatch 的字符类是原样搬进正则的，配置里写成 `[z-a]` / `[]` / `[!]` 时正则编译会失败。
     * 这类规则只能整条判为不可用：异常抛出去会连同一次调用里其它规则的保护一起丢掉。
     */
    fun toRegexOrNull(pattern: String): Regex? {
        regexCache[pattern]?.let { return it }
        if (pattern in invalidPatterns) return null
        return try {
            toRegex(pattern)
        } catch (e: IllegalArgumentException) {
            if (invalidPatterns.size < MAX_CACHE_SIZE) invalidPatterns.add(pattern)
            null
        }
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
