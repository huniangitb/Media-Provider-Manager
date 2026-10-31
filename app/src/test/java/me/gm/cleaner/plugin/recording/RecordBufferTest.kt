package me.gm.cleaner.plugin.recording

import me.gm.cleaner.plugin.dao.MediaProviderRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordBufferTest {
    private fun event(now: Long = 1_000_000, data: List<String> = listOf("/one.png")) = MediaProviderRecord(
        0, now, "test.app", 1, 0, data, data.map { "image/png" }, data.map { true })

    @Test
    fun repeatQueriesKeepCountsAndOnlyOneClearlyIdentifiedSample() {
        val buffer = RecordBuffer(true, "session")
        repeat(20_000) {
            val ticket = buffer.query("test.app", 1, true, 1_000_000)!!
            assertEquals(it == 0, ticket.capture)
            val record = if (ticket.capture) {
                event()
            } else {
                event().copy(
                    data = emptyList(), mimeType = emptyList(), intercepted = emptyList(),
                    sampleKind = RecordPolicy.SAMPLE_NONE,
                )
            }
            assertTrue(buffer.offer(record, ticket))
        }
        val row = buffer.drain().single()
        assertEquals(20_000, row.eventCount)
        assertEquals(listOf("/one.png"), row.data)
        assertEquals(listOf(true), row.intercepted)
    }

    @Test
    fun concurrentFirstSampleArrivingLateReplacesOnlyMissingDetails() {
        val buffer = RecordBuffer(true)
        val first = buffer.query("test.app", 1, true, 1_000_000)!!
        val second = buffer.query("test.app", 1, true, 1_000_001)!!
        buffer.offer(
            event(1_000_001).copy(
                data = emptyList(), mimeType = emptyList(), intercepted = emptyList(), sampleKind = 0,
            ),
            second,
        )
        buffer.offer(event(), first)
        val row = buffer.drain().single()
        assertEquals(2, row.eventCount)
        assertEquals(1_000_000, row.sampleTimeMillis)
        assertEquals(1_000_001, row.lastTimeMillis)
        assertEquals(listOf(true), row.intercepted)
    }

    @Test
    fun windowAndFilterChangesCannotMergeDifferentGroups() {
        val buffer = RecordBuffer(true)
        val a = buffer.query("test.app", 1, true, 59_999)!!
        val b = buffer.query("test.app", 1, true, 60_000)!!
        val c = buffer.query("test.app", 1, false, 60_000)!!
        val d = buffer.query("other.app", 1, true, 60_000)!!
        assertEquals(4, setOf(a.key, b.key, c.key, d.key).size)
        assertTrue(listOf(a, b, c, d).all { it.capture })
    }

    @Test
    fun clearAndDisableInvalidateInflightSamplesAndQueuedWork() {
        val buffer = RecordBuffer(true)
        val old = buffer.query("test.app", 1, true, 1_000_000)!!
        buffer.offer(event(), old)
        buffer.reset()
        assertFalse(buffer.offer(event(), old))
        assertTrue(buffer.drain().isEmpty())
        val current = buffer.query("test.app", 1, true, 1_000_000)!!
        assertNotEquals(old.key, current.key)
        buffer.setEnabled(false)
        assertFalse(buffer.offer(event(), current))
        assertNull(buffer.query("test.app", 1, true, 1_000_000))
        buffer.setEnabled(true)
        assertTrue(buffer.query("test.app", 1, true, 1_000_000)!!.capture)
    }

    @Test
    fun pendingQueueHasAHardBoundUnderDistinctFloods() {
        val buffer = RecordBuffer(true)
        repeat(10_000) { buffer.offer(event().copy(operation = 1)) }
        var rows = 0
        while (buffer.hasPending()) rows += buffer.drain().size
        assertEquals(RecordPolicy.MAX_PENDING, rows)
        assertEquals((10_000 - RecordPolicy.MAX_PENDING).toLong(), buffer.dropped)
    }

    @Test
    fun drainIsBoundedByWriteBatch() {
        val buffer = RecordBuffer(true)
        repeat(40) { buffer.offer(event().copy(operation = 1)) }
        assertEquals(RecordPolicy.WRITE_BATCH, buffer.drain().size)
        assertEquals(RecordPolicy.WRITE_BATCH, buffer.drain().size)
        assertEquals(8, buffer.drain().size)
        assertFalse(buffer.hasPending())
    }

    @Test
    fun oversizedPackageNameIsNotSampled() {
        val buffer = RecordBuffer(true)
        assertNull(buffer.query("p".repeat(257), 1, true, 1_000_000))
        assertTrue(buffer.drain().isEmpty())
    }

    @Test
    fun disabledBufferNeverAcceptsWork() {
        val buffer = RecordBuffer(false)
        assertNull(buffer.query("test.app", 1, true, 1_000_000))
        assertFalse(buffer.offer(event()))
        assertEquals(0L, buffer.dropped)
    }

    @Test
    fun concurrentProducersDoNotLoseAcceptedAggregateCounts() {
        val buffer = RecordBuffer(true)
        val threads = List(8) {
            Thread {
                repeat(500) {
                    val ticket = buffer.query("test.app", 1, true, 1_000_000)!!
                    buffer.offer(event(), ticket)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(4_000, buffer.drain().single().eventCount)
    }
}
