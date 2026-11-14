package me.gm.cleaner.plugin.model

import me.gm.cleaner.plugin.xposed.util.FileUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 逐行路径改写的回归测试。
 *
 * [PathMapping] 是查询结果改写 _data 的热路径实现：规则路径预先解析成绝对路径，
 * 每行只做一次前缀比较。这里锁住三件事：
 * 1. 目录边界匹配（"/DCIM" 不能吃掉 "/DCIM2"）；
 * 2. 大小写不敏感（与 FileUtils.contains 一致）；
 * 3. 多条映射时最长前缀优先，与 Templates.remapByRules 的语义一致。
 */
class PathMappingTest {

    private val root: String = FileUtils.externalStorageDirPath

    private fun mapping(from: String, to: String) = PathMapping("$root/$from", "$root/$to")

    @Test
    fun remapsExactPathAndChildren() {
        val m = mapping("DCIM/Backup", "Private")
        assertEquals("$root/Private", m.remap("$root/DCIM/Backup"))
        assertEquals("$root/Private/a.jpg", m.remap("$root/DCIM/Backup/a.jpg"))
    }

    @Test
    fun doesNotMatchSiblingDirectoryWithSamePrefix() {
        val m = mapping("DCIM/Backup", "Private")
        assertNull(m.remap("$root/DCIM/Backup2/a.jpg"))
        assertNull(m.remap("$root/DCIM/Other/a.jpg"))
    }

    @Test
    fun matchingIsCaseInsensitiveLikeFileUtilsContains() {
        val m = mapping("DCIM/Backup", "Private")
        assertEquals("$root/Private/a.jpg", m.remap("$root/dcim/backup/a.jpg"))
    }

    @Test
    fun emptyFromNeverMatches() {
        assertNull(PathMapping("", "$root/Private").remap("$root/DCIM/a.jpg"))
    }

    @Test
    fun longestPrefixWins() {
        val mappings = listOf(
            mapping("DCIM", "Private"),
            mapping("DCIM/Backup", "PrivateBackup"),
        )
        assertEquals(
            "$root/PrivateBackup/a.jpg",
            PathMapping.remapAll(mappings, "$root/DCIM/Backup/a.jpg"),
        )
        assertEquals(
            "$root/Private/a.jpg",
            PathMapping.remapAll(mappings, "$root/DCIM/a.jpg"),
        )
    }

    @Test
    fun untouchedWhenNothingMatchesOrListIsEmpty() {
        val mappings = listOf(mapping("DCIM", "Private"))
        assertEquals("$root/Movies/a.jpg", PathMapping.remapAll(mappings, "$root/Movies/a.jpg"))
        assertEquals("$root/Movies/a.jpg", PathMapping.remapAll(emptyList(), "$root/Movies/a.jpg"))
        assertEquals("", PathMapping.remapAll(mappings, ""))
    }
}
