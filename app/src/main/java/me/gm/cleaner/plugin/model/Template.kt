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

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.hooker.InsertHooker
import me.gm.cleaner.plugin.xposed.hooker.QueryHooker
import me.gm.cleaner.plugin.xposed.util.FileUtils
import me.gm.cleaner.plugin.xposed.util.MimeUtils

data class Template(
    @field:SerializedName("template_name") val templateName: String,
    @field:SerializedName("hook_operation") val hookOperation: List<String>,
    @field:SerializedName("apply_to_app") val applyToApp: List<String>?,
    @field:SerializedName("permitted_media_types") val permittedMediaTypes: List<Int>?,
    @field:SerializedName("filter_path") val filterPath: List<String>?,
    // 沙盒占位符：字段存在但无实际功能
    @field:SerializedName("enable_sandbox") val enableSandbox: Boolean = false,
    // 只读路径列表，匹配的文件/目录不可写入（远程配置专用）
    @field:SerializedName("read_only_path") val readOnlyPaths: List<String>? = null,
    // 放行路径列表，此路径下的文件不受 permittedMediaTypes 限制
    @field:SerializedName("allow_paths") val allowPaths: List<String>? = null,
    // 重定向规则：source → target 路径映射
    @field:SerializedName("redirect_rules") val redirectRules: List<RedirectRule>? = null,
    // 是否注入到所有应用（false 时仅注入到有显式模板的应用）
    @field:SerializedName("global_inject") val globalInject: Boolean = true,
    // 配置来源标记："local" 或 "remote"，不参与序列化。
    // 必须可空：Gson 反序列化会绕过 Kotlin 构造器，@Transient 字段拿到的是 null；
    // 若声明成非空 String，任何 copy() 都会因为把 null 传给非空参数而抛 NPE
    // （曾被 sanitizeRedirectRules 触发，进而让 parseTemplates 把所有模板当非法 JSON 清空）。
    @Transient val source: String? = null,
) {
    companion object {
        val GSON: Gson = GsonBuilder().disableHtmlEscaping().create()

        /** 供 UI 层使用：将相对路径/通配符路径解析为绝对路径 */
        private val storagePathRegex = Regex("^/storage/emulated/\\d+(/|$)")

        fun resolveDisplayPath(path: String): String {
            if (storagePathRegex.containsMatchIn(path)) return path
            val storageRoot = FileUtils.externalStorageDirPath.takeUnless { it.isNullOrBlank() }
                ?: "/storage/emulated/0"
            val cleaned = path.trimStart('/')
            return if (cleaned == "?" || cleaned.startsWith("?/")) {
                "${storageRoot.trimEnd('/')}/${cleaned.removePrefix("?").trimStart('/')}"
            } else {
                "${storageRoot.trimEnd('/')}/$cleaned"
            }
        }
    }

    data class RedirectRule(
        @field:SerializedName("source") val source: String,
        @field:SerializedName("target") val target: String,
    )
}

class Templates(json: String?, private val remoteValues: List<Template> = emptyList()) {
    private val _values = mutableListOf<Template>()
    val values: List<Template>
        get() = _values

    /** 本地 + 远程（优先级：本地 > 远程，同名去重） */
    private val mergedValues: List<Template> by lazy {
        _values.toMutableList().apply {
            val localNames = _values.map { it.templateName }.toSet()
            for (rt in remoteValues) {
                if (rt.templateName !in localNames) {
                    add(rt.copy(source = "remote"))
                }
            }
        }
    }

    // 按 (操作, 包名) 缓存的过滤结果。
    // 用 accessOrder=true 的 LinkedHashMap 做有界 LRU：命中/写入都是 O(1)，
    // 不再维护额外的 access-order 队列（原实现每次命中都要 O(n) 的队列 remove）。
    private val filteredCache: MutableMap<String, List<Template>> =
        object : LinkedHashMap<String, List<Template>>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, List<Template>>?
            ): Boolean = size > MAX_CACHE_SIZE
        }

    companion object {
        private const val MAX_CACHE_SIZE = 512

        /** 应用级模板缓存键前缀（见 getApplicableTemplates） */
        private const val APPLICABLE_CACHE_PREFIX = "rules:"

        /**
         * 已经带用户前缀的绝对路径（/storage/emulated/{userId}/...）。
         *
         * 必须放在 companion 里：init 阶段的 sanitizeRedirectRules → resolveRulePath → resolvePath
         * 会用到它，而实例属性按声明顺序初始化，放在类体后半段会导致 init 时读到 null（NPE，
         * 进而被 parseTemplates 吞掉、把所有模板当成非法 JSON 清空）。
         */
        private val STORAGE_PATH_REGEX = Regex("^/storage/emulated/\\d+(/|$)")
    }

    init {
        if (!json.isNullOrEmpty()) {
            val parsed = Template.GSON.fromJson(json, Array<Template>::class.java)
                ?: throw IllegalArgumentException("Template document must be a JSON array")
            parsed.forEach { template ->
                require(template.templateName.isNotBlank()) { "Template name must not be blank" }
                require(template.hookOperation.isNotEmpty()) { "Template operation must not be empty" }
                require(template.hookOperation.all { it == "query" || it == "insert" }) {
                    "Unsupported template operation"
                }
                require(template.applyToApp?.none { it.isBlank() } != false) {
                    "Application package name must not be blank"
                }
                require(template.permittedMediaTypes?.all { it in 0..6 } != false) {
                    "Unsupported media type"
                }
                require(template.filterPath?.none { it.isBlank() } != false) {
                    "Filter path must not be blank"
                }
            }
            require(parsed.map { it.templateName }.distinct().size == parsed.size) {
                "Template names must be unique"
            }
            // 丢弃无效的重定向规则（宁可少一条规则，也不能把整个存储重定向掉）
            _values.addAll(parsed.map { sanitizeRedirectRules(it) })
        }
    }
    
    /**
     * Clear the cache. Should be called when templates are updated.
     */
    fun clearCache() {
        synchronized(filteredCache) { filteredCache.clear() }
    }

    /**
     * 按 hook 操作类型 + 调用包名过滤模板。
     *
     * 应用是否命中统一走 [appliesTo]：应用专属模板（applyToApp 只列出别的包名）
     * 绝不会作用到其他应用，这是重定向规则跨应用污染的关键修复点。
     */
    fun getFilteredTemplates(cls: Class<*>, packageName: String): List<Template> {
        val operation = when (cls) {
            QueryHooker::class.java -> "query"
            InsertHooker::class.java -> "insert"
            else -> throw IllegalArgumentException()
        }
        return getFilteredTemplates(operation, packageName)
    }

    fun getFilteredTemplates(operation: String, packageName: String): List<Template> =
        cached("$operation:$packageName") {
            // 先过滤：匹配操作类型 + 剔除无规则的空模板
            val filtered = mergedValues.filter { template ->
                template.hookOperation.contains(operation) && !isRuleless(template)
            }
            // 检查此包是否有显式模板匹配
            val hasExplicit = filtered.any { t ->
                packageName.isNotEmpty() && t.applyToApp?.contains(packageName) == true
            }
            // 优先级：应用专属 → 传统全局 → 被动全局（与模板创建/合并顺序无关）
            orderByScope(filtered, packageName, hasExplicit)
        }

    /**
     * 该应用当前生效的全部模板（不区分 hook_operation），供重定向 / 只读路径使用。
     *
     * 顺序固定为「应用专属/传统全局 → 被动全局」，因此同一应用的规则优先级由模板
     * 类型决定，而不是由模板在列表中的先后顺序决定（修复"先来后到"劫持问题）。
     */
    fun getApplicableTemplates(packageName: String): List<Template> =
        cached("$APPLICABLE_CACHE_PREFIX$packageName") {
            val hasExplicit = packageName.isNotEmpty() && mergedValues.any {
                !isRuleless(it) && it.applyToApp?.contains(packageName) == true
            }
            orderByScope(mergedValues, packageName, hasExplicit)
        }

    /**
     * 判断模板是否作用于 [packageName]（fail-closed：没绑定应用的模板一律不生效）。
     *
     * - applyToApp 为空：模板没绑定任何应用 → 不生效
     *   （重定向 / 只读规则曾在这里对所有应用生效，是跨应用污染的来源之一；
     *   这类模板从「模板」页创建，正确做法是从应用详情页创建以绑定 apply_to_app）
     * - 显式列出 packageName：生效
     * - 只列出其他包名：不生效 ← 修复跨应用污染
     * - 含 "*" 且 globalInject：传统全局模板，对所有应用生效
     * - 含 "*" 且 !globalInject：被动全局模板，仅当该应用自身有显式模板时生效
     * - 无法确定调用方（packageName 为空）：仅全局模板生效，宁可不动也不能误伤
     */
    private fun appliesTo(template: Template, packageName: String, hasExplicit: Boolean): Boolean {
        val apps = template.applyToApp
        if (apps.isNullOrEmpty()) return false
        if (packageName.isNotEmpty() && packageName in apps) return true
        if ("*" !in apps) return false
        if (template.globalInject) return true
        return hasExplicit
    }

    /** 被动全局模板：applyToApp 只含 "*" 且关闭了 global_inject */
    private fun isPassiveGlobal(template: Template): Boolean {
        val apps = template.applyToApp ?: return false
        return "*" in apps && !template.globalInject
    }

    /**
     * 按作用域排序：应用专属 → 传统全局（* + global_inject）→ 被动全局。
     * 同一应用的规则优先级由模板类型决定，而不是由模板在列表中的先后顺序决定，
     * 因此不会出现「先创建的全局规则压住应用专属规则」的先来后到问题。
     */
    private fun orderByScope(
        templates: List<Template>, packageName: String, hasExplicit: Boolean
    ): List<Template> {
        val explicit = mutableListOf<Template>()
        val global = mutableListOf<Template>()
        val passive = mutableListOf<Template>()
        for (template in templates) {
            if (!appliesTo(template, packageName, hasExplicit)) continue
            when {
                packageName.isNotEmpty() && template.applyToApp?.contains(packageName) == true ->
                    explicit.add(template)

                isPassiveGlobal(template) -> passive.add(template)
                else -> global.add(template)
            }
        }
        return explicit + global + passive
    }

    /** 无任何规则的模板不参与过滤，避免影响规则生效或产生无意义缓存条目 */
    private fun isRuleless(template: Template): Boolean =
        template.permittedMediaTypes.isNullOrEmpty() &&
                template.filterPath.isNullOrEmpty() &&
                template.readOnlyPaths.isNullOrEmpty() &&
                template.redirectRules.isNullOrEmpty() &&
                template.allowPaths.isNullOrEmpty() &&
                !template.enableSandbox

    /** 带 LRU 淘汰的模板缓存查询（命中与写入均为 O(1)） */
    private fun cached(key: String, compute: () -> List<Template>): List<Template> =
        synchronized(filteredCache) {
            filteredCache[key] ?: compute().also { filteredCache[key] = it }
        }

    /**
     * 将远程配置中的相对路径解析为绝对路径。
     * 远程配置的路径是相对于存储根目录的（如 /DataBackup），
     * 需要转换为 /storage/emulated/0/DataBackup 才能匹配系统操作路径。
     * 支持 /storage/emulated/?/ 任意用户 ID 前缀。
     */
    private fun resolvePath(path: String): String {
        // 已包含 /storage/emulated/{userId}/ 前缀 → 已经是绝对路径
        if (STORAGE_PATH_REGEX.containsMatchIn(path)) return path
        val storageRoot = FileUtils.externalStorageDirPath.takeUnless { it.isNullOrBlank() }
            ?: "/storage/emulated/0"
        val cleaned = path.trimStart('/')
        // 通配符 ? → 当前用户的存储根目录（支持多用户）
        return if (cleaned == "?" || cleaned.startsWith("?/")) {
            "${storageRoot.trimEnd('/')}/${cleaned.removePrefix("?").trimStart('/')}"
        } else {
            "${storageRoot.trimEnd('/')}/$cleaned"
        }
    }

    fun applyTemplates(
        templates: List<Template>, dataList: List<String>, mimeTypeList: List<String>
    ): List<Boolean> =
        dataList.zip(mimeTypeList).map { (data, mimeType) ->
            // 全局放行检查：任一模板的 allowPaths 匹配 → 此路径不受任何限制
            if (templates.any { t ->
                    t.allowPaths?.any { FileUtils.contains(resolveRulePath(it), data) } == true
                }) return@map false
            // 拒绝检查：任一模板拒绝则拦截
            // 但若存在显式（非全局）模板明确设置 enable_sandbox=false，
            // 则全局模板的沙盒不应对此包生效，由显式模板按自身规则决定
            val globalSandboxOverridden = templates.any { t ->
                !t.enableSandbox && (t.applyToApp?.contains("*") != true)
            }
            templates.any { template ->
                // 沙盒开启 → 拒绝所有媒体类型（全局模板的沙盒被显式模板覆盖时跳过）
                if (template.enableSandbox && !(globalSandboxOverridden && template.applyToApp?.contains("*") == true)) {
                    return@any true
                }
                // 有限拒绝：permittedMediaTypes 设置且当前类型不在其中
                (template.permittedMediaTypes != null && template.permittedMediaTypes.isNotEmpty() &&
                        MimeUtils.resolveMediaType(mimeType) !in template.permittedMediaTypes) ||
                        template.filterPath?.any { FileUtils.contains(resolveRulePath(it), data) } == true
            }
        }

    /**
     * 过滤无效的重定向规则，避免一条坏规则破坏所有应用的路径：
     * - source / target 为空
     * - source 解析后是存储根（"/"、"?"）→ 等于重定向整个外置存储
     * - source 与 target 相同 → 空操作
     */
    private fun sanitizeRedirectRules(template: Template): Template {
        val rules = template.redirectRules ?: return template
        val storageRoot = resolveRulePath("/")
        val valid = rules.filter { rule ->
            if (rule.source.isBlank() || rule.target.isBlank()) return@filter false
            val source = resolveRulePath(rule.source)
            val target = resolveRulePath(rule.target)
            if (source.equals(storageRoot, ignoreCase = true)) return@filter false
            !source.equals(target, ignoreCase = true)
        }
        if (valid.size == rules.size) return template
        L.e(
            "Templates",
            "dropped ${rules.size - valid.size} invalid redirect rule(s) in ${template.templateName}",
        )
        return template.copy(redirectRules = valid.ifEmpty { null })
    }

    /**
     * 规则路径规范化：解析为绝对路径并去掉尾部分隔符。
     * 规则里的 "/DCIM/" 与 "/DCIM" 等价，避免拼接时丢分隔符或 contains() 匹配失败。
     */
    private fun resolveRulePath(path: String): String {
        val abs = resolvePath(path)
        return if (abs.length > 1) abs.trimEnd('/') else abs
    }

    /**
     * 按目录边界做前缀替换："/DCIM" 只匹配 "/DCIM" 与 "/DCIM/..."，不会误伤 "/DCIM2"；
     * 匹配不区分大小写，与 [FileUtils.contains] 保持一致。
     */
    private fun remapPath(
        path: String, from: String, to: String, guardIdempotent: Boolean = false
    ): String? {
        if (from.isEmpty()) return null
        // 目标目录嵌套在源目录内时（如 /DCIM → /DCIM/Backup），已经在目标里的路径不再重复改写
        if (guardIdempotent && isUnderOrEqual(to, from) && isUnderOrEqual(path, to)) return null
        if (path.equals(from, ignoreCase = true)) return to
        if (!isUnderOrEqual(path, from)) return null
        return to + path.substring(from.length)
    }

    /** [child] 是否等于 [parent] 或位于 [parent] 目录下（不区分大小写，按目录边界匹配） */
    private fun isUnderOrEqual(child: String, parent: String): Boolean {
        if (parent.isEmpty() || child.length < parent.length) return false
        if (child.equals(parent, ignoreCase = true)) return true
        if (child.length == parent.length) return false
        if (!child.regionMatches(0, parent, 0, parent.length, ignoreCase = true)) return false
        val boundary = child[parent.length]
        return boundary == '/' || boundary == '\\'
    }

    /**
     * 检查 [path] 是否在任一作用于 [packageName] 的模板 readOnlyPaths 中。
     * 仅检查 readOnlyPaths 非空的模板；应用专属模板只对自己的应用生效。
     */
    fun isReadOnlyPath(path: String, packageName: String = ""): Boolean =
        isReadOnlyPath(getApplicableTemplates(packageName), path)

    private fun isReadOnlyPath(templates: List<Template>, path: String): Boolean {
        if (path.isEmpty()) return false
        // 重定向让 source 与 target 指向同一份文件，两个方向都要检查：
        // 只读规则写在 source 上时，落到 target 的文件同样受保护（反之亦然）
        val candidates = arrayOf(path, resolveRedirect(templates, path), reverseRedirect(templates, path))
        return candidates.any { candidate ->
            templates.any { t ->
                t.readOnlyPaths?.any { FileUtils.contains(resolveRulePath(it), candidate) } == true
            }
        }
    }

    /**
     * 解析路径重定向：如果 [path] 匹配任一作用于 [packageName] 的模板 redirectRules 的
     * source，返回替换后的 target 路径；否则返回原路径。
     *
     * 只遍历该应用自己的模板，因此 A 应用的重定向规则不会作用到 B 应用。
     */
    fun resolveRedirect(path: String, packageName: String = ""): String =
        resolveRedirect(getApplicableTemplates(packageName), path)

    private fun resolveRedirect(templates: List<Template>, path: String): String =
        remapByRules(templates, path, guardIdempotent = true) { rule ->
            resolveRulePath(rule.source) to resolveRulePath(rule.target)
        }

    /**
     * 在所有模板的规则里找最匹配（from 最长、最具体）的一条做路径替换。
     * 用「最长前缀优先」而不是「先定义先赢」，避免同一应用的宽规则压住窄规则。
     */
    private fun remapByRules(
        templates: List<Template>,
        path: String,
        guardIdempotent: Boolean,
        direction: (Template.RedirectRule) -> Pair<String, String>,
    ): String {
        if (path.isEmpty()) return path
        var bestFromLength = -1
        var bestResult: String? = null
        for (template in templates) {
            val rules = template.redirectRules ?: continue
            for (rule in rules) {
                val (from, to) = direction(rule)
                val mapped = remapPath(path, from, to, guardIdempotent) ?: continue
                if (from.length > bestFromLength) {
                    bestFromLength = from.length
                    bestResult = mapped
                }
            }
        }
        return bestResult ?: path
    }

    /**
     * 反转重定向：将 [path] 中匹配 target 前缀的部分替换为 source 前缀。
     * 用于查询结果中 _data 列的路径重写，让应用看到的是 source 路径。
     * 同样只使用该应用自己的模板。
     */
    fun reverseRedirect(path: String, packageName: String = ""): String =
        reverseRedirect(getApplicableTemplates(packageName), path)

    private fun reverseRedirect(templates: List<Template>, path: String): String =
        remapByRules(templates, path, guardIdempotent = false) { rule ->
            resolveRulePath(rule.target) to resolveRulePath(rule.source)
        }
}
