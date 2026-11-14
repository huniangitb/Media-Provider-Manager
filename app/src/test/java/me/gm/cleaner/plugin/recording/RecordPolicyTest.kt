package me.gm.cleaner.plugin.recording

import me.gm.cleaner.plugin.dao.MediaProviderRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordPolicyTest {
    private fun event(now: Long = 1_000_000, data: List<String> = listOf("/one.png")) = MediaProviderRecord(
        0, now, "test.app", 1, 0, data, data.map { "image/png" }, data.map { true })

    @Test
    fun hugeDetailsAndEscapedCharactersStayWithinSerializedBudget() {
        val source = event(data = List(200) { "\u0001\"\\\uD83D\uDE00".repeat(2_000) })
        val result = RecordPolicy.bound(source)!!
        assertTrue(result.detailsTruncated)
        assertTrue(result.data.size <= RecordPolicy.MAX_DETAILS)
        assertTrue(RecordPolicy.detailBytes(result) <= RecordPolicy.MAX_DETAIL_BYTES)
        assertEquals(result.data.size, result.intercepted.size)
        assertTrue(result.intercepted.all { it })
        // 原记录不能被就地修改
        assertEquals(200, source.data.size)
    }

    @Test
    fun detailsAreClippedPerEntryNotDroppedSilently() {
        val longPath = "/storage/emulated/0/" + "a".repeat(2_000)
        val result = RecordPolicy.bound(event(data = List(4) { longPath }))!!
        assertTrue(result.detailsTruncated)
        assertEquals(4, result.data.size)
        result.data.forEach { assertEquals(RecordPolicy.MAX_PATH_BYTES, it.toByteArray(Charsets.UTF_8).size) }
    }

    @Test
    fun clippingDoesNotSplitUnicodeOrWalkTheWholeHugeString() {
        assertEquals("汉\uD83D\uDE00", RecordPolicy.clip("汉\uD83D\uDE00字", 7))
        assertEquals("汉", RecordPolicy.clip("汉\uD83D\uDE00字", 6))
        assertEquals("abc", RecordPolicy.clip("abcdef", 3))
    }

    @Test
    fun malformedAlignedDataAndOversizedPackageAreRejected() {
        assertNull(RecordPolicy.bound(event().copy(intercepted = emptyList())))
        assertNull(RecordPolicy.bound(event().copy(mimeType = emptyList())))
        assertNull(RecordPolicy.bound(event().copy(packageName = "x".repeat(10_000))))
        assertNull(RecordPolicy.bound(event().copy(packageName = " ")))
        assertNull(RecordPolicy.bound(event().copy(operation = 3)))
    }

    @Test
    fun boundNormalisesCountersAndKeepsSingleEventRecordsUntouched() {
        val result = RecordPolicy.bound(event().copy(eventCount = 0, lastTimeMillis = 0))!!
        assertEquals(1, result.eventCount)
        assertEquals(1_000_000, result.lastTimeMillis)
        assertFalse(result.detailsTruncated)
        assertEquals(listOf("/one.png"), result.data)
    }

    @Test
    fun auxiliaryLimitPreservesOffsetAndNeverExpandsCallerLimit() {
        assertEquals("17", RecordPolicy.capSqlLimit(null, 17))
        assertEquals("17", RecordPolicy.capSqlLimit("  ", 17))
        assertEquals("5 OFFSET 12", RecordPolicy.capSqlLimit("5 OFFSET 12", 17))
        assertEquals("17 OFFSET 12", RecordPolicy.capSqlLimit("12,1000", 17))
        assertEquals("0", RecordPolicy.capSqlLimit("0", 17))
        assertEquals("17", RecordPolicy.capSqlLimit("-1", 17))
        assertNull(RecordPolicy.capSqlLimit("10; DELETE FROM x", 17))
        assertNull(RecordPolicy.capSqlLimit("999999999999999999999999999999", 17))
        // 负数 count 表示「不限行数」：只压到采样上限，偏移照旧保留
        assertEquals("17 OFFSET 5", RecordPolicy.capSqlLimit("-1 OFFSET 5", 17))
    }

    @Test
    fun mergeKeepsCountsAndPrefersTheSampleWithDetails() {
        val first = event(1_000_000).copy(
            aggregateKey = "k", sampleKind = RecordPolicy.SAMPLE_NONE,
            data = emptyList(), mimeType = emptyList(), intercepted = emptyList(), eventCount = 3,
        )
        val second = event(1_000_500).copy(aggregateKey = "k", sampleKind = RecordPolicy.SAMPLE_DETAILS)
        val merged = RecordPolicy.merge(first, second)
        assertEquals(4, merged.eventCount)
        assertEquals(1_000_000, merged.timeMillis)
        assertEquals(1_000_500, merged.lastTimeMillis)
        assertEquals(listOf("/one.png"), merged.data)
    }

    @Test(expected = IllegalArgumentException::class)
    fun mergeRefusesDifferentAggregateGroups() {
        RecordPolicy.merge(event().copy(aggregateKey = "a"), event().copy(aggregateKey = "b"))
    }
}
