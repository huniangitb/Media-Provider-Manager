package me.gm.cleaner.plugin.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 不可见 / 易混淆字符的展示规则。
 *
 * 这些字符如果被原样显示，两条看起来一模一样的路径其实指向不同目录，
 * 规则就会落到用户没预期的地方；展示时必须标出来，但保存用的原始字符串不能变。
 */
class FilterPathDisplayTest {

    @Test
    fun revealsThinSpaceFromDeviceRuleWithoutChangingTheOriginalPath() {
        val path = "/storage/emulated/0/\u2009爱好"
        assertEquals("/storage/emulated/0/[U+2009]爱好", FilterPathDisplay.revealed(path))
        // 原始字符串保持不变：第一个字符仍是窄空格
        assertEquals('\u2009', path.substringAfterLast('/').first())
    }

    @Test
    fun revealsBoundarySpacesAndFormatCharacters() {
        assertEquals(
            "/Pictures/[U+0020]Private[U+0020]/[U+200B]",
            FilterPathDisplay.revealed("/Pictures/ Private /\u200B"),
        )
        // 紧贴分隔符的空格也算边界空格
        assertEquals("/a/[U+0020]/b", FilterPathDisplay.revealed("/a/ /b"))
    }

    @Test
    fun revealsNonBreakingAndWideSpaces() {
        // NBSP：Char.isWhitespace 返回 false，只有 isSpaceChar 能兜住
        assertEquals("/Pictures/[U+00A0]Private", FilterPathDisplay.revealed("/Pictures/\u00A0Private"))
        // 全角空格（表意空格）
        assertEquals("/Pictures/[U+3000]Private", FilterPathDisplay.revealed("/Pictures/\u3000Private"))
        // 图空格
        assertEquals("/Pictures/[U+2007]Private", FilterPathDisplay.revealed("/Pictures/\u2007Private"))
        // 窄不换行空格
        assertEquals("/Pictures/[U+202F]Private", FilterPathDisplay.revealed("/Pictures/\u202FPrivate"))
    }

    @Test
    fun revealsBidiAndZeroWidthFormatCharacters() {
        assertEquals("/Pictures/[U+202E]Private", FilterPathDisplay.revealed("/Pictures/\u202EPrivate"))
        assertEquals("/Pictures/[U+200E]Private", FilterPathDisplay.revealed("/Pictures/\u200EPrivate"))
        assertEquals("/Pictures/[U+FEFF]Private", FilterPathDisplay.revealed("/Pictures/\uFEFFPrivate"))
    }

    @Test
    fun revealsControlCharacters() {
        assertEquals("/Pictures/[U+0001]Private", FilterPathDisplay.revealed("/Pictures/\u0001Private"))
        assertEquals("/Pictures/[U+0009]Private", FilterPathDisplay.revealed("/Pictures/\u0009Private"))
        assertEquals("/Pictures/[U+007F]Private", FilterPathDisplay.revealed("/Pictures/\u007FPrivate"))
    }

    @Test
    fun ordinaryFolderNamesRemainReadable() {
        assertEquals("/Pictures/My Photos/爱好", FilterPathDisplay.revealed("/Pictures/My Photos/爱好"))
        assertEquals("", FilterPathDisplay.revealed(""))
        // 代理对（emoji）不能被拆成两个占位
        assertEquals("/Pictures/\uD83D\uDE00", FilterPathDisplay.revealed("/Pictures/\uD83D\uDE00"))
    }

    @Test
    fun hasHiddenCharactersMatchesTheRevealedForm() {
        assertTrue(FilterPathDisplay.hasHiddenCharacters("/Pictures/\u200BPrivate"))
        assertTrue(FilterPathDisplay.hasHiddenCharacters(" /Pictures"))
        assertFalse(FilterPathDisplay.hasHiddenCharacters("/Pictures/Private"))
        assertFalse(FilterPathDisplay.hasHiddenCharacters(""))
    }
}
