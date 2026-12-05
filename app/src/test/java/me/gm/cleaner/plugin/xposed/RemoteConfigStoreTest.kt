package me.gm.cleaner.plugin.xposed

import me.gm.cleaner.plugin.model.TemplateCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 远程快照的唯一性与版本化回归。
 *
 * 覆盖三件事：
 * 1. 拉取、推送、磁盘重读都只经由 [RemoteConfigStore] 提交，后到的旧内容不会盖掉新内容；
 * 2. 模板与 STATIC 开关存在同一份文档里，冷启动恢复要一次拿齐（开关不能退回默认 false）；
 * 3. 替换与通知只有一个出口：被丢弃的提交既不写盘也不触发刷新。
 */
class RemoteConfigStoreTest {

    private class FakeStorage(var text: String = "") : RemoteConfigStorage {
        var writes = 0
            private set
        private var cache: String? = null

        /** 模拟读取失败（文件被锁 / 存储不可用） */
        var readFailing = false

        override fun read(): String? {
            if (readFailing) throw java.io.IOException("read failed")
            return cache ?: text.also { cache = it }
        }

        /** 模拟落盘失败（磁盘满 / 权限被撤） */
        var failing = false

        override fun write(content: String) {
            if (failing) throw java.io.IOException("disk full")
            text = content
            cache = null
            writes++
        }

        override fun invalidate() {
            cache = null
        }

        /** 模拟外部直接改写文件（管理员手改 rule_remote） */
        fun writeExternally(content: String) {
            text = content
            cache = null
        }
    }

    private fun templateJson(name: String) = """
        [
          {
            "template_name": "$name",
            "hook_operation": ["query"],
            "apply_to_app": ["com.example.app"],
            "filter_path": ["/DCIM/Private"]
          }
        ]
    """.trimIndent()

    private fun switches(globalInject: Boolean?, skipSystemApps: Boolean?) =
        TemplateCompat.GlobalSwitches(globalInject = globalInject, skipSystemApps = skipSystemApps)

    @Test
    fun newerSourceReplacesOlder() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)

        assertEquals(
            RemoteConfigStore.Result.ACCEPTED,
            store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L),
        )
        assertEquals(
            RemoteConfigStore.Result.ACCEPTED,
            store.offer(RemoteConfigStore.SOURCE_PUSH, templateJson("b"), null, 2_000L),
        )

        assertEquals(templateJson("b"), store.content)
        assertEquals(listOf("b"), store.templates.map { it.templateName })
        assertEquals(2_000L, store.version)
        assertEquals(templateJson("b"), RemoteConfigSnapshot.decode(storage.text)?.content)
    }

    @Test
    fun stalePullDoesNotOverwriteNewerPush() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(RemoteConfigStore.SOURCE_PUSH, templateJson("b"), null, 2_000L)
        val writesAfterPush = storage.writes

        // 拉取以请求发起时刻记版本：请求在推送落地之前发出，响应回来时不许把它退回去
        assertEquals(
            RemoteConfigStore.Result.STALE,
            store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L),
        )

        assertEquals(templateJson("b"), store.content)
        assertEquals(listOf("b"), store.templates.map { it.templateName })
        assertEquals(2_000L, store.version)
        assertEquals("被丢弃的提交不能写盘", writesAfterPush, storage.writes)
        assertEquals(templateJson("b"), RemoteConfigSnapshot.decode(storage.text)?.content)
    }

    @Test
    fun reloadKeepsNewerMemorySnapshotWhenPersistFailed() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        storage.failing = true
        assertEquals(
            RemoteConfigStore.Result.ACCEPTED,
            store.offer(RemoteConfigStore.SOURCE_PUSH, templateJson("b"), null, 2_000L),
        )
        // 落盘失败不回滚内存，但磁盘上仍是旧的
        assertEquals(listOf("b"), store.templates.map { it.templateName })
        assertEquals(templateJson("a"), RemoteConfigSnapshot.decode(storage.text)?.content)

        // 重读磁盘不能拿旧文档把内存里更新的快照顶掉
        assertTrue(store.reloadFromDisk())
        assertEquals(listOf("b"), store.templates.map { it.templateName })
        assertEquals(2_000L, store.version)

        // 磁盘恢复可写后，重读时补写的是内存里那份
        storage.failing = false
        assertTrue(store.reloadFromDisk())
        assertEquals(templateJson("b"), RemoteConfigSnapshot.decode(storage.text)?.content)
        assertEquals(listOf("b"), store.templates.map { it.templateName })
    }

    @Test
    fun sameVersionIsIgnored() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        assertEquals(
            RemoteConfigStore.Result.STALE,
            store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L),
        )
        assertEquals(1, storage.writes)
    }

    @Test
    fun equalTimestampWithDifferentContentIsIgnored() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(RemoteConfigStore.SOURCE_PUSH, templateJson("a"), null, 1_000L)

        // 同一毫秒内的两份不同内容无法判定先后，保留先到的那一份
        assertEquals(
            RemoteConfigStore.Result.STALE,
            store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("b"), null, 1_000L),
        )
        assertEquals(templateJson("a"), store.content)
    }

    @Test
    fun corruptPayloadKeepsCurrentSnapshot() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        assertEquals(
            RemoteConfigStore.Result.REJECTED,
            store.offer(RemoteConfigStore.SOURCE_PULL, """{"not":"an array"}""", null, 2_000L),
        )
        assertEquals(templateJson("a"), store.content)
        assertEquals(1_000L, store.version)
        assertEquals(templateJson("a"), RemoteConfigSnapshot.decode(storage.text)?.content)
    }

    @Test
    fun blankPayloadIsRejected() {
        val store = RemoteConfigStore(FakeStorage())
        assertEquals(
            RemoteConfigStore.Result.REJECTED,
            store.offer(RemoteConfigStore.SOURCE_PUSH, "   ", null, 1_000L),
        )
        assertNull(store.content)
        assertEquals(0L, store.version)
    }

    @Test
    fun switchesSurviveColdRestart() {
        val storage = FakeStorage()
        val first = RemoteConfigStore(storage)
        first.offer(
            RemoteConfigStore.SOURCE_PULL,
            templateJson("a"),
            switches(globalInject = true, skipSystemApps = true),
            1_000L,
        )

        // 冷启动：新进程只读文件，不再问一次 STATIC
        val restored = RemoteConfigStore(storage)
        assertTrue(restored.restoreFromDisk())

        assertEquals(templateJson("a"), restored.content)
        assertEquals(listOf("a"), restored.templates.map { it.templateName })
        assertEquals(1_000L, restored.version)
        assertEquals(true, restored.switches?.globalInject)
        assertEquals(true, restored.switches?.skipSystemApps)
        assertTrue("冷启动恢复后 SKIP_SYSTEM_APPS 必须立即可用", restored.skipSystemApps)
    }

    @Test
    fun skipSystemAppsRequiresBothSwitches() {
        val combos = listOf(
            Triple(true, true, true),
            Triple(true, false, false),
            Triple(false, true, false),
            Triple(false, false, false),
        )
        combos.forEach { (globalInject, skipSystemApps, expected) ->
            val storage = FakeStorage()
            RemoteConfigStore(storage).offer(
                RemoteConfigStore.SOURCE_PULL,
                templateJson("a"),
                switches(globalInject = globalInject, skipSystemApps = skipSystemApps),
                1_000L,
            )
            val restored = RemoteConfigStore(storage).also { it.restoreFromDisk() }
            assertEquals(
                "inject=$globalInject skip=$skipSystemApps",
                expected,
                restored.skipSystemApps,
            )
        }
    }

    @Test
    fun unavailableSwitchesKeepLastKnownValue() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(
            RemoteConfigStore.SOURCE_PUSH,
            templateJson("a"),
            switches(globalInject = true, skipSystemApps = true),
            1_000L,
        )
        // 这一次 STATIC 读不到：不许把已知的 ON 退回默认的 false
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("b"), null, 2_000L)

        assertEquals(templateJson("b"), store.content)
        assertEquals(true, store.switches?.skipSystemApps)
        assertTrue(store.skipSystemApps)

        val restored = RemoteConfigStore(storage).also { it.restoreFromDisk() }
        assertEquals(templateJson("b"), restored.content)
        assertTrue(restored.skipSystemApps)
    }

    @Test
    fun unknownSwitchesAreNotFalse() {
        val store = RemoteConfigStore(FakeStorage())
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        // 未知与「关」必须能区分：未知按 false 处理，但开关本身要看得出来还没读到过
        assertNull(store.switches)
        assertFalse(store.skipSystemApps)
    }

    @Test
    fun restoreAcceptsLegacyArrayFile() {
        val storage = FakeStorage(templateJson("legacy"))
        val store = RemoteConfigStore(storage)

        assertTrue(store.restoreFromDisk())
        assertEquals(templateJson("legacy"), store.content)
        assertEquals(listOf("legacy"), store.templates.map { it.templateName })
        assertEquals("旧格式没有版本信息", 0L, store.version)
        assertNull(store.switches)

        // 任何一次新到达的配置都能替换它
        assertEquals(
            RemoteConfigStore.Result.ACCEPTED,
            store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("new"), null, 1_000L),
        )
        assertEquals(templateJson("new"), store.content)
    }

    @Test
    fun restoreClearsCorruptDocument() {
        val storage = FakeStorage("""{"schema":1,"content":{""")
        val store = RemoteConfigStore(storage)

        assertFalse(store.restoreFromDisk())
        assertNull(store.content)
        assertEquals("损坏的文档不能留在盘上", "", storage.text)
    }

    @Test
    fun restoreIgnoresUnknownSchema() {
        val storage = FakeStorage("""{"schema":99,"content":{"body":"[]"}}""")
        val store = RemoteConfigStore(storage)

        assertFalse(store.restoreFromDisk())
        assertNull(store.content)
    }

    @Test
    fun reloadFollowsFileContent() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        storage.writeExternally(templateJson("edited"))
        assertTrue(store.reloadFromDisk())

        // 显式重读以文件为准：文件是被人直接改写的，没有版本可比
        assertEquals(templateJson("edited"), store.content)
        assertEquals(0L, store.version)
    }

    @Test
    fun reloadClearsWhenFileDisappears() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        storage.writeExternally("")
        assertFalse(store.reloadFromDisk())

        assertNull(store.content)
        assertTrue(store.templates.isEmpty())
    }

    @Test
    fun reloadKeepsUnsyncedSnapshotWhenDiskIsEmpty() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        storage.failing = true
        store.offer(RemoteConfigStore.SOURCE_PUSH, templateJson("a"), null, 1_000L)
        assertEquals(templateJson("a"), store.content)

        // 落盘失败后文件被清空（或从来没写成功过）：一次重读不能把已生效的规则清掉
        storage.writeExternally("")
        storage.failing = false
        assertTrue(store.reloadFromDisk())

        assertEquals(templateJson("a"), store.content)
        assertEquals("内存里那份要补写到磁盘", templateJson("a"), RemoteConfigSnapshot.decode(storage.text)?.content)
        assertTrue(store.reloadFromDisk())
        assertEquals(templateJson("a"), store.content)
    }

    @Test
    fun reloadKeepsUnsyncedSnapshotWhenDiskIsUnreadable() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        storage.failing = true
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        storage.failing = false
        storage.readFailing = true
        assertTrue(store.reloadFromDisk())

        assertEquals(templateJson("a"), store.content)
        assertTrue(store.templates.isNotEmpty())
    }

    @Test
    fun partialSwitchesKeepKnownFields() {
        val store = RemoteConfigStore(FakeStorage())
        store.offer(
            RemoteConfigStore.SOURCE_PULL,
            templateJson("a"),
            switches(globalInject = true, skipSystemApps = true),
            1_000L,
        )
        // 这一轮只读到 SKIP_SYSTEM_APPS：GLOBAL_INJECT 不能退回未知
        store.offer(
            RemoteConfigStore.SOURCE_PULL,
            templateJson("b"),
            switches(globalInject = null, skipSystemApps = false),
            2_000L,
        )

        assertEquals(true, store.switches?.globalInject)
        assertEquals(false, store.switches?.skipSystemApps)
        // 两个开关都在时 SKIP_SYSTEM_APPS 才收窄通配模板
        assertFalse(store.skipSystemApps)
    }

    @Test
    fun unknownSchemaKeepsDocumentAndMemory() {
        val storage = FakeStorage("""{"schema":99,"content":{"body":"[]","timestamp_ms":9}}""")
        val fresh = RemoteConfigStore(storage)

        assertFalse(fresh.restoreFromDisk())
        assertNull(fresh.content)
        assertTrue("更新的版本写的文档不能被本版本清掉", storage.text.contains("\"schema\":99"))

        // 内存里已有快照时，读到更新的版本也不能动它
        val live = FakeStorage()
        val store = RemoteConfigStore(live)
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)
        live.writeExternally("""{"schema":99,"content":{"body":"[]"}}""")

        assertTrue(store.reloadFromDisk())
        assertEquals(templateJson("a"), store.content)
        assertTrue("文档留在原处，等更新的版本去读", live.text.contains("\"schema\":99"))
    }

    @Test
    fun clearWipesMemoryAndDocument() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        store.clear()

        assertNull(store.content)
        assertTrue(store.templates.isEmpty())
        assertEquals(0L, store.version)
        assertEquals("", storage.text)
    }

    @Test
    fun snapshotChangedFiresOnlyForAcceptedCommits() {
        val storage = FakeStorage()
        val store = RemoteConfigStore(storage)
        var notifications = 0
        store.onSnapshotChanged = { notifications++ }

        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)
        assertEquals(1, notifications)

        store.offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)
        assertEquals("被丢弃的提交不能触发刷新", 1, notifications)

        store.offer(RemoteConfigStore.SOURCE_PULL, "not json", null, 2_000L)
        assertEquals(1, notifications)

        store.offer(RemoteConfigStore.SOURCE_PUSH, templateJson("b"), null, 2_000L)
        assertEquals(2, notifications)
    }

    @Test
    fun restoreNotifiesOnce() {
        val storage = FakeStorage()
        RemoteConfigStore(storage).offer(RemoteConfigStore.SOURCE_PULL, templateJson("a"), null, 1_000L)

        val restored = RemoteConfigStore(storage)
        var notifications = 0
        restored.onSnapshotChanged = { notifications++ }
        restored.restoreFromDisk()

        assertEquals(1, notifications)
        assertNotNull(restored.content)
    }

    @Test
    fun documentRoundTripsSwitches() {
        val snapshot = RemoteConfigSnapshot.of(
            templateJson("a"),
            1_234L,
            switches(globalInject = false, skipSystemApps = true),
        )
        val decoded = RemoteConfigSnapshot.decode(snapshot.encode())

        assertNotNull(decoded)
        assertEquals(snapshot.content, decoded?.content)
        assertEquals(snapshot.hash, decoded?.hash)
        assertEquals(1_234L, decoded?.timestampMs)
        assertEquals(false, decoded?.switches?.globalInject)
        assertEquals(true, decoded?.switches?.skipSystemApps)
    }
}
