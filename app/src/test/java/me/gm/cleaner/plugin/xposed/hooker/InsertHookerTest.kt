package me.gm.cleaner.plugin.xposed.hooker

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class InsertHookerTest {
    @Test fun rejectionMatchesProviderReturnType() {
        assertEquals(0L, InsertHooker.rejectedInsertResult(29))
        for (sdk in 30..36) assertNull(InsertHooker.rejectedInsertResult(sdk))
    }

    @Test fun preservesSanitizedDirectoryHierarchy() {
        val path = arrayOf("Pictures", "_Hidden", "nested")
        assertSame(path, InsertHooker.androidQRelativePathSegments(path))
        assertArrayEquals(arrayOf("Pictures/Camera"), InsertHooker.androidQRelativePathSegments("Pictures/Camera"))
        assertNull(InsertHooker.androidQRelativePathSegments(arrayOf(123)))
        assertNull(InsertHooker.androidQRelativePathSegments(null))
    }
}
