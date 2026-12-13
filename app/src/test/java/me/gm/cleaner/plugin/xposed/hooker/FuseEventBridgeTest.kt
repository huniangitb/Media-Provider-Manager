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
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class FuseEventBridgeTest {
    private val scans = LinkedBlockingQueue<String>()

    private fun bridge(resolve: (String) -> String): FuseEventBridge = FuseEventBridge(
        context = ContextWrapper(null),
        queryClient = ScanQueryClient(transport = { path, _, _ ->
            """{"ok":1,"exists":1,"spath":"${resolve(path)}"}"""
        }),
        templates = { error("unexpected local lookup") },
        enabled = { true },
        scanner = { scans.offer(it) },
        minScanIntervalMs = 0,
        clock = { 1000L },
    )

    private fun FuseEventBridge.refresh(name: String) {
        onFuseEvent("""{"type":"media_refresh","uid":1,"spath":"/view/$name"}""".toByteArray())
    }

    @Test
    fun `rename sources deduplicate after translation within each batch`() {
        val bridge = bridge { path ->
            when (path) {
                "/view/a", "/view/b" -> "/real/first/" + path.substringAfterLast('/')
                "/view/c" -> "/real/second/c"
                else -> path
            }
        }
        bridge.start()
        try {
            repeat(2) {
                for (name in listOf("a", "b", "c")) {
                    bridge.onFuseEvent(
                        """{"type":"write_done","uid":1,"spath":"/dest/$name","src_spath":"/view/$name"}""".toByteArray(),
                    )
                }
                bridge.refresh("done")
                assertEquals("/real/first", scans.poll(5, TimeUnit.SECONDS))
                assertEquals("/real/second", scans.poll(5, TimeUnit.SECONDS))
                assertEquals("/view/done", scans.poll(5, TimeUnit.SECONDS))
            }
        } finally {
            bridge.stop()
        }
    }

    @Test
    fun `stop during translation cancels old scan and restart processes new frames`() {
        val started = CountDownLatch(1)
        val bridge = bridge { path ->
            if (path == "/view/old") {
                started.countDown()
                try {
                    CountDownLatch(1).await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    // 模拟查询在 stop 中断后仍返回结果。
                }
            }
            path
        }
        bridge.start()
        try {
            bridge.refresh("old")
            assertTrue(started.await(5, TimeUnit.SECONDS))
            bridge.stop()
            assertFalse(bridge.isRunning)
            bridge.refresh("stopped")
            bridge.start()
            bridge.refresh("new")
            assertEquals("/view/new", scans.poll(5, TimeUnit.SECONDS))
        } finally {
            bridge.stop()
        }
    }
}
