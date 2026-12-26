package me.gm.cleaner.plugin.xposed

import android.content.pm.PackageInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class PackageListTest {
    private open class ParceledListSlice(private val packages: List<PackageInfo>) {
        fun getList() = packages
    }

    private class PackageInfoList(packages: List<PackageInfo>) : ParceledListSlice(packages)

    @Test
    fun nullSliceMatchesFrameworkEmptyResult() {
        assertEquals(emptyList<PackageInfo>(), unpackPackageList(null))
    }

    @Test
    fun readsDeclaredAndInheritedPackageLists() {
        val packages = listOf(PackageInfo(), PackageInfo())
        assertEquals(packages, unpackPackageList(ParceledListSlice(packages)))
        assertEquals(packages, unpackPackageList(PackageInfoList(packages)))
    }
}
