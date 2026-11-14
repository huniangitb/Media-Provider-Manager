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

/**
 * 事件补扫的**去抖队列**（FUSE-EVENTS.md v5 §5 的 P3 消费端）。
 *
 * 一次相机连拍/一次编辑器自动保存会在几百毫秒内产生几十条 `write_done`；逐条扫描会把
 * MediaProvider 的扫描线程打满。这里按**父目录**聚合：同一目录的写事件合并成一批，等
 * 目录「安静」[debounceMs] 后再扫，一批扫描覆盖该目录下的所有新文件。
 *
 * 两个上限避免无限等待：`deadline` 不会被续命超过 [firstAt] + [maxDelayMs]（持续写入
 * 的目录最多延迟 5 秒也会被扫一次），目录数超过 [maxDirs] 时新目录直接丢弃并计数
 * （宁可少扫一次，也不能让内存被事件风暴拖垮）。
 *
 * 纯状态机、无锁外依赖：[offer] / [pollDue] 的 `now` 由调用方给，便于在 JVM 单测里
 * 把整条时间线跑完，不需要真实时钟与线程。
 */
class ScanDebouncer(
    private val debounceMs: Long = DEBOUNCE_MS,
    private val maxDelayMs: Long = MAX_DELAY_MS,
    private val maxDirs: Int = MAX_DIRS,
) {
    companion object {
        /** 目录静默窗口：明显短于相册 idle 维护（分钟级），又足以吸收一次保存的抖动。 */
        const val DEBOUNCE_MS = 2_000L

        /** 持续写入的目录最迟多久扫一次（去抖不能把扫描饿死）。 */
        const val MAX_DELAY_MS = 5_000L

        const val MAX_DIRS = 256
    }

    /**
     * 一条待扫请求：路径 + 写入方身份（QUERY 的 uid 语义：由 daemon 判断该 uid 能否看见）。
     *
     * [scanParent] 用于 rename：源路径本身已经不存在，只有扫**它所在的真实目录**才能让
     * MediaProvider 发现「这个文件没了」并删掉旧行（逐文件扫描不会清理兄弟条目）。
     */
    data class Request(
        val path: String,
        val uid: Int,
        val pkg: String,
        val scanParent: Boolean = false,
        /**
         * 立即扫描，不等目录静默。
         *
         * 去抖是为「一次保存产生几十条写事件」准备的；而 daemon 的 `media_refresh` 是
         * 「这个落点现在就该进媒体库」的明确要求，再压 2 秒只会让用户看着文件没进相册。
         * 限速仍由调用方统一施加，这里只改「什么时候轮到它」。
         */
        val urgent: Boolean = false,
    )

    data class Batch(val dir: String, val requests: List<Request>)

    private class Slot(
        val dir: String,
        val firstAt: Long,
        var deadline: Long,
        val requests: LinkedHashMap<String, Request>,
    )

    private val lock = Any()
    private val slots = LinkedHashMap<String, Slot>()
    private var droppedCount = 0

    /**
     * 收一条写完成事件。
     *
     * @return true 已入队；false 目录数超限被丢弃（计入 [dropped]）。
     */
    fun offer(request: Request, now: Long): Boolean {
        if (request.path.isEmpty()) return false
        val dir = parentOf(request.path)
        synchronized(lock) {
            val existing = slots[dir]
            if (existing == null) {
                if (slots.size >= maxDirs) {
                    droppedCount++
                    return false
                }
                slots[dir] = Slot(
                    dir = dir,
                    firstAt = now,
                    deadline = if (request.urgent) now else now + debounceMs,
                    requests = linkedMapOf(request.path to request),
                )
                return true
            }
            val merged = existing.requests[request.path]
            val urgent = request.urgent || merged?.urgent == true
            // 同一路径既是「扫文件」又是「扫父目录」时，按更强的父目录语义合并；
            // 紧急标记也不能因为后来的普通请求而丢掉
            existing.requests[request.path] =
                if (merged?.scanParent == true) merged.copy(scanParent = true, urgent = urgent)
                else if (urgent) request.copy(urgent = true)
                else request
            if (urgent) {
                // 紧急请求直接到期：不再等静默窗口，也不再受 maxDelayMs 约束
                existing.deadline = now
                return true
            }
            // 续命但不无限续：deadline 只会推后，且不越过 firstAt + maxDelayMs
            val extended = minOf(now + debounceMs, existing.firstAt + maxDelayMs)
            if (extended > existing.deadline) existing.deadline = extended
            return true
        }
    }

    /** 取一批到期的请求（每次最多一批，调用方扫完再来取）。 */
    fun pollDue(now: Long): Batch? {
        synchronized(lock) {
            val entry = slots.entries.firstOrNull { it.value.deadline <= now } ?: return null
            slots.remove(entry.key)
            return Batch(entry.value.dir, entry.value.requests.values.toList())
        }
    }

    /** 距最早一批到期还有多少毫秒；没有待处理返回 -1。 */
    fun nextDueIn(now: Long): Long {
        synchronized(lock) {
            val deadline = slots.values.minOfOrNull { it.deadline } ?: return -1
            return (deadline - now).coerceAtLeast(0L)
        }
    }

    fun pendingDirs(): Int = synchronized(lock) { slots.size }

    fun pendingPaths(): Int = synchronized(lock) { slots.values.sumOf { it.requests.size } }

    fun dropped(): Int = synchronized(lock) { droppedCount }

    fun clear() {
        synchronized(lock) {
            slots.clear()
            droppedCount = 0
        }
    }

    private fun parentOf(path: String): String {
        val normalized = path.trimEnd('/')
        val index = normalized.lastIndexOf('/')
        return if (index <= 0) "/" else normalized.substring(0, index)
    }
}
