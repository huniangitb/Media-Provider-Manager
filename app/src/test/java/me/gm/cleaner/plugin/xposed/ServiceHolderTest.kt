package me.gm.cleaner.plugin.xposed

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServiceHolderTest {
    @Test
    fun retriesFailedStartupButNeverStartsAfterShutdown() {
        val context = ContextWrapper(null)
        var attempts = 0
        val holder = ServiceHolder {
            attempts++
            error("startup failed")
        }
        repeat(2) { runCatching { holder.get(context) } }
        assertEquals(2, attempts)
        holder.shutdown()
        holder.shutdown()
        runCatching { holder.get(context) }
        assertEquals(2, attempts)
        assertNull(holder.current())
    }
}
