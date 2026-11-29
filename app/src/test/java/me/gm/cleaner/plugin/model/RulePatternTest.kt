package me.gm.cleaner.plugin.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则模式匹配的回归测试：缓存只改变编译次数，不改变 fnmatch 语义。
 */
class RulePatternTest {

    @Test
    fun toRegexIsCached() {
        val pattern = "/Download/*.mp3"
        val first = RulePattern.toRegex(pattern)
        val second = RulePattern.toRegex(pattern)
        assertSame("同一个模式串应复用已编译的 Regex", first, second)
    }

    @Test
    fun cacheOverflowStillMatches() {
        // 超过缓存上限后不应清空导致结果错误；循环构造足够多的唯一模式。
        for (i in 0 until 1200) {
            val pattern = "/Overflow/$i/*.jpg"
            assertTrue(RulePattern.matches(pattern, "/Overflow/$i/a.jpg"))
            assertFalse(RulePattern.matches(pattern, "/Overflow/$i/a.png"))
        }
    }

    @Test
    fun matchesKeepFnmatchSemantics() {
        assertTrue(RulePattern.matches("/Download/*.mp3", "/Download/a.mp3"))
        assertTrue("fnmatch 未开 FNM_PATHNAME，* 应跨 /",
            RulePattern.matches("/Download/*.mp3", "/Download/sub/a.mp3"))
        assertFalse(RulePattern.matches("/Download/*.mp3", "/Download/a.mp4"))
        assertTrue(RulePattern.matches("/DCIM/IMG_2024[01].jpg", "/DCIM/IMG_20240.jpg"))
        assertFalse(RulePattern.matches("/DCIM/IMG_2024[01].jpg", "/DCIM/IMG_20242.jpg"))
        assertTrue("大小写不敏感与字面路径匹配保持一致",
            RulePattern.matches("/Download/*.MP3", "/download/a.mp3"))
    }
}
