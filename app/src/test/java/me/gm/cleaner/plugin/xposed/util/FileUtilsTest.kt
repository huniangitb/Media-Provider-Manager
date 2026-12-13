package me.gm.cleaner.plugin.xposed.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 路径匹配工具的回归测试。
 *
 * 规则匹配依赖 [FileUtils.contains] 的目录边界语义：/Pictures 不能覆盖 /PicturesBackup，
 * 否则过滤 / 只读 / 重定向规则会误伤同前缀的兄弟目录。
 */
class FileUtilsTest {

    @Test
    fun includesPublicDirectoriesWithoutHiddenEnvironmentField() {
        assertTrue("Download" in FileUtils.standardDirs)
        assertTrue("DCIM" in FileUtils.standardDirs)
        assertTrue("Pictures" in FileUtils.standardDirs)
    }

    // ------------------------------------------------------------ normalizePath

    @Test
    fun normalizePathTrimsTrailingSeparators() {
        assertEquals("/storage/emulated/0/DCIM", FileUtils.normalizePath("/storage/emulated/0/DCIM/"))
        assertEquals("/storage/emulated/0/DCIM", FileUtils.normalizePath("/storage/emulated/0/DCIM//"))
    }

    @Test
    fun normalizePathCollapsesDotSegmentsAndRepeatedSeparators() {
        assertEquals(
            "/storage/emulated/0/DCIM",
            FileUtils.normalizePath("/storage/emulated/0/./DCIM"),
        )
        assertEquals(
            "/storage/emulated/0/Tracking",
            FileUtils.normalizePath("/storage/emulated/0/Download/../Tracking"),
        )
        assertEquals(
            "/storage/emulated/0/DCIM",
            FileUtils.normalizePath("//storage///emulated//0//DCIM"),
        )
    }

    @Test
    fun normalizePathKeepsTheStorageRoot() {
        assertEquals("/", FileUtils.normalizePath("/"))
        assertEquals("/", FileUtils.normalizePath(""))
    }

    // ---------------------------------------------------------------- contains

    @Test
    fun containsAcceptsSamePathAndDescendants() {
        assertTrue(FileUtils.contains("/storage/emulated/0/Pictures", "/storage/emulated/0/Pictures"))
        assertTrue(
            FileUtils.contains(
                "/storage/emulated/0/Pictures",
                "/storage/emulated/0/Pictures/Camera/photo.jpg",
            ),
        )
    }

    @Test
    fun containsRejectsSiblingAndStringPrefixes() {
        assertFalse(
            FileUtils.contains(
                "/storage/emulated/0/Pictures",
                "/storage/emulated/0/PicturesBackup/photo.jpg",
            ),
        )
        assertFalse(
            FileUtils.contains(
                "/storage/emulated/0/Pic",
                "/storage/emulated/0/Pictures/photo.jpg",
            ),
        )
        assertFalse(
            FileUtils.contains(
                "/storage/emulated/0/Pictures",
                "/storage/emulated/0/Download/photo.jpg",
            ),
        )
    }

    @Test
    fun containsIsCaseInsensitive() {
        assertTrue(
            FileUtils.contains(
                "/storage/emulated/0/Pictures",
                "/storage/emulated/0/pictures/photo.jpg",
            ),
        )
    }

    @Test
    fun containsMatchesEveryAbsolutePathBelowRoot() {
        assertTrue(FileUtils.contains("/", "/storage/emulated/0/photo.jpg"))
    }

    @Test
    fun containsSupportsFileOverloads() {
        assertTrue(FileUtils.contains(File("/storage/emulated/0/Pictures"), File("/storage/emulated/0/Pictures/a.jpg")))
        assertFalse(FileUtils.contains(File("/storage/emulated/0/Pictures"), File("/storage/emulated/0/PicturesBackup/a.jpg")))
    }

    @Test
    fun normalizedRulePathsMatchTrailingSlashDirectories() {
        // 规则里写 "/DCIM/" 时，先 normalizePath 再比较才能命中子文件
        val rule = FileUtils.normalizePath("/storage/emulated/0/DCIM/")
        assertTrue(FileUtils.contains(rule, "/storage/emulated/0/DCIM/photo.jpg"))
        assertFalse(FileUtils.contains(rule, "/storage/emulated/0/DCIM2/photo.jpg"))
    }

    // ------------------------------------------------------------ ensureParentDir

    @Test
    fun ensureParentDirAcceptsExistingDirectory() {
        val root = Files.createTempDirectory("nsp-ensure").toFile()
        val target = File(root, "Pictures/Taobao/tb.png")
        target.parentFile!!.mkdirs()
        assertTrue(FileUtils.ensureParentDir(target.path))
        assertTrue(target.parentFile!!.isDirectory)
    }

    @Test
    fun ensureParentDirCreatesMissingDirectory() {
        // 重定向目标目录由第一次写入顺带建出来，不必用户先手动 mkdir
        val root = Files.createTempDirectory("nsp-ensure").toFile()
        val target = File(root, "Pictures/Taobao/tb.png")
        assertTrue(FileUtils.ensureParentDir(target.path))
        assertTrue(target.parentFile!!.isDirectory)
    }

    @Test
    fun ensureParentDirFailsWhenParentPathIsAFile() {
        // 建不出来时报 false，调用方据此回退原路径，而不是硬改写落点
        val root = Files.createTempDirectory("nsp-ensure").toFile()
        val blocking = File(root, "Pictures").apply { writeText("not a dir") }
        val target = File(blocking, "Taobao/tb.png")
        assertFalse(FileUtils.ensureParentDir(target.path))
        assertFalse(File(blocking, "Taobao").exists())
    }

    @Test
    fun ensureParentDirWithoutParentIsTriviallyReady() {
        assertTrue(FileUtils.ensureParentDir("tb.png"))
    }

    @Test
    fun dotSegmentsMustBeNormalizedBeforeMatching() {
        // 当前 contains 不做规范化，调用方需要先 normalizePath：
        // 规范化后 ".." 逃逸的路径不再被当作子路径，而 "./" 仍能命中
        assertFalse(
            FileUtils.contains(
                "/storage/emulated/0/Download",
                FileUtils.normalizePath("/storage/emulated/0/Download/../Tracking/id.txt"),
            ),
        )
        assertTrue(
            FileUtils.contains(
                "/storage/emulated/0/Pictures/Camera",
                FileUtils.normalizePath("/storage/emulated/0/Pictures/./Camera/photo.jpg"),
            ),
        )
    }
}
