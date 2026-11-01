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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3：QUERY 结果的进程内缓存（避免对同一路径反复通讯）。
 *
 * 关键约束用断言钉住：正负结果有效期不同、`busy` 不入缓存、写事件按路径/目录失效。
 */
class ScanQueryCacheTest {

    private var now = 1_000L
    private val cache = ScanQueryCache(ttlMs = 3_000L, negativeTtlMs = 1_000L, clock = { now })

    private fun answer(
        exists: Boolean = true,
        denied: Boolean = false,
        busy: Boolean = false,
        spath: String? = "/storage/emulated/0/DCIM/a.jpg",
    ) = FuseQueryResult(
        ok = !busy,
        exists = exists,
        denied = denied,
        busy = busy,
        reason = "redirect",
        spath = spath,
        rpath = null,
    )

    @Test
    fun `hit returns the same answer without a second lookup`() {
        val path = "/storage/emulated/0/Pictures/a.jpg"
        cache.put(path, 1000, answer())
        assertNotNull(cache.get(path, 1000))
        assertNull(cache.get(path, 2000)) // uid 不同就是另一个问题
    }

    @Test
    fun `entries expire after the positive ttl`() {
        val path = "/storage/emulated/0/Pictures/a.jpg"
        cache.put(path, 1000, answer())
        now += 3_001
        assertNull(cache.get(path, 1000))
    }

    @Test
    fun `negative answers expire faster`() {
        val path = "/storage/emulated/0/Pictures/b.jpg"
        cache.put(path, 1000, answer(exists = false, spath = null))
        now += 1_001
        assertNull(cache.get(path, 1000))
    }

    @Test
    fun `busy answers are never cached`() {
        val path = "/storage/emulated/0/Pictures/c.jpg"
        cache.put(path, 1000, answer(busy = true))
        assertNull(cache.get(path, 1000))
        assertEquals(0, cache.size())
    }

    @Test
    fun `invalidate drops every uid for the path only`() {
        val path = "/storage/emulated/0/Pictures/a.jpg"
        cache.put(path, 1000, answer())
        cache.put(path, 2000, answer())
        cache.put("/storage/emulated/0/Pictures/b.jpg", 1000, answer())
        assertEquals(2, cache.invalidate(path))
        assertNull(cache.get(path, 1000))
        assertNull(cache.get(path, 2000))
        assertNotNull(cache.get("/storage/emulated/0/Pictures/b.jpg", 1000))
    }

    @Test
    fun `invalidate tree only touches the subtree`() {
        cache.put("/storage/emulated/0/Pictures/x/a.jpg", 1000, answer())
        cache.put("/storage/emulated/0/Pictures/y/b.jpg", 1000, answer())
        assertEquals(1, cache.invalidateTree("/storage/emulated/0/Pictures/x"))
        assertNull(cache.get("/storage/emulated/0/Pictures/x/a.jpg", 1000))
        assertNotNull(cache.get("/storage/emulated/0/Pictures/y/b.jpg", 1000))
    }

    @Test
    fun `stats report hits and invalidations`() {
        val path = "/storage/emulated/0/Pictures/a.jpg"
        cache.put(path, 1000, answer())
        cache.get(path, 1000)
        cache.get("/storage/emulated/0/Pictures/none.jpg", 1000)
        cache.invalidate(path)
        val json = cache.statsJson()
        assertTrue(json.contains("\"hits\":1"))
        assertTrue(json.contains("\"invalidated\":1"))
    }
}
