package me.gm.cleaner.plugin.model

import me.gm.cleaner.plugin.xposed.hooker.MediaTables
import me.gm.cleaner.plugin.xposed.hooker.QueryFilter
import me.gm.cleaner.plugin.xposed.util.FileUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则快照（[Templates.ruleSnapshot]）的回归测试。
 *
 * 两件事：
 * 1. 语义等价：预编译不能改变作用域优先级、沙盒、allow/RO、重定向与不支持规则的记录；
 * 2. 缓存复用：同一份模板列表 + 同一个包名只编译一次（identity 不变），clearCache 之后重编。
 *
 * 全部走 String 重载与 [Templates.ruleSnapshot]，不加载依赖 libxposed 的 hooker 类。
 */
class RuleSnapshotTest {

    /** 规则里的相对路径解析到外置存储根（单测环境退回 /storage/emulated/0） */
    private val root: String = FileUtils.externalStorageDirPath

    private fun load(json: String) = Templates(json.trimIndent())

    // ------------------------------------------------------------ 缓存复用

    @Test
    fun snapshotIsReusedPerListIdentityAndPackage() {
        val templates = load(SANDBOX)
        val applicable = templates.getApplicableTemplates("com.app.a")

        val first = templates.ruleSnapshot(applicable, "com.app.a")
        assertSame(first, templates.ruleSnapshot(applicable, "com.app.a"))
        // 包名参与变量展开：换包名就是另一份快照
        assertNotSame(first, templates.ruleSnapshot(applicable, "com.app.b"))
        // 内容相同但不是同一个列表对象：必须各自编译，不能共享缓存项
        assertNotSame(first, templates.ruleSnapshot(applicable.toList(), "com.app.a"))
    }

    @Test
    fun clearCacheDropsSnapshotAndPatternCache() {
        val templates = load(SANDBOX)
        val applicable = templates.getApplicableTemplates("com.app.a")
        val before = templates.ruleSnapshot(applicable, "com.app.a")
        val pattern = RulePattern.toRegex("/DCIM/*")

        templates.clearCache()

        assertNotSame(before, templates.ruleSnapshot(applicable, "com.app.a"))
        // RulePattern 的正则缓存也要失效：规则更新后不能继续用旧编译结果
        assertNotSame(pattern, RulePattern.toRegex("/DCIM/*"))
    }

    @Test
    fun queryFilterIsCompiledOnceAndEqualsDirectBuild() {
        val templates = load(SANDBOX)
        val scoped = templates.getFilteredTemplates("query", "com.app.a")

        val first = templates.getQueryFilter(scoped, MediaTables.FILES)
        assertEquals(QueryFilter.build(scoped, MediaTables.FILES), first)
        assertSame(first, templates.getQueryFilter(scoped, MediaTables.FILES))
        // 沙盒开关与 QueryFilter 的口径同源
        assertEquals(
            QueryFilter.isSandboxEffective(scoped),
            templates.ruleSnapshot(scoped, "com.app.a").sandboxActive,
        )
    }

    @Test
    fun emptyQueryFilterIsCached() {
        val templates = load(PLAIN)
        val scoped = templates.getFilteredTemplates("query", "com.app.a")

        assertNull(templates.getQueryFilter(scoped, MediaTables.FILES))
        assertNull(templates.getQueryFilter(scoped, MediaTables.FILES))
    }

    @Test
    fun rebuildAfterClearCacheKeepsResults() {
        val templates = load(SANDBOX)
        val pkg = "com.app.a"
        val data = listOf("$root/DCIM/a.jpg", "$root/Public/a.jpg")
        val mime = listOf("image/jpeg", "image/jpeg")

        val before = templates.applyTemplates(templates.getApplicableTemplates(pkg), data, mime, pkg)
        templates.clearCache()

        assertEquals(
            before,
            templates.applyTemplates(templates.getApplicableTemplates(pkg), data, mime, pkg),
        )
    }

    // ------------------------------------------------------------ 语义等价

    @Test
    fun sandboxAndAllowPathsKeepTheirPriority() {
        val templates = load(SANDBOX)
        val pkg = "com.app.a"
        val applicable = templates.getApplicableTemplates(pkg)
        val snapshot = templates.ruleSnapshot(applicable, pkg)

        assertTrue(snapshot.sandboxActive)
        assertTrue(snapshot.shouldIntercept("$root/DCIM/a.jpg", "image/jpeg"))
        assertFalse(snapshot.shouldIntercept("$root/Public/a.jpg", "image/jpeg"))
        // 单行版与逐行版必须给出同一结果
        assertEquals(
            listOf(true, false),
            templates.applyTemplates(
                applicable,
                listOf("$root/DCIM/a.jpg", "$root/Public/a.jpg"),
                listOf("image/jpeg", "image/jpeg"),
                pkg,
            ),
        )
    }

    @Test
    fun redirectLandingIsNotSwallowedBySandbox() {
        val templates = load(SANDBOX_REDIRECT)
        val pkg = "com.app.a"
        val snapshot = templates.ruleSnapshot(templates.getApplicableTemplates(pkg), pkg)

        // 落点是磁盘上的真实目录：写入不被沙盒拦
        assertFalse(snapshot.shouldIntercept("$root/Private/Cam/a.jpg", "image/jpeg"))
        assertTrue(snapshot.shouldIntercept("$root/DCIM/other.jpg", "image/jpeg"))
        assertEquals("$root/Private/Cam/a.jpg", snapshot.resolveRedirect("$root/DCIM/Cam/a.jpg"))
    }

    @Test
    fun readOnlyKeepsScopePriorityAndAllowWins() {
        val templates = load(RO_SCOPES)
        val path = "$root/DCIM/a.jpg"

        // 应用段写了 ALLOW：本应用可写；别的应用吃全局段的 RO
        assertFalse(templates.isReadOnlyPath(path, "com.app.a"))
        assertTrue(templates.isReadOnlyPath(path, "com.app.b"))
        assertTrue(templates.isReadOnlyPath(path, ""))
    }

    @Test
    fun readOnlyAlsoProtectsTheRedirectLanding() {
        val templates = load(RO_REDIRECT)
        val pkg = "com.app.a"

        // RO 规则写在 source 上：落到 target 的那份文件同样受保护（反之亦然）
        assertTrue(templates.isReadOnlyPath("$root/DCIM/Keep/a.jpg", pkg))
        assertTrue(templates.isReadOnlyPath("$root/Private/Keep/a.jpg", pkg))
    }

    @Test
    fun redirectMappingIsPrecomputedAndReused() {
        val templates = load(RO_REDIRECT)
        val pkg = "com.app.a"
        val applicable = templates.getApplicableTemplates(pkg)

        assertEquals(
            listOf(PathMapping("$root/Private/Keep", "$root/DCIM/Keep")),
            templates.reverseRedirectMappings(applicable, pkg),
        )
        // 展示映射与逐行改写共用同一份预编译表（同一实例）
        assertSame(
            templates.reverseRedirectMappings(applicable, pkg),
            templates.reverseRedirectMappingsForDisplay(applicable, sandboxed = false, pkg),
        )
        assertTrue(templates.reverseRedirectMappingsForDisplay(applicable, sandboxed = true, pkg).isEmpty())
        assertEquals("$root/DCIM/Keep/a.jpg", templates.reverseRedirect("$root/Private/Keep/a.jpg", pkg))
    }

    /**
     * 通配源的反向映射只取通配符之前的字面目录：把整条模式当目录会拼出
     * 一条带通配符的假路径（字面目录上再接通配符和文件名），磁盘上并不存在。
     */
    @Test
    fun wildcardSourceReversesToItsLiteralDirectory() {
        val templates = load(PATTERN_REDIRECT)
        val pkg = "com.app.a"

        assertEquals(
            listOf(PathMapping("$root/Vault", "$root/Download")),
            templates.reverseRedirectMappings(pkg),
        )
        assertEquals("$root/Vault/a.mp3", templates.resolveRedirect("$root/Download/a.mp3", pkg))
        assertEquals("$root/Download/a.mp3", templates.reverseRedirect("$root/Vault/a.mp3", pkg))
    }

    @Test
    fun wildcardSourceAtStorageRootReversesToRoot() {
        val templates = load(ROOT_PATTERN_REDIRECT)

        assertEquals(
            listOf(PathMapping("$root/Vault", "$root")),
            templates.reverseRedirectMappings("com.app.a"),
        )
        assertEquals("$root/Vault/a.mp3", templates.resolveRedirect("$root/a.mp3", "com.app.a"))
        assertEquals("$root/a.mp3", templates.reverseRedirect("$root/Vault/a.mp3", "com.app.a"))
    }

    @Test
    fun nestedRedirectIsIdempotent() {
        val templates = load(NESTED_REDIRECT)
        val pkg = "com.app.a"

        assertEquals("$root/DCIM/A/B/x.jpg", templates.resolveRedirect("$root/DCIM/A/x.jpg", pkg))
        // 已经在落点里的路径不再改写第二次
        assertEquals("$root/DCIM/A/B/x.jpg", templates.resolveRedirect("$root/DCIM/A/B/x.jpg", pkg))
    }

    @Test
    fun unsupportedRuleIsRecordedOnlyWhenEvaluated() {
        val templates = load(UNSUPPORTED)
        val pkg = "com.app.a"
        val applicable = templates.getApplicableTemplates(pkg)

        // 取模板不会记录：规则在被求值时才判为不支持
        assertTrue(templates.unsupportedRules.isEmpty())
        assertFalse(
            templates.applyTemplates(applicable, listOf("$root/DCIM/a.jpg"), listOf("image/jpeg"), pkg).first(),
        )
        assertEquals(setOf(UNSUPPORTED_RULE), templates.unsupportedRules)
    }

    @Test
    fun packageVariableIsResolvedNotUnsupported() {
        val templates = load(PACKAGE_VAR)
        val pkg = "com.app.a"
        val applicable = templates.getApplicableTemplates(pkg)

        assertTrue(
            templates.applyTemplates(
                applicable,
                listOf("$root/com.app.a/Private/a.jpg"),
                listOf("image/jpeg"),
                pkg,
            ).first(),
        )
        assertTrue(templates.unsupportedRules.isEmpty())
    }

    // ------------------------------------------------------------ 路径未知的写入

    @Test
    fun unknownPathIsInterceptedWhenARejectingRuleExists() {
        val sandbox = load(SANDBOX)
        val pkg = "com.app.a"
        val rules = sandbox.ruleSnapshot(sandbox.getFilteredTemplates("insert", pkg), pkg)

        // 沙盒的判定与路径无关：推导不出落点也不能当成放行
        assertTrue(rules.shouldIntercept(null, "image/jpeg"))
        assertTrue(rules.shouldIntercept("", "image/jpeg"))
        // 有路径时行为不变，放行条件仍然优先
        assertFalse(rules.shouldIntercept("$root/Public/a.jpg", "image/jpeg"))
    }

    @Test
    fun unknownPathIsInterceptedByFilterPathOrTypeWhitelist() {
        val filterOnly = load(FILTER_ONLY)
        val pkg = "com.app.a"
        assertTrue(
            filterOnly
                .ruleSnapshot(filterOnly.getFilteredTemplates("insert", pkg), pkg)
                .shouldIntercept(null, "image/jpeg"),
        )

        val types = load(IMAGE_ONLY)
        // 拿不到 MIME 时无从判断类型，按「可能拒绝」拦下
        assertTrue(
            types.ruleSnapshot(types.getFilteredTemplates("insert", pkg), pkg)
                .shouldIntercept(null, null),
        )
        // 拿到了 MIME 就按它判：白名单里有该类型时不能因为缺路径被拒（合法插入不该失败）
        val typeRules = types.ruleSnapshot(types.getFilteredTemplates("insert", pkg), pkg)
        assertFalse(typeRules.shouldIntercept(null, "image/jpeg"))
        assertFalse(typeRules.shouldIntercept("", "image/jpeg"))
        // 类型不在白名单里仍然拒
        assertTrue(typeRules.shouldIntercept(null, "video/mp4"))
    }

    @Test
    fun invalidPatternRuleOnlyDisablesItself() {
        val templates = load(INVALID_PATTERN)
        val pkg = "com.app.a"
        val rules = templates.ruleSnapshot(templates.getFilteredTemplates("insert", pkg), pkg)

        // 非法字符类的规则编译不出来，只判为不支持；同一份模板里另一条规则照常生效
        assertTrue(rules.shouldIntercept("$root/DCIM/a.jpg", "image/jpeg"))
        assertFalse(rules.shouldIntercept("$root/Public/a.jpg", "image/jpeg"))
        assertTrue(templates.unsupportedRules.contains("/Private/[z-a]"))

        // 查询侧同一份规则：不抛异常，坏规则整条丢弃
        val scoped = templates.getFilteredTemplates("query", pkg)
        templates.getQueryFilter(scoped, MediaTables.FILES)
        assertTrue(templates.applyTemplates(scoped, listOf("$root/DCIM/a.jpg"), listOf("image/jpeg"), pkg).first())
    }

    @Test
    fun unknownPathPassesWhenNoRuleCouldRejectIt() {
        val allowOnly = load(ALLOW_ONLY)
        val pkg = "com.app.a"
        val rules = allowOnly.ruleSnapshot(allowOnly.getFilteredTemplates("insert", pkg), pkg)

        assertFalse(rules.shouldIntercept(null, "image/jpeg"))
    }

    private companion object {
        /** 段内自定义变量：管理端没有取值来源，只能判为不支持 */
        const val UNSUPPORTED_RULE = "\$myvar/Private"

        const val SANDBOX = """
            [
              {
                "template_name": "sandbox",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "enable_sandbox": true,
                "allow_paths": ["/Public"]
              }
            ]
        """

        const val PLAIN = """
            [
              {
                "template_name": "plain",
                "hook_operation": ["query"],
                "apply_to_app": ["*"]
              }
            ]
        """

        const val FILTER_ONLY = """
            [
              {
                "template_name": "filter-only",
                "hook_operation": ["insert"],
                "apply_to_app": ["*"],
                "filter_path": ["/Private"]
              }
            ]
        """

        const val IMAGE_ONLY = """
            [
              {
                "template_name": "image-only",
                "hook_operation": ["insert"],
                "apply_to_app": ["*"],
                "permitted_media_types": [1]
              }
            ]
        """

        const val ALLOW_ONLY = """
            [
              {
                "template_name": "allow-only",
                "hook_operation": ["insert"],
                "apply_to_app": ["*"],
                "allow_paths": ["/Public"]
              }
            ]
        """

        const val SANDBOX_REDIRECT = """
            [
              {
                "template_name": "sandbox",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "enable_sandbox": true,
                "redirect_rules": [{"source": "/DCIM/Cam", "target": "/Private/Cam"}]
              }
            ]
        """

        const val RO_SCOPES = """
            [
              {
                "template_name": "global-ro",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "read_only_path": ["/DCIM"]
              },
              {
                "template_name": "app-allow",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["com.app.a"],
                "allow_paths": ["/DCIM"]
              }
            ]
        """

        const val RO_REDIRECT = """
            [
              {
                "template_name": "ro-redirect",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "read_only_path": ["/DCIM/Keep"],
                "redirect_rules": [{"source": "/DCIM/Keep", "target": "/Private/Keep"}]
              }
            ]
        """

        const val PATTERN_REDIRECT = """
            [
              {
                "template_name": "pattern-redirect",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "redirect_rules": [{"source": "/Download/*.mp3", "target": "/Vault"}]
              }
            ]
        """

        const val ROOT_PATTERN_REDIRECT = """
            [
              {
                "template_name": "root-pattern",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "redirect_rules": [{"source": "/*.mp3", "target": "/Vault"}]
              }
            ]
        """

        const val NESTED_REDIRECT = """
            [
              {
                "template_name": "nested",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "redirect_rules": [{"source": "/DCIM/A", "target": "/DCIM/A/B"}]
              }
            ]
        """

        const val INVALID_PATTERN = """
            [
              {
                "template_name": "bad-pattern",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "filter_path": ["/Private/[z-a]"]
              },
              {
                "template_name": "good-pattern",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "filter_path": ["/DCIM"]
              }
            ]
        """

        val UNSUPPORTED =
            "[{\"template_name\":\"custom-var\",\"hook_operation\":[\"query\",\"insert\"]," +
                "\"apply_to_app\":[\"*\"],\"filter_path\":[\"\$myvar/Private\"]}]"

        val PACKAGE_VAR =
            "[{\"template_name\":\"package-var\",\"hook_operation\":[\"query\",\"insert\"]," +
                "\"apply_to_app\":[\"*\"],\"filter_path\":[\"\$package/Private\"]}]"
    }
}
