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
 * P3：`nsp_fs_events` 帧解析（FUSE-EVENTS.md v5 §3）。
 *
 * 解析层是事件通道唯一会「误判事实」的地方：把坏帧当成 write_done 会去扫一条不存在
 * 的路径，把 `write_denied` 当成写完成会在相册里凭空造行。所以逐字段验证。
 */
class FuseEventTest {

    @Test
    fun `parses write done with all optional fields`() {
        val event = FuseEvent.parse(
            """{"v":1,"seq":10232,"ts":1761971234601,"type":"write_done","vol":"external_primary",""" +
                """"uid":10337,"pkg":"com.larus.nova","op":"rename",""" +
                """"vpath":"/Pictures/a.jpg","spath":"/storage/emulated/0/Pictures/a.jpg",""" +
                """"rpath":"/data/media/0/Pictures/a.jpg",""" +
                """"src_vpath":"/Pictures/.tmp/a.jpg","src_spath":"/storage/emulated/0/Pictures/.tmp/a.jpg"}"""
        )!!
        assertEquals(FuseEvent.TYPE_WRITE_DONE, event.type)
        assertTrue(event.isWriteDone)
        assertFalse(event.isPing)
        assertEquals(10232L, event.seq)
        assertEquals(10337, event.uid)
        assertEquals("com.larus.nova", event.pkg)
        assertEquals("rename", event.op)
        assertEquals("/storage/emulated/0/Pictures/a.jpg", event.spath)
        assertEquals("/data/media/0/Pictures/a.jpg", event.rpath)
        assertEquals("/storage/emulated/0/Pictures/.tmp/a.jpg", event.srcSpath)
    }

    @Test
    fun `parses write denied without rpath`() {
        val event = FuseEvent.parse(
            """{"v":1,"seq":7,"ts":1,"type":"write_denied","uid":10086,"pkg":"com.foo","op":"create",""" +
                """"vpath":"/Pictures/b.jpg","spath":"/storage/emulated/0/Pictures/b.jpg","errno":"EROFS"}"""
        )!!
        assertTrue(event.isWriteDenied)
        assertFalse(event.isWriteDone)
        assertEquals("EROFS", event.errno)
        assertNull(event.rpath)
        assertNull(event.srcSpath)
    }

    @Test
    fun `parses ping with dropped counter`() {
        val event = FuseEvent.parse("""{"v":1,"seq":9,"ts":2,"type":"ping","dropped":3}""")!!
        assertTrue(event.isPing)
        assertEquals(3, event.dropped)
        assertEquals(-1, event.uid)
    }

    @Test
    fun `rejects garbage and frameless payloads`() {
        assertNull(FuseEvent.parse(null))
        assertNull(FuseEvent.parse(""))
        assertNull(FuseEvent.parse("not json"))
        assertNull(FuseEvent.parse("""{"seq":1}"""))
    }

    @Test
    fun `parses media refresh with reason and media class`() {
        val event = FuseEvent.parse(
            """{"v":1,"seq":7,"ts":5,"type":"media_refresh","vol":"external_primary",""" +
                """"uid":10123,"pkg":"com.foo","reason":"redirect_write","media":"image",""" +
                """"vpath":"/Pictures/a.jpg","spath":"/storage/emulated/0/Pictures/a.jpg",""" +
                """"rpath":"/data/media/0/DCIM/a.jpg"}"""
        )!!
        assertTrue(event.isMediaRefresh)
        assertFalse(event.isWriteDone)
        assertEquals("redirect_write", event.reason)
        assertEquals("image", event.media)
        assertEquals("/storage/emulated/0/Pictures/a.jpg", event.spath)
        assertEquals("/data/media/0/DCIM/a.jpg", event.rpath)
    }

    @Test
    fun `media refresh without spath is not scannable`() {
        // 没有 spath 就没有扫描目标：帧本身合法，但消费端必须认得出"扫不了"
        val event = FuseEvent.parse(
            """{"v":1,"seq":8,"ts":6,"type":"media_refresh","uid":1,"reason":"ftp_upload"}"""
        )!!
        assertNull(event.spath)
        assertEquals("ftp_upload", event.reason)
        assertNull(event.media)
    }

    @Test
    fun `treats empty strings as absent`() {
        val event = FuseEvent.parse(
            """{"v":1,"seq":1,"ts":1,"type":"write_done","uid":1,"pkg":"","op":"create",""" +
                """"vpath":"/x","spath":"","rpath":""}"""
        )!!
        assertNull(event.spath)
        assertNull(event.rpath)
    }
}
