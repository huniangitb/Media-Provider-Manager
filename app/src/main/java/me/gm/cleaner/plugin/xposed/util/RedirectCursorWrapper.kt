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

package me.gm.cleaner.plugin.xposed.util

import android.database.CharArrayBuffer
import android.database.Cursor
import android.database.CursorWrapper
import android.provider.MediaStore.Files.FileColumns
import me.gm.cleaner.plugin.model.PathMapping

/**
 * 结果集里 _data 列下标的缓存。
 *
 * 列名在结果集生命周期内不变，但「一个 _data 列都没有」也是合法结果：用 null 表示「还没算
 * 过」，空集合表示「算过了，没有」。原来的 `emptySet` 哨兵把这两种情况混在一起，没有 _data
 * 列的结果集（例如元数据表的投影）每次 getString / getBlob 都要重新扫一遍列名，还把整个
 * 列名数组复制出来。
 */
internal class DataColumnIndexCache {
    private var cached: Set<Int>? = null

    /** [readColumnNames] 只在第一次取值时调用；读取失败（游标已关闭）按「没有 _data 列」缓存 */
    fun get(readColumnNames: () -> Array<String>?): Set<Int> =
        cached ?: RedirectCursorWrapper.dataColumnIndices(readColumnNames()).also { cached = it }
}

/**
 * CursorWrapper 重写 getString，对 _data 列应用反向路径重定向。
 *
 * 当远程配置定义了 redirect_rules（source → target），
 * 数据库中实际文件路径是 target 前缀，但应用查询到的结果应显示为 source 前缀。
 * 此类在 getString 中拦截 _data 列，将 target 前缀替换回 source。
 *
 * 结果集里的 _data 列可能不止一个：hook 为了让过滤与记录可用会往投影里补
 * _data 与 mime_type，调用方自己也可能要了 _data。按列名收集全部同名下标，
 * 否则改写只落到其中一个下标上，调用方读到的仍是 target 路径。
 *
 * [mappings] 是发起查询的应用自己的反向映射（已解析成绝对路径，见
 * [me.gm.cleaner.plugin.model.Templates.reverseRedirectMappings]）。逐行改写只用它，
 * 不再回头查模板缓存或重解析规则路径——每行成本退化成一次前缀比较。
 */
class RedirectCursorWrapper(
    cursor: Cursor,
    private val mappings: List<PathMapping>,
) : CursorWrapper(cursor) {

    private val dataColumnCache = DataColumnIndexCache()

    /** 按列名收集 _data 下标并缓存（「没有 _data 列」这个空结果同样缓存） */
    private fun ensureDataColumnIndices(): Set<Int> = dataColumnCache.get {
        try {
            columnNames
        } catch (_: Throwable) {
            null
        }
    }

    override fun getString(columnIndex: Int): String? {
        val value = super.getString(columnIndex)
        if (value == null) return null
        return if (columnIndex in ensureDataColumnIndices()) {
            PathMapping.remapAll(mappings, value)
        } else {
            value
        }
    }

    override fun getBlob(columnIndex: Int): ByteArray? {
        val value = super.getBlob(columnIndex)
        if (value == null) return null
        if (columnIndex !in ensureDataColumnIndices()) return value
        val path = String(value, Charsets.UTF_8)
        val reversed = PathMapping.remapAll(mappings, path)
        return reversed.toByteArray(Charsets.UTF_8)
    }

    override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer) {
        // 用 getString 确保经过路径重写
        val s = getString(columnIndex)
        if (s != null) {
            buffer.data = s.toCharArray()
            buffer.sizeCopied = s.length
        } else {
            buffer.sizeCopied = 0
        }
    }

    companion object {

        /** 列名里所有 _data 列的下标（不区分大小写）；列名未知时返回空集合 */
        internal fun dataColumnIndices(columnNames: Array<String>?): Set<Int> {
            if (columnNames.isNullOrEmpty()) return emptySet()
            return columnNames.indices.filterTo(LinkedHashSet()) { index ->
                columnNames[index].equals(FileColumns.DATA, ignoreCase = true)
            }
        }
    }
}
