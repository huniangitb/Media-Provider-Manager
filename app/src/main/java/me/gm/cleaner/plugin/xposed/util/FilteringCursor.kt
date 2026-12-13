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
 * 一行里参与判定的三列。
 *
 * [mediaType] 为 null 表示结果集里没有 media_type 列，**或**这一行的值是 NULL——两者都不能
 * 当成 MEDIA_TYPE_NONE(0)：`getInt` 把 NULL 读成 0，「类型未知」会因此变成「确实不是媒体
 * 文件」，媒体类型白名单下本该放行的行被误拦。[mimeType] 缺失时同理由
 * [QueryFilter.RowFilter] 退回「类型未知」的语义。
 */
internal data class RowValues(
    val data: String?,
    val mimeType: String?,
    val mediaType: Int?,
)

/** [FilteringCursor] 扫描结果集用的最小游标视图（抽出来是为了能用内存表单测扫描与 NULL 语义） */
internal interface RowColumns {
    fun moveToPosition(position: Int): Boolean
    fun isNull(columnIndex: Int): Boolean
    fun getString(columnIndex: Int): String?
    fun getInt(columnIndex: Int): Int
}

/** 把 [Cursor] 包成 [RowColumns]；包的是内层游标，不经过 [FilteringCursor] 重写的定位方法 */
private class CursorRowColumns(private val cursor: Cursor) : RowColumns {
    override fun moveToPosition(position: Int): Boolean = cursor.moveToPosition(position)
    override fun isNull(columnIndex: Int): Boolean = cursor.isNull(columnIndex)
    override fun getString(columnIndex: Int): String? = cursor.getString(columnIndex)
    override fun getInt(columnIndex: Int): Int = cursor.getInt(columnIndex)
}

/**
 * 行级过滤游标：把过滤从 SQL 下推退回结果集上做。
 *
 * 只在过滤条件下推失败（MediaProvider 的 QueryBuilder 拒绝该条件，或 provider 刚启动、
 * 数据库还没就绪）时作为兜底。代价是分页精度——先由 provider 分好页再丢行，
 * 页长可能不足；换来的是「规则要求隐藏的行不会因为一次失败漏给调用方」。
 *
 * 判定与下推同源（[QueryFilter.RowFilter]，SQL 条件由 [QueryFilter.build] 编译），
 * 两者必须继续保持一致。
 */
internal class FilteringCursor(
    cursor: Cursor,
    templates: List<Template>,
    table: Int,
    packageName: String = "",
    private val publicColumnCount: Int = cursor.columnCount,
) : CursorWrapper(cursor) {

    /** 规则只编译一次：逐行复用一个 [QueryFilter.RowFilter]（原来每行都重新编译整份规则） */
    private val rowFilter = QueryFilter.rowFilter(templates, table, packageName)

    private val dataIndex = cursor.getColumnIndex(FileColumns.DATA)
    private val mimeTypeIndex = cursor.getColumnIndex(FileColumns.MIME_TYPE)
    private val mediaTypeIndex = cursor.getColumnIndex(FileColumns.MEDIA_TYPE)

    /** 扫描用视图：包的是内层游标，避免调用到本类重写的 moveToPosition（会递归） */
    private val columns: RowColumns = CursorRowColumns(cursor)

    /** 可见行在原始结果集里的下标；null 表示还没扫过 */
    private var visiblePositions: IntArray? = null

    /** 当前位置的语义与 Cursor 一致：-1 = 首行之前，count = 末行之后 */
    private var position = -1

    init {
        require(publicColumnCount in 0..cursor.columnCount && rowFilter.canEvaluate(dataIndex, mediaTypeIndex))
    }

    override fun getColumnCount(): Int = publicColumnCount
    override fun getColumnNames(): Array<String> = super.getColumnNames().take(publicColumnCount).toTypedArray()
    override fun getColumnName(columnIndex: Int): String {
        require(columnIndex in 0 until publicColumnCount)
        return super.getColumnName(columnIndex)
    }
    override fun getColumnIndex(columnName: String): Int =
        super.getColumnIndex(columnName).takeIf { it < publicColumnCount } ?: -1
    override fun getColumnIndexOrThrow(columnName: String): Int =
        getColumnIndex(columnName).also { require(it >= 0) { "Unknown column $columnName" } }

    override fun getCount(): Int = visible().size

    override fun move(offset: Int): Boolean = moveToPosition(position + offset)

    @Suppress("DEPRECATION")
    override fun requery(): Boolean {
        visiblePositions = null
        position = -1
        return super.requery()
    }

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

    override fun isBeforeFirst(): Boolean = position < 0 || count == 0

    override fun isAfterLast(): Boolean = count == 0 || position >= count

    override fun isFirst(): Boolean = position == 0 && count > 0

    override fun isLast(): Boolean = visiblePositions?.let { it.isNotEmpty() && position == it.size - 1 } ?: false

    /**
     * 扫一遍结果集，记下放行的行。
     *
     * 用窗口游标逐个取行而不是一次性装载：行数由调用方的 LIMIT 决定，扫描本身就是
     * provider 已经做过的一次顺序读，额外开销只有每行一次「三列读取 + 已编译规则判定」。
     */
    private fun visible(): IntArray {
        visiblePositions?.let { return it }
        val positions = visibleRowPositions(
            super.getCount(), columns, dataIndex, mimeTypeIndex, mediaTypeIndex,
        ) { row -> rowFilter.rejectsRow(row.data, row.mediaType) }
        visiblePositions = positions
        position = -1
        super.moveToPosition(-1)
        return positions
    }

    companion object {
        /**
         * 结果集里被放行的行之外的原始下标，顺序与结果集一致。
         *
         * 列缺失（下标 -1）与 NULL 都由 [readRowValues] 折成 null 再交给 [isRejected]，
         * 判定侧不会再把「未知」当成 0。
         */
        internal fun visibleRowPositions(
            count: Int,
            columns: RowColumns,
            dataIndex: Int,
            mimeTypeIndex: Int,
            mediaTypeIndex: Int,
            isRejected: (RowValues) -> Boolean,
        ): IntArray {
            if (count <= 0) return IntArray(0)
            var positions = IntArray(count)
            var size = 0
            for (index in 0 until count) {
                // 读不到这一行就不再往后扫：与「读不到当拒绝」同口径
                if (!columns.moveToPosition(index)) break
                if (!isRejected(readRowValues(columns, dataIndex, mimeTypeIndex, mediaTypeIndex))) {
                    positions[size++] = index
                }
            }
            return if (size == count) positions else positions.copyOf(size)
        }

        /** 取一行的三列；列缺失（下标 -1）与 NULL 都读成 null */
        internal fun readRowValues(
            columns: RowColumns,
            dataIndex: Int,
            mimeTypeIndex: Int,
            mediaTypeIndex: Int,
        ): RowValues = RowValues(
            data = if (dataIndex >= 0) columns.getString(dataIndex) else null,
            mimeType = if (mimeTypeIndex >= 0) columns.getString(mimeTypeIndex) else null,
            mediaType = if (mediaTypeIndex >= 0 && !columns.isNull(mediaTypeIndex)) {
                columns.getInt(mediaTypeIndex)
            } else {
                null
            },
        )
    }
}
