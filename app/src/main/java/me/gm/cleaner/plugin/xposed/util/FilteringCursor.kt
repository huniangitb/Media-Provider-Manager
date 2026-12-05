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

import android.database.Cursor
import android.database.CursorWrapper
import android.provider.MediaStore.Files.FileColumns
import me.gm.cleaner.plugin.model.Template
import me.gm.cleaner.plugin.xposed.hooker.QueryFilter

/**
 * 行级过滤游标：把过滤从 SQL 下推退回结果集上做。
 *
 * 只在过滤条件下推失败（MediaProvider 的 QueryBuilder 拒绝该条件，或 provider 刚启动、
 * 数据库还没就绪）时作为兜底。代价是分页精度——先由 provider 分好页再丢行，
 * 页长可能不足；换来的是「规则要求隐藏的行不会因为一次失败漏给调用方」。
 *
 * 判定与下推同源（[QueryFilter.rejectsSample]），两者必须继续保持一致。
 */
internal class FilteringCursor(
    cursor: Cursor,
    private val templates: List<Template>,
    private val table: Int,
    private val packageName: String = "",
) : CursorWrapper(cursor) {

    private val dataIndex = cursor.getColumnIndex(FileColumns.DATA)
    private val mimeTypeIndex = cursor.getColumnIndex(FileColumns.MIME_TYPE)
    private val mediaTypeIndex = cursor.getColumnIndex(FileColumns.MEDIA_TYPE)

    /** 可见行在原始结果集里的下标；null 表示还没扫过 */
    private var visiblePositions: IntArray? = null

    /** 当前位置的语义与 Cursor 一致：-1 = 首行之前，count = 末行之后 */
    private var position = -1

    override fun getCount(): Int = visible().size

    override fun getPosition(): Int = position

    override fun moveToPosition(position: Int): Boolean {
        val visible = visible()
        if (position < 0) {
            this.position = -1
            super.moveToPosition(-1)
            return false
        }
        if (position >= visible.size) {
            this.position = visible.size
            super.moveToPosition(super.getCount())
            return false
        }
        this.position = position
        return super.moveToPosition(visible[position])
    }

    override fun moveToFirst(): Boolean = moveToPosition(0)

    override fun moveToNext(): Boolean = moveToPosition(position + 1)

    override fun moveToLast(): Boolean = moveToPosition(visible().size - 1)

    override fun moveToPrevious(): Boolean = moveToPosition(position - 1)

    override fun isBeforeFirst(): Boolean = position < 0

    override fun isAfterLast(): Boolean = visiblePositions?.let { position >= it.size } ?: false

    override fun isFirst(): Boolean = position == 0

    override fun isLast(): Boolean = visiblePositions?.let { it.isNotEmpty() && position == it.size - 1 } ?: false

    /**
     * 扫一遍结果集，记下放行的行。
     *
     * 用窗口游标逐个取行而不是一次性装载：行数由调用方的 LIMIT 决定，扫描本身就是
     * provider 已经做过的一次顺序读，额外开销只有每行一次拒绝判定。
     */
    private fun visible(): IntArray {
        visiblePositions?.let { return it }
        val positions = visibleRowPositions(super.getCount()) { index ->
            if (!super.moveToPosition(index)) return@visibleRowPositions true
            val data = if (dataIndex >= 0) super.getString(dataIndex) else null
            val mimeType = if (mimeTypeIndex >= 0) super.getString(mimeTypeIndex) else null
            val mediaType = if (mediaTypeIndex >= 0) super.getInt(mediaTypeIndex) else null
            QueryFilter.rejectsSample(templates, table, data, mimeType, mediaType, packageName)
        }
        visiblePositions = positions
        position = -1
        super.moveToPosition(-1)
        return positions
    }

    companion object {
        /** 结果集里被拦截的行之外的原始下标，顺序保持与结果集一致。 */
        internal fun visibleRowPositions(count: Int, isRejected: (Int) -> Boolean): IntArray {
            if (count <= 0) return IntArray(0)
            var positions = IntArray(count)
            var size = 0
            for (index in 0 until count) {
                if (!isRejected(index)) positions[size++] = index
            }
            return if (size == count) positions else positions.copyOf(size)
        }
    }
}
