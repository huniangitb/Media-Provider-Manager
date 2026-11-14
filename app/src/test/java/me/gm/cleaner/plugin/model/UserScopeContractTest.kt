package me.gm.cleaner.plugin.model

import me.gm.cleaner.plugin.xposed.util.FileUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户维、作用域与规则语法的契约测试。
 *
 * 三组口径都要和框架侧（fw_rules.c / find_app_cfg_locked）一致：
 * 1. 用户：应用配置「先精确 user_id、再回退 -1」，显式 user 0 不是全用户；
 * 2. 作用域：逐层裁决，应用专属层先于全局层，层内 ALLOW 先于 RO；
 * 3. 语法：规则可以是 fnmatch 模式与 \$package 变量，不能按字面路径比较。
 */
class UserScopeContractTest {

    /** 相对规则路径落到外置存储根（单测环境退回 /storage/emulated/0） */
    private val root: String = FileUtils.externalStorageDirPath

    private fun templates(
        local: String? = null,
        remote: String? = null,
        userId: Int? = null,
    ) = Templates(
        local,
        remoteValues = remote?.let { TemplateCompat.parse(it) } ?: emptyList(),
        processUserId = userId,
    )

    private fun segment(name: String, pkg: String, userId: Int?): String = buildString {
        append("{\"template_name\":\"").append(name).append("\"")
        append(",\"hook_operation\":[\"query\",\"insert\"]")
        append(",\"apply_to_app\":[\"").append(pkg).append("\"]")
        if (userId != null) append(",\"user_id\":").append(userId)
        append(",\"filter_path\":[\"/DCIM\"]}")
    }

    private fun offSegment(name: String, userId: Int?): String = buildString {
        append("{\"template_name\":\"").append(name).append("\"")
        append(",\"hook_operation\":[\"query\"]")
        append(",\"apply_to_app\":[\"com.app.a\"]")
        if (userId != null) append(",\"user_id\":").append(userId)
        append(",\"inject_enable\":false,\"filter_path\":[\"/Movies\"]}")
    }

    private fun arrayOf(vararg items: String): String = items.joinToString(",", "[", "]")

    // ------------------------------------------------------------ 用户维裁剪

    @Test
    fun remoteSegmentOfAnotherUserDoesNotReachThisUser() {
        val remote = arrayOf(segment("seg10", "com.app.a", 10))
        val ts = templates(remote = remote, userId = 0)
        assertTrue(ts.getApplicableTemplates("com.app.a").isEmpty())
    }

    @Test
    fun remoteSegmentWithoutUserIdAppliesToEveryUser() {
        val remote = arrayOf(segment("seg", "com.app.a", null))
        assertEquals(1, templates(remote = remote, userId = 10).getApplicableTemplates("com.app.a").size)
        assertEquals(1, templates(remote = remote, userId = 0).getApplicableTemplates("com.app.a").size)
    }

    @Test
    fun explicitUserZeroDoesNotLeakIntoAnotherUser() {
        val remote = arrayOf(segment("seg0", "com.app.a", 0))
        assertEquals(1, templates(remote = remote, userId = 0).getApplicableTemplates("com.app.a").size)
        assertTrue(templates(remote = remote, userId = 10).getApplicableTemplates("com.app.a").isEmpty())
    }

    @Test
    fun allUsersFallbackSegmentAppliesToAnyUser() {
        val remote = arrayOf(segment("segAll", "com.app.a", -1))
        assertEquals(1, templates(remote = remote, userId = 10).getApplicableTemplates("com.app.a").size)
    }

    // ------------------------------------------------------------ OFF 的用户维

    @Test
    fun offSegmentOfAnotherUserDoesNotDisableThisUser() {
        // user10 写了 OFF，user0 自己的 ON 段必须继续生效
        val remote = arrayOf(segment("seg0", "com.app.a", 0), offSegment("seg10", 10))
        val ts = templates(remote = remote, userId = 0)
        assertEquals(listOf("seg0"), ts.getApplicableTemplates("com.app.a").map { it.templateName })
    }

    @Test
    fun offSegmentOfThisUserDisablesEveryRuleOfThePackage() {
        val remote = arrayOf(segment("seg10", "com.app.a", 10), offSegment("off10", 10))
        val ts = templates(remote = remote, userId = 10)
        assertTrue(ts.getApplicableTemplates("com.app.a").isEmpty())
        assertTrue(ts.getFilteredTemplates("query", "com.app.a").isEmpty())
    }

    @Test
    fun offSegmentOfUserZeroDoesNotDisableAnotherUser() {
        val remote = arrayOf(segment("seg10", "com.app.a", 10), offSegment("off0", 0))
        val ts = templates(remote = remote, userId = 10)
        assertEquals(listOf("seg10"), ts.getApplicableTemplates("com.app.a").map { it.templateName })
    }

    @Test
    fun offSegmentWithoutUserIdStillDisablesEveryUser() {
        val remote = arrayOf(segment("seg", "com.app.a", null), offSegment("offAll", null))
        for (user in intArrayOf(0, 10)) {
            val ts = templates(remote = remote, userId = user)
            assertTrue("user " + user, ts.getApplicableTemplates("com.app.a").isEmpty())
        }
    }

    // ------------------------------------------------------------ 身份键合并

    @Test
    fun remoteWinsOnSameNameAndUser() {
        val local = """
            [{"template_name": "same", "hook_operation": ["insert"],
              "apply_to_app": ["com.app.a"], "user_id": 10, "filter_path": ["/LocalOnly"]}]
        """.trimIndent()
        val remote = """
            [{"template_name": "same", "hook_operation": ["insert"],
              "apply_to_app": ["com.app.a"], "user_id": 10, "filter_path": ["/RemoteOnly"]}]
        """.trimIndent()
        val applied = templates(local = local, remote = remote, userId = 10)
            .getApplicableTemplates("com.app.a")
        assertEquals(listOf("same"), applied.map { it.templateName })
        assertEquals(listOf("/RemoteOnly"), applied.single().filterPath)
    }

    @Test
    fun localSegmentOfAnotherUserIsKeptSeparately() {
        val local = """
            [{"template_name": "same", "hook_operation": ["insert"],
              "apply_to_app": ["com.app.a"], "user_id": 0, "filter_path": ["/LocalOnly"]}]
        """.trimIndent()
        val remote = """
            [{"template_name": "same", "hook_operation": ["insert"],
              "apply_to_app": ["com.app.a"], "user_id": 10, "filter_path": ["/RemoteOnly"]}]
        """.trimIndent()
        // 本进程在 user10：只有远程那段
        val inTen = templates(local = local, remote = remote, userId = 10)
        assertEquals(listOf("/RemoteOnly"), inTen.getApplicableTemplates("com.app.a").single().filterPath)
        // 本进程在 user0：只有本地那段
        val inZero = templates(local = local, remote = remote, userId = 0)
        assertEquals(listOf("/LocalOnly"), inZero.getApplicableTemplates("com.app.a").single().filterPath)
    }

    // ------------------------------------------------------------ 作用域优先

    @Test
    fun appAllowCancelsGlobalReadOnlyAtTheSamePath() {
        val local = """
            [{"template_name": "app", "hook_operation": ["insert"],
              "apply_to_app": ["com.app.a"], "allow_paths": ["/DCIM/Open"]},
             {"template_name": "global", "hook_operation": ["insert"],
              "apply_to_app": ["*"], "read_only_path": ["/DCIM"]}]
        """.trimIndent()
        val ts = templates(local = local, userId = 0)
        assertFalse(ts.isReadOnlyPath(root + "/DCIM/Open/x.jpg", "com.app.a"))
        assertTrue(ts.isReadOnlyPath(root + "/DCIM/x.jpg", "com.app.a"))
    }

    @Test
    fun appRedirectBeatsLongerGlobalPrefix() {
        val local = """
            [{"template_name": "app", "hook_operation": ["insert"],
              "apply_to_app": ["com.app.a"],
              "redirect_rules": [{"source": "/DCIM", "target": "/PrivateA"}]},
             {"template_name": "global", "hook_operation": ["insert"],
              "apply_to_app": ["*"],
              "redirect_rules": [{"source": "/DCIM/Sub", "target": "/PrivateG"}]}]
        """.trimIndent()
        val ts = templates(local = local, userId = 0)
        assertEquals(
            root + "/PrivateA/Sub/x.jpg",
            ts.resolveRedirect(root + "/DCIM/Sub/x.jpg", "com.app.a"),
        )
    }

    // ------------------------------------------------------------ 规则语法

    @Test
    fun filterPathAcceptsFnmatchPattern() {
        // 与框架侧一致：通配规则按 fnmatch 全路径匹配（* 可跨 '/'），字面规则按目录前缀匹配
        val local = """
            [{"template_name": "pat", "hook_operation": ["query"],
              "apply_to_app": ["com.app.a"], "filter_path": ["/DCIM/[Pp]rivate/*"]},
             {"template_name": "lit", "hook_operation": ["query"],
              "apply_to_app": ["com.app.a"], "filter_path": ["/Movies/Hidden"]}]
        """.trimIndent()
        val ts = templates(local = local, userId = 0)
        val scoped = ts.getFilteredTemplates("query", "com.app.a")
        assertEquals(
            listOf(true, false),
            ts.applyTemplates(
                scoped,
                listOf(root + "/DCIM/Private/a.jpg", root + "/DCIM/Public/a.jpg"),
                listOf("image/jpeg", "image/jpeg"),
                "com.app.a",
            ),
        )
        assertEquals(
            listOf(true),
            ts.applyTemplates(scoped, listOf(root + "/Movies/Hidden/b.mp4"), listOf("video/mp4"), "com.app.a"),
        )
    }

    @Test
    fun readOnlyAcceptsWildcardSuffix() {
        val local = """
            [{"template_name": "ro", "hook_operation": ["insert"],
              "apply_to_app": ["com.app.a"], "read_only_path": ["/Download/*.mp4"]}]
        """.trimIndent()
        val ts = templates(local = local, userId = 0)
        assertTrue(ts.isReadOnlyPath(root + "/Download/a.mp4", "com.app.a"))
        assertFalse(ts.isReadOnlyPath(root + "/Download/a.mp3", "com.app.a"))
    }

    @Test
    fun redirectSourceAcceptsPattern() {
        val local = """
            [{"template_name": "r", "hook_operation": ["insert"],
              "apply_to_app": ["com.app.a"],
              "redirect_rules": [{"source": "/Download/*.mp3", "target": "/Music"}]}]
        """.trimIndent()
        val ts = templates(local = local, userId = 0)
        assertEquals(root + "/Music/a.mp3", ts.resolveRedirect(root + "/Download/a.mp3", "com.app.a"))
        assertEquals(root + "/Download/a.mp4", ts.resolveRedirect(root + "/Download/a.mp4", "com.app.a"))
    }

    @Test
    fun redirectTargetExpandsPackageVariable() {
        val local = "[{\"template_name\": \"pkg\", \"hook_operation\": [\"insert\"]," +
            " \"apply_to_app\": [\"com.app.a\"], \"redirect_rules\": [{\"source\": \"/DCIM\"," +
            " \"target\": \"/Android/data/\$package/files/DCIM\"}]}]"
        val ts = templates(local = local, userId = 0)
        assertEquals(
            root + "/Android/data/com.app.a/files/DCIM/a.jpg",
            ts.resolveRedirect(root + "/DCIM/a.jpg", "com.app.a"),
        )
    }

    @Test
    fun customVariableRuleIsReportedUnsupported() {
        val local = "[{\"template_name\": \"var\", \"hook_operation\": [\"insert\"]," +
            " \"apply_to_app\": [\"com.app.a\"], \"read_only_path\": [\"\$MNT_BASE/x\"]}]"
        val ts = templates(local = local, userId = 0)
        assertFalse(ts.isReadOnlyPath(root + "/x", "com.app.a"))
        assertTrue("\$MNT_BASE/x" in ts.unsupportedRules)
    }
}
