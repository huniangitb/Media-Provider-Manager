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

    @Test
    fun dataColumnIndicesAreComputedOnlyOncePerCursor() {
        val cache = DataColumnIndexCache()
        var reads = 0
        val columnNames = { reads++; arrayOf("_id", "_data", "mime_type") }

        assertEquals(linkedSetOf(1), cache.get(columnNames))
        assertEquals(linkedSetOf(1), cache.get(columnNames))
        assertEquals(linkedSetOf(1), cache.get(columnNames))
        assertEquals(1, reads)
    }

    @Test
    fun emptyIndexSetIsCachedToo() {
        // 没有 _data 的结果集同样只算一次：否则每次 getString/getBlob 都要重新读列名
        val cache = DataColumnIndexCache()
        var reads = 0
        val columnNames = { reads++; arrayOf("_id", "mime_type") }

        assertEquals(emptySet<Int>(), cache.get(columnNames))
        assertEquals(emptySet<Int>(), cache.get(columnNames))
        assertEquals(1, reads)
    }

    @Test
    fun nullColumnNamesAreCachedAsEmptySet() {
        val cache = DataColumnIndexCache()
        var reads = 0

        // 读列名抛异常时调用方折成 null → 空集合，这个空结果也要被记住
        assertEquals(emptySet<Int>(), cache.get { reads++; null })
        assertEquals(emptySet<Int>(), cache.get { reads++; null })
        assertEquals(1, reads)
    }
}
