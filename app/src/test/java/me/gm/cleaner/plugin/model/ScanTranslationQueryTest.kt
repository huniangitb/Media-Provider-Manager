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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2b：daemon 权威翻译的决策表（FUSE-EVENTS.md v5 §4 的六类响应）。
 *
 * 断言的是「哪一类响应会导致改写」，而不是翻译算法本身 —— 翻译规则在 daemon 里。
 */
class ScanTranslationQueryTest {

    private val original = "/storage/emulated/0/Pictures/a.jpg"

    private fun answer(
        ok: Boolean = true,
        exists: Boolean = true,
        denied: Boolean = false,
        busy: Boolean = false,
        reason: String = "redirect",
        spath: String? = null,
    ) = FuseQueryResult(ok, exists, denied, busy, reason, spath, null)

    @Test
    fun `redirect answer rewrites to daemon spath`() {
        val d = ScanTranslation.decideWithQuery(
            original,
            answer(spath = "/storage/emulated/0/DCIM/a.jpg"),
        )
        assertTrue(d.rewritten)
        assertEquals("/storage/emulated/0/DCIM/a.jpg", d.path)
        assertEquals(ScanTranslation.REASON_QUERY_REDIRECT, d.reason)
    }

    @Test
    fun `identity translation passes through`() {
        val d = ScanTranslation.decideWithQuery(original, answer(spath = original))
        assertFalse(d.rewritten)
        assertEquals(ScanTranslation.REASON_PASSTHROUGH, d.reason)
    }

    @Test
    fun `missing target passes through`() {
        val d = ScanTranslation.decideWithQuery(original, answer(exists = false))
        assertFalse(d.rewritten)
        assertEquals(ScanTranslation.REASON_MISSING_TARGET, d.reason)
    }

    @Test
    fun `denied answer never scans`() {
        val d = ScanTranslation.decideWithQuery(original, answer(denied = true, reason = "ro"))
        assertFalse(d.rewritten)
        assertEquals(ScanTranslation.REASON_DENIED, d.reason)
    }

    @Test
    fun `unknown path is not a failure`() {
        val d = ScanTranslation.decideWithQuery(original, answer(ok = false, spath = null))
        assertFalse(d.rewritten)
        assertEquals(ScanTranslation.REASON_NO_RULE, d.reason)
    }

    @Test
    fun `busy answer defers to caller`() {
        val d = ScanTranslation.decideWithQuery(original, answer(busy = true, spath = null))
        assertFalse(d.rewritten)
        assertEquals(ScanTranslation.REASON_BUSY, d.reason)
    }

    @Test
    fun `blank path passes through`() {
        val d = ScanTranslation.decideWithQuery("", answer(spath = "/storage/emulated/0/DCIM/x.jpg"))
        assertFalse(d.rewritten)
        assertEquals(ScanTranslation.REASON_PASSTHROUGH, d.reason)
    }

    @Test
    fun `exists with empty spath passes through`() {
        val d = ScanTranslation.decideWithQuery(original, answer(spath = null))
        assertFalse(d.rewritten)
        assertEquals(ScanTranslation.REASON_PASSTHROUGH, d.reason)
    }

    private fun adjudicated(
        rule: String,
        spath: String? = null,
        scope: String = "app",
    ) = FuseQueryResult(
        ok = true,
        exists = true,
        denied = false,
        busy = false,
        reason = "none",
        spath = spath,
        rpath = null,
        scope = scope,
        rule = rule,
    )

    @Test
    fun `allow verdict suppresses any rewrite`() {
        // daemon 说这条路径是显式放行的：落点就是入参本身。这里连"spath 不同"的
        // 坏帧也一并按放行处理——放行是最终裁决，本地规则与翻译都不许再改它。
        val d = ScanTranslation.decideWithQuery(
            original,
            adjudicated(ScanTranslation.RULE_ALLOW, spath = "/storage/emulated/0/DCIM/a.jpg"),
        )
        assertFalse(d.rewritten)
        assertEquals(original, d.path)
        assertEquals(ScanTranslation.REASON_ALLOW, d.reason)
    }

    @Test
    fun `allow verdict is reported even when spath is identical`() {
        val d = ScanTranslation.decideWithQuery(original, adjudicated(ScanTranslation.RULE_ALLOW, original))
        assertFalse(d.rewritten)
        assertEquals(ScanTranslation.REASON_ALLOW, d.reason)
    }

    @Test
    fun `missing attribution keeps the old reasons`() {
        // 旧 daemon 不带 scope/rule：归因字段为空，判定必须与引入归因之前完全一致
        val same = ScanTranslation.decideWithQuery(original, adjudicated("", spath = original))
        assertEquals(ScanTranslation.REASON_PASSTHROUGH, same.reason)
        val moved = ScanTranslation.decideWithQuery(
            original,
            adjudicated("", spath = "/storage/emulated/0/DCIM/a.jpg"),
        )
        assertTrue(moved.rewritten)
        assertEquals(ScanTranslation.REASON_QUERY_REDIRECT, moved.reason)
    }
}
