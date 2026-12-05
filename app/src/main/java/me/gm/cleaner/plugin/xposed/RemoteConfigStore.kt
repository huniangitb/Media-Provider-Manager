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

package me.gm.cleaner.plugin.xposed

import java.security.MessageDigest
import me.gm.cleaner.plugin.model.Template
import me.gm.cleaner.plugin.model.TemplateCompat
import me.gm.cleaner.plugin.util.L
import org.json.JSONObject

/**
 * 远程配置快照的持久化出口。
 *
 * 生产实现由 [JsonFileSpImpl] 提供（AtomicFile 整体替换）；单元测试换成内存实现，
 * 免得把 android.util.AtomicFile 拖进 JVM 测试。
 */
internal interface RemoteConfigStorage {
    /** 读当前文本；文件不存在时返回 null 或空串 */
    fun read(): String?

    /** 整体替换文件内容 */
    fun write(content: String)

    /** 作废已缓存的读取结果，下一次 [read] 直接回源 */
    fun invalidate()
}

/**
 * 文档的 schema 版本比本进程认识的新。
 *
 * 与「文档损坏」分开：内容本身可能是完好的，只是由更新过的版本写的。此刻既不能按本版本的
 * 解析规则去读它，也不该把文件清掉——交给读得懂它的版本，本进程继续用内存里现有的快照。
 */
internal class UnsupportedSchemaException(val schema: Int) : Exception("unsupported snapshot schema: $schema")

/**
 * 一份远程模板快照 —— 内存与磁盘上都只有这一个对象。
 *
 * [timestampMs] 是这份内容被观察到的时刻：拉取用**请求发起**时刻，推送用回调到达时刻。
 * 它和 [hash] 一起决定先后，只有时间戳更大的快照才能替换当前快照；时间戳相同时按
 * 「先到者胜」处理 —— 同一毫秒内的两份不同内容无法判定先后，此时不动现有快照比赌一边安全。
 *
 * 拉取用请求时刻而不是响应时刻：请求在途期间到达的推送比它新，响应回来时不该把推送
 * 刚落地的新规则退回旧版本。
 *
 * [switches] 是同一轮读到的 STATIC 全局开关。它与模板内容存在同一份文档里，
 * 因此「模板恢复了、开关还没读到」的窗口不存在：冷启动恢复出来的快照与关机前是同一份。
 */
internal data class RemoteConfigSnapshot(
    /** 模板数组原文（已按全局注入开关改写） */
    val content: String,
    /** [content] 的 SHA-256（十六进制小写） */
    val hash: String,
    /** 这份快照的观察时刻（epoch millis）；0 表示内容来自旧格式文件，没有版本信息 */
    val timestampMs: Long,
    /** 同一次读到的 STATIC 开关；取不到为 null（未知） */
    val switches: TemplateCompat.GlobalSwitches?,
    /** [content] 解析结果 */
    val templates: List<Template>,
) {
    /** 本快照是否比 [other] 新；时间戳相同一律当「不更新」 */
    fun isNewerThan(other: RemoteConfigSnapshot): Boolean = timestampMs > other.timestampMs

    fun encode(): String = JSONObject().apply {
        put(KEY_SCHEMA, SCHEMA_VERSION)
        put(
            KEY_CONTENT, JSONObject().apply {
                put(KEY_TIMESTAMP, timestampMs)
                put(KEY_HASH, hash)
                put(KEY_BODY, content)
            }
        )
        put(
            KEY_SWITCHES, JSONObject().apply {
                put(KEY_GLOBAL_INJECT, switches?.globalInject ?: JSONObject.NULL)
                put(KEY_SKIP_SYSTEM_APPS, switches?.skipSystemApps ?: JSONObject.NULL)
            }
        )
    }.toString()

    companion object {
        /** 文档格式版本；读到不认识的版本时保留文件与内存快照，按损坏处理就会清掉它 */
        const val SCHEMA_VERSION = 1

        private const val KEY_SCHEMA = "schema"
        private const val KEY_CONTENT = "content"
        private const val KEY_TIMESTAMP = "timestamp_ms"
        private const val KEY_HASH = "hash"
        private const val KEY_BODY = "body"
        private const val KEY_SWITCHES = "switches"
        private const val KEY_GLOBAL_INJECT = "global_inject"
        private const val KEY_SKIP_SYSTEM_APPS = "skip_system_apps"

        /**
         * 用模板数组原文构造快照。
         *
         * @throws IllegalArgumentException [content] 不是合法模板数组（调用方按损坏内容拒绝）
         */
        fun of(
            content: String,
            timestampMs: Long,
            switches: TemplateCompat.GlobalSwitches?,
        ): RemoteConfigSnapshot = RemoteConfigSnapshot(
            content = content,
            hash = sha256(content),
            timestampMs = timestampMs,
            switches = switches,
            templates = TemplateCompat.parse(content),
        )

        /**
         * 解析持久化文档。
         *
         * 兼容旧格式：早期版本直接把模板数组写进文件，那种文件没有时间戳与开关，
         * 按「时间戳 0、开关未知」接受 —— 之后任何一次新到达的配置都能替换它。
         *
         * @return null 表示文件里没有配置（空文件）
         * @throws UnsupportedSchemaException 文档版本比本进程认识的新
         * @throws Exception 文档损坏
         */
        fun decode(text: String): RemoteConfigSnapshot? {
            if (text.isBlank()) return null
            if (text.trimStart().startsWith("[")) return of(text, 0L, null)

            val root = JSONObject(text)
            val schema = root.optInt(KEY_SCHEMA, 0)
            if (schema != SCHEMA_VERSION) {
                throw UnsupportedSchemaException(schema)
            }
            val body = root.optJSONObject(KEY_CONTENT)?.optString(KEY_BODY, "") ?: ""
            if (body.isBlank()) return null
            val timestamp = root.optJSONObject(KEY_CONTENT)?.optLong(KEY_TIMESTAMP, 0L) ?: 0L
            return of(body, timestamp, switchesFromJson(root.optJSONObject(KEY_SWITCHES)))
        }

        private fun switchesFromJson(json: JSONObject?): TemplateCompat.GlobalSwitches? {
            if (json == null) return null
            val globalInject = readNullableBoolean(json, KEY_GLOBAL_INJECT)
            val skipSystemApps = readNullableBoolean(json, KEY_SKIP_SYSTEM_APPS)
            if (globalInject == null && skipSystemApps == null) return null
            return TemplateCompat.GlobalSwitches(
                globalInject = globalInject,
                skipSystemApps = skipSystemApps,
            )
        }

        /** 键不存在或显式 null 都算「未知」，不能塌成 false */
        private fun readNullableBoolean(json: JSONObject, key: String): Boolean? =
            if (json.has(key) && !json.isNull(key)) json.optBoolean(key) else null

        fun sha256(content: String): String = MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
    }
}

/**
 * 远程模板快照的唯一持有者。
 *
 * 拉取响应、订阅推送、磁盘重读三条来源都只能经由 [offer] / [reloadFromDisk] 提交候选内容，
 * 由这里比较版本后**一次性**替换内存与磁盘 —— 不存在两条路径各写一半、后写的旧内容盖掉
 * 新内容的窗口。所有读写都在同一把锁上，[current] 与磁盘文档同进同退。
 *
 * 替换成功后回调 [onSnapshotChanged]（只在这一处回调），上层据此重建 hook 侧使用的模板实例。
 */
internal class RemoteConfigStore(
    private val storage: RemoteConfigStorage,
) {
    companion object {
        const val SOURCE_PULL = "pull"
        const val SOURCE_PUSH = "push"
    }

    /** 提交结果 */
    enum class Result {
        /** 版本更新，已替换内存与磁盘 */
        ACCEPTED,

        /** 现有快照不比候选旧，什么都没写 */
        STALE,

        /** 候选内容为空或损坏，现有快照保持不变 */
        REJECTED,
    }

    /** 快照替换后的回调；同一处回调保证上层只按最终提交的内容刷新 */
    @Volatile
    var onSnapshotChanged: (() -> Unit)? = null

    @Volatile
    private var current: RemoteConfigSnapshot? = null

    /**
     * 落盘失败后仍留在内存里、磁盘还没有的快照。
     *
     * 非空说明磁盘文档比内存旧：此时从磁盘重读会把新规则顶掉，必须继续以内存为准。
     */
    private var unsyncedSnapshot: RemoteConfigSnapshot? = null

    /** 当前快照的模板数组原文；无快照时为 null */
    val content: String? get() = current?.content

    /** 当前快照的模板列表 */
    val templates: List<Template> get() = current?.templates ?: emptyList()

    /** 当前快照的 STATIC 开关；null 表示还没读到过（未知），不是「关」 */
    val switches: TemplateCompat.GlobalSwitches? get() = current?.switches

    /** 当前快照的版本（观察时刻）；0 表示无快照或快照来自旧格式文件 */
    val version: Long get() = current?.timestampMs ?: 0L

    /** 当前快照的内容哈希；无快照时为 null */
    val hash: String? get() = current?.hash

    /**
     * 是否裁剪系统应用的通配模板。
     *
     * 与 injector 侧语义一致：SKIP_SYSTEM_APPS 只收窄 GLOBAL_INJECT 的作用域，
     * 全局注入没开时它不单独生效。开关值未知（还没读到过 STATIC）时按 false 处理 ——
     * 宁可少裁一层，也不把本可能生效的规则藏起来。
     */
    val skipSystemApps: Boolean
        get() = switches?.let { it.skipSystemApps == true && it.globalInject == true } ?: false

    /**
     * 提交一份候选快照。
     *
     * @param source 提交来源（[SOURCE_PULL] / [SOURCE_PUSH]），只用于日志
     * @param body 模板数组原文
     * @param switches 同一轮读到的 STATIC 开关；null 表示这次没读到，沿用当前快照里的值
     * @param timestampMs 观察时刻（epoch millis）
     */
    @Synchronized
    fun offer(
        source: String,
        body: String,
        switches: TemplateCompat.GlobalSwitches?,
        timestampMs: Long,
    ): Result {
        if (body.isBlank()) {
            RemoteConfigLogBuffer.log("[" + source + "] empty payload rejected, keeping current snapshot")
            return Result.REJECTED
        }
        val candidate = try {
            RemoteConfigSnapshot.of(body, timestampMs, mergeSwitches(switches, current?.switches))
        } catch (e: Exception) {
            RemoteConfigLogBuffer.log(
                "[" + source + "] payload rejected: " + e.javaClass.simpleName + ": " + e.message +
                    " | preview: " + body.take(120)
            )
            return Result.REJECTED
        }
        val existing = current
        if (existing != null && !candidate.isNewerThan(existing)) {
            RemoteConfigLogBuffer.log(
                "[" + source + "] v=" + candidate.timestampMs + " (" + candidate.hash.take(8) +
                    ") not newer than v=" + existing.timestampMs + " (" + existing.hash.take(8) +
                    "), snapshot kept"
            )
            return Result.STALE
        }
        persist(candidate, source)
        install(candidate, source)
        return Result.ACCEPTED
    }

    /**
     * 与已知的开关做字段级合并。
     *
     * 这一次 STATIC 只读到一半（一个开关有值、另一个没值）时，没读到的那个沿用上一次的值：
     * 对象级回退 `switches ?: previous` 会让「读到一半」整体盖掉已知状态，
     * SKIP_SYSTEM_APPS 于是退回 false，同步全局注入也跟着不再改写模板。
     */
    private fun mergeSwitches(
        switches: TemplateCompat.GlobalSwitches?,
        previous: TemplateCompat.GlobalSwitches?,
    ): TemplateCompat.GlobalSwitches? {
        if (switches == null) return previous
        if (previous == null) return switches
        val globalInject = switches.globalInject ?: previous.globalInject
        val skipSystemApps = switches.skipSystemApps ?: previous.skipSystemApps
        if (globalInject == switches.globalInject && skipSystemApps == switches.skipSystemApps) {
            return switches
        }
        if (globalInject == null && skipSystemApps == null) return null
        return TemplateCompat.GlobalSwitches(globalInject, skipSystemApps)
    }

    /**
     * 冷启动恢复：从磁盘装回上一份快照。
     *
     * 文件缺失或为空等于没有远程配置，直接返回；文档损坏时清掉文件（否则每次启动都要
     * 重新踩一遍），并清空内存。
     *
     * @return true 表示装回了快照
     */
    @Synchronized
    fun restoreFromDisk(): Boolean = loadFromDisk(clearWhenMissing = false)

    /**
     * 外部改写后重读：让内存与磁盘内容一致。
     *
     * 与 [restoreFromDisk] 的区别是文件缺失或为空时**清空**内存快照，而不是保留旧值。
     * 磁盘是远程配置唯一的持久化来源，显式重读以文件为准（文件是被人直接改写的，
     * 没有版本可比），所以这里不做「只接受更新版本」的判定。
     *
     * @return true 表示从文件读到了配置
     */
    @Synchronized
    fun reloadFromDisk(): Boolean = loadFromDisk(clearWhenMissing = true)

    /** 清空内存快照并清空磁盘文档（文件留着，内容为空） */
    @Synchronized
    fun clear() {
        current = null
        unsyncedSnapshot = null
        persistText("")
        RemoteConfigLogBuffer.log("Snapshot cleared")
        notifyChanged()
    }

    private fun loadFromDisk(clearWhenMissing: Boolean): Boolean {
        RemoteConfigLogBuffer.log("=== Load snapshot from disk ===")
        storage.invalidate()
        val text = try {
            storage.read().orEmpty()
        } catch (t: Throwable) {
            RemoteConfigLogBuffer.log("Snapshot read FAILED: " + t.javaClass.simpleName + ": " + t.message)
            L.e("RemoteConfigStore", "read failed", t)
            // 读不出来的磁盘已经不是可信来源；内存里那份还没落盘的快照仍然是当前配置
            if (keepUnsyncedSnapshot()) return true
            if (clearWhenMissing) clearSnapshot()
            return false
        }
        if (text.isBlank()) {
            RemoteConfigLogBuffer.log("Snapshot file is empty")
            if (keepUnsyncedSnapshot()) return true
            if (clearWhenMissing) clearSnapshot()
            return false
        }
        val snapshot = try {
            RemoteConfigSnapshot.decode(text)
        } catch (e: UnsupportedSchemaException) {
            // 文件是更新的版本写的：留着文件，也留着内存里这份，等读得懂它的版本处理
            RemoteConfigLogBuffer.log("Snapshot schema " + e.schema + " is newer than supported, keeping file and memory")
            return current != null
        } catch (e: Exception) {
            RemoteConfigLogBuffer.log(
                "Snapshot decode FAILED: " + e.javaClass.simpleName + ": " + e.message +
                    " | preview: " + text.take(120)
            )
            L.e("RemoteConfigStore", "decode failed", e)
            // 内存里还有没落盘的快照时以它为准，顺手把这份坏文档覆盖掉
            if (keepUnsyncedSnapshot()) return true
            current = null
            persistText("")
            notifyChanged()
            return false
        }
        if (snapshot == null) {
            if (keepUnsyncedSnapshot()) return true
            if (clearWhenMissing) clearSnapshot()
            return false
        }
        // 磁盘这份是完整的，但它可能比内存里那份还没落盘的更旧：重读不能把新的顶掉，
        // 否则规则在下次落盘成功前退回旧版本；顺手补写一次。
        val memory = current
        if (unsyncedSnapshot != null && memory != null && !snapshot.isNewerThan(memory)) {
            RemoteConfigLogBuffer.log(
                "disk v=" + snapshot.timestampMs + " (" + snapshot.hash.take(8) +
                    ") older than unsynced memory v=" + memory.timestampMs + " (" +
                    memory.hash.take(8) + "), keeping memory snapshot"
            )
            if (keepUnsyncedSnapshot()) return true
        }
        unsyncedSnapshot = null
        install(snapshot, "disk")
        return true
    }

    /**
     * 内存里那份「落盘失败、磁盘上还没有」的快照优先：重读磁盘不能把它顶掉。
     *
     * 补写成功就清掉待落盘标记，磁盘与内存重新一致；补写还是失败就继续留着，
     * 下次提交或下次重读再试。
     *
     * @return true 表示保留（并补写）了内存快照
     */
    private fun keepUnsyncedSnapshot(): Boolean {
        val pending = unsyncedSnapshot ?: return false
        val memory = current ?: return false
        RemoteConfigLogBuffer.log(
            "keeping unsynced memory v=" + memory.timestampMs + " (" + memory.hash.take(8) +
                ") over disk by v=" + pending.timestampMs + " (" + pending.hash.take(8) + ")"
        )
        if (persistText(memory.encode(), "disk")) unsyncedSnapshot = null
        return true
    }

    private fun clearSnapshot() {
        current = null
        notifyChanged()
    }

    private fun install(snapshot: RemoteConfigSnapshot, source: String) {
        current = snapshot
        RemoteConfigLogBuffer.log(
            "[" + source + "] snapshot v=" + snapshot.timestampMs + " (" + snapshot.hash.take(8) +
                "), " + snapshot.templates.size + " templates, switches=" + describe(snapshot.switches)
        )
        notifyChanged()
    }

    private fun persist(snapshot: RemoteConfigSnapshot, source: String) {
        if (persistText(snapshot.encode(), source)) {
            unsyncedSnapshot = null
        } else {
            // 落盘失败不让内存回滚：下一次提交会整体重写这份文档。但在补写成功之前，
            // 磁盘上那份是旧的，重读时不能拿它顶掉内存里更新的快照。
            unsyncedSnapshot = snapshot
        }
    }

    private fun persistText(text: String, source: String? = null): Boolean {
        try {
            storage.write(text)
            return true
        } catch (t: Throwable) {
            RemoteConfigLogBuffer.log(
                "[" + (source ?: "store") + "] persist FAILED: " + t.javaClass.simpleName + ": " + t.message
            )
            L.e("RemoteConfigStore", "persist failed", t)
            return false
        }
    }

    private fun notifyChanged() {
        val callback = onSnapshotChanged ?: return
        try {
            callback()
        } catch (t: Throwable) {
            L.e("RemoteConfigStore", "onSnapshotChanged failed", t)
        }
    }

    private fun describe(switches: TemplateCompat.GlobalSwitches?): String {
        if (switches == null) return "unknown"
        return "inject=" + (switches.globalInject ?: "?") + ", skip=" + (switches.skipSystemApps ?: "?")
    }
}
