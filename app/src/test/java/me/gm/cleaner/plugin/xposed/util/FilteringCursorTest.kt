package me.gm.cleaner.plugin.xposed.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * FilteringCursor 的下标映射：下推失败时它决定调用方还能看到哪些行。
 */
class FilteringCursorTest {

    @Test
    fun keepsOnlyTheAcceptedRowsInTheirOriginalOrder() {
        assertArrayEquals(
            intArrayOf(0, 2, 3),
            FilteringCursor.visibleRowPositions(4) { index -> index == 1 },
        )
    }

    @Test
    fun keepsEveryRowWhenNothingIsRejected() {
        assertArrayEquals(
            intArrayOf(0, 1, 2),
            FilteringCursor.visibleRowPositions(3) { false },
        )
    }

    @Test
    fun dropsEveryRowWhenEverythingIsRejected() {
        assertEquals(0, FilteringCursor.visibleRowPositions(5) { true }.size)
    }

    @Test
    fun emptyResultSetHasNoVisibleRows() {
        assertEquals(0, FilteringCursor.visibleRowPositions(0) { true }.size)
    }
}
