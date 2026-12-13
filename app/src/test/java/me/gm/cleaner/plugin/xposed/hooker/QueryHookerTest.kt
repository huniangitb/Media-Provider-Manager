package me.gm.cleaner.plugin.xposed.hooker

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * QueryHooker 的投影补列：只能补目标表真有的列。
 *
 * Android 16 的 music artist 表没有 _data，补一列就让 provider 抛 "no such column: _data"，
 * 兜底查询与行级过滤一起失败，规则过滤整份丢掉；缩略图 / playlist 表没有 mime_type 同理。
 */
class QueryHookerTest {
    @Test fun onlySimpleProjectionsCanBeExtendedForRowFiltering() {
        org.junit.Assert.assertTrue(QueryHooker.canFilterRows(arrayOf("_id")))
        for (expression in listOf("COUNT(*)", "DISTINCT owner", "*", "x AS _data")) {
            org.junit.Assert.assertFalse(QueryHooker.canFilterRows(arrayOf(expression)))
        }
    }

    @Test
    fun nullProjectionAsksForEveryColumnAlready() {
        assertNull(QueryHooker.extendProjection(null, MediaTables.FILES))
    }

    @Test
    fun filesProjectionGetsDataMimeTypeAndMediaType() {
        assertArrayEquals(
            arrayOf("_id", "_data", "mime_type", "media_type"),
            QueryHooker.extendProjection(arrayOf("_id"), MediaTables.FILES),
        )
    }

    @Test
    fun collectionViewsGetDataAndMimeTypeOnly() {
        // 集合视图的媒体类型是固定的，没有 media_type 列
        assertArrayEquals(
            arrayOf("_id", "_data", "mime_type"),
            QueryHooker.extendProjection(arrayOf("_id"), MediaTables.IMAGES_MEDIA),
        )
        assertArrayEquals(
            arrayOf("_id", "_data", "mime_type"),
            QueryHooker.extendProjection(arrayOf("_id"), MediaTables.DOWNLOADS),
        )
    }

    @Test
    fun thumbnailAndPlaylistTablesOnlyGetTheDataColumn() {
        assertArrayEquals(
            arrayOf("_id", "_data"),
            QueryHooker.extendProjection(arrayOf("_id"), MediaTables.IMAGES_THUMBNAILS),
        )
        assertArrayEquals(
            arrayOf("_id", "_data"),
            QueryHooker.extendProjection(arrayOf("_id"), MediaTables.AUDIO_PLAYLISTS),
        )
    }

    @Test
    fun metadataTablesAreLeftAlone() {
        val projection = arrayOf("_id", "artist")
        // 一列都不补，并且不复制数组
        assertSame(projection, QueryHooker.extendProjection(projection, MediaTables.AUDIO_ARTISTS))
    }

    @Test
    fun callerColumnsAreNeverDuplicated() {
        val projection = arrayOf("_id", "_data", "_DATA", "Mime_Type")
        val extended = QueryHooker.extendProjection(projection, MediaTables.FILES)!!

        // 大小写不敏感：调用方已经要过的列不再追加（重复列会让按列名取值的调用方读到第一个）
        assertArrayEquals(
            arrayOf("_id", "_data", "_DATA", "Mime_Type", "media_type"),
            extended,
        )
    }

    @Test
    fun completeProjectionIsReturnedAsIs() {
        val projection = arrayOf("_data", "mime_type", "media_type")
        assertSame(projection, QueryHooker.extendProjection(projection, MediaTables.FILES))
    }
}
