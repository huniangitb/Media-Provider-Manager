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

import org.json.JSONObject

/**
 * `nsp_fs_query` 结果的进程内缓存（FUSE-EVENTS.md v5 §4 的消费侧）。
 *
 * 为什么要有它：一次保存/编辑会触发同一路径的多次 `scan_file`（保存回调、缩略图、
 * 媒体库自检），每次 2ms 的同步查询都在 MediaProvider binder 线程上；缓存把「同一路径
 * 短时间内反复问同一个 daemon」压成一次。事件通道 `write_done`/`write_denied` 到达时
 * 按路径失效，所以缓存不会让「刚写完的文件」长时间看不到。
 *
 * 三条设计约束：
 * - **正负结果分开计时**：`exists=0` 的有效期必须短（文件可能马上被创建，而写事件
 *   在某些路径上并不保证到达），`exists=1`/`denied=1` 相对稳定可以放长；
 * - **不缓存 busy**：`busy=1` 表示 daemon 没作答，缓存它等于把拥塞放大成 3 秒的降级；
 * - **不持锁做 IO**：调用方先 [get]，未命中去查询，再 [put]。
 */
class ScanQueryCache(
    private val ttlMs: Long = TTL_MS,
    private val negativeTtlMs: Long = NEGATIVE_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        /** 命中重定向/只读这类稳定结论的有效期。 */
        const val TTL_MS = 3_000L

        /** 「目标不存在」的有效期：短到不会挡住刚写好的文件，长到能吸收一次保存里的重复查询。 */
        const val NEGATIVE_TTL_MS = 1_000L

        /** 上限：扫路径的并发面很窄，512 条足够，超出按访问序淘汰。 */
        const val MAX_ENTRIES = 512
    }

    private class Entry(val result: FuseQueryResult, val expiresAt: Long)

    private val lock = Any()

    /** 访问序 LRU：扫描路径量级很小（每次保存几条），这里的锁不会成为热点。 */
    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries
    }

    @Volatile private var hitCount = 0L
    @Volatile private var missCount = 0L
    @Volatile private var invalidateCount = 0L

    /** 命中返回上次的结论；过期/未命中返回 null。 */
    fun get(spath: String, uid: Int): FuseQueryResult? {
        val key = key(spath, uid)
        synchronized(lock) {
            val entry = entries[key] ?: run {
                missCount++
                return null
            }
            if (entry.expiresAt <= clock()) {
                entries.remove(key)
                missCount++
                return null
            }
            hitCount++
            return entry.result
        }
    }

    /** 存入一条 daemon 的作答；`busy` 不入缓存（那不是答案）。 */
    fun put(spath: String, uid: Int, result: FuseQueryResult) {
        if (result.busy) return
        val ttl = if (result.exists || result.denied) ttlMs else negativeTtlMs
        val expiresAt = clock() + ttl
        synchronized(lock) {
            entries[key(spath, uid)] = Entry(result, expiresAt)
        }
    }

    /** 写事件到达：同一条路径的所有 uid 结论全部作废。返回被清掉的条数。 */
    fun invalidate(spath: String): Int {
        if (spath.isEmpty()) return 0
        val suffix = "|" + spath
        synchronized(lock) {
            val removed = entries.keys.filter { it.endsWith(suffix) }
            removed.forEach { entries.remove(it) }
            if (removed.isNotEmpty()) invalidateCount += removed.size
            return removed.size
        }
    }

    /** 目录级失效（mkdir / rename 的源目录）：该目录及其子路径的结论全部作废。 */
    fun invalidateTree(dir: String): Int {
        val prefix = dir.trimEnd('/') + "/"
        synchronized(lock) {
            val removed = entries.keys.filter { it.substringAfter('|').startsWith(prefix) }
            removed.forEach { entries.remove(it) }
            if (removed.isNotEmpty()) invalidateCount += removed.size
            return removed.size
        }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun statsJson(): String = JSONObject().apply {
        put("size", size())
        put("hits", hitCount)
        put("misses", missCount)
        put("invalidated", invalidateCount)
    }.toString()

    private fun key(spath: String, uid: Int): String = "$uid|$spath"
}
