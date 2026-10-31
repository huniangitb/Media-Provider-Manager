package me.gm.cleaner.plugin.xposed.util

import android.provider.MediaStore.Files.FileColumns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * MIME 类型判定的回归测试（按现有实现断言）。
 *
 * 媒体类型映射直接决定 permitted_media_types 的拦截结果，
 * 因此播放列表 / 字幕这类「子类型优先」的判定必须固定下来。
 */
class MimeUtilsTest {

    @Test
    fun resolveMediaTypeMapsTypicalMimeTypes() {
        assertEquals(FileColumns.MEDIA_TYPE_IMAGE, MimeUtils.resolveMediaType("image/jpeg"))
        assertEquals(FileColumns.MEDIA_TYPE_IMAGE, MimeUtils.resolveMediaType("image/png"))
        assertEquals(FileColumns.MEDIA_TYPE_AUDIO, MimeUtils.resolveMediaType("audio/mpeg"))
        assertEquals(FileColumns.MEDIA_TYPE_AUDIO, MimeUtils.resolveMediaType("audio/flac"))
        assertEquals(FileColumns.MEDIA_TYPE_VIDEO, MimeUtils.resolveMediaType("video/mp4"))
        assertEquals(FileColumns.MEDIA_TYPE_VIDEO, MimeUtils.resolveMediaType("video/quicktime"))
        assertEquals(FileColumns.MEDIA_TYPE_DOCUMENT, MimeUtils.resolveMediaType("application/pdf"))
        assertEquals(FileColumns.MEDIA_TYPE_DOCUMENT, MimeUtils.resolveMediaType("application/epub+zip"))
        assertEquals(FileColumns.MEDIA_TYPE_SUBTITLE, MimeUtils.resolveMediaType("application/x-subrip"))
        assertEquals(FileColumns.MEDIA_TYPE_PLAYLIST, MimeUtils.resolveMediaType("audio/x-mpegurl"))
    }

    @Test
    fun resolveMediaTypeFallsBackToNone() {
        assertEquals(FileColumns.MEDIA_TYPE_NONE, MimeUtils.resolveMediaType(null))
        assertEquals(FileColumns.MEDIA_TYPE_NONE, MimeUtils.resolveMediaType(""))
        assertEquals(FileColumns.MEDIA_TYPE_NONE, MimeUtils.resolveMediaType("application/octet-stream"))
        assertEquals(FileColumns.MEDIA_TYPE_NONE, MimeUtils.resolveMediaType("image"))
    }

    @Test
    fun resolveMediaTypeIsCaseInsensitive() {
        assertEquals(FileColumns.MEDIA_TYPE_IMAGE, MimeUtils.resolveMediaType("IMAGE/JPEG"))
        assertEquals(FileColumns.MEDIA_TYPE_AUDIO, MimeUtils.resolveMediaType("Audio/MPEG"))
        assertEquals(FileColumns.MEDIA_TYPE_DOCUMENT, MimeUtils.resolveMediaType("APPLICATION/PDF"))
        assertEquals(FileColumns.MEDIA_TYPE_PLAYLIST, MimeUtils.resolveMediaType("AUDIO/MPEGURL"))
    }

    @Test
    fun specificFamiliesTakePriorityOverGenericOnes() {
        // 播放列表优先于 audio/*
        assertTrue(MimeUtils.isAudioMimeType("audio/x-mpegurl"))
        assertEquals(FileColumns.MEDIA_TYPE_PLAYLIST, MimeUtils.resolveMediaType("audio/x-mpegurl"))
        // 字幕优先于 text/* 文档
        assertTrue(MimeUtils.isDocumentMimeType("text/vtt"))
        assertEquals(FileColumns.MEDIA_TYPE_SUBTITLE, MimeUtils.resolveMediaType("text/vtt"))
        assertEquals(FileColumns.MEDIA_TYPE_SUBTITLE, MimeUtils.resolveMediaType("application/smil+xml"))
        // text/* 一律算文档
        assertEquals(FileColumns.MEDIA_TYPE_DOCUMENT, MimeUtils.resolveMediaType("text/plain"))
    }

    @Test
    fun mimeTypeFamilyPredicates() {
        assertTrue(MimeUtils.isAudioMimeType("audio/mpeg"))
        assertFalse(MimeUtils.isAudioMimeType("video/mp4"))
        assertFalse(MimeUtils.isAudioMimeType(null))
        assertTrue(MimeUtils.isVideoMimeType("video/mp4"))
        assertFalse(MimeUtils.isVideoMimeType("audio/mpeg"))
        assertFalse(MimeUtils.isVideoMimeType(null))
        assertTrue(MimeUtils.isImageMimeType("image/webp"))
        assertFalse(MimeUtils.isImageMimeType("application/pdf"))
        assertFalse(MimeUtils.isImageMimeType(null))
        assertTrue(MimeUtils.isDocumentMimeType("application/msword"))
        assertFalse(MimeUtils.isDocumentMimeType("image/png"))
        assertFalse(MimeUtils.isDocumentMimeType(null))
        assertTrue(MimeUtils.isPlaylistMimeType("application/vnd.apple.mpegurl"))
        assertFalse(MimeUtils.isPlaylistMimeType("audio/mpeg"))
        assertFalse(MimeUtils.isPlaylistMimeType(null))
        assertTrue(MimeUtils.isSubtitleMimeType("application/x-extension-srt"))
        assertFalse(MimeUtils.isSubtitleMimeType("video/mp4"))
        assertFalse(MimeUtils.isSubtitleMimeType(null))
    }

    @Test
    fun caseInsensitiveStringHelpers() {
        assertTrue(MimeUtils.equalIgnoreCase("image/jpeg", "IMAGE/JPEG"))
        assertFalse(MimeUtils.equalIgnoreCase("image/jpeg", "image/png"))
        assertFalse(MimeUtils.equalIgnoreCase(null, "image/jpeg"))
        assertTrue(MimeUtils.startsWithIgnoreCase("image/jpeg", "IMAGE/"))
        assertFalse(MimeUtils.startsWithIgnoreCase("image/jpeg", "video/"))
        assertFalse(MimeUtils.startsWithIgnoreCase("image/jpeg", "image/jpeg2"))
        assertFalse(MimeUtils.startsWithIgnoreCase(null, "image/"))
        assertFalse(MimeUtils.startsWithIgnoreCase("image/jpeg", null))
    }

    @Test
    fun extractFileExtensionHandlesEdgeCases() {
        assertEquals("JPG", MimeUtils.extractFileExtension("/storage/emulated/0/DCIM/photo.JPG"))
        assertEquals("mp4", MimeUtils.extractFileExtension("video.mp4"))
        assertEquals("c", MimeUtils.extractFileExtension("a.b.c"))
        assertEquals("", MimeUtils.extractFileExtension("photo."))
        assertNull(MimeUtils.extractFileExtension("/storage/emulated/0/Download/README"))
        assertNull(MimeUtils.extractFileExtension(null))
    }

    @Test
    fun extractPrimaryTypeSplitsOnTheFirstSlash() {
        assertEquals("image", MimeUtils.extractPrimaryType("image/jpeg"))
        assertEquals("application", MimeUtils.extractPrimaryType("application/vnd.ms-excel"))
        assertThrows(IllegalArgumentException::class.java) {
            MimeUtils.extractPrimaryType("jpeg")
        }
    }

    @Test
    fun resolveMimeTypeFallsBackToUnknownWithoutAnExtension() {
        // 无扩展名时不会走到 MimeTypeMap，直接返回 application/octet-stream
        assertEquals(
            "application/octet-stream",
            MimeUtils.resolveMimeType(File("/storage/emulated/0/Download/README")),
        )
    }
}
