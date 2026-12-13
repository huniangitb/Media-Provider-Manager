package me.gm.cleaner.plugin.xposed.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FilteringCursor 的下标映射：下推失败时它决定调用方还能看到哪些行。
 *
 * 单测里 android.jar 的 CursorWrapper 构造器是空桩，真的 FilteringCursor 实例化不了，
 * 所以直接测它内部那两个纯函数（行读取 + 判定），用假的 [RowColumns] 提供结果集。
 */
class FilteringCursorTest {

    @Test
    fun keepsOnlyTheAcceptedRowsInTheirOriginalOrder() {
        val rows = FakeColumns(
            Row("/storage/emulated/0/a.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/Private/b.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/c.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/d.jpg", "image/jpeg", 1),
        )

        assertArrayEquals(
            intArrayOf(0, 2, 3),
            FilteringCursor.visibleRowPositions(4, rows, DATA, MIME, MEDIA) { it.data!!.contains("Private") },
        )
    }

    @Test
    fun keepsEveryRowWhenNothingIsRejected() {
        val rows = FakeColumns(
            Row("/storage/emulated/0/a.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/b.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/c.jpg", "image/jpeg", 1),
        )

        assertArrayEquals(
            intArrayOf(0, 1, 2),
            FilteringCursor.visibleRowPositions(3, rows, DATA, MIME, MEDIA) { false },
        )
    }

    @Test
    fun dropsEveryRowWhenEverythingIsRejected() {
        val rows = FakeColumns(
            Row("/storage/emulated/0/a.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/b.jpg", "image/jpeg", 1),
        )

        assertEquals(0, FilteringCursor.visibleRowPositions(2, rows, DATA, MIME, MEDIA) { true }.size)
    }

    @Test
    fun emptyResultSetHasNoVisibleRows() {
        val rows = FakeColumns()

        assertEquals(0, FilteringCursor.visibleRowPositions(0, rows, DATA, MIME, MEDIA) { true }.size)
        assertEquals(0, FilteringCursor.visibleRowPositions(-1, rows, DATA, MIME, MEDIA) { true }.size)
        // 一行都没读，判定器不该被调用
        assertTrue(rows.moves == 0)
    }

    @Test
    fun stopsScanningWhenARowCannotBeRead() {
        val rows = FakeColumns(
            Row("/storage/emulated/0/a.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/b.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/c.jpg", "image/jpeg", 1),
        ).apply { failFrom = 2 }

        // 第 2 行读不到就不再往后扫：已放行的两行照旧返回，不抛异常也不把「读不到」当放行
        assertArrayEquals(
            intArrayOf(0, 1),
            FilteringCursor.visibleRowPositions(3, rows, DATA, MIME, MEDIA) { false },
        )
    }

    @Test
    fun missingColumnsAreReadAsNull() {
        val rows = FakeColumns(Row(null, null, null)).apply { moveToPosition(0) }

        val values = FilteringCursor.readRowValues(rows, -1, -1, -1)

        assertNull(values.data)
        assertNull(values.mimeType)
        assertNull(values.mediaType)
    }

    @Test
    fun nullMediaTypeStaysNullInsteadOfBecomingZero() {
        val rows = FakeColumns(Row("/storage/emulated/0/a.jpg", "video/mp4", null))
            .apply { moveToPosition(0) }

        val values = FilteringCursor.readRowValues(rows, DATA, MIME, MEDIA)

        assertEquals("/storage/emulated/0/a.jpg", values.data)
        assertEquals("video/mp4", values.mimeType)
        // NULL 不能读成 0（0 = 确实不是媒体文件），否则媒体类型白名单会误放行/误拦截
        assertNull(values.mediaType)
        assertTrue(rows.nullChecks > 0)
    }

    @Test
    fun zeroMediaTypeIsNotConfusedWithNull() {
        val rows = FakeColumns(Row("/storage/emulated/0/a.bin", null, 0))
            .apply { moveToPosition(0) }

        val values = FilteringCursor.readRowValues(rows, DATA, MIME, MEDIA)

        assertEquals(0, values.mediaType)
        assertNull(values.mimeType)
    }

    @Test
    fun rejectedRowIsJudgedOnAllThreeColumns() {
        val rows = FakeColumns(
            Row("/storage/emulated/0/Pictures/a.jpg", "image/jpeg", 1),
            Row("/storage/emulated/0/Movies/a.mp4", "video/mp4", 3),
        )
        val seen = mutableListOf<RowValues>()

        val positions = FilteringCursor.visibleRowPositions(2, rows, DATA, MIME, MEDIA) { row ->
            seen += row
            row.mediaType == 3
        }

        assertArrayEquals(intArrayOf(0), positions)
        assertEquals(
            listOf(
                RowValues("/storage/emulated/0/Pictures/a.jpg", "image/jpeg", 1),
                RowValues("/storage/emulated/0/Movies/a.mp4", "video/mp4", 3),
            ),
            seen,
        )
    }

    private class Row(val data: String?, val mimeType: String?, val mediaType: Int?)

    /** 列下标固定为 [_data, mime_type, media_type] */
    private class FakeColumns(vararg rows: Row) : RowColumns {

        private val rows: Array<out Row> = rows

        var position = -1
        var moves = 0
        var nullChecks = 0

        /** 从这里开始的行读不到（模拟窗口游标失效） */
        var failFrom = Int.MAX_VALUE

        override fun moveToPosition(position: Int): Boolean {
            moves++
            if (position >= failFrom || position < 0 || position >= rows.size) {
                this.position = -1
                return false
            }
            this.position = position
            return true
        }

        override fun isNull(columnIndex: Int): Boolean {
            nullChecks++
            return value(columnIndex) == null
        }

        override fun getString(columnIndex: Int): String? = value(columnIndex) as String?

        override fun getInt(columnIndex: Int): Int {
            val value = value(columnIndex) ?: throw AssertionError("NULL 不能用 getInt 读成 0")
            return (value as Number).toInt()
        }

        private fun value(columnIndex: Int): Any? = when (columnIndex) {
            DATA -> rows[position].data
            MIME -> rows[position].mimeType
            MEDIA -> rows[position].mediaType
            else -> throw AssertionError("unexpected column index $columnIndex")
        }
    }

    private companion object {
        const val DATA = 0
        const val MIME = 1
        const val MEDIA = 2
    }
}
