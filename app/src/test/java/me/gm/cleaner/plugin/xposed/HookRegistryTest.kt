package me.gm.cleaner.plugin.xposed

import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import org.junit.Assert.*
import org.junit.Test

class HookRegistryTest {
    @Test fun queryAcceptsQThroughRAndForSelfOnSAndLater() {
        val base = arrayOf<Class<*>>(Uri::class.java, Array<String>::class.java, Bundle::class.java, CancellationSignal::class.java)
        assertTrue(HookSignatures.isQueryInternalSignature(base))
        assertTrue(HookSignatures.isQueryInternalSignature(base + java.lang.Boolean.TYPE))
        assertFalse(HookSignatures.isQueryInternalSignature(base.reversedArray()))
    }

    @Test fun insertAcceptsQNotifyAndModernExtras() {
        val int = java.lang.Integer.TYPE
        val q = arrayOf<Class<*>>(Any::class.java, int, Uri::class.java, ContentValues::class.java, int, java.lang.Boolean.TYPE)
        val r = arrayOf<Class<*>>(Any::class.java, Any::class.java, int, Uri::class.java, Bundle::class.java, ContentValues::class.java, int)
        assertTrue(HookSignatures.isInsertFileSignature(q, false))
        assertTrue(HookSignatures.isInsertFileSignature(r, true))
        assertFalse(HookSignatures.isInsertFileSignature(q, true))
        assertFalse(HookSignatures.isInsertFileSignature(r, false))
    }

    @Test fun deleteAndScanCheckPositionsBeforeVendorSuffix() {
        val q = arrayOf<Class<*>>(Uri::class.java, String::class.java, Array<String>::class.java)
        assertTrue(HookSignatures.isDeleteInternalSignature(q, false))
        assertFalse(HookSignatures.isDeleteInternalSignature(q, true))
        assertTrue(HookSignatures.isDeleteInternalSignature(arrayOf(Uri::class.java, Bundle::class.java), true))
        val scan = arrayOf<Class<*>>(String::class.java, String::class.java, Bundle::class.java, java.lang.Integer.TYPE)
        assertTrue(HookSignatures.isScanCallSignature(scan))
        assertFalse(HookSignatures.isScanCallSignature(scan.reversedArray()))
    }

    @Test fun retriesOnlyFailedRegistrations() {
        val hooks = HookRegistry<Int>()
        var calls = 0
        assertEquals(1, hooks.install("query") { ++calls })
        assertTrue(runCatching { hooks.install("insert") { error("transient") } }.isFailure)
        assertEquals(1, hooks.install("query") { ++calls })
        assertEquals(2, hooks.install("insert") { ++calls })
        hooks.retire()
        assertTrue(runCatching { hooks.install("query") { ++calls } }.isFailure)
        assertEquals(2, calls)
    }

    @Test fun matchesWholeAuthorityOnly() {
        assertTrue(isMediaAuthority("custom;media"))
        assertTrue(isMediaAuthority("com.google.android.providers.media.module"))
        assertFalse(isMediaAuthority("custom.media;downloads"))
        assertFalse(isMediaAuthority(null))
    }
}
