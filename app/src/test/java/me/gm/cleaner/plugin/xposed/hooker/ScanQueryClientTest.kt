/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package me.gm.cleaner.plugin.xposed.hooker

import me.gm.cleaner.plugin.model.FuseQueryResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * P2b：通道熔断与失败语义（v5 R1/R2）。
 *
 * 关键点：只有「超时/连不上/坏响应」计入熔断；ok=0、denied=1、busy=1 都是 daemon 正常作答。
 */
class ScanQueryClientTest {

    private var now = 1_000L
    private val clock = { now }

    private fun client(transport: (String, Int, Int) -> String?) =
        ScanQueryClient(clock = clock, transport = transport)

    private val okJson =
        """{"v":1,"seq":1,"ok":1,"exists":1,"denied":0,"reason":"redirect","spath":"/storage/emulated/0/DCIM/a.jpg","rpath":"/data/media/0/DCIM/a.jpg","vol":"external_primary"}"""

    @Test
    fun `parses daemon answer`() {
        val c = client { _, _, _ -> okJson }
        val r: FuseQueryResult? = c.query("/storage/emulated/0/Pictures/a.jpg", 10123)
        assertNotNull(r)
        assertTrue(r!!.ok)
        assertEquals("/storage/emulated/0/DCIM/a.jpg", r.spath)
        assertTrue(c.available)
    }

    @Test
    fun `five consecutive timeouts open the breaker`() {
        var calls = 0
        val c = client { _, _, _ -> calls++; null }
        repeat(ScanQueryClient.FAILURE_THRESHOLD) {
            assertNull(c.query("/storage/emulated/0/Pictures/a.jpg", 1))
        }
        assertFalse(c.available)
        // 熔断期内不再打通道（否则每次扫描都白等一个超时）
        val before = calls
        assertNull(c.query("/storage/emulated/0/Pictures/a.jpg", 1))
        assertEquals(before, calls)
    }

    @Test
    fun `answer started before breaker opened cannot end cooldown`() {
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val c = client { path, _, _ ->
            if (path == "/slow") {
                started.countDown()
                if (resume.await(5, TimeUnit.SECONDS)) okJson else null
            } else null
        }
        val slow = Thread { c.query("/slow", 1) }.apply { start() }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(ScanQueryClient.FAILURE_THRESHOLD) { c.query("/failure", 1) }
            assertFalse(c.available)
        } finally {
            resume.countDown()
            slow.join(5000)
        }
        assertFalse(slow.isAlive)
        assertTrue(c.statusJson().contains("\"answered\":1"))
        assertFalse(c.available)
        now += ScanQueryClient.COOLDOWN_MS
        assertTrue(c.available)
    }

    @Test
    fun `breaker closes after cooldown`() {
        val c = client { _, _, _ -> null }
        repeat(ScanQueryClient.FAILURE_THRESHOLD) { c.query("/storage/emulated/0/Pictures/a.jpg", 1) }
        assertFalse(c.available)
        now += ScanQueryClient.COOLDOWN_MS + 1
        assertTrue(c.available)
    }

    @Test
    fun `ok zero is a normal answer, not a failure`() {
        val c = client { _, _, _ -> """{"v":1,"seq":1,"ok":0}""" }
        repeat(20) { assertNotNull(c.query("/storage/emulated/0/Pictures/a.jpg", 1)) }
        assertTrue(c.available)
    }

    @Test
    fun `busy answer does not trip the breaker`() {
        val c = client { _, _, _ -> """{"v":1,"seq":1,"busy":1}""" }
        repeat(10) {
            val r = c.query("/storage/emulated/0/Pictures/a.jpg", 1)
            assertTrue(r!!.busy)
        }
        assertTrue(c.available)
    }

    @Test
    fun `transport throwing is treated as timeout`() {
        val c = client { _, _, _ -> throw UnsatisfiedLinkError("libnsp_bridge.so not found") }
        repeat(ScanQueryClient.FAILURE_THRESHOLD) { assertNull(c.query("/storage/emulated/0/Pictures/a.jpg", 1)) }
        assertFalse(c.available)
    }

    @Test
    fun `status json carries counters`() {
        val c = client { _, _, _ -> okJson }
        c.query("/storage/emulated/0/Pictures/a.jpg", 1)
        val json = c.statusJson()
        assertTrue(json.contains("\"available\":true"))
        assertTrue(json.contains("\"queries\":1"))
    }
}
