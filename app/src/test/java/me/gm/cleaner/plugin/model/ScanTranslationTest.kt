package me.gm.cleaner.plugin.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扫描路径改写（FUSE-EVENTS v5 的 P2a）决策表回归。
 *
 * 这张表决定「应用请求扫描虚拟路径时到底扫哪条路径」，一旦顺序写错就是「相册多出不该有的
 * 行」或「该出现的文件不出现」，所以逐条钉住：RO 优先、目标不存在不伪造成功、无命中原样放行。
 */
class ScanTranslationTest {

    private val virtual = "/storage/emulated/0/Pictures/a.jpg"
    private val real = "/storage/emulated/0/DCIM/Redirected/a.jpg"

    @Test
    fun rewritesWhenRedirectTargetExists() {
        val decision = ScanTranslation.decide(virtual, real, readOnly = false, targetExists = true)
        assertEquals(real, decision.path)
        assertTrue(decision.rewritten)
        assertEquals(ScanTranslation.REASON_REDIRECT, decision.reason)
    }

    @Test
    fun readOnlyWinsEvenWhenTargetExists() {
        // RO 优先于 REDIRECT：写本来就被拒，扫了只会把不该出现的行带进媒体库
        val decision = ScanTranslation.decide(virtual, real, readOnly = true, targetExists = true)
        assertEquals(virtual, decision.path)
        assertFalse(decision.rewritten)
        assertEquals(ScanTranslation.REASON_READ_ONLY, decision.reason)
    }

    @Test
    fun keepsOriginalWhenTranslatedPathMissing() {
        val decision = ScanTranslation.decide(virtual, real, readOnly = false, targetExists = false)
        assertEquals(virtual, decision.path)
        assertFalse(decision.rewritten)
        assertEquals(ScanTranslation.REASON_MISSING_TARGET, decision.reason)
    }

    @Test
    fun keepsOriginalWhenNoRedirectMatches() {
        val same = ScanTranslation.decide(virtual, virtual, readOnly = false, targetExists = true)
        assertFalse(same.rewritten)
        assertEquals(ScanTranslation.REASON_PASSTHROUGH, same.reason)
        val empty = ScanTranslation.decide(virtual, "", readOnly = false, targetExists = true)
        assertFalse(empty.rewritten)
        assertEquals(ScanTranslation.REASON_PASSTHROUGH, empty.reason)
    }

    @Test
    fun fallbackPrefixIsStrippedBeforeComparingReasons() {
        // 本地降级把原因写成 fallback_local:<原因>；按常量比较（跳过 denied / missing）前必须剥掉前缀
        assertEquals(
            ScanTranslation.REASON_MISSING_TARGET,
            ScanTranslation.reasonCode("fallback_local:missing"),
        )
        assertEquals(ScanTranslation.REASON_DENIED, ScanTranslation.reasonCode("fallback_local:denied"))
        assertEquals(
            ScanTranslation.REASON_REDIRECT,
            ScanTranslation.reasonCode(ScanTranslation.REASON_REDIRECT),
        )
        assertEquals(
            ScanTranslation.REASON_FALLBACK_LOCAL,
            ScanTranslation.reasonCode(ScanTranslation.REASON_FALLBACK_LOCAL),
        )
    }

    @Test
    fun blankPathIsNeverRewritten() {
        val decision = ScanTranslation.decide("", real, readOnly = false, targetExists = true)
        assertEquals("", decision.path)
        assertFalse(decision.rewritten)
        assertEquals(ScanTranslation.REASON_PASSTHROUGH, decision.reason)
    }

    @Test
    fun readOnlyDecisionDoesNotDependOnExistence() {
        // RO 分支必须在存在性检查之前短路：RO 命中时 target 是否存在都不该扫
        val exists = ScanTranslation.decide(virtual, real, readOnly = true, targetExists = true)
        val missing = ScanTranslation.decide(virtual, real, readOnly = true, targetExists = false)
        assertEquals(exists, missing)
    }
}
