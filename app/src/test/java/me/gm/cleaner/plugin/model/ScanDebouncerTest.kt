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
package me.gm.cleaner.plugin.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3：按父目录去抖 + 上限（FUSE-EVENTS.md v5 §5 的 P3 消费端）。
 *
 * 断言的是「扫几次、什么时候扫、扫哪些路径」——这三件事决定了补扫到底是省事还是
 * 把 MediaProvider 打满。时间由测试给，不需要真实等待。
 */
class ScanDebouncerTest {

    private val debouncer = ScanDebouncer(debounceMs = 2_000L, maxDelayMs = 5_000L, maxDirs = 3)

    private fun request(path: String, uid: Int = 10086) =
        ScanDebouncer.Request(path = path, uid = uid, pkg = "com.foo")

    @Test
    fun `events in the same directory collapse into one batch`() {
        assertTrue(debouncer.offer(request("/storage/emulated/0/Pictures/a.jpg"), 0L))
        assertTrue(debouncer.offer(request("/storage/emulated/0/Pictures/b.jpg"), 500L))
        assertNull(debouncer.pollDue(2_499L))
        val batch = debouncer.pollDue(2_500L)!!
        assertEquals("/storage/emulated/0/Pictures", batch.dir)
        assertEquals(
            listOf("/storage/emulated/0/Pictures/a.jpg", "/storage/emulated/0/Pictures/b.jpg"),
            batch.requests.map { it.path },
        )
        assertEquals(0, debouncer.pendingDirs())
    }

    @Test
    fun `later writes extend the window`() {
        debouncer.offer(request("/storage/emulated/0/Pictures/a.jpg"), 0L)
        debouncer.offer(request("/storage/emulated/0/Pictures/b.jpg"), 1_500L)
        assertNull(debouncer.pollDue(2_000L)) // 窗口被续到 3.5s
        assertNotNull(debouncer.pollDue(3_500L))
    }

    @Test
    fun `continuous writes cannot postpone past max delay`() {
        var now = 0L
        repeat(10) {
            debouncer.offer(request("/storage/emulated/0/Pictures/$it.jpg"), now)
            now += 1_000L
        }
        // firstAt=0 → 最迟 5000ms 必须可取出，即使一直在续命
        assertNotNull(debouncer.pollDue(5_000L))
    }

    @Test
    fun `different directories are independent`() {
        debouncer.offer(request("/storage/emulated/0/Pictures/a.jpg"), 0L)
        debouncer.offer(request("/storage/emulated/0/DCIM/b.jpg"), 3_000L)
        val first = debouncer.pollDue(2_000L)!!
        assertEquals("/storage/emulated/0/Pictures", first.dir)
        assertNull(debouncer.pollDue(4_999L))
        val second = debouncer.pollDue(5_000L)!!
        assertEquals("/storage/emulated/0/DCIM", second.dir)
    }

    @Test
    fun `directory overflow drops new directories but keeps counting`() {
        debouncer.offer(request("/a/1.jpg"), 0L)
        debouncer.offer(request("/b/1.jpg"), 0L)
        debouncer.offer(request("/c/1.jpg"), 0L)
        assertFalse(debouncer.offer(request("/d/1.jpg"), 0L))
        assertEquals(1, debouncer.dropped())
        assertEquals(3, debouncer.pendingDirs())
    }

    @Test
    fun `next due reports the earliest deadline`() {
        assertEquals(-1L, debouncer.nextDueIn(0L))
        debouncer.offer(request("/a/1.jpg"), 1_000L)
        assertEquals(2_000L, debouncer.nextDueIn(1_000L))
        assertEquals(0L, debouncer.nextDueIn(9_999L))
    }

    @Test
    fun `parent scan intent wins when the same path is queued twice`() {
        debouncer.offer(request("/a/1.jpg"), 0L)
        debouncer.offer(
            ScanDebouncer.Request("/a/1.jpg", 10086, "com.foo", scanParent = true),
            100L,
        )
        val batch = debouncer.pollDue(2_100L)!!
        assertEquals(1, batch.requests.size)
        assertTrue(batch.requests[0].scanParent)
    }

    @Test
    fun `urgent request is due in the same tick`() {
        debouncer.offer(request("/storage/emulated/0/Movies/a.mp4"), 0L)
        debouncer.offer(
            ScanDebouncer.Request(
                "/storage/emulated/0/Movies/b.mp4",
                10086,
                "com.foo",
                urgent = true,
            ),
            10L,
        )
        // 同一目录：紧急请求把整批拉到当下，普通请求的 2s 静默窗口不再等
        val batch = debouncer.pollDue(10L)!!
        assertEquals(2, batch.requests.size)
        assertNull(debouncer.pollDue(9_999L))
    }

    @Test
    fun `urgent flag survives a later ordinary request`() {
        debouncer.offer(
            ScanDebouncer.Request("/a/1.jpg", 10086, "com.foo", urgent = true),
            0L,
        )
        debouncer.offer(request("/a/1.jpg"), 100L)
        val batch = debouncer.pollDue(100L)!!
        assertTrue(batch.requests[0].urgent)
    }

    @Test
    fun `parent scan intent keeps the urgent flag`() {
        debouncer.offer(
            ScanDebouncer.Request("/a/1.jpg", 10086, "com.foo", scanParent = true, urgent = true),
            0L,
        )
        debouncer.offer(request("/a/1.jpg"), 100L)
        val batch = debouncer.pollDue(100L)!!
        assertTrue(batch.requests[0].scanParent)
        assertTrue(batch.requests[0].urgent)
    }

    @Test
    fun `same path written twice keeps one request`() {
        debouncer.offer(request("/a/1.jpg", uid = 1), 0L)
        debouncer.offer(request("/a/1.jpg", uid = 2), 100L)
        val batch = debouncer.pollDue(2_100L)!!
        assertEquals(1, batch.requests.size)
        assertEquals(2, batch.requests[0].uid) // 后写者覆盖：以最后一次写入的身份查询
    }
}
