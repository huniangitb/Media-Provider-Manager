/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *     required by applicable law or agreed to in writing, software
 *     distributed under the License is distributed on an "AS IS" BASIS,
 *     WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.gm.cleaner.plugin.xposed.hooker

import android.provider.MediaStore.Files.FileColumns
import me.gm.cleaner.plugin.model.RulePattern
import me.gm.cleaner.plugin.model.Template
import me.gm.cleaner.plugin.model.Templates
import me.gm.cleaner.plugin.model.sandboxDisabledByExplicitTemplate
import me.gm.cleaner.plugin.model.sandboxEffective
import me.gm.cleaner.plugin.model.scopedGroups
import me.gm.cleaner.plugin.xposed.util.FileUtils
import me.gm.cleaner.plugin.xposed.util.MimeUtils

/**
 * 一段编译好的 SQL 条件：[clause] 里的每个 `?` 依次对应 [arguments]。
 */
internal data class SqlSelection(
    val clause: String,
    val arguments: List<String>,
    /** SQL 是否真的表达了 permittedMediaTypes 限制（UNSUPPORTED 表 / 沙盒时无法表达） */
    val filtersMediaTypes: Boolean = true,
)

/**
 * 把「当前调用应用适用的模板」编译成 MediaProvider 能直接执行的 SQL 条件，
 * 让过滤发生在 LIMIT/OFFSET 分页**之前**。
 *
 * 旧实现（FilteredCursor）是「先查库 → 再在结果集上过滤」，分页会算错：
 * 第 N 页可能不足页长，被过滤掉的行会让后面的行提前出现（漏行）。
 * 把条件合进 query Bundle 的 QUERY_ARG_SQL_SELECTION 后，分页作用在过滤后的结果集上。
 *
 * 语义必须与 [Templates.applyTemplates] 一致：按作用域从高到低（应用专属 → 全局）逐层裁决，
 * 每一层的判定顺序是
 * 1. allowPaths 命中 → 这一层放行，本层其它拒绝规则不再生效；
 * 2. enableSandbox → 这一层拒绝所有，只留本层 allowPaths；
 * 3. 否则这一层有拒绝规则就拦截（permittedMediaTypes 不含该行类型，或 filterPath 命中该行路径），
 *    没有规则涉及这一行则交给更低的作用域。
 *
 * 用「保留条件」（keep）递归表达：
 * ```
 * keep(第 i 层) = 本层 allowPaths 命中 OR (本层「不拒绝」条件 AND keep(第 i+1 层))
 * ```
 * 全部层都不拦截时 keep 退化成常量 true（返回 null 不过滤），整层全拒且没有 allowPaths 时是 `0`。
 */
internal object QueryFilter {

    /**
     * 把 [templates] 编译成一条 SQL 条件；返回 null 表示「不需要过滤」。
     *
     * [table] 来自 MediaProvider 的 matchUri，不同表的列能力不同（见 [tableCapabilities]）。
     */
    fun build(templates: List<Template>, table: Int, packageName: String = ""): SqlSelection? {
        if (templates.isEmpty()) return null
        val capabilities = tableCapabilities(table)
        // 未纳入映射的表（genres/albums/artists 等元数据表）：路径与媒体类型都表达不了。
        // 唯一能安全表达的是「全拒」语义（常量 false 对任何表都合法），而全拒只可能来自沙盒。
        if (capabilities == null) {
            return if (isSandboxEffective(templates)) {
                SqlSelection(DENY_ALL, emptyList(), filtersMediaTypes = false)
            } else {
                null
            }
        }
        val scopes = scopeFilters(templates, capabilities, packageName)
        val clause = keepCondition(scopes) ?: return null
        // 整份模板全拒（沙盒且没有 allowPaths / 固定类型表不允许该类型）时退化成常量 false
        if (clause.clause == DENY_ALL) {
            return SqlSelection(DENY_ALL, emptyList(), filtersMediaTypes = false)
        }
        // 沙盒 / 固定媒体类型表全拒时，类型限制没法用「保留哪些类型」表达
        val rejectsAll = scopes.any { it.rejectsAll }
        val filtersMediaTypes = !rejectsAll && !templates.any { template ->
            permittedTypes(template) != null &&
                    capabilities.mediaTypeStrategy == MediaTypeStrategy.UNSUPPORTED
        }
        return SqlSelection(clause.clause, clause.arguments, filtersMediaTypes)
    }

    /**
     * 逐层编译 keep 表达式；返回 null 表示「这份模板不会拦截任何行」。
     *
     * 每一层先看自己的 allowPaths，否则本层的「不拒绝」条件要与更低层的结果同时成立。
     */
    private fun keepCondition(scopes: List<ScopeFilter>, index: Int = 0): Condition? {
        if (index >= scopes.size) return null
        val scope = scopes[index]
        val allows = orConditions(scope.allows)
        // 整层拒绝（沙盒 / 固定媒体类型的表不允许该类型）：只剩本层 allowPaths
        if (scope.rejectsAll) return allows
        val deeper = keepCondition(scopes, index + 1)
        val keep = andConditions(scope.keep + listOfNotNull(deeper)) ?: return null
        // 本层放行优先：命中的行不受本层与更低层的拒绝条件约束
        return if (allows.clause == DENY_ALL) {
            keep
        } else {
            Condition(
                clause = if (index == 0) "(${allows.clause}) OR (${keep.clause})"
                    else "((${allows.clause}) OR (${keep.clause}))",
                arguments = allows.arguments + keep.arguments,
            )
        }
    }

    /** OR 组合；空列表 = 常量 false（[DENY_ALL]） */
    private fun orConditions(conditions: List<Condition>): Condition {
        val effective = conditions.filterNot { it.clause == DENY_ALL }
        return when (effective.size) {
            0 -> Condition(DENY_ALL)
            1 -> effective.first()
            // 结果会被当成一个整体再与其它层 AND，必须自带括号：
            // 否则 "a AND b OR c" 会按 AND 优先解析，c 直接绕开前面所有条件
            else -> Condition(
                clause = effective.joinToString(" OR ", "(", ")") { it.clause },
                arguments = effective.flatMap { it.arguments },
            )
        }
    }

    /** AND 组合；空列表 = 常量 true（返回 null，不产生条件） */
    private fun andConditions(conditions: List<Condition>): Condition? {
        if (conditions.any { it.clause == DENY_ALL }) return Condition(DENY_ALL)
        return when (conditions.size) {
            0 -> null
            1 -> conditions.first()
            else -> Condition(
                clause = conditions.joinToString(" AND ", "(", ")") { it.clause },
                arguments = conditions.flatMap { it.arguments },
            )
        }
    }

    /** 把 [filter] 合到调用方自己的 selection 后面，参数顺序保持不变。 */
    fun merge(
        existingClause: String?,
        existingArguments: Array<String>?,
        filter: SqlSelection,
    ): SqlSelection {
        val clause = if (existingClause.isNullOrBlank()) {
            filter.clause
        } else {
            "($existingClause) AND (${filter.clause})"
        }
        return SqlSelection(
            clause,
            existingArguments.orEmpty().toList() + filter.arguments,
            filter.filtersMediaTypes,
        )
    }

    /** 只有 FILES 这类「媒体类型写在 media_type 列里」的表才需要额外取这一列。 */
    fun needsMediaTypeColumn(table: Int): Boolean =
        tableCapabilities(table)?.mediaTypeStrategy == MediaTypeStrategy.COLUMN

    /**
     * 查询投影里需要补充的列（按表能力，顺序固定：_data、mime_type、media_type）。
     *
     * 过滤、用量记录与反向重定向都要读 `_data`，媒体类型判定要读 `mime_type`
     * （FILES 这种媒体类型写在列里的表还要 `media_type`）。但补列必须按表能力来：
     * 元数据表（artists / albums / genres / volumes / scanner …）根本没有 `_data` 列，
     * 补进去会让 provider 直接抛 "no such column: _data"（Android 16 的 music artist 表就是
     * 这样），退化查询与行级兜底跟着一起失败，规则过滤整份丢掉。缩略图 / album art /
     * playlist 表没有 `mime_type`，同理只补真有的列。
     */
    fun projectionExtras(table: Int): List<String> {
        val capabilities = tableCapabilities(table) ?: return emptyList()
        return buildList(3) {
            if (capabilities.hasDataColumn) add(FileColumns.DATA)
            if (capabilities.hasMimeTypeColumn) add(FileColumns.MIME_TYPE)
            if (capabilities.mediaTypeStrategy == MediaTypeStrategy.COLUMN) add(FileColumns.MEDIA_TYPE)
        }
    }

    /**
     * 与 [build] 同源的「这一行会不会被拦截」判断，供**单行**采样使用。
     *
     * 逐行判定请改用 [rowFilter]：这里每次都重新编译整份规则，一行一次，大结果集上的成本
     * 会是「行数 × 规则数」。保留这个名字是给调用方一次性的单行判断用的，语义完全一致。
     */
    fun rejectsSample(
        templates: List<Template>,
        table: Int,
        data: String?,
        mimeType: String?,
        mediaType: Int?,
        packageName: String = "",
    ): Boolean = rowFilter(templates, table, packageName).rejects(data, mimeType, mediaType)

    /**
     * 编译一份可复用的逐行判定器。
     *
     * 规则编译（展开 `$package`、路径归一化成绝对路径、编译模式正则、去重、按作用域分组）与
     * 具体行无关，[rowFilter] 时做一次，之后每行只是一次调用。原来 [rejectsSample] 每次判定
     * 都把这一整套重做一遍：结果集一大，编译成本直接乘以行数。
     *
     * 判定语义与 [build] 的 SQL 条件同源：作用域顺序由高到低、allowPaths 优先、沙盒只挡非落点
     * 行、permittedMediaTypes 与 filterPath 逐条裁决；NULL 的取舍见 [RowFilter.rejects]。
     */
    internal fun rowFilter(
        templates: List<Template>,
        table: Int,
        packageName: String = "",
    ): RowFilter {
        val capabilities = tableCapabilities(table)
        val sandboxEffective = sandboxEffective(templates)
        // 未纳入映射的表（genres/albums/artists 等元数据表）表达不了路径与媒体类型，
        // 只剩沙盒的全拒语义；没有模板时什么都不拒绝。
        if (templates.isEmpty() || capabilities == null) {
            return RowFilter(capabilities, sandboxEffective, false, emptyList(), emptyList())
        }
        val globalSandboxOverridden = templates.sandboxDisabledByExplicitTemplate()
        val redirectTargets = compileRules(
            templates.flatMap { it.redirectRules.orEmpty().map { rule -> rule.target } },
            packageName,
        )
        // 与 [build] 同一套作用域顺序：由高到低，第一个表态的作用域决定结果
        val scopes = templates.scopedGroups().map { group ->
            RowScope(
                allows = if (capabilities.hasDataColumn) {
                    compileRules(group.flatMap { it.allowPaths.orEmpty() }, packageName)
                } else {
                    emptyList()
                },
                hasSandbox = group.any { it.enableSandbox },
                isGlobal = group.any { it.applyToApp?.contains("*") == true },
                entries = group.map { template ->
                    val permitted = permittedTypes(template)
                    RowEntry(
                        // 只有 COLUMN 策略的表才需要逐行比较媒体类型
                        permittedTypes = permitted.takeIf {
                            capabilities.mediaTypeStrategy == MediaTypeStrategy.COLUMN
                        },
                        // 固定媒体类型的表：「整张表都不在允许的类型里」编译期就能定下来
                        rejectsAll = capabilities.mediaTypeStrategy == MediaTypeStrategy.FIXED &&
                                permitted != null &&
                                (capabilities.fixedMediaType == null ||
                                        capabilities.fixedMediaType !in permitted),
                        filters = if (capabilities.hasDataColumn) {
                            compileRules(template.filterPath.orEmpty(), packageName)
                        } else {
                            emptyList()
                        },
                    )
                },
            )
        }
        return RowFilter(
            capabilities, sandboxEffective, globalSandboxOverridden, redirectTargets, scopes,
        )
    }

    /**
     * 一次编译、逐行复用的判定器（见 [rowFilter]）。
     */
    internal class RowFilter internal constructor(
        private val capabilities: TableCapabilities?,
        private val sandboxEffective: Boolean,
        private val sandboxOverridden: Boolean,
        private val redirectTargets: List<PathRule>,
        private val scopes: List<RowScope>,
    ) {
        /** 这份规则集有没有可能拒绝任何行；false 时逐行判定可以整段跳过 */
        val rejectsNothing: Boolean = if (capabilities == null) {
            !sandboxEffective
        } else {
            scopes.none { scope ->
                (scope.hasSandbox && !(scope.isGlobal && sandboxOverridden)) ||
                        scope.entries.any { entry ->
                            entry.rejectsAll || entry.permittedTypes != null || entry.filters.isNotEmpty()
                        }
            }
        }

        fun canEvaluate(dataIndex: Int, mediaTypeIndex: Int): Boolean = scopes.all { scope ->
            (dataIndex >= 0 || (scope.allows.isEmpty() && scope.entries.none { it.filters.isNotEmpty() } &&
                    !(scope.hasSandbox && redirectTargets.isNotEmpty()))) &&
                (mediaTypeIndex >= 0 || scope.entries.none { it.permittedTypes != null })
        }

        /** 诊断样本允许从 MIME 推断类型。 */
        fun rejects(data: String?, mimeType: String?, mediaType: Int?): Boolean =
            rejectsRow(data, mediaType ?: MimeUtils.resolveMediaType(mimeType))

        /** 实际过滤与 SQL IN 一致，NULL 不匹配任何媒体类型。 */
        fun rejectsRow(data: String?, mediaTypeValue: Int?): Boolean {
            if (rejectsNothing) return false
            val caps = capabilities ?: return sandboxEffective
            val hasRowPath = data != null
            val rowPath = data.orEmpty()
            for (scope in scopes) {
                if (caps.hasDataColumn && hasRowPath &&
                    scope.allows.any { matchesRule(it, rowPath) }
                ) {
                    return false
                }
                // 沙盒只挡非落点行：落点下的行属于 redirect 的正常落盘区
                if (scope.hasSandbox && !(scope.isGlobal && sandboxOverridden) &&
                    (!hasRowPath || redirectTargets.none { matchesRule(it, rowPath) })
                ) {
                    return true
                }
                val rejected = scope.entries.any { entry ->
                    entry.rejectsAll ||
                            (entry.permittedTypes != null && (mediaTypeValue == null || mediaTypeValue !in entry.permittedTypes)) ||
                            (caps.hasDataColumn && hasRowPath &&
                                    entry.filters.any { matchesRule(it, rowPath) })
                }
                if (rejected) return true
            }
            return false
        }
    }

    /** 一个作用域（应用专属 / 全局）编译后的判定材料；内部结构，只在本文件里构造与使用 */
    internal class RowScope(
        val allows: List<PathRule>,
        val hasSandbox: Boolean,
        val isGlobal: Boolean,
        val entries: List<RowEntry>,
    )

    /** 一个模板编译后的判定材料 */
    internal class RowEntry(
        /** COLUMN 策略下才算的媒体类型白名单；null = 不限制 */
        val permittedTypes: List<Int>?,
        /** 固定媒体类型的表「整张表都不允许」：编译期就能定的常量拒绝 */
        val rejectsAll: Boolean,
        val filters: List<PathRule>,
    )

    /**
     * 沙盒是否生效，与 [Templates.applyTemplates] 共用同一份判定（[sandboxEffective]）：
     * 全局模板的沙盒只在被本地模板显式关闭时对它不生效。
     */
    fun isSandboxEffective(templates: List<Template>): Boolean = sandboxEffective(templates)

    /**
     * 规则路径 → 数据库里的绝对路径。
     *
     * 必须与 `Templates.resolveRulePath` 保持一致：相对路径补全存储根、`?` 代表当前用户存储根、
     * 去掉结尾分隔符、折叠 `.`/`..` 与重复分隔符。
     * 单元测试环境下 [FileUtils.externalStorageDirPath] 可能取不到值，退回默认存储根。
     */
    internal fun resolveRulePath(path: String, packageName: String = ""): String {
        val expanded = expandRuleVars(path, packageName)
        val absolute = if (STORAGE_PATH_REGEX.containsMatchIn(expanded)) {
            expanded
        } else {
            val root = storageRoot.trimEnd('/')
            val cleaned = expanded.trimStart('/')
            if (cleaned == USER_ROOT_TOKEN || cleaned.startsWith("$USER_ROOT_TOKEN/")) {
                "$root/${cleaned.removePrefix(USER_ROOT_TOKEN).trimStart('/')}"
            } else {
                "$root/$cleaned"
            }
        }
        return FileUtils.normalizePath(absolute)
    }

    /**
     * 一条规则路径的编译结果。
     *
     * 字面路径按「目录及其子项」匹配；模式路径（`*` / `?` / `[...]`）按整条路径整体匹配，
     * 与 [RulePattern] 的 fnmatch 口径一致。SQL 侧字面路径用 LIKE、模式路径用 GLOB 表达。
     */
    internal class PathRule(val resolved: String, val glob: String?, val regex: Regex?)

    private fun compileRules(raws: List<String>, packageName: String): List<PathRule> =
        raws.mapNotNull { compileRule(it, packageName) }.distinctBy { it.resolved }

    /**
     * 编译一条规则路径；null 表示这条规则不参与过滤。
     *
     * 展开变量后仍留有变量引用的规则没有取值来源，模式编译不出来（非法字符类）的规则没有
     * 可用的匹配器，两者与 [RuleSnapshot] 的「不支持」同口径：整条丢弃，而不是退化成字面路径
     * ——字面比较永远不命中，等于让这条规则悄悄放行。
     */
    private fun compileRule(raw: String, packageName: String): PathRule? {
        if (raw.isEmpty()) return null
        val expanded = expandRuleVars(raw, packageName)
        if ('$' in expanded && VAR_REF_REGEX.containsMatchIn(expanded)) return null
        val resolved = resolveRulePath(expanded)
        if (!RulePattern.isPattern(resolved)) return PathRule(resolved, null, null)
        val regex = RulePattern.toRegexOrNull(resolved) ?: return null
        return PathRule(resolved, toGlob(resolved), regex)
    }

    /**
     * fnmatch 模式 → SQLite GLOB 模式。
     *
     * GLOB 与本项目的 fnmatch 口径几乎重合：`*` 同样跨分隔符、`?` 单字符、`[...]` 字符类。
     * 差异有两处：取反只认 `^`，且没有转义符——字面 `*` / `?` / `[` 要写成
     * `[*]` / `[?]` / `[[]`。未闭合的 `[` 按字面量处理，与 [RulePattern.toRegex] 一致。
     */
    private fun toGlob(pattern: String): String = buildString(pattern.length) {
        var index = 0
        while (index < pattern.length) {
            when (val character = pattern[index]) {
                '*' -> {
                    append('*')
                    index++
                }

                '?' -> {
                    append('?')
                    index++
                }

                '[' -> {
                    val close = pattern.indexOf(']', index + 1)
                    if (close <= index + 1) {
                        append("[[]")
                        index++
                    } else {
                        val inner = pattern.substring(index + 1, close)
                        append('[')
                        if (inner.startsWith("!")) append('^').append(inner.substring(1))
                        else append(inner)
                        append(']')
                        index = close + 1
                    }
                }

                else -> {
                    append(character)
                    index++
                }
            }
        }
    }

    /** `$package` / `${package}` → 调用方包名；包名未知时原样保留，由 [compileRule] 判为不支持 */
    private fun expandRuleVars(raw: String, packageName: String): String =
        if (packageName.isEmpty() || '$' !in raw) raw else raw.replace(PACKAGE_VAR_REGEX, packageName)

    private val storageRoot: String by lazy {
        runCatching { FileUtils.externalStorageDirPath }
            .getOrNull()
            ?.takeUnless { it.isBlank() }
            ?: DEFAULT_STORAGE_ROOT
    }

    /** allowPaths：命中的行放行（OR 关系） */
    private fun allowConditions(templates: List<Template>, packageName: String): List<Condition> =
        compileRules(templates.flatMap { it.allowPaths.orEmpty() }, packageName).map(::underCondition)

    /** 行位于规则路径之内：字面条目按目录边界，模式条目按整条路径整体匹配 */
    private fun underCondition(rule: PathRule): Condition =
        when {
            rule.glob != null -> Condition(
                clause = "(${FileColumns.DATA} IS NOT NULL AND " +
                        "LOWER(${FileColumns.DATA}) GLOB LOWER(?))",
                arguments = listOf(rule.glob),
            )

            rule.resolved == ROOT_PATH -> Condition("(${FileColumns.DATA} IS NOT NULL)")
            else -> Condition(
                clause = "(${FileColumns.DATA} IS NOT NULL AND " +
                        "(LOWER(${FileColumns.DATA}) = LOWER(?) OR " +
                        "LOWER(${FileColumns.DATA}) LIKE LOWER(?) ESCAPE '\\'))",
                arguments = listOf(rule.resolved, escapeLike(rule.resolved) + CHILD_PATTERN_SUFFIX),
            )
        }

    /** 行不在规则路径之内：filterPath 的「不拒绝」条件 */
    private fun notUnderCondition(rule: PathRule): Condition =
        when {
            rule.glob != null -> Condition(
                clause = "(${FileColumns.DATA} IS NULL OR " +
                        "LOWER(${FileColumns.DATA}) NOT GLOB LOWER(?))",
                arguments = listOf(rule.glob),
            )

            rule.resolved == ROOT_PATH -> Condition("(${FileColumns.DATA} IS NULL)")
            else -> Condition(
                clause = "(${FileColumns.DATA} IS NULL OR " +
                        "(LOWER(${FileColumns.DATA}) != LOWER(?) AND " +
                        "LOWER(${FileColumns.DATA}) NOT LIKE LOWER(?) ESCAPE '\\'))",
                arguments = listOf(rule.resolved, escapeLike(rule.resolved) + CHILD_PATTERN_SUFFIX),
            )
        }

    /** 模板里生效的 permittedMediaTypes；(0..6) 表示「不限制」，与上游一致按中性处理 */
    private fun permittedTypes(template: Template): List<Int>? =
        template.permittedMediaTypes.orEmpty().toSortedSet()
            .takeIf { it.isNotEmpty() && it != ALL_MEDIA_TYPES }
            ?.toList()

    /**
     * 规则是否命中某一行：与 [RulePattern.matches] 同口径——字面条目按目录边界比较，
     * 模式条目按整条路径整体匹配。
     */
    private fun matchesRule(rule: PathRule, data: String): Boolean =
        if (rule.regex != null) rule.regex.matches(data) else containsPath(rule.resolved, data)

    private fun List<String>.anyMatches(data: String, packageName: String): Boolean =
        any { raw -> compileRule(raw, packageName)?.let { matchesRule(it, data) } ?: false }

    /** 与 SQL 的 LIKE 保持一致的路径包含判断（目录边界、ASCII 大小写折叠） */
    private fun containsPath(rulePath: String, data: String): Boolean {
        val parent = asciiLower(rulePath)
        if (parent == ROOT_PATH) return true
        val child = asciiLower(data)
        return child == parent || child.startsWith("$parent/")
    }

    private fun asciiLower(value: String): String = buildString(value.length) {
        value.forEach { append(if (it in 'A'..'Z') it.lowercaseChar() else it) }
    }

    private fun placeholders(count: Int): String = List(count) { "?" }.joinToString(", ")

    private fun escapeLike(value: String): String = buildString(value.length) {
        value.forEach { character ->
            if (character == '\\' || character == '%' || character == '_') append('\\')
            append(character)
        }
    }

    /**
     * 表能力：结果集里有哪些列、媒体类型怎么表达。
     *
     * null = 元数据表（genres / albums / artists / volumes / scanner …），既没有 _data 也没有
     * media_type，路径与媒体类型都表达不了。补列前必须查这张表（见 [projectionExtras]），
     * 否则会拼出 provider 直接拒绝的投影。
     */
    internal fun tableCapabilities(table: Int): TableCapabilities? = when (table) {
        MediaTables.FILES,
        MediaTables.FILES_ID,
        -> TableCapabilities(
            hasDataColumn = true,
            hasMimeTypeColumn = true,
            mediaTypeStrategy = MediaTypeStrategy.COLUMN,
        )

        MediaTables.IMAGES_MEDIA,
        MediaTables.IMAGES_MEDIA_ID,
        -> TableCapabilities.fixed(MEDIA_TYPE_IMAGE)

        MediaTables.AUDIO_MEDIA,
        MediaTables.AUDIO_MEDIA_ID,
        MediaTables.AUDIO_GENRES_ID_MEMBERS,
        MediaTables.AUDIO_GENRES_ALL_MEMBERS,
        MediaTables.AUDIO_PLAYLISTS_ID_MEMBERS,
        MediaTables.AUDIO_PLAYLISTS_ID_MEMBERS_ID,
        -> TableCapabilities.fixed(MEDIA_TYPE_AUDIO)

        MediaTables.AUDIO_PLAYLISTS,
        MediaTables.AUDIO_PLAYLISTS_ID,
        // playlist 表有 _data，但没有 mime_type：补这一列会让 provider 抛 "no such column"
        -> TableCapabilities(
            hasDataColumn = true,
            hasMimeTypeColumn = false,
            mediaTypeStrategy = MediaTypeStrategy.FIXED,
            fixedMediaType = MEDIA_TYPE_PLAYLIST,
        )

        MediaTables.VIDEO_MEDIA,
        MediaTables.VIDEO_MEDIA_ID,
        -> TableCapabilities.fixed(MEDIA_TYPE_VIDEO)

        MediaTables.DOWNLOADS,
        MediaTables.DOWNLOADS_ID,
        -> TableCapabilities(
            hasDataColumn = true,
            hasMimeTypeColumn = true,
            mediaTypeStrategy = MediaTypeStrategy.UNSUPPORTED,
        )

        MediaTables.IMAGES_MEDIA_ID_THUMBNAIL,
        MediaTables.IMAGES_THUMBNAILS,
        MediaTables.IMAGES_THUMBNAILS_ID,
        MediaTables.VIDEO_MEDIA_ID_THUMBNAIL,
        MediaTables.VIDEO_THUMBNAILS,
        MediaTables.VIDEO_THUMBNAILS_ID,
        MediaTables.AUDIO_ALBUMART,
        MediaTables.AUDIO_ALBUMART_ID,
        MediaTables.AUDIO_ALBUMART_FILE_ID,
        // 缩略图与 album art 只有 image 语义（_data），没有 mime_type 列
        -> TableCapabilities(
            hasDataColumn = true,
            hasMimeTypeColumn = false,
            mediaTypeStrategy = MediaTypeStrategy.FIXED,
            fixedMediaType = MEDIA_TYPE_IMAGE,
        )

        else -> null
    }

    /**
     * 一个作用域编译出来的三部分：放行条件（OR）、不拒绝条件（AND）、是否整层拒绝。
     *
     * [rejectsAll] 来自沙盒或「固定媒体类型的表 + 模板不允许该类型」：这一层只剩 [allows] 能留下。
     */
    private class ScopeFilter(
        val allows: List<Condition>,
        val keep: List<Condition>,
        val rejectsAll: Boolean,
    )

    /** 按作用域优先级分组编译：应用专属模板在前，全局模板在后 */
    private fun scopeFilters(
        templates: List<Template>, capabilities: TableCapabilities, packageName: String,
    ): List<ScopeFilter> {
        val globalSandboxOverridden = templates.sandboxDisabledByExplicitTemplate()
        // 沙盒里真实文件躺在 redirect 的落点上，改写到 source 只是展示层的事：
        // 命中落点的行照常放行，源路径本身不因此变成可访问目录
        val redirectTargets = if (capabilities.hasDataColumn) {
            compileRules(
                templates.flatMap { it.redirectRules.orEmpty().map { rule -> rule.target } },
                packageName,
            )
        } else {
            emptyList()
        }
        return templates.scopedGroups().map { group ->
            compileScope(group, capabilities, globalSandboxOverridden, redirectTargets, packageName)
        }
    }

    private fun compileScope(
        templates: List<Template>,
        capabilities: TableCapabilities,
        globalSandboxOverridden: Boolean,
        redirectTargets: List<PathRule>,
        packageName: String,
    ): ScopeFilter {
        val allows = if (capabilities.hasDataColumn) {
            val allowed = allowConditions(templates, packageName).toMutableList()
            // 沙盒只挡非落点行：落点下的行属于 redirect 的正常落盘区
            if (templates.any { it.enableSandbox } &&
                !(templates.any { it.applyToApp?.contains("*") == true } && globalSandboxOverridden)
            ) {
                redirectTargets.forEach { allowed += underCondition(it) }
            }
            allowed
        } else {
            emptyList()
        }
        val globalScope = templates.any { it.applyToApp?.contains("*") == true }
        var rejectsAll = templates.any { it.enableSandbox } &&
                !(globalScope && globalSandboxOverridden)
        val keep = mutableListOf<Condition>()
        for (template in templates) {
            val permitted = permittedTypes(template)
            if (permitted != null) {
                when (capabilities.mediaTypeStrategy) {
                    MediaTypeStrategy.COLUMN -> keep += Condition(
                        clause = "(${FileColumns.MEDIA_TYPE} IN (${placeholders(permitted.size)}))",
                        arguments = permitted.map { it.toString() },
                    )

                    MediaTypeStrategy.FIXED -> {
                        val fixedMediaType = capabilities.fixedMediaType
                        if (fixedMediaType == null || fixedMediaType !in permitted) rejectsAll = true
                    }

                    MediaTypeStrategy.UNSUPPORTED -> Unit
                }
            }
            if (capabilities.hasDataColumn) {
                compileRules(template.filterPath.orEmpty(), packageName)
                    .forEach { keep += notUnderCondition(it) }
            }
        }
        return ScopeFilter(allows, keep, rejectsAll)
    }

    private data class Condition(val clause: String, val arguments: List<String> = emptyList())

    /** 表的列能力（见 [tableCapabilities]） */
    internal data class TableCapabilities(
        val hasDataColumn: Boolean,
        val hasMimeTypeColumn: Boolean,
        val mediaTypeStrategy: MediaTypeStrategy,
        val fixedMediaType: Int? = null,
    ) {
        companion object {
            /** 媒体表（images / audio / video 视图族）：有 _data 与 mime_type，整表只有一种类型 */
            fun fixed(mediaType: Int) = TableCapabilities(
                hasDataColumn = true,
                hasMimeTypeColumn = true,
                mediaTypeStrategy = MediaTypeStrategy.FIXED,
                fixedMediaType = mediaType,
            )
        }
    }

    internal enum class MediaTypeStrategy {
        /** 媒体类型写在 media_type 列里（FILES） */
        COLUMN,

        /** 整张表只有一种媒体类型（IMAGES/AUDIO/VIDEO/缩略图…） */
        FIXED,

        /** 表里有媒体类型但没法用 SQL 表达（DOWNLOADS 视图） */
        UNSUPPORTED,
    }

    private val ALL_MEDIA_TYPES = (0..6).toSortedSet()
    private const val MEDIA_TYPE_IMAGE = 1
    private const val MEDIA_TYPE_AUDIO = 2
    private const val MEDIA_TYPE_VIDEO = 3
    private const val MEDIA_TYPE_PLAYLIST = 4

    /** 框架支持、管理端能还原的变量：`$package` 与 `${package}`，与 Template 侧保持同一条正则 */
    private val PACKAGE_VAR_REGEX = Regex("[$](?:[{]package[}]|package)")

    /** 任意变量引用：展开后仍有它，说明这条规则没有取值来源，不能当字面路径比较 */
    private val VAR_REF_REGEX = Regex("[$][{]?[A-Za-z_][A-Za-z0-9_]*[}]?")

    private const val DENY_ALL = "0"
    private const val ROOT_PATH = "/"
    private const val USER_ROOT_TOKEN = "?"
    private const val CHILD_PATTERN_SUFFIX = "/%"
    private const val DEFAULT_STORAGE_ROOT = "/storage/emulated/0"
    private val STORAGE_PATH_REGEX = Regex("^/storage/emulated/\\d+(/|${'$'})")
}
