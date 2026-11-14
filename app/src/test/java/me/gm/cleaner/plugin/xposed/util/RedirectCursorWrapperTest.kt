package me.gm.cleaner.plugin.xposed.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 反向重定向要改哪些列：结果集里 _data 可能重复出现（hook 会补一列给过滤与记录用），
 * 只改其中一个下标，调用方读到的那一列仍是 target 路径。
 */
class RedirectCursorWrapperTest {

    @Test
    fun everyDataColumnIsRewritten() {
        assertEquals(
            linkedSetOf(0, 1),
            RedirectCursorWrapper.dataColumnIndices(arrayOf("_data", "_data", "mime_type")),
        )
    }

    @Test
    fun dataColumnNameIsCaseInsensitive() {
        assertEquals(
            linkedSetOf(1),
            RedirectCursorWrapper.dataColumnIndices(arrayOf("_id", "_DATA")),
        )
    }

    @Test
    fun noDataColumnMeansNothingToRewrite() {
        assertEquals(
            emptySet<Int>(),
            RedirectCursorWrapper.dataColumnIndices(arrayOf("_id", "mime_type")),
        )
        assertEquals(emptySet<Int>(), RedirectCursorWrapper.dataColumnIndices(null))
    }
}
