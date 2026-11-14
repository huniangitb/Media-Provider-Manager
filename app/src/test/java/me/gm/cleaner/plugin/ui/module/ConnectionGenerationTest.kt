package me.gm.cleaner.plugin.ui.module

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 连接代际的判定规则。
 *
 * 界面靠这个值决定要不要重新登记服务端观察者：同一个连接重复登记只是覆盖同一条，
 * 换一个连接则完全没有共享。判错的后果是页面停在旧连接上不再收到变更通知。
 */
class ConnectionGenerationTest {

    @Test
    fun startsAtZero() {
        assertEquals(0L, ConnectionGeneration().generation.value)
    }

    @Test
    fun sameConnectionDoesNotAdvanceGeneration() {
        val tracker = ConnectionGeneration()
        val connection = Any()
        assertTrue(tracker.connected(connection))
        assertFalse(tracker.connected(connection))
        assertEquals(1L, tracker.generation.value)
    }

    @Test
    fun newConnectionAdvancesGeneration() {
        val tracker = ConnectionGeneration()
        assertTrue(tracker.connected(Any()))
        assertTrue(tracker.connected(Any()))
        assertEquals(2L, tracker.generation.value)
    }

    @Test
    fun missingConnectionIsNotAGenerationChange() {
        val tracker = ConnectionGeneration()
        assertFalse(tracker.connected(null))
        tracker.connected(Any())
        // 查询没拿到 binder 只是这一次没拿到，不代表手上的连接已经作废
        assertFalse(tracker.connected(null))
        assertEquals(1L, tracker.generation.value)
    }

    @Test
    fun disconnectAdvancesSoObserversReregister() {
        val tracker = ConnectionGeneration()
        val connection = Any()
        tracker.connected(connection)
        tracker.disconnected()
        assertEquals(2L, tracker.generation.value)
        // 断线后重新拿到同一个对象也要再登记一次：旧登记已经随旧服务消失
        assertTrue(tracker.connected(connection))
        assertEquals(3L, tracker.generation.value)
    }

    @Test
    fun repeatedDisconnectsKeepAdvancing() {
        val tracker = ConnectionGeneration()
        tracker.disconnected()
        tracker.disconnected()
        assertEquals(2L, tracker.generation.value)
    }

    @Test
    fun concurrentConnectionsAreCountedExactly() {
        val tracker = ConnectionGeneration()
        val threads = 8
        val perThread = 50
        val accepted = AtomicInteger()
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val start = CountDownLatch(1)
            val tasks = (1..threads).map {
                pool.submit {
                    start.await()
                    repeat(perThread) {
                        if (tracker.connected(Any())) accepted.incrementAndGet()
                    }
                }
            }
            start.countDown()
            tasks.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        val total = (threads * perThread).toLong()
        assertEquals(total, accepted.get().toLong())
        assertEquals(total, tracker.generation.value)
    }
}
