package me.gm.cleaner.plugin.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旧配置升级兼容的回归测试。
 *
 * 覆盖「尽可能兼容配置升级，做不到就跳过该条」的语义：
 * 1. 历史字段名（hide_paths / allow_rules / read_only_paths / media_types / name / operations）能迁移；
 * 2. 旧版本剥离掉的 global_inject 按 true 处理（传统全局），而不是 Gson 的 false（被动全局）；
 * 3. 缺失或空的 hook_operation 补成 [query, insert]；
 * 4. 单条坏模板（空名字 / 类型不匹配）只跳过该条，其余照常生效；
 * 5. 重名模板保留第一条，不再因为重名让整份配置失效；
 * 6. 结构性错误（不是 JSON 数组）仍然抛出，由调用方整体禁用。
 */
class TemplateCompatTest {

    private fun parse(json: String) = TemplateCompat.parse(json.trimIndent())

    @Test
    fun legacyKeyAliasesAreMigrated() {
        val templates = parse(
            """
            [
              {
                "name": "legacy",
                "operations": ["query"],
                "apply_to_app": ["com.app.a"],
                "hide_paths": ["/DCIM/Private"],
                "allow_rules": ["/Pictures/Shared"],
                "read_only_paths": ["/Movies/RO"],
                "media_types": [1, 2]
              }
            ]
            """
        )
        assertEquals(1, templates.size)
        val template = templates.single()
        assertEquals("legacy", template.templateName)
        assertEquals(listOf("query"), template.hookOperation)
        assertEquals(listOf("/DCIM/Private"), template.filterPath)
        assertEquals(listOf("/Pictures/Shared"), template.allowPaths)
        assertEquals(listOf("/Movies/RO"), template.readOnlyPaths)
        assertEquals(listOf(1, 2), template.permittedMediaTypes)
    }

    @Test
    fun newKeyWinsWhenBothPresent() {
        val template = parse(
            """
            [
              {
                "template_name": "both",
                "name": "stale",
                "hook_operation": ["insert"],
                "operations": ["query"],
                "filter_path": ["/New"],
                "hide_paths": ["/Old"]
              }
            ]
            """
        ).single()
        assertEquals("both", template.templateName)
        assertEquals(listOf("insert"), template.hookOperation)
        assertEquals(listOf("/New"), template.filterPath)
    }

    @Test
    fun missingGlobalInjectDefaultsToTraditionalGlobal() {
        // 旧版本保存本地模板时会剥离 global_inject，Gson 会让非空 Boolean 拿到 false，
        // 模板就从「传统全局」退化成「被动全局」——这里必须是 true。
        val template = parse(
            """
            [
              {
                "template_name": "legacy-global",
                "hook_operation": ["query"],
                "apply_to_app": ["*"],
                "filter_path": ["/DCIM"]
              }
            ]
            """
        ).single()
        assertTrue(template.globalInject)
    }

    @Test
    fun explicitGlobalInjectFalseIsKept() {
        val template = parse(
            """
            [
              {
                "template_name": "passive",
                "hook_operation": ["query"],
                "apply_to_app": ["*"],
                "global_inject": false,
                "filter_path": ["/DCIM"]
              }
            ]
            """
        ).single()
        assertFalse(template.globalInject)
    }

    @Test
    fun missingHookOperationDefaultsToQueryAndInsert() {
        val template = parse(
            """
            [
              { "template_name": "no-ops", "filter_path": ["/DCIM"] },
              { "template_name": "empty-ops", "hook_operation": [], "filter_path": ["/Music"] }
            ]
            """
        )
        assertEquals(2, template.size)
        assertEquals(listOf("query", "insert"), template[0].hookOperation)
        assertEquals(listOf("query", "insert"), template[1].hookOperation)
    }

    @Test
    fun invalidEntryIsSkippedButOthersKept() {
        val templates = parse(
            """
            [
              { "template_name": "good", "hook_operation": ["query"], "filter_path": ["/DCIM"] },
              { "hook_operation": ["query"], "filter_path": ["/NoName"] },
              { "template_name": "   ", "hook_operation": ["query"] },
              { "template_name": "bad-op", "hook_operation": ["delete"] },
              { "template_name": "bad-media", "hook_operation": ["query"], "permitted_media_types": [99] }
            ]
            """
        )
        assertEquals(listOf("good"), templates.map { it.templateName })
    }

    @Test
    fun wrongTypedEntryIsSkippedButOthersKept() {
        val templates = parse(
            """
            [
              { "template_name": "good", "hook_operation": ["query"], "filter_path": ["/DCIM"] },
              { "template_name": "broken", "hook_operation": ["query"], "permitted_media_types": "images" }
            ]
            """
        )
        assertEquals(listOf("good"), templates.map { it.templateName })
    }

    @Test
    fun duplicateNamesKeepFirst() {
        val templates = Templates(
            """
            [
              { "template_name": "dup", "hook_operation": ["query"], "filter_path": ["/First"] },
              { "template_name": "dup", "hook_operation": ["query"], "filter_path": ["/Second"] }
            ]
            """.trimIndent()
        )
        assertEquals(1, templates.values.size)
        assertEquals(listOf("/First"), templates.values.single().filterPath)
    }

    @Test
    fun nonArrayDocumentThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            TemplateCompat.parse("""{ "template_name": "not-an-array" }""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TemplateCompat.parse("not json at all")
        }
    }

    @Test
    fun blankDocumentYieldsNoTemplates() {
        assertTrue(TemplateCompat.parse(null).isEmpty())
        assertTrue(TemplateCompat.parse("").isEmpty())
        assertTrue(TemplateCompat.parse("   ").isEmpty())
    }

    @Test
    fun normalizeWritesCurrentSchema() {
        val normalized = TemplateCompat.normalize(
            """
            [
              {
                "name": "legacy",
                "operations": ["query"],
                "apply_to_app": ["*"],
                "hide_paths": ["/DCIM/Private"]
              }
            ]
            """
        )
        assertFalse(normalized.contains("\"name\""))
        assertFalse(normalized.contains("hide_paths"))
        assertTrue(normalized.contains("template_name"))
        assertTrue(normalized.contains("filter_path"))
        assertTrue(normalized.contains("global_inject"))
        // 规整后的内容能被当前解析器读回同样的模板
        val reparsed = TemplateCompat.parse(normalized).single()
        assertEquals("legacy", reparsed.templateName)
        assertEquals(listOf("/DCIM/Private"), reparsed.filterPath)
        assertTrue(reparsed.globalInject)
    }

    @Test
    fun globalInjectSwitchIsReadFromStaticPayload() {
        val staticOn = """
            {
              "type": "static",
              "global": { "switches": { "global_inject": "ON", "sandbox": "OFF" }, "hide_rules": [] }
            }
        """
        val staticOff = """
            {
              "type": "static",
              "global": { "switches": { "global_inject": "OFF", "sandbox": "ON" } }
            }
        """
        assertEquals(true, TemplateCompat.globalInjectFromStatic(staticOn))
        assertEquals(false, TemplateCompat.globalInjectFromStatic(staticOff))
    }

    @Test
    fun globalInjectSwitchIsUnknownWhenPayloadLacksIt() {
        // GET 载荷里只有模板，没有 switches；旧广播也可能整段缺 global
        assertNull(TemplateCompat.globalInjectFromStatic("""[{"template_name":"GLOBAL","global_inject":false}]"""))
        assertNull(TemplateCompat.globalInjectFromStatic("""{"type":"get","templates":[]}"""))
        assertNull(TemplateCompat.globalInjectFromStatic("""{"global":{"switches":{"global_inject":false}}}"""))
        assertNull(TemplateCompat.globalInjectFromStatic("not json"))
        assertNull(TemplateCompat.globalInjectFromStatic(null))
    }

    @Test
    fun globalSwitchesReadSkipSystemApps() {
        val switches = TemplateCompat.switchesFromStatic(
            """
            {
              "type": "static",
              "global": { "switches": { "global_inject": "OFF", "skip_system_apps": "on" } }
            }
            """.trimIndent()
        )
        assertEquals(false, switches.globalInject)
        assertEquals(true, switches.skipSystemApps)
    }

    @Test
    fun globalSwitchesAreUnknownWhenSkipFieldMissing() {
        // 旧广播没有 skip_system_apps：两者都为 null，调用方保持原有行为
        val switches = TemplateCompat.switchesFromStatic(
            """
            {"type":"static","global":{"switches":{"global_inject":"ON","sandbox":"OFF"}}}
            """.trimIndent()
        )
        assertEquals(true, switches.globalInject)
        assertNull(switches.skipSystemApps)
        val absent = TemplateCompat.switchesFromStatic(null)
        assertNull(absent.globalInject)
        assertNull(absent.skipSystemApps)
    }

    @Test
    fun globalInjectSwitchOverwritesOnlyWildcardTemplates() {
        val payload = """
            [
              {
                "template_name": "GLOBAL",
                "hook_operation": ["query", "insert"],
                "apply_to_app": ["*"],
                "global_inject": false,
                "hide_paths": ["/Pictures"]
              },
              {
                "template_name": "com.app.a:0",
                "hook_operation": ["query"],
                "apply_to_app": ["com.app.a"],
                "global_inject": false
              }
            ]
        """
        val rewritten = TemplateCompat.parse(TemplateCompat.applyGlobalInject(payload, true))
        assertEquals(2, rewritten.size)
        // 全局模板跟随开关：ON → 对所有应用生效
        assertTrue(rewritten.first { it.templateName == "GLOBAL" }.globalInject)
        // 应用模板的注入与否由应用段决定，不受全局开关影响
        assertFalse(rewritten.first { it.templateName == "com.app.a:0" }.globalInject)

        val off = TemplateCompat.parse(TemplateCompat.applyGlobalInject(payload, false))
        assertFalse(off.first { it.templateName == "GLOBAL" }.globalInject)
    }

    @Test
    fun unknownGlobalInjectSwitchKeepsDocumentUntouched() {
        val payload = """[{"template_name":"GLOBAL","apply_to_app":["*"],"global_inject":false}]"""
        assertEquals(payload, TemplateCompat.applyGlobalInject(payload, null))
    }

    @Test
    fun templatesStillRejectsStructuralGarbage() {
        assertThrows(IllegalArgumentException::class.java) { Templates("{\"a\":1}") }
    }
}
