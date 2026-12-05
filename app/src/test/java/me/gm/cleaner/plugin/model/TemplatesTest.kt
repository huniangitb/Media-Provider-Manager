package me.gm.cleaner.plugin.model

import me.gm.cleaner.plugin.xposed.util.FileUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模板作用域 + 重定向规则的回归测试。
 *
 * 覆盖最近修复的语义：
 * 1. 应用专属模板只对自己生效（修复重定向 / 只读规则的跨应用污染）；
 * 2. apply_to_app 为空 / null 一律不生效（fail-closed）；
 * 3. 传统全局（* + global_inject=true）对所有应用生效，被动全局（global_inject=false）
 *    只对「自身有显式模板」的应用生效；
 * 4. 重定向按目录边界匹配、最长前缀优先、嵌套幂等，且只使用调用方自己的模板；
 * 5. 危险重定向规则（source 为 "/"、"?" 或 source == target）在解析时被丢弃。
 *
 * 全部走 String 重载（getFilteredTemplates(operation, pkg) / getApplicableTemplates(pkg)），
 * 避免加载依赖 libxposed 的 hooker 类。
 */
class TemplatesTest {

    /** 规则里的相对路径会被解析到外置存储根（单测环境退回默认根 /storage/emulated/0） */
    private val root: String = FileUtils.externalStorageDirPath

    private fun load(json: String) = Templates(json.trimIndent())

    private val scopedRedirects = """
        [
          {
            "template_name": "a-scope",
            "hook_operation": ["query", "insert"],
            "apply_to_app": ["com.app.a"],
            "redirect_rules": [
              {"source": "/DCIM", "target": "/Private"},
              {"source": "/Movies", "target": "/Hidden"}
            ]
          },
          {
            "template_name": "b-scope",
            "hook_operation": ["query"],
            "apply_to_app": ["com.app.b"],
            "redirect_rules": [{"source": "/DCIM", "target": "/PrivateB"}]
          }
        ]
    """

    // ---------------------------------------------------------------- 作用域

    @Test
    fun explicitTemplateOnlyAppliesToItsOwnPackage() {
        val templates = load(
            """
            [
              {"template_name": "photos", "hook_operation": ["query"],
               "apply_to_app": ["com.app.a"], "permitted_media_types": [1]},
              {"template_name": "saves", "hook_operation": ["insert"],
               "apply_to_app": ["com.app.a"], "permitted_media_types": [1]}
            ]
            """
        )
        assertEquals(
            listOf("photos"),
            templates.getFilteredTemplates("query", "com.app.a").map { it.templateName },
        )
        assertEquals(
            listOf("saves"),
            templates.getFilteredTemplates("insert", "com.app.a").map { it.templateName },
        )
        assertTrue(templates.getFilteredTemplates("query", "com.app.b").isEmpty())
        assertEquals(
            listOf("photos", "saves"),
            templates.getApplicableTemplates("com.app.a").map { it.templateName },
        )
        assertTrue(templates.getApplicableTemplates("com.app.b").isEmpty())
    }

    @Test
    fun traditionalGlobalTemplateAppliesToEveryPackage() {
        val templates = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true, "permitted_media_types": [1]}
            ]
            """
        )
        for (pkg in listOf("com.app.a", "com.app.b", "")) {
            assertEquals(
                "传统全局模板应对包名 '$pkg' 生效",
                listOf("global"),
                templates.getFilteredTemplates("query", pkg).map { it.templateName },
            )
        }
        assertEquals(
            listOf("global"),
            templates.getApplicableTemplates("com.app.a").map { it.templateName },
        )
        assertEquals(listOf("global"), templates.getApplicableTemplates("").map { it.templateName })
    }

    @Test
    fun passiveGlobalTemplateRequiresAnExplicitTemplateForThePackage() {
        val templates = load(
            """
            [
              {"template_name": "passive", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": false, "permitted_media_types": [1]},
              {"template_name": "own", "hook_operation": ["query"],
               "apply_to_app": ["com.with.own"], "permitted_media_types": [1]}
            ]
            """
        )
        // 自身有显式模板的应用：显式模板在前，被动全局在后
        assertEquals(
            listOf("own", "passive"),
            templates.getFilteredTemplates("query", "com.with.own").map { it.templateName },
        )
        assertEquals(
            listOf("own", "passive"),
            templates.getApplicableTemplates("com.with.own").map { it.templateName },
        )
        // 没有任何显式模板的应用：被动全局不生效
        assertTrue(templates.getFilteredTemplates("query", "com.other").isEmpty())
        assertTrue(templates.getApplicableTemplates("com.other").isEmpty())
    }

    @Test
    fun unboundTemplatesNeverApply() {
        val templates = load(
            """
            [
              {"template_name": "no-apps", "hook_operation": ["query"],
               "apply_to_app": [], "permitted_media_types": [1]},
              {"template_name": "null-apps", "hook_operation": ["query"],
               "permitted_media_types": [1]}
            ]
            """
        )
        for (pkg in listOf("com.app.a", "")) {
            assertTrue(
                "apply_to_app 为空的模板不应作用于 '$pkg'",
                templates.getFilteredTemplates("query", pkg).isEmpty(),
            )
            assertTrue(
                "apply_to_app 为空的模板不应作用于 '$pkg'",
                templates.getApplicableTemplates(pkg).isEmpty(),
            )
        }
        // 也不能通过 redirect / read_only 影响任何应用
        assertEquals("$root/DCIM/a.jpg", templates.resolveRedirect("$root/DCIM/a.jpg", "com.app.a"))
        assertFalse(templates.isReadOnlyPath("$root/DCIM/a.jpg", "com.app.a"))
    }

    @Test
    fun emptyPackageNameOnlyReceivesTraditionalGlobalTemplates() {
        val templates = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true, "permitted_media_types": [1]},
              {"template_name": "passive", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": false, "permitted_media_types": [1]},
              {"template_name": "explicit", "hook_operation": ["query"],
               "apply_to_app": ["com.app.a"], "permitted_media_types": [1]}
            ]
            """
        )
        assertEquals(
            listOf("global"),
            templates.getFilteredTemplates("query", "").map { it.templateName },
        )
        assertEquals(listOf("global"), templates.getApplicableTemplates("").map { it.templateName })
    }

    @Test
    fun explicitTemplatesOutrankGlobalOnesRegardlessOfDeclarationOrder() {
        val templates = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true, "permitted_media_types": [1]},
              {"template_name": "explicit", "hook_operation": ["query"],
               "apply_to_app": ["com.app.a"], "permitted_media_types": [1]}
            ]
            """
        )
        assertEquals(
            listOf("explicit", "global"),
            templates.getFilteredTemplates("query", "com.app.a").map { it.templateName },
        )
        assertEquals(
            listOf("explicit", "global"),
            templates.getApplicableTemplates("com.app.a").map { it.templateName },
        )
        assertEquals(
            listOf("global"),
            templates.getFilteredTemplates("query", "com.app.b").map { it.templateName },
        )
    }

    @Test
    fun rulelessTemplatesAreNotReturnedByOperationFilter() {
        val templates = load(
            """
            [
              {"template_name": "empty", "hook_operation": ["query"], "apply_to_app": ["com.app.a"]}
            ]
            """
        )
        assertTrue(templates.getFilteredTemplates("query", "com.app.a").isEmpty())
    }

    @Test
    fun cacheIsScopedPerPackageAndOperation() {
        val templates = load(
            """
            [
              {"template_name": "photos", "hook_operation": ["query"],
               "apply_to_app": ["com.app.a"], "permitted_media_types": [1]}
            ]
            """
        )
        assertEquals(
            listOf("photos"),
            templates.getFilteredTemplates("query", "com.app.a").map { it.templateName },
        )
        // 同一实例、不同包名 / 操作不能命中彼此的缓存
        assertTrue(templates.getFilteredTemplates("query", "com.app.b").isEmpty())
        assertTrue(templates.getFilteredTemplates("insert", "com.app.a").isEmpty())
        assertTrue(templates.getApplicableTemplates("com.app.b").isEmpty())
        templates.clearCache()
        assertEquals(
            listOf("photos"),
            templates.getFilteredTemplates("query", "com.app.a").map { it.templateName },
        )
        assertTrue(templates.getFilteredTemplates("query", "com.app.b").isEmpty())
    }

    // ---------------------------------------------------------------- 重定向

    @Test
    fun redirectRulesAreScopedToTheCallingPackage() {
        val templates = load(scopedRedirects)
        assertEquals(
            "$root/Private/photo.jpg",
            templates.resolveRedirect("$root/DCIM/photo.jpg", "com.app.a"),
        )
        assertEquals(
            "$root/PrivateB/photo.jpg",
            templates.resolveRedirect("$root/DCIM/photo.jpg", "com.app.b"),
        )
        // 没有模板的应用 / 无法确定调用方：规则不生效
        assertEquals(
            "$root/DCIM/photo.jpg",
            templates.resolveRedirect("$root/DCIM/photo.jpg", "com.app.c"),
        )
        assertEquals("$root/DCIM/photo.jpg", templates.resolveRedirect("$root/DCIM/photo.jpg"))
        // A 的 /Movies 规则不能作用到 B
        assertEquals(
            "$root/Movies/a.mp4",
            templates.resolveRedirect("$root/Movies/a.mp4", "com.app.b"),
        )
        // 反向重定向同样按应用隔离
        assertEquals(
            "$root/DCIM/photo.jpg",
            templates.reverseRedirect("$root/Private/photo.jpg", "com.app.a"),
        )
        assertEquals(
            "$root/Private/photo.jpg",
            templates.reverseRedirect("$root/Private/photo.jpg", "com.app.b"),
        )
        assertEquals(
            "$root/DCIM/photo.jpg",
            templates.reverseRedirect("$root/PrivateB/photo.jpg", "com.app.b"),
        )
    }

    @Test
    fun redirectOnlyMatchesWholeDirectorySegments() {
        val templates = load(scopedRedirects)
        // /DCIM 不能误伤 /DCIM2
        assertEquals(
            "$root/DCIM2/photo.jpg",
            templates.resolveRedirect("$root/DCIM2/photo.jpg", "com.app.a"),
        )
        assertEquals("$root/Private", templates.resolveRedirect("$root/DCIM", "com.app.a"))
        // 大小写不敏感，与 FileUtils.contains 保持一致
        assertEquals(
            "$root/Private/photo.jpg",
            templates.resolveRedirect("$root/dcim/photo.jpg", "com.app.a"),
        )
        // 反向匹配同样要求目录边界
        assertEquals(
            "$root/PrivateB/photo.jpg",
            templates.reverseRedirect("$root/PrivateB/photo.jpg", "com.app.a"),
        )
    }

    @Test
    fun redirectRuleTrailingSlashesAreNormalized() {
        val templates = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true,
               "redirect_rules": [{"source": "/DCIM/", "target": "/Private/"}]}
            ]
            """
        )
        assertEquals("$root/Private/photo.jpg", templates.resolveRedirect("$root/DCIM/photo.jpg"))
        assertEquals("$root/Private", templates.resolveRedirect("$root/DCIM"))
        assertEquals("$root/DCIM/photo.jpg", templates.reverseRedirect("$root/Private/photo.jpg"))
    }

    @Test
    fun longestPrefixRuleWinsRegardlessOfDeclarationOrder() {
        val broadFirst = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true,
               "redirect_rules": [
                 {"source": "/DCIM", "target": "/Backup"},
                 {"source": "/DCIM/Private", "target": "/Secret"}
               ]}
            ]
            """
        )
        val narrowFirst = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true,
               "redirect_rules": [
                 {"source": "/DCIM/Private", "target": "/Secret"},
                 {"source": "/DCIM", "target": "/Backup"}
               ]}
            ]
            """
        )
        for (templates in listOf(broadFirst, narrowFirst)) {
            assertEquals(
                "$root/Secret/x.jpg",
                templates.resolveRedirect("$root/DCIM/Private/x.jpg"),
            )
            assertEquals("$root/Backup/x.jpg", templates.resolveRedirect("$root/DCIM/x.jpg"))
        }
    }

    @Test
    fun nestedRedirectIsIdempotent() {
        val templates = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true,
               "redirect_rules": [{"source": "/DCIM", "target": "/DCIM/Backup"}]}
            ]
            """
        )
        assertEquals("$root/DCIM/Backup/a.jpg", templates.resolveRedirect("$root/DCIM/a.jpg"))
        // 已经落在 target 里的路径不能被再次改写
        assertEquals(
            "$root/DCIM/Backup/a.jpg",
            templates.resolveRedirect("$root/DCIM/Backup/a.jpg"),
        )
        assertEquals("$root/DCIM/Backup", templates.resolveRedirect("$root/DCIM/Backup"))
    }

    @Test
    fun sanitizeDropsRedirectRulesThatWouldEscapeTheStorageRoot() {
        val templates = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true,
               "redirect_rules": [
                 {"source": "/", "target": "/Hidden"},
                 {"source": "?", "target": "/Hidden2"},
                 {"source": "/DCIM", "target": "/DCIM"},
                 {"source": "", "target": "/Hidden3"},
                 {"source": "/Movies", "target": "/Hidden"}
               ]}
            ]
            """
        )
        val rules = templates.values.single().redirectRules
        assertEquals(listOf("/Movies"), rules?.map { it.source })
        // 整盘重定向已被丢弃：存储根下的路径不会被搬走
        assertEquals("$root/Anything/x", templates.resolveRedirect("$root/Anything/x"))
        assertEquals("$root/DCIM/a.jpg", templates.resolveRedirect("$root/DCIM/a.jpg"))
        // 唯一合法的规则仍然生效
        assertEquals("$root/Hidden/a.mp4", templates.resolveRedirect("$root/Movies/a.mp4"))
    }

    @Test
    fun sanitizeClearsRedirectRulesWhenEveryRuleIsInvalid() {
        val templates = load(
            """
            [
              {"template_name": "global", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true,
               "redirect_rules": [{"source": "/", "target": "/Hidden"}]}
            ]
            """
        )
        assertNull(templates.values.single().redirectRules)
    }

    // ---------------------------------------------------------- 只读路径

    @Test
    fun readOnlyPathsProtectBothRedirectDirections() {
        val templates = load(
            """
            [
              {"template_name": "guard", "hook_operation": ["query"],
               "apply_to_app": ["com.app.a"],
               "read_only_path": ["/DCIM"],
               "redirect_rules": [{"source": "/DCIM", "target": "/Hidden"}]}
            ]
            """
        )
        assertTrue(templates.isReadOnlyPath("$root/DCIM/x.jpg", "com.app.a"))
        // 重定向后的 target 路径同样受保护
        assertTrue(templates.isReadOnlyPath("$root/Hidden/x.jpg", "com.app.a"))
        assertFalse(templates.isReadOnlyPath("$root/Hidden/x.jpg", "com.app.b"))
        assertFalse(templates.isReadOnlyPath("$root/Pictures/x.jpg", "com.app.a"))
        // 目录边界：/DCIM 不覆盖 /DCIM2
        assertFalse(templates.isReadOnlyPath("$root/DCIM2/x.jpg", "com.app.a"))
        assertFalse(templates.isReadOnlyPath("", "com.app.a"))
    }

    @Test
    fun globalReadOnlyPathsApplyToEveryPackage() {
        val templates = load(
            """
            [
              {"template_name": "global-guard", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": true,
               "read_only_path": ["/Android/data"]}
            ]
            """
        )
        assertTrue(
            templates.isReadOnlyPath("$root/Android/data/com.foo/files/a.txt", "com.app.z"),
        )
        assertTrue(templates.isReadOnlyPath("$root/Android/data/com.foo/files/a.txt"))
        assertFalse(templates.isReadOnlyPath("$root/DCIM/a.txt", "com.app.z"))
    }

    // ------------------------------------------------ 远程配置：沙盒继承与注入开关

    @Test
    fun remoteAppTemplateWithoutSandboxInheritsGlobalSandbox() {
        // injector 广播的应用模板 enable_sandbox 是原始开关：应用段没写 SANDBOX 时同样是 false，
        // 不能当显式关闭处理，[GLOBAL] 的沙盒要继承下来（展示与过滤共用这份判定）
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate("GLOBAL", listOf("*"), sandbox = true),
                remoteTemplate("com.app.a", listOf("com.app.a")),
            ),
        )
        val applicable = templates.getApplicableTemplates("com.app.a")
        assertEquals(listOf("com.app.a", "GLOBAL"), applicable.map { it.templateName })
        // 只写 ON 的应用段模板没有规则，但它是「该应用被注入」的证据，被动全局因此生效
        assertEquals(
            listOf("GLOBAL"),
            templates.getFilteredTemplates("query", "com.app.a").map { it.templateName },
        )
        assertTrue(sandboxEffective(applicable))
        assertEquals(
            listOf(true),
            templates.applyTemplates(applicable, listOf("$root/DCIM/a.jpg"), listOf("image/jpeg")),
        )
    }

    @Test
    fun localTemplateSandboxOffStillOverridesGlobalSandbox() {
        // 本地模板是我方配置，enable_sandbox=false 就是显式关闭，仍是否决全局沙盒的凭证
        val templates = load(
            """
            [
              {"template_name": "GLOBAL", "hook_operation": ["query"],
               "apply_to_app": ["*"], "global_inject": false, "enable_sandbox": true},
              {"template_name": "com.app.a", "hook_operation": ["query"],
               "apply_to_app": ["com.app.a"], "permitted_media_types": [1]}
            ]
            """
        )
        val applicable = templates.getApplicableTemplates("com.app.a")
        assertFalse(sandboxEffective(applicable))
        assertEquals(
            listOf(false),
            templates.applyTemplates(applicable, listOf("$root/DCIM/a.jpg"), listOf("image/jpeg")),
        )
    }

    @Test
    fun remoteAppSegmentWithExplicitSandboxOffOverridesGlobalSandbox() {
        // [GLOBAL] SANDBOX ON + [APP] SANDBOX OFF：应用段显式写了 OFF，全局沙盒对它就不再生效。
        // 应用段的 enable_sandbox 为 false 且 sandbox_explicit 为 true —— 与「没写 SANDBOX 的继承段」
        // （同样 false，但 explicit 为 false）必须区分开
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate("GLOBAL", listOf("*"), sandbox = true, sandboxExplicit = true),
                remoteTemplate(
                    "com.app.a", listOf("com.app.a"), sandbox = false, sandboxExplicit = true,
                ),
            ),
        )
        val applicable = templates.getApplicableTemplates("com.app.a")
        assertEquals(listOf("com.app.a", "GLOBAL"), applicable.map { it.templateName })
        assertFalse(sandboxEffective(applicable))
        assertEquals(
            listOf(false),
            templates.applyTemplates(applicable, listOf("$root/DCIM/a.jpg"), listOf("image/jpeg")),
        )
        // 只声明沙盒 OFF 的应用段不算「无规则模板」：它得留在过滤结果里，否则全局沙盒照旧压下来
        assertEquals(
            listOf("com.app.a", "GLOBAL"),
            templates.getFilteredTemplates("query", "com.app.a").map { it.templateName },
        )
        // 对照组：没写 SANDBOX 的应用段（explicit=false）照旧继承全局沙盒
        val inheriting = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate("GLOBAL", listOf("*"), sandbox = true, sandboxExplicit = true),
                remoteTemplate(
                    "com.app.b", listOf("com.app.b"), sandbox = false, sandboxExplicit = false,
                ),
            ),
        )
        assertTrue(sandboxEffective(inheriting.getApplicableTemplates("com.app.b")))
    }

    @Test
    fun remoteAppSegmentWithExplicitSandboxOnKeepsSandbox() {
        // 全局关、应用段显式开：应用自己开着沙盒，不受全局开关影响
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate("GLOBAL", listOf("*"), sandbox = false, sandboxExplicit = true),
                remoteTemplate("com.app.a", listOf("com.app.a"), sandbox = true, sandboxExplicit = true),
            ),
        )
        assertTrue(sandboxEffective(templates.getApplicableTemplates("com.app.a")))
    }

    @Test
    fun injectionDisabledAppTemplateStopsApplyingItsRules() {
        // 应用段写 OFF（inject_enable=false）：该应用不注入，规则不生效，也不再算显式模板，
        // 因此被动全局模板同样带不出来
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate("GLOBAL", listOf("*"), sandbox = true),
                remoteTemplate("com.app.a", listOf("com.app.a"), injectEnable = false),
            ),
        )
        assertTrue(templates.getApplicableTemplates("com.app.a").isEmpty())
        assertTrue(templates.getFilteredTemplates("query", "com.app.a").isEmpty())
    }

    @Test
    fun injectionOffAppSegmentAlsoStopsGlobalInjectableTemplates() {
        // 应用段写 OFF 时，连 global_inject=true 的传统全局模板也不得套到该应用上；
        // 别的应用照旧吃全局规则（对照组）
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate(
                    "GLOBAL", listOf("*"), sandbox = true, allowPaths = listOf("/Pictures"),
                    globalInject = true,
                ),
                remoteTemplate("com.app.a", listOf("com.app.a"), injectEnable = false),
            ),
        )
        assertTrue(templates.getApplicableTemplates("com.app.a").isEmpty())
        assertTrue(templates.getFilteredTemplates("query", "com.app.a").isEmpty())

        assertEquals(
            listOf("GLOBAL"),
            templates.getApplicableTemplates("com.app.b").map { it.templateName },
        )
        // 全局模板的沙盒 + 放行对 com.app.b 仍然生效：/Pictures 之外照旧被拦
        assertEquals(
            listOf(true, false),
            templates.applyTemplates(
                templates.getApplicableTemplates("com.app.b"),
                listOf("$root/DCIM/a.jpg", "$root/Pictures/a.jpg"),
                listOf("image/jpeg", "image/jpeg"),
            ),
        )
    }

    @Test
    fun injectionOffAppSegmentAlsoWinsOverPassthroughGrouping() {
        // OFF 段自己没有任何规则时也不该反过来把全局模板「带出来」：该应用整体不吃规则
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate("GLOBAL", listOf("*"), filterPath = listOf("/Pictures")),
                remoteTemplate("com.app.a", listOf("com.app.a"), injectEnable = false),
            ),
        )
        assertTrue(templates.getApplicableTemplates("com.app.a").isEmpty())
        assertTrue(templates.getFilteredTemplates("insert", "com.app.a").isEmpty())
        // 同样配置下 com.app.b 走被动全局（global_inject=false + 没有显式模板）→ 不受影响
        assertTrue(templates.getApplicableTemplates("com.app.b").isEmpty())
    }

    // ------------------------------------------------ 规则裁决：作用域优先

    @Test
    fun appSpecificHideOutranksGlobalAllowPaths() {
        // 应用段声明 HIDE，全局段只写了 ALLOW：高作用域先发言，全局的放行不得豁免它
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate("GLOBAL", listOf("*"), allowPaths = listOf("/Pictures")),
                remoteTemplate("com.app.a", listOf("com.app.a"), filterPath = listOf("/Pictures")),
            ),
        )
        val applicable = templates.getApplicableTemplates("com.app.a")
        assertEquals(listOf("com.app.a", "GLOBAL"), applicable.map { it.templateName })
        assertEquals(
            listOf(true, false),
            templates.applyTemplates(
                applicable,
                listOf("$root/Pictures/a.jpg", "$root/DCIM/a.jpg"),
                listOf("image/jpeg", "image/jpeg"),
            ),
        )
    }

    @Test
    fun appSpecificAllowPathsOutrankGlobalFilterPath() {
        // 反向：应用段放行、全局段拦截 → 应用可以豁免全局的 HIDE，全局其它路径仍然生效
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate(
                    "GLOBAL", listOf("*"), filterPath = listOf("/Pictures", "/Movies"),
                ),
                remoteTemplate("com.app.a", listOf("com.app.a"), allowPaths = listOf("/Pictures")),
            ),
        )
        val applicable = templates.getApplicableTemplates("com.app.a")
        assertEquals(
            listOf(false, false, true),
            templates.applyTemplates(
                applicable,
                listOf("$root/Pictures/a.jpg", "$root/DCIM/a.jpg", "$root/Movies/a.mp4"),
                listOf("image/jpeg", "image/jpeg", "video/mp4"),
            ),
        )
    }

    @Test
    fun sandboxKeepsRedirectLandingsReachable() {
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate(
                    name = "redirect",
                    apps = listOf("com.app.a"),
                    sandbox = true,
                    redirectRules = listOf(Template.RedirectRule("Pictures", "Pictures/@AI/app")),
                ),
            ),
        )
        val applicable = templates.getApplicableTemplates("com.app.a")
        fun intercept(path: String) = templates.applyTemplates(
            applicable, listOf(path), listOf("image/jpeg")
        ).single()

        // 写入走 source 路径、落盘在 target：沙盒按落点裁决，两者都不拦
        assertFalse(intercept("$root/Pictures/a.jpg"))
        assertFalse(intercept("$root/Pictures/@AI/app/a.jpg"))
        // 落点之外照旧被沙盒拦住
        assertTrue(intercept("$root/Movies/a.mp4"))
    }

    private fun remoteTemplate(
        name: String,
        apps: List<String>,
        sandbox: Boolean = false,
        sandboxExplicit: Boolean? = null,
        injectEnable: Boolean? = null,
        filterPath: List<String>? = null,
        allowPaths: List<String>? = null,
        redirectRules: List<Template.RedirectRule>? = null,
        globalInject: Boolean = false,
    ) = Template(
        templateName = name,
        hookOperation = listOf("query", "insert"),
        applyToApp = apps,
        permittedMediaTypes = null,
        filterPath = filterPath,
        allowPaths = allowPaths,
        redirectRules = redirectRules,
        enableSandbox = sandbox,
        sandboxExplicit = sandboxExplicit,
        injectEnable = injectEnable,
        globalInject = globalInject,
    )

    // ---------------------------------------------------------- 文档校验

    @Test
    fun invalidEntriesAreSkippedAndStructuralErrorsStillThrow() {
        // 升级兼容：坏条目只跳过该条，不再让整份配置失效
        // 模板名重复 → 保留第一条
        val duplicates = load(
            """
            [
              {"template_name": "same", "hook_operation": ["query"]},
              {"template_name": "same", "hook_operation": ["insert"]}
            ]
            """
        )
        assertEquals(1, duplicates.values.size)
        assertEquals(listOf("query"), duplicates.values.single().hookOperation)

        // 不支持的操作类型 / 空包名 → 该条被跳过
        assertTrue(load("""[{"template_name": "bad", "hook_operation": ["delete"]}]""").values.isEmpty())
        assertTrue(
            load("""[{"template_name": "blank", "hook_operation": ["query"], "apply_to_app": [""]}]""")
                .values.isEmpty()
        )

        // 结构性错误（不是 JSON 数组 / 不是合法 JSON）仍然抛出，由调用方整体禁用
        assertThrows(RuntimeException::class.java) {
            load("""{"template_name": "object"}""")
        }
        assertThrows(RuntimeException::class.java) {
            load("not json at all")
        }
    }

    // ------------------------------------------------ 反向重定向映射表（热路径）

    @Test
    fun reverseRedirectMappingsResolvesTargetsToSources() {
        val templates = load(scopedRedirects)
        val mappings = templates.reverseRedirectMappings("com.app.a")
        // 只包含该应用自己的两条规则，且已解析成绝对路径
        assertEquals(2, mappings.size)
        val mapped = listOf("$root/Private/a.jpg", "$root/Hidden/a.jpg")
            .map { PathMapping.remapAll(mappings, it) }
        assertEquals(listOf("$root/DCIM/a.jpg", "$root/Movies/a.jpg"), mapped)
    }

    @Test
    fun reverseRedirectMappingsIgnoreOtherAppsRules() {
        val templates = load(scopedRedirects)
        val mappings = templates.reverseRedirectMappings("com.app.b")
        assertEquals(1, mappings.size)
        assertEquals(
            "$root/DCIM/a.jpg",
            PathMapping.remapAll(mappings, "$root/PrivateB/a.jpg"),
        )
    }

    // ------------------------------------- 沙盒下的 _data：展示映射不改成虚拟 source

    private val sandboxRedirect = """
        [
          {
            "template_name": "app-scope",
            "hook_operation": ["query", "insert"],
            "apply_to_app": ["com.app.a"],
            "enable_sandbox": true,
            "redirect_rules": [{"source": "/Pictures", "target": "/Pictures/@购物/闲鱼"}]
          }
        ]
    """

    @Test
    fun sandboxedQueriesKeepRedirectLandingPaths() {
        val templates = load(sandboxRedirect)
        val applicable = templates.getApplicableTemplates("com.app.a")
        assertTrue(sandboxEffective(applicable))
        val mappings = templates.reverseRedirectMappingsForDisplay(applicable, sandboxed = true)
        // 沙盒放行的行是落点上的真实文件，_data 不能再改写成 source（应用侧不存在）
        assertTrue(mappings.isEmpty())
        assertEquals(
            "$root/Pictures/@购物/闲鱼/a.jpg",
            PathMapping.remapAll(mappings, "$root/Pictures/@购物/闲鱼/a.jpg"),
        )
    }

    @Test
    fun nonSandboxedQueriesStillRewriteToSource() {
        val templates = load(sandboxRedirect.replace("\"enable_sandbox\": true", "\"enable_sandbox\": false"))
        val applicable = templates.getApplicableTemplates("com.app.a")
        assertFalse(sandboxEffective(applicable))
        val mappings = templates.reverseRedirectMappingsForDisplay(applicable, sandboxed = false)
        assertEquals(
            "$root/Pictures/a.jpg",
            PathMapping.remapAll(mappings, "$root/Pictures/@购物/闲鱼/a.jpg"),
        )
    }

    // --------------------------------------------- SKIP_SYSTEM_APPS：系统应用跳过全局模板

    private val systemPkg = "com.android.system.app"
    private val normalPkg = "com.app.normal"

    private fun skipSystemTemplates(skip: Boolean, withOwnTemplate: Boolean = true) = Templates(
        null,
        remoteValues = listOfNotNull(
            remoteTemplate(
                name = "GLOBAL",
                apps = listOf("*"),
                filterPath = listOf("/Pictures"),
                globalInject = true,
            ),
            if (withOwnTemplate) {
                remoteTemplate("own", listOf(systemPkg), filterPath = listOf("/DCIM"))
            } else {
                null
            },
        ),
        skipSystemApps = skip,
        systemAppLookup = { it == systemPkg },
    )

    @Test
    fun skipSystemAppsOffKeepsGlobalTemplatesForSystemApp() {
        val templates = skipSystemTemplates(skip = false)
        // 应用段模板在前，全局模板照旧套过来
        assertEquals(
            listOf("own", "GLOBAL"),
            templates.getApplicableTemplates(systemPkg).map { it.templateName },
        )
        assertEquals(
            listOf("own", "GLOBAL"),
            templates.getFilteredTemplates("query", systemPkg).map { it.templateName },
        )
    }

    @Test
    fun skipSystemAppsOnDropsGlobalTemplatesForSystemApp() {
        val templates = skipSystemTemplates(skip = true)
        // 只剩应用段显式点名的那条
        assertEquals(listOf("own"), templates.getApplicableTemplates(systemPkg).map { it.templateName })
        assertEquals(listOf("own"), templates.getFilteredTemplates("query", systemPkg).map { it.templateName })
        // 连「有显式模板就带出被动全局」的桥也不走了
        val noOwnTemplate = skipSystemTemplates(skip = true, withOwnTemplate = false)
        assertTrue(noOwnTemplate.getApplicableTemplates(systemPkg).isEmpty())
        assertTrue(noOwnTemplate.getFilteredTemplates("query", systemPkg).isEmpty())
    }

    @Test
    fun skipSystemAppsOnStillAppliesGlobalTemplatesToNormalApp() {
        val templates = skipSystemTemplates(skip = true)
        assertEquals(listOf("GLOBAL"), templates.getApplicableTemplates(normalPkg).map { it.templateName })
        assertEquals(listOf("GLOBAL"), templates.getFilteredTemplates("query", normalPkg).map { it.templateName })
    }

    @Test
    fun skipSystemAppsWithoutLookupKeepsGlobalTemplates() {
        // 拿不到系统应用判定（PM 查不到）时按普通应用处理，不能把全局模板整体丢掉
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate(
                    name = "GLOBAL",
                    apps = listOf("*"),
                    filterPath = listOf("/Pictures"),
                    globalInject = true,
                ),
            ),
            skipSystemApps = true,
        )
        assertEquals(listOf("GLOBAL"), templates.getApplicableTemplates(systemPkg).map { it.templateName })
    }

    // ---------------------------------------------------------------- 用户维度 / 沙箱显式位

    @Test
    fun sameNameInDifferentUsersIsKept() {
        // 应用分身/工作资料的同一包名各有一段：去重键带上 user_id 才不会被后到的那条覆盖
        val json = """
            [
              {"template_name": "dual", "hook_operation": ["query"],
               "apply_to_app": ["com.app.dual"], "user_id": 0, "permitted_media_types": [1]},
              {"template_name": "dual", "hook_operation": ["query"],
               "apply_to_app": ["com.app.dual"], "user_id": 10, "permitted_media_types": [2]}
            ]
        """.trimIndent()
        // 管理端（不传 processUserId）两个用户的段都要看得到
        assertEquals(2, Templates(json).values.size)
        // 工作资料进程：只吃自己那段。段里的 user_id 就是这段规则所属的用户，
        // 显式 0 只对主用户成立（全用户要写 -1 / 不写 user_id），否则分身规则会
        // 拿着主用户的路径假设去改工作资料的数据。
        assertEquals(
            listOf(10),
            Templates(json, processUserId = 10)
                .getApplicableTemplates("com.app.dual").map { it.userId },
        )
        // 主用户进程：不吃其他用户的段，否则分身规则会漏到本用户
        assertEquals(
            listOf(0),
            Templates(json, processUserId = 0)
                .getApplicableTemplates("com.app.dual").map { it.userId },
        )
    }

    @Test
    fun sandboxExplicitTellsInheritedFromExplicit() {
        val templates = load(
            """
            [
              {"template_name": "inherit", "hook_operation": ["query"],
               "apply_to_app": ["com.app.s"], "enable_sandbox": false},
              {"template_name": "explicit", "hook_operation": ["query"],
               "apply_to_app": ["com.app.s"], "enable_sandbox": false, "sandbox_explicit": true}
            ]
            """
        )
        val byName = templates.values.associateBy { it.templateName }
        // 没写 sandbox_explicit 的是旧配置/继承：分不出「段内写了 OFF」，按继承处理
        assertNull(byName.getValue("inherit").sandboxExplicit)
        assertTrue(byName.getValue("explicit").sandboxExplicit!!)
        // 两种情况下 enable_sandbox 都是解析出来的生效值，UI 要靠 explicit 位判断能不能说「继承」
        assertFalse(byName.getValue("inherit").enableSandbox)
        assertFalse(byName.getValue("explicit").enableSandbox)
    }

    // --------------------------------------------- 远程段的重定向清洗

    @Test
    fun remoteRedirectCoveringStorageRootIsDropped() {
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate(
                    name = "remote-root",
                    apps = listOf("*"),
                    redirectRules = listOf(Template.RedirectRule(source = "?", target = "/Private")),
                    globalInject = true,
                ),
            ),
        )
        // 远程段也是外部数据：source 落在存储根会把整份外置存储改写到同一个落点
        assertEquals(
            "$root/DCIM/a.jpg",
            templates.resolveRedirect("$root/DCIM/a.jpg", "com.app.a"),
        )
    }

    @Test
    fun remoteRedirectToSubdirectorySurvivesSanitizing() {
        val templates = Templates(
            null,
            remoteValues = listOf(
                remoteTemplate(
                    name = "remote-sub",
                    apps = listOf("*"),
                    redirectRules = listOf(
                        Template.RedirectRule(source = "/DCIM", target = "/Private"),
                    ),
                    globalInject = true,
                ),
            ),
        )
        assertEquals(
            "$root/Private/a.jpg",
            templates.resolveRedirect("$root/DCIM/a.jpg", "com.app.a"),
        )
    }

    @Test
    fun snapshotOverloadsMatchPackageLookup() {
        val templates = load(scopedRedirects)
        val applicable = templates.getApplicableTemplates("com.app.a")
        // 热路径用「快照 + 重载」，结果必须与按包名查询完全一致
        assertEquals(
            templates.resolveRedirect("$root/DCIM/a.jpg", "com.app.a"),
            templates.resolveRedirect(applicable, "$root/DCIM/a.jpg"),
        )
        assertEquals(
            templates.isReadOnlyPath("$root/DCIM/a.jpg", "com.app.a"),
            templates.isReadOnlyPath(applicable, "$root/DCIM/a.jpg"),
        )
    }
}
