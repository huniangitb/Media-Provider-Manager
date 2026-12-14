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
import me.gm.cleaner.plugin.xposed.hooker.QueryFilter
import me.gm.cleaner.plugin.xposed.hooker.QueryHooker
import me.gm.cleaner.plugin.xposed.hooker.SqlSelection
import me.gm.cleaner.plugin.xposed.util.FileUtils
import me.gm.cleaner.plugin.xposed.util.MimeUtils
import java.util.Optional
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
    /**
     * 本进程所在用户；为空表示不按用户裁剪（管理端要能看到并编辑全部用户的段）。
     *
     * 非空时只有「本用户段 + 全用户段（未标注 user_id / -1）」参与规则判定，与 FUSE 的
     * 「精确用户优先、回退 -1」口径一致。
     */
    private val processUserId: Int? = null,
) {
    private val _values = mutableListOf<Template>()
    val values: List<Template>
        get() = _values

    /**
     * 模板的身份键：同一包名在不同用户下各有一段，只按名字去重会互相覆盖。
     *
     * 未标注用户的段（旧发布端不写 user_id）用 `#*`，与显式 user 0 的 `#0` 分开：
     * 前者是全用户段，后者只对主用户生效，合并成同一个键会把两种语义混成一种。
     */
    private fun identityKey(template: Template): String =
        "${template.templateName}#${template.userId ?: ALL_USERS_USER_ID}"

    /**
     * 生效模板 = 远程段为主 + 本地段补充。
     *
     * 远程段是注入器从应用自己的配置目录发布的同一份真值，FUSE 已按它裁决路径；本地段是
     * 管理端额外叠加的规则。同一个键上两者冲突时以远程为准——否则界面里一条旧本地模板
     * 就能把 FUSE 实际生效的配置顶掉，媒体侧看到的规则与物理 I/O 走的那套不一致。
     * 用户维同样在合并时裁剪：远程会把所有用户的段一起送来（发布端只做过滤不做裁剪）。
     */
    private val mergedValues: List<Template> by lazy {
        // 远程段同样要过重定向清洗：来源是外部发布端，一条 source 落在存储根的规则
        // 会把整个外置存储改写到同一个落点上
        val remote = remoteValues.filter { belongsToProcessUser(it) }
            .map { sanitizeRedirectRules(it.copy(source = Template.SOURCE_REMOTE)) }
        val remoteKeys = remote.mapTo(HashSet()) { identityKey(it) }
        remote + _values.filter { identityKey(it) !in remoteKeys }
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
    private val injectionDisabledSegments: List<Pair<String, Int>> by lazy {
        mergedValues.asSequence()
            .filter { it.injectEnable == false }
            .flatMap { template ->
                val owner = template.userId ?: ALL_USERS_USER_ID
                (template.applyToApp ?: emptyList()).asSequence()
                    .filter { it.isNotEmpty() && it != "*" }
                    .map { it to owner }
            }
            .toList()
    }

    /** 全用户段（未标注用户 / user_id=-1）里的 OFF：对所有用户生效 */
    private val injectionDisabledAllUsers: Set<String> by lazy {
        injectionDisabledSegments.filter { it.second == ALL_USERS_USER_ID }.mapTo(HashSet()) { it.first }
    }

    /** 显式用户段里的 OFF：键是「包名#用户号」，只关掉那个用户的应用 */
    private val injectionDisabledUsers: Set<String> by lazy {
        injectionDisabledSegments.filter { it.second != ALL_USERS_USER_ID }
            .mapTo(HashSet()) { "${it.first}#${it.second}" }
    }

    /** 管理端（[processUserId] 为空）没有用户维：任一段 OFF 都算这个应用已被关掉，与旧行为一致 */
    private val injectionDisabledPackages: Set<String> by lazy {
        injectionDisabledSegments.mapTo(HashSet()) { it.first }
    }

    /**
     * 该包名当前进程的用户是否被应用段关掉了注入。
     *
     * 用户维必须参与：工作资料/应用分身里同一个包名各有一段，A 用户写了 OFF 不能把 B 用户的
     * 应用一起关掉（那会让 B 用户的规则整片失效）。没写 user_id 的段按全用户处理。
     */
    private fun isInjectionDisabled(packageName: String): Boolean {
        if (packageName.isEmpty()) return false
        if (packageName in injectionDisabledAllUsers) return true
        val mine = processUserId ?: return packageName in injectionDisabledPackages
        return "$packageName#$mine" in injectionDisabledUsers
    }

    // 按 (操作, 包名) 缓存的过滤结果。
    // 每次媒体查询都要读这张表，命中必须是单次 map 访问：ConcurrentHashMap 无锁读，
    // 不像访问序 LinkedHashMap 那样每次 get 都改链表、还要在外部抢 monitor。
    private val filteredCache = ConcurrentHashMap<String, List<Template>>()

    /**
     * 按模板列表身份缓存的预编译规则快照。
     *
     * getApplicableTemplates / getFilteredTemplates 返回的列表是稳定引用（clearCache 才会换掉），
     * 以 identity + 包名做键可以在一次查询内把变量展开、路径解析、模式正则编译全部前置，
     * 逐行/逐规则只剩已经编译好的匹配器。
     */
    private val snapshotCache = ConcurrentHashMap<IdentityListKey, RuleSnapshot>()

    /**
     * 查询 SQL 下推条件的编译缓存。
     *
     * QueryFilter.build 是纯函数，但每次查询都要重新拼条件串与参数列表；对同一份模板快照
     * 和同一张表，结果固定，直接复用。Optional.empty 表示「不需要过滤」也缓存命中。
     */
    private val queryFilterCache = ConcurrentHashMap<IdentityListKey, Optional<SqlSelection>>()

    /**
     * 规则路径解析缓存。
     *
     * [resolveRulePath] 处在拦截热路径上：每次 insert 的过滤 / 只读 / 重定向检查、批量删除的
     * 每一行、反向重定向的每一行都会调用它，而它每次都要跑一遍正则与字符串拼接。键是配置里的
     * 原始字符串（数量由配置决定，天然有界），值是解析后的绝对路径。
     */
    private val resolvedRulePathCache = ConcurrentHashMap<String, String>()

    /**
     * 管理端没能还原的规则（段内自定义变量等）。
     *
     * 这类规则在框架侧仍然生效，管理端没有取值来源，只能按「不命中」处理——把它们当字面
     * 路径去比同样是永远不命中，但那样看不出规则被丢掉了。收集起来供界面与测试核对。
     */
    internal val unsupportedRules: MutableSet<String> = ConcurrentHashMap.newKeySet()

    companion object {
        /** 未标注用户 / user_id=-1 的段：对所有用户生效（FUSE 的 -1 回退段与旧发布端数据） */
        internal const val ALL_USERS_USER_ID = -1

        /** 框架支持、管理端能还原的变量：`$package` 与 `${package}` */
        private val PACKAGE_VAR_REGEX = Regex("[$](?:[{]package[}]|package)")

        /** 任意变量引用（含段内自定义变量）：展开后仍有它，说明管理端还原不了这条规则 */
        private val VAR_REF_REGEX = Regex("[$][{]?[A-Za-z_][A-Za-z0-9_]*[}]?")

        private const val MAX_CACHE_SIZE = 512

        /** 规则路径解析缓存的条目上限（键是配置里的原始路径，数量由配置决定） */
        private const val MAX_PATH_CACHE_SIZE = 256

        private const val MAX_SNAPSHOT_CACHE_SIZE = 256

        private const val MAX_FILTER_CACHE_SIZE = 256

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
        snapshotCache.clear()
        queryFilterCache.clear()
        RulePattern.clearCache()
    }

    /**
     * 取 (模板列表, 包名) 对应的预编译规则快照。
     *
     * 热路径上的模板列表本身就是稳定引用（[getApplicableTemplates] / [getFilteredTemplates]
     * 缓存到 [clearCache] 为止），所以按 identity 缓存就够：命中是一次 ConcurrentHashMap 读。
     */
    internal fun ruleSnapshot(templates: List<Template>, packageName: String = ""): RuleSnapshot {
        val key = IdentityListKey(templates, packageName)
        snapshotCache[key]?.let { return it }
        val computed = RuleSnapshot(templates, packageName)
        if (snapshotCache.size >= MAX_SNAPSHOT_CACHE_SIZE) snapshotCache.clear()
        snapshotCache[key] = computed
        return computed
    }

    /** 同一模板快照 + 表号下的 SQL 下推条件是纯函数结果，编译一次即可复用。 */
    internal fun getQueryFilter(
        templates: List<Template>, table: Int, packageName: String = "",
    ): SqlSelection? {
        // 键里必须带包名：同一份模板对不同调用应用展开 $package 后是不同的条件
        val key = IdentityListKey(templates, table to packageName)
        queryFilterCache[key]?.let { return it.orElse(null) }
        val computed = QueryFilter.build(templates, table, packageName)
        if (queryFilterCache.size >= MAX_FILTER_CACHE_SIZE) queryFilterCache.clear()
        queryFilterCache[key] = Optional.ofNullable(computed)
        return computed
    }

    /**
     * 模板列表按身份比较，不用 List.equals：同一份内容由不同 generation 构建时也必须分别编译，
     * 而 clearCache 后旧列表仍可能被某次拦截持有到结束，不能让它们共享缓存项。
     */
    private class IdentityListKey(val list: List<Template>, val extra: Any) {
        override fun equals(other: Any?): Boolean =
            other is IdentityListKey && list === other.list && extra == other.extra

        override fun hashCode(): Int = 31 * System.identityHashCode(list) + extra.hashCode()
    }

    /**
     * 一份模板列表 × 调用包名的预编译规则集。
     *
     * 拦截热路径上原先每行、每条规则都要重做的事——展开 $package、把规则解析成绝对路径、
     * 按作用域分组、编译模式正则、拼重定向落点——在这里构造时做一次；之后逐行只剩已经
     * 编译好的匹配器调用。判定口径与 [Templates] 里的即时实现逐条对应，调用方只做委托。
     */
    internal inner class RuleSnapshot internal constructor(
        private val templates: List<Template>,
        private val packageName: String,
    ) {
        /** 作用域层，高 → 低（应用专属 → 全局），空层不保留，与 [scopedGroups] 同序 */
        private val scopes: List<Scope> = run {
            val (appSpecific, global) = templates.partition { it.applyToApp?.contains("*") != true }
            listOf(appSpecific, global).filter { it.isNotEmpty() }.map(::compileScope)
        }

        /** 全局层的沙盒是否被应用层显式关闭（见 [sandboxDisabledByExplicitTemplate]） */
        val sandboxOverridden: Boolean = templates.sandboxDisabledByExplicitTemplate()

        /** 沙盒对这份模板列表是否整体生效（与 [sandboxEffective] 同义，省掉调用方再扫一遍模板） */
        val sandboxActive: Boolean = sandboxEffective(templates)

        /** 有没有只读规则：没有时调用方可以整段跳过逐路径检查 */
        val hasReadOnlyRules: Boolean = templates.any { !it.readOnlyPaths.isNullOrEmpty() }

        /**
         * 反向重定向表（target → source，均已解析），[reverseRedirectMappings] 的同一份结果。
         * 不参与作用域分组：它是给游标逐行改写用的展示映射，与裁决次序无关。
         */
        val reverseMappings: List<PathMapping> = templates.flatMap { template ->
            template.redirectRules.orEmpty().mapNotNull { rule ->
                val source = compileRedirect(resolveRulePath(rule.source, packageName))
                val base = reverseBase(source) ?: return@mapNotNull null
                PathMapping(resolveRulePath(rule.target, packageName), base)
            }
        }

        /** 重定向落点（已解析、去重）：写入走 source、落盘在 target，沙盒要按落点裁决 */
        private val redirectTargets: List<CompiledRule> = templates
            .flatMap { it.redirectRules.orEmpty() }
            .mapTo(LinkedHashSet()) { resolveRulePath(it.target, packageName) }
            .map(::compileRedirect)

        /** 展示用映射：沙盒生效时为空表（口径见 [reverseRedirectMappingsForDisplay]） */
        fun reverseMappingsForDisplay(sandboxed: Boolean): List<PathMapping> =
            if (sandboxed) emptyList() else reverseMappings

        /**
         * [applyTemplates] 的单行版：省掉一次 List 分配。
         *
         * [data] 允许为空：插入方推导不出落点路径时（DATA 缺失且补全失败），放行等于让这条写入
         * 整条绕过规则，所以仍然裁决，只是拿不到路径可匹配。判定口径与带路径时一致：
         * 沙盒照样全拒（落点无从判断，不能因此放行），类型白名单按实际 MIME 判，
         * 只按路径匹配的规则（filterPath）无从验证，仍按「可能拒绝」对待。
         */
        fun shouldIntercept(data: String?, mimeType: String?): Boolean {
            val mediaType = MimeUtils.resolveMediaType(mimeType)
            if (data.isNullOrEmpty()) {
                return scopes.firstNotNullOfOrNull { it.decideWithoutPath(mediaType, sandboxOverridden) }
                    ?: false
            }
            return decide(data, mediaType) ?: false
        }

        /** 与 [Templates.applyTemplates] 同语义：逐行按作用域从高到低裁决，无人表态即放行 */
        fun applyTemplates(dataList: List<String>, mimeTypeList: List<String>): List<Boolean> =
            dataList.zip(mimeTypeList).map { (data, mimeType) ->
                decide(data, MimeUtils.resolveMediaType(mimeType)) ?: false
            }

        private fun decide(data: String, mediaType: Int): Boolean? =
            scopes.firstNotNullOfOrNull { it.decide(data, mediaType, sandboxOverridden) }

        /**
         * 单层作用域对一条数据的裁决；null 表示这一层没有任何规则涉及它，交给更低作用域。
         *
         * 作用域内同样是「放行优先」：同层命中 allowPaths 后，本层其它拒绝规则不再生效。
         */
        private fun Scope.decide(data: String, mediaType: Int, globalSandboxOverridden: Boolean): Boolean? {
            if (allows.anyMatch(data)) return false
            // 沙盒开启 → 拒绝所有媒体类型；全局层的沙盒被应用层显式关闭时跳过
            if (hasSandbox && !(isGlobal && globalSandboxOverridden) && !isRedirectLanding(data)) {
                return true
            }
            val rejected = entries.any { entry ->
                (entry.permittedTypes != null && mediaType !in entry.permittedTypes) ||
                        entry.filters.anyMatch(data)
            }
            return if (rejected) true else null
        }

        /** 一次判定只解析一次落点（旧写法把它放在 any 内，每个 target 都重跑一遍解析） */
        private fun isRedirectLanding(path: String): Boolean {
            val landing = resolveRedirect(path)
            return redirectTargets.any { it.matches(landing) }
        }

        /**
         * 与 [Templates.isReadOnlyPath] 同语义，逐层裁决：
         * 作用域从高到低，**第一个有声明的作用域说了算**；层内 ALLOW 先于 RO
         * （框架的固定次序是 HIDE > ALLOW > RO > REDIRECT）。
         */
        fun isReadOnlyPath(path: String): Boolean {
            if (path.isEmpty()) return false
            // 重定向让 source 与 target 指向同一份文件，两个方向都要检查：
            // 只读规则写在 source 上时，落到 target 的文件同样受保护（反之亦然）
            val candidates = arrayOf(path, resolveRedirect(path), reverseRedirect(path))
            for (scope in scopes) {
                // ALLOW 只按虚拟路径判：框架里 ALLOW 是「不重定向、放行到自身」，
                // 换成重定向落点去套 ALLOW 会凭空造出一条豁免
                if (scope.allows.anyMatch(path)) return false
                if (scope.readOnly.any { rule -> candidates.any { rule.matchesChecked(it) } }) return true
            }
            return false
        }

        /** 与 [Templates.resolveRedirect] 同语义：source → target，带幂等保护 */
        fun resolveRedirect(path: String): String =
            remapByRules(path, guardIdempotent = true, reverse = false)

        /** 与 [Templates.reverseRedirect] 同语义：target → source */
        fun reverseRedirect(path: String): String =
            remapByRules(path, guardIdempotent = false, reverse = true)

        /**
         * 在所有规则里找最匹配的一条做路径替换。
         *
         * 两层次序与框架裁决一致：先按作用域（应用专属 > 全局），**第一个有命中的作用域
         * 说了算**；同层内取 from 最长的一条，避免宽规则压住窄规则——否则全局段的
         * /DCIM/Sub 会盖住应用段的 /DCIM，而框架那边应用段先表态。
         */
        private fun remapByRules(path: String, guardIdempotent: Boolean, reverse: Boolean): String {
            if (path.isEmpty()) return path
            for (scope in scopes) {
                var bestFromLength = -1
                var bestResult: String? = null
                for (mapping in scope.redirects) {
                    val from = if (reverse) mapping.target else mapping.source
                    val to = if (reverse) {
                        reverseBase(mapping.source) ?: continue
                    } else {
                        mapping.target.resolved
                    }
                    val mapped = remapPath(path, from, to, guardIdempotent) ?: continue
                    if (from.resolved.length > bestFromLength) {
                        bestFromLength = from.resolved.length
                        bestResult = mapped
                    }
                }
                if (bestResult != null) return bestResult
            }
            return path
        }

        /**
         * 按目录边界做前缀替换：/DCIM 只匹配 /DCIM 与 /DCIM/...，不会误伤 /DCIM2；
         * 不区分大小写，与 [FileUtils.contains] 一致。
         */
        private fun remapPath(
            path: String,
            from: CompiledRule,
            to: String,
            guardIdempotent: Boolean,
        ): String? {
            val source = from.resolved
            if (source.isEmpty() || from.unsupported) return null
            // 目标目录嵌套在源目录内时（/DCIM → /DCIM/Backup），已经在目标里的路径不再重复改写
            if (guardIdempotent && isUnderOrEqual(to, source) && isUnderOrEqual(path, to)) return null
            val regex = from.regex
            if (regex != null) {
                // 模式源按 fnmatch 整体匹配，再取「首个通配符之前的字面长度」切后缀拼落点，
                // 与框架 check_redir_rule 的切法一致（/Download/*.mp3 命中 /Download/a.mp3 → a.mp3）
                if (!regex.matches(path)) return null
                val literal = from.literalPrefixLength
                val suffix = if (literal >= path.length) "" else path.substring(literal)
                val base = to.trimEnd('/')
                return when {
                    suffix.isEmpty() -> base
                    suffix.startsWith("/") -> base + suffix
                    else -> "$base/$suffix"
                }
            }
            if (path.equals(source, ignoreCase = true)) return to
            if (!isUnderOrEqual(path, source)) return null
            return to + path.substring(source.length)
        }

        /**
         * 反向改写的起点。
         *
         * 模式源本身不是一个目录（例如只匹配 mp3 的 /Download 规则），把它整串当落点的
         * 「来源」会拼出带通配符的假路径；能还原的只有通配符之前的字面部分。
         * 取不到可用的字面目录（通配符在头、或只剩根）时返回 null：这条规则没有可展示的反向映射。
         */
        private fun reverseBase(rule: CompiledRule): String? {
            val base = if (rule.regex == null) {
                rule.resolved
            } else {
                rule.resolved.substring(0, rule.literalPrefixLength.coerceIn(0, rule.resolved.length))
            }
            return base.trimEnd('/').takeIf { it.length > 1 && it.startsWith("/") }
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

        /** 逐条匹配；不支持的规则只在被求值时才记进 [unsupportedRules]，与旧的 matchesRule 时序一致 */
        private fun List<CompiledRule>.anyMatch(path: String): Boolean = any { it.matchesChecked(path) }

        private fun CompiledRule.matchesChecked(path: String): Boolean {
            if (unsupported) {
                unsupportedRules.add(raw)
                return false
            }
            return matches(path)
        }

        /**
         * 编译一条路径规则；空规则在框架侧永不命中，直接丢掉。
         *
         * 展开后仍有变量引用（段内自定义变量）的规则没有任何取值来源，只能显式判为「不支持」
         * 而不是当字面路径去比较——字面比较永远不命中，等于悄悄把规则丢掉。
         */
        private fun compileRule(raw: String): CompiledRule? {
            if (raw.isEmpty()) return null
            val resolved = resolveRulePath(raw, packageName)
            if (isUnsupported(raw)) return CompiledRule(raw, resolved, true, null, -1)
            return compileRedirect(resolved, raw)
        }

        private fun isUnsupported(raw: String): Boolean {
            // containsMatchIn 要扫整个串；规则里真的有变量引用时一定带 '$'，先用廉价检查短路
            if ('$' !in raw) return false
            val expanded = expandRuleVars(raw, packageName)
            return '$' in expanded && VAR_REF_REGEX.containsMatchIn(expanded)
        }

        /**
         * 已经是解析后路径的编译（重定向规则、落点用）。
         *
         * 模式编译不出来时判为「不支持」：这条规则永不命中并记进 [unsupportedRules]。
         * 一条写错的规则不能连坐——编译异常抛到 applyTemplates 之外，同一次调用里其它规则的
         * 保护会一起失效。
         */
        private fun compileRedirect(resolved: String, raw: String = resolved): CompiledRule {
            if (!RulePattern.isPattern(resolved)) {
                return CompiledRule(raw, resolved, unsupported = false, regex = null, literalPrefixLength = -1)
            }
            val regex = RulePattern.toRegexOrNull(resolved)
                ?: return CompiledRule(raw, resolved, unsupported = true, regex = null, literalPrefixLength = -1)
            return CompiledRule(
                raw = raw,
                resolved = resolved,
                unsupported = false,
                regex = regex,
                literalPrefixLength = RulePattern.literalPrefixLength(resolved),
            )
        }

        private fun compileScope(group: List<Template>): Scope {
            val allows = ArrayList<CompiledRule>()
            val entries = ArrayList<ScopeEntry>(group.size)
            val readOnly = ArrayList<CompiledRule>()
            val redirects = ArrayList<RedirectMapping>()
            var hasSandbox = false
            var isGlobal = false
            for (template in group) {
                template.allowPaths?.forEach { raw -> compileRule(raw)?.let(allows::add) }
                // 每个模板保留一条 entry：类型白名单与 filterPath 在旧实现里是同一条 || 表达式，
                // 求值次序（先类型、后 filterPath、命中即止）决定了哪些不支持规则会被记下来
                entries += ScopeEntry(
                    permittedTypes = template.permittedMediaTypes?.takeIf { it.isNotEmpty() },
                    filters = template.filterPath.orEmpty().mapNotNull(::compileRule),
                )
                template.readOnlyPaths?.forEach { raw -> compileRule(raw)?.let(readOnly::add) }
                template.redirectRules?.forEach { rule ->
                    redirects += RedirectMapping(
                        source = compileRedirect(resolveRulePath(rule.source, packageName)),
                        target = compileRedirect(resolveRulePath(rule.target, packageName)),
                    )
                }
                if (template.enableSandbox) hasSandbox = true
                if (template.applyToApp?.contains("*") == true) isGlobal = true
            }
            return Scope(
                allows = allows,
                entries = entries,
                readOnly = readOnly,
                hasSandbox = hasSandbox,
                isGlobal = isGlobal,
                redirects = redirects,
            )
        }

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
            if (isInjectionDisabled(pkg)) {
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
            if (isInjectionDisabled(pkg)) {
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
        val owner = template.userId ?: ALL_USERS_USER_ID
        // 未标注用户（旧发布端不写 user_id）与显式 -1 都是全用户段：FUSE 侧查应用配置也是
        // 「先精确 user_id、再回退 -1」，两者落在同一条上。显式 user 0 只对主用户生效——
        // 把它当成全用户会让工作资料的进程吃到主用户的规则。
        if (owner == ALL_USERS_USER_ID) return true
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
        templates: List<Template>,
        dataList: List<String>,
        mimeTypeList: List<String>,
        packageName: String = "",
    ): List<Boolean> {
        if (templates.isEmpty()) return dataList.map { false }
        return ruleSnapshot(templates, packageName).applyTemplates(dataList, mimeTypeList)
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
     * 规则路径规范化：展开变量、解析为绝对路径并去掉尾部分隔符。
     * 规则里的 "/DCIM/" 与 "/DCIM" 等价，避免拼接时丢分隔符或匹配失败。
     *
     * 带变量的规则不进缓存：同一个规则串在不同调用方下展开结果不同。
     */
    private fun resolveRulePath(raw: String, packageName: String = ""): String {
        val expanded = expandRuleVars(raw, packageName)
        if (expanded != raw) return resolveRulePathUncached(expanded)
        resolvedRulePathCache[raw]?.let { return it }
        val resolved = resolveRulePathUncached(raw)
        if (resolvedRulePathCache.size >= MAX_PATH_CACHE_SIZE) resolvedRulePathCache.clear()
        resolvedRulePathCache[raw] = resolved
        return resolved
    }

    private fun resolveRulePathUncached(path: String): String {
        val abs = resolvePath(path)
        return if (abs.length > 1) abs.trimEnd('/') else abs
    }

    /** `$package` / `${package}` → 调用方包名；包名未知时原样保留，由 [RuleSnapshot] 判为不支持 */
    private fun expandRuleVars(raw: String, packageName: String): String =
        if (packageName.isEmpty() || '$' !in raw) raw else raw.replace(PACKAGE_VAR_REGEX, packageName)

    /**
     * 检查 [path] 是否在任一作用于 [packageName] 的模板 readOnlyPaths 中。
     * 仅检查 readOnlyPaths 非空的模板；应用专属模板只对自己的应用生效。
     */
    fun isReadOnlyPath(path: String, packageName: String = ""): Boolean =
        ruleSnapshot(getApplicableTemplates(packageName), packageName).isReadOnlyPath(path)

    /**
     * 用已经取好的模板快照做只读检查（热路径专用：一次拦截里模板快照与重定向规则只取一次，
     * 不再为每个路径重复查 LRU 缓存）。
     */
    fun isReadOnlyPath(
        applicableTemplates: List<Template>,
        path: String,
        packageName: String = "",
    ): Boolean = ruleSnapshot(applicableTemplates, packageName).isReadOnlyPath(path)

    /**
     * 解析路径重定向：如果 [path] 匹配任一作用于 [packageName] 的模板 redirectRules 的
     * source，返回替换后的 target 路径；否则返回原路径。
     *
     * 只遍历该应用自己的模板，因此 A 应用的重定向规则不会作用到 B 应用。
     */
    fun resolveRedirect(path: String, packageName: String = ""): String =
        ruleSnapshot(getApplicableTemplates(packageName), packageName).resolveRedirect(path)

    /** 用已经取好的模板快照做重定向（热路径专用，避免重复查 LRU 缓存） */
    fun resolveRedirect(
        applicableTemplates: List<Template>,
        path: String,
        packageName: String = "",
    ): String = ruleSnapshot(applicableTemplates, packageName).resolveRedirect(path)

    /**
     * 反转重定向：将 [path] 中匹配 target 前缀的部分替换为 source 前缀。
     * 用于查询结果中 _data 列的路径重写，让应用看到的是 source 路径。
     * 同样只使用该应用自己的模板。
     */
    fun reverseRedirect(path: String, packageName: String = ""): String =
        ruleSnapshot(getApplicableTemplates(packageName), packageName).reverseRedirect(path)

    /**
     * 预先算好该应用的反向重定向规则表（target → source，均已解析成绝对路径）。
     *
     * [me.gm.cleaner.plugin.xposed.util.RedirectCursorWrapper] 每读一行 _data 都要改写，
     * 若每行都重新遍历模板 + 解析路径，大结果集会把成本放大到 O(行数 × 规则数)。
     * 这里一次性算好，逐行只剩一次前缀比较。
     */
    fun reverseRedirectMappings(packageName: String): List<PathMapping> =
        reverseRedirectMappings(getApplicableTemplates(packageName), packageName)

    /** 同上，直接复用已经取好的模板快照（热路径专用） */
    fun reverseRedirectMappings(
        applicableTemplates: List<Template>,
        packageName: String = "",
    ): List<PathMapping> = ruleSnapshot(applicableTemplates, packageName).reverseMappings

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
        packageName: String = "",
    ): List<PathMapping> =
        ruleSnapshot(applicableTemplates, packageName).reverseMappingsForDisplay(sandboxed)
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

// ---------------------------------------------------------------- 规则快照的构件
// 声明在文件级而不是 [Templates.RuleSnapshot] 内部：Kotlin 不允许 inner class 里再嵌套类，
// 而这些构件本身也不需要外部实例。

/** 一条已编译的路径规则 */
private class CompiledRule(
    /** 配置里的原始规则串：只用于把不支持的规则记进 Templates.unsupportedRules */
    val raw: String,
    /** 变量已展开、已解析成绝对路径 */
    val resolved: String,
    /** 规则不可用（展开后仍有无法还原的变量，或模式编译不出来）：永不命中，被求值时记进 unsupportedRules */
    val unsupported: Boolean,
    /** 模式规则编译好的正则；字面规则为 null（按目录前缀比较） */
    val regex: Regex?,
    /** 模式里第一个通配符之前的字面长度，重定向拼落点用；字面规则无用 */
    val literalPrefixLength: Int,
) {
    fun matches(path: String): Boolean = when {
        unsupported -> false
        regex != null -> regex.matches(path)
        else -> FileUtils.contains(resolved, path)
    }
}

/** 一个模板在拒绝判定里的两半：媒体类型白名单 + filterPath（判空后为 null 表示不限制） */
private class ScopeEntry(
    val permittedTypes: List<Int>?,
    val filters: List<CompiledRule>,
)

/** 一条已解析的重定向规则：正向与反向映射共用同一对编译结果 */
private class RedirectMapping(val source: CompiledRule, val target: CompiledRule)

/** 一层作用域内所有模板的编译结果 */
private class Scope(
    val allows: List<CompiledRule>,
    val entries: List<ScopeEntry>,
    val readOnly: List<CompiledRule>,
    val hasSandbox: Boolean,
    val isGlobal: Boolean,
    val redirects: List<RedirectMapping>,
) {
    /**
     * 没有落点路径时的裁决；null 表示这一层没有任何规则涉及这条写入，交给更低作用域。
     *
     * 与带路径的裁决同一套次序，只是少了路径匹配：沙盒仍然全拒（只是全局层的沙盒被应用层
     * 显式关闭时跳过），类型白名单按拿到的 MIME 判——类型对得上的写入不该因为没有路径被拒；
     * filterPath 没有路径可比，只能继续按「可能拒绝」对待。
     */
    fun decideWithoutPath(mediaType: Int, globalSandboxOverridden: Boolean): Boolean? {
        if (hasSandbox && !(isGlobal && globalSandboxOverridden)) return true
        val rejected = entries.any { entry ->
            (entry.permittedTypes != null && mediaType !in entry.permittedTypes) ||
                    entry.filters.isNotEmpty()
        }
        return if (rejected) true else null
    }
}
