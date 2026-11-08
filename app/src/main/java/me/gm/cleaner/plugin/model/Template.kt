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
import java.util.concurrent.ConcurrentHashMap

data class Template(
    @field:SerializedName("template_name") val templateName: String,
    @field:SerializedName("hook_operation") val hookOperation: List<String>,
    @field:SerializedName("apply_to_app") val applyToApp: List<String>?,
    @field:SerializedName("permitted_media_types") val permittedMediaTypes: List<Int>?,
    @field:SerializedName("filter_path") val filterPath: List<String>?,
    // 沙盒开关：启用后拒绝该应用的全部媒体查询，仅 allowPaths 例外
    @field:SerializedName("enable_sandbox") val enableSandbox: Boolean = false,
    // injector 应用段的注入使能：false 表示该段写了 OFF，其规则在 injector 侧不生效
    @field:SerializedName("inject_enable") val injectEnable: Boolean? = null,
    // enable_sandbox 是否段内显式写的：false = 继承 [GLOBAL] 的同名开关
    @field:SerializedName("sandbox_explicit") val sandboxExplicit: Boolean? = null,
    // 该段所属用户（工作资料 / 应用分身）：同一包名在不同用户下各有一段
    @field:SerializedName("user_id") val userId: Int? = null,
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

        /** 远程模板的来源标记（见 [Template.source]） */
        const val SOURCE_REMOTE = "remote"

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

class Templates(
    json: String?,
    private val remoteValues: List<Template> = emptyList(),
    /** injector 的 SKIP_SYSTEM_APPS：为 true 时系统应用不吃通配（全局）模板 */
    private val skipSystemApps: Boolean = false,
    /** 包名 → 是否系统应用；为空表示无法判定，此时 [skipSystemApps] 不生效 */
    private val systemAppLookup: ((String) -> Boolean)? = null,
    /** 本进程所在用户；为空表示不按用户裁剪（管理端要能看到并编辑全部用户的段） */
    private val processUserId: Int? = null,
) {
    private val _values = mutableListOf<Template>()
    val values: List<Template>
        get() = _values

    /** 模板的身份键：同一包名在不同用户下各有一段，只按名字去重会互相覆盖 */
    private fun identityKey(template: Template): String =
        "${template.templateName}#${template.userId ?: 0}"

    /** 本地 + 远程（优先级：本地 > 远程，同名同用户去重） */
    private val mergedValues: List<Template> by lazy {
        _values.toMutableList().apply {
            val localKeys = _values.map { identityKey(it) }.toSet()
            for (rt in remoteValues) {
                if (identityKey(rt) !in localKeys) {
                    add(rt.copy(source = Template.SOURCE_REMOTE))
                }
            }
        }
    }

    /** 参与规则判定的模板：injector 应用段写了 OFF（inject_enable=false）时该模板的规则不生效 */
    private val activeValues: List<Template> by lazy {
        mergedValues.filter { it.injectEnable != false }
    }

    /**
     * injector 应用段写了 OFF（inject_enable=false）的包名。
     *
     * 「应用段 OFF」的含义是这个应用不再被任何规则影响，而不是这一条模板不存在：只把模板从列表里
     * 去掉的话，全局模板仍会照常套到该应用上。因此两件事分开做——模板自己退出别人的判定
     * （[activeValues]），该包名拿到的模板列表整体清空（见 [getFilteredTemplates] /
     * [getApplicableTemplates]）。
     */
    private val injectionDisabledPackages: Set<String> by lazy {
        mergedValues.asSequence()
            .filter { it.injectEnable == false }
            .flatMap { (it.applyToApp ?: emptyList()).asSequence() }
            .filter { it.isNotEmpty() && it != "*" }
            .toSet()
    }

    // 按 (操作, 包名) 缓存的过滤结果。
    // 每次媒体查询都要读这张表，命中必须是单次 map 访问：ConcurrentHashMap 无锁读，
    // 不像访问序 LinkedHashMap 那样每次 get 都改链表、还要在外部抢 monitor。
    private val filteredCache = ConcurrentHashMap<String, List<Template>>()

    /**
     * 规则路径解析缓存。
     *
     * [resolveRulePath] 处在拦截热路径上：每次 insert 的过滤 / 只读 / 重定向检查、批量删除的
     * 每一行、反向重定向的每一行都会调用它，而它每次都要跑一遍正则与字符串拼接。键是配置里的
     * 原始字符串（数量由配置决定，天然有界），值是解析后的绝对路径。
     */
    private val resolvedRulePathCache = ConcurrentHashMap<String, String>()

    companion object {
        private const val MAX_CACHE_SIZE = 512

        /** 规则路径解析缓存的条目上限（键是配置里的原始路径，数量由配置决定） */
        private const val MAX_PATH_CACHE_SIZE = 256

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
            // 旧配置兼容：规整历史键名与缺省值，逐条解析；坏条目只跳过该条，
            // 不再用 require() 让整份配置失效（那样一条坏模板会清空所有规则）。
            val parsed = TemplateCompat.parse(json)
            // 同名模板只保留第一条（旧版本可能产生重名，同样不该禁用全部规则）；
            // 键里带上 user_id：应用分身/工作资料的同一包名各有一段，只按名字去重会互相覆盖。
            // 其他用户的段不进本进程的判定表——规则按进程所属用户生效。
            val unique = LinkedHashMap<String, Template>()
            for (template in parsed) {
                if (!belongsToProcessUser(template)) continue
                val key = identityKey(template)
                if (unique.putIfAbsent(key, template) != null) {
                    L.e("Templates", "dropped duplicate template ${key}")
                }
            }
            // 丢弃无效的重定向规则（宁可少一条规则，也不能把整个存储重定向掉）
            _values.addAll(unique.values.map { sanitizeRedirectRules(it) })
        }
    }
    
    /**
     * Clear the cache. Should be called when templates are updated.
     */
    fun clearCache() {
        filteredCache.clear()
        resolvedRulePathCache.clear()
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

    fun getFilteredTemplates(operation: String, packageName: String): List<Template> {
        val pkg = packageName
        return cached("$operation:$pkg") {
            if (pkg in injectionDisabledPackages) {
                // 该应用的注入已被应用段关闭：不吃任何规则，全局模板也不套过来
                emptyList()
            } else {
                // 先过滤：匹配操作类型 + 剔除无规则的空模板
                val filtered = activeValues.filter { template ->
                    template.hookOperation.contains(operation) && !isRuleless(template)
                }
                // 优先级：应用专属 → 传统全局 → 被动全局（与模板创建/合并顺序无关）
                orderByScope(filtered, pkg, hasExplicitTemplate(pkg))
            }
        }
    }

    /**
     * 该应用当前生效的全部模板（不区分 hook_operation），供重定向 / 只读路径使用。
     *
     * 顺序固定为「应用专属/传统全局 → 被动全局」，因此同一应用的规则优先级由模板
     * 类型决定，而不是由模板在列表中的先后顺序决定（修复"先来后到"劫持问题）。
     */
    fun getApplicableTemplates(packageName: String): List<Template> {
        val pkg = packageName
        return cached("$APPLICABLE_CACHE_PREFIX$pkg") {
            if (pkg in injectionDisabledPackages) {
                emptyList()
            } else {
                orderByScope(activeValues, pkg, hasExplicitTemplate(pkg))
            }
        }
    }

    /**
     * 该包名是否被某个应用段点过名：只看「有没有点名」，不看模板里有没有规则。
     *
     * 应用段只写 ON 时模板没有规则，但它仍代表该应用被 injector 注入，被动全局要因此带出来；
     * 写了 OFF 的应用段已在 [activeValues] 里被剔除，不会算进来。
     */
    private fun hasExplicitTemplate(packageName: String): Boolean =
        packageName.isNotEmpty() && activeValues.any { template ->
            template.applyToApp?.contains(packageName) == true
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
        // injector 的 SKIP_SYSTEM_APPS 打开时系统应用根本不会被注入：apply_to_app 含 "*" 的
        // 模板对它没有意义，只有应用段点名的那份仍然有效（应用段是显式意图，不受该开关裁剪）。
        val globalSkipped = skipsGlobalTemplates(packageName)
        val explicit = mutableListOf<Template>()
        val global = mutableListOf<Template>()
        val passive = mutableListOf<Template>()
        for (template in templates) {
            if (!appliesTo(template, packageName, hasExplicit)) continue
            if (packageName.isNotEmpty() && template.applyToApp?.contains(packageName) == true) {
                explicit.add(template)
                continue
            }
            if (globalSkipped) continue
            if (isPassiveGlobal(template)) passive.add(template) else global.add(template)
        }
        return explicit + global + passive
    }

    /** 该包名是否因 SKIP_SYSTEM_APPS 而需要丢掉通配模板（无法判定是否为系统应用时不丢） */
    private fun skipsGlobalTemplates(packageName: String): Boolean {
        if (!skipSystemApps || packageName.isEmpty()) return false
        return systemAppLookup?.invoke(packageName) == true
    }

    /**
     * 该段是否属于本进程所在用户。
     *
     * [processUserId] 为空（管理端界面）时一律保留，用户要能看到并编辑其他用户的段；
     * 段内没写 user_id 或写 0 时按主用户处理——旧版 injector 只发 user 0 的段。
     */
    private fun belongsToProcessUser(template: Template): Boolean {
        val owner = template.userId ?: return true
        if (owner == 0) return true
        val mine = processUserId ?: return true
        return owner == mine
    }

    /**
     * 无任何规则的模板不参与过滤，避免影响规则生效或产生无意义缓存条目。
     *
     * 显式声明「沙盒关闭」的应用段例外：它没有规则，但它是全局沙盒对该应用失效的唯一凭证，
     * 丢掉它等于让 [GLOBAL] 的沙盒重新压回来。
     */
    private fun isRuleless(template: Template): Boolean =
        template.permittedMediaTypes.isNullOrEmpty() &&
                template.filterPath.isNullOrEmpty() &&
                template.readOnlyPaths.isNullOrEmpty() &&
                template.redirectRules.isNullOrEmpty() &&
                template.allowPaths.isNullOrEmpty() &&
                !template.enableSandbox &&
                template.sandboxExplicit != true

    /**
     * 模板缓存查询：命中即一次 CHM 读；未命中时重复计算是安全的（纯函数）。
     * 满了就整体丢弃，代价是每包多一次过滤，换掉每次查询都要走的淘汰簿记。
     * 不用 computeIfAbsent：它会在过滤（整表扫描）期间持桶锁，热路径上更糟。
     */
    private fun cached(key: String, compute: () -> List<Template>): List<Template> {
        filteredCache[key]?.let { return it }
        val computed = compute()
        if (filteredCache.size >= MAX_CACHE_SIZE) filteredCache.clear()
        filteredCache[key] = computed
        return computed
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
    ): List<Boolean> {
        if (templates.isEmpty()) return dataList.map { false }
        val scopes = templates.scopedGroups()
        val globalSandboxOverridden = templates.sandboxDisabledByExplicitTemplate()
        // 重定向先定落点再判沙盒：写入走的是 source 路径，落盘在 target，沙盒要按落点裁决
        val redirectTargets = redirectTargetPrefixes(templates)
        val isRedirectLanding: (String) -> Boolean = { path ->
            redirectTargets.any {
                FileUtils.contains(it, resolveRedirectInternal(templates, path))
            }
        }
        return dataList.zip(mimeTypeList).map { (data, mimeType) ->
            val mediaType = MimeUtils.resolveMediaType(mimeType)
            // 作用域优先：由高到低，第一个对这条数据表态的作用域决定结果
            scopes.firstNotNullOfOrNull { scope ->
                scope.decide(data, mediaType, globalSandboxOverridden, isRedirectLanding)
            } ?: false
        }
    }

    /**
     * 单个作用域对一条数据的裁决；返回 null 表示这一层没有任何规则涉及它，交给更低作用域。
     *
     * 作用域内同样是「放行优先」：同层命中 allowPaths 后，本层其它拒绝规则不再生效。
     */
    private fun List<Template>.decide(
        data: String,
        mediaType: Int,
        globalSandboxOverridden: Boolean,
        isRedirectLanding: (String) -> Boolean,
    ): Boolean? {
        if (any { template ->
                template.allowPaths?.any { FileUtils.contains(resolveRulePath(it), data) } == true
            }) {
            return false
        }
        // 沙盒开启 → 拒绝所有媒体类型；全局层的沙盒被应用层显式关闭时跳过
        val globalScope = any { it.applyToApp?.contains("*") == true }
        if (any { it.enableSandbox } && !(globalScope && globalSandboxOverridden) &&
            !isRedirectLanding(data)
        ) {
            return true
        }
        val rejected = any { template ->
            (template.permittedMediaTypes != null && template.permittedMediaTypes.isNotEmpty() &&
                    mediaType !in template.permittedMediaTypes) ||
                    template.filterPath?.any { FileUtils.contains(resolveRulePath(it), data) } == true
        }
        return if (rejected) true else null
    }

    /** 所有重定向规则的落点前缀（已解析成绝对路径） */
    private fun redirectTargetPrefixes(templates: List<Template>): List<String> =
        templates.flatMap { it.redirectRules.orEmpty() }
            .map { resolveRulePath(it.target) }
            .distinct()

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
        resolvedRulePathCache[path]?.let { return it }
        val resolved = resolveRulePathUncached(path)
        if (resolvedRulePathCache.size >= MAX_PATH_CACHE_SIZE) resolvedRulePathCache.clear()
        resolvedRulePathCache[path] = resolved
        return resolved
    }

    private fun resolveRulePathUncached(path: String): String {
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

    /**
     * 用已经取好的模板快照做只读检查（热路径专用：一次拦截里模板快照与重定向规则只取一次，
     * 不再为每个路径重复查 LRU 缓存）。
     */
    fun isReadOnlyPath(applicableTemplates: List<Template>, path: String): Boolean =
        isReadOnlyPathInternal(applicableTemplates, path)

    private fun isReadOnlyPathInternal(templates: List<Template>, path: String): Boolean {
        if (path.isEmpty()) return false
        // 重定向让 source 与 target 指向同一份文件，两个方向都要检查：
        // 只读规则写在 source 上时，落到 target 的文件同样受保护（反之亦然）
        val candidates = arrayOf(path, resolveRedirectInternal(templates, path), reverseRedirect(templates, path))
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

    /** 用已经取好的模板快照做重定向（热路径专用，避免重复查 LRU 缓存） */
    fun resolveRedirect(applicableTemplates: List<Template>, path: String): String =
        resolveRedirectInternal(applicableTemplates, path)

    private fun resolveRedirectInternal(templates: List<Template>, path: String): String =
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

    /**
     * 预先算好该应用的反向重定向规则表（target → source，均已解析成绝对路径）。
     *
     * [me.gm.cleaner.plugin.xposed.util.RedirectCursorWrapper] 每读一行 _data 都要改写，
     * 若每行都重新遍历模板 + 解析路径，大结果集会把成本放大到 O(行数 × 规则数)。
     * 这里一次性算好，逐行只剩一次前缀比较。
     */
    fun reverseRedirectMappings(packageName: String): List<PathMapping> =
        reverseRedirectMappings(getApplicableTemplates(packageName))

    /** 同上，直接复用已经取好的模板快照（热路径专用） */
    fun reverseRedirectMappings(applicableTemplates: List<Template>): List<PathMapping> =
        applicableTemplates.flatMap { template ->
            template.redirectRules.orEmpty().map { rule ->
                PathMapping(resolveRulePath(rule.target), resolveRulePath(rule.source))
            }
        }

    /**
     * 查询结果里 _data 的展示映射。
     *
     * 沙盒生效时返回空表：沙盒放行的行都是重定向落点上的真实文件，target 是磁盘上真实存在的
     * 目录，而 source 只是 MediaProvider 侧的虚拟路径（写入与扫描时由 hook 翻译成 target）。
     * 应用进程按 _data 自己 stat / open 时只看得到真实文件系统，改写成 source 必然得到一条
     * 不存在的路径，列表里的行反而用不了。
     * 非沙盒时保持反向改写，让应用看到与它写入时一致的逻辑路径。
     */
    fun reverseRedirectMappingsForDisplay(
        applicableTemplates: List<Template>,
        sandboxed: Boolean,
    ): List<PathMapping> =
        if (sandboxed) emptyList() else reverseRedirectMappings(applicableTemplates)
}

/**
 * 该模板是否声明了「沙盒关闭」（应用段，非全局模板）。
 *
 * injector 应用段的 enable_sandbox 是段内自己的取值：段内没写 SANDBOX 时它同样是 false，
 * 只是继承 [GLOBAL] 之前的占位。所以远程模板必须看 sandbox_explicit——只有段内真的写了
 * OFF（explicit=true）才算声明；把继承段的 false 当成关闭会抹掉 [GLOBAL] SANDBOX 的继承。
 * 本地模板没有这个位，用户从模板页建出来就是显式意图，按关闭处理。
 */
internal fun Template.sandboxExplicitlyOff(): Boolean =
    !enableSandbox &&
            applyToApp?.contains("*") != true &&
            (sandboxExplicit == true || source != Template.SOURCE_REMOTE)

/** 全局模板（apply_to_app 含 "*"）的沙盒是否被应用模板显式关闭。 */
internal fun List<Template>.sandboxDisabledByExplicitTemplate(): Boolean =
    any { it.sandboxExplicitlyOff() }

/**
 * 沙盒是否对这份模板列表整体生效。
 *
 * 与 [Templates.applyTemplates] 的判定同源：全局模板的沙盒被应用模板显式关闭时对它不生效，
 * 应用模板自己开启的沙盒始终生效。
 */
internal fun sandboxEffective(templates: List<Template>): Boolean {
    val overridden = templates.sandboxDisabledByExplicitTemplate()
    return templates.any { template ->
        template.enableSandbox && !(overridden && template.applyToApp?.contains("*") == true)
    }
}

/**
 * 按作用域优先级分组：应用专属模板（applyToApp 不含通配 "*"）在前，传统 / 被动全局模板在后。
 *
 * 规则裁决按作用域从高到低进行，同一层内「任一模板发言」即视为这一层发了话：
 * 高作用域的 ALLOW 不豁免低作用域声明的拒绝，低作用域的 ALLOW 也不豁免高作用域声明的拒绝。
 */
internal fun List<Template>.scopedGroups(): List<List<Template>> {
    val (appSpecific, global) = partition { it.applyToApp?.contains("*") != true }
    return listOf(appSpecific, global).filter { it.isNotEmpty() }
}
