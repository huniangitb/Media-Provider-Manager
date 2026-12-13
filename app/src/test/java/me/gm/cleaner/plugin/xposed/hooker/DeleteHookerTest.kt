package me.gm.cleaner.plugin.xposed.hooker

import android.database.Cursor
import android.net.Uri
import java.util.function.Consumer
import android.os.Bundle
import android.os.CancellationSignal
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeleteHookerTest {
    @Test fun fileBackedIdsAndCollectionsUsePathChecks() {
        for (table in listOf(1, 2, 100, 101, 110, 111, 200, 201, 700, 701, 800, 801)) {
            assertTrue("table $table", MediaTables.deletesFiles(table))
            assertTrue(MediaTables.promptsForDelete(table) == (table in listOf(2, 101, 201)))
        }
        for (table in listOf(112, 113, 114, 116, 300, 500, -1)) {
            assertFalse(MediaTables.deletesFiles(table))
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private class LegacyProvider {
        fun getQueryBuilder(type: Int, uri: Uri, table: Int, args: Bundle) = Builder()
        fun getQueryBuilder(type: Int, uri: Uri, table: String, args: Bundle) = Builder()
    }

    @Suppress("UNUSED_PARAMETER")
    private class ModernProvider {
        fun getQueryBuilder(type: Int, table: Int, uri: Uri, args: Bundle, honored: Consumer<String>) = Builder()
        fun getQueryBuilder(type: Int, table: Int, uri: Uri, args: Bundle, flag: Boolean) = Builder()
    }

    @Test fun matchesEachProvidersBuilderAndRejectsVendorOverloads() {
        for (owner in listOf(LegacyProvider::class.java, ModernProvider::class.java, LegacyProvider::class.java)) {
            val methods = owner.declaredMethods.filter { it.name == "getQueryBuilder" }
            val plan = requireNotNull(MediaProviderHooker.builderPlan(methods))
            assertTrue(plan.method.declaringClass == owner)
            assertTrue(plan.uriSecond == (owner == LegacyProvider::class.java))
            assertTrue(MediaProviderHooker.builderPlan(methods - plan.method) == null)
        }
    }

    private open class Helper
    private class Child : Helper()

    @Suppress("UNUSED_PARAMETER")
    private class Builder {
        fun query(db: Helper, projection: Array<String>, extras: Bundle, signal: CancellationSignal?): Cursor? = null
        fun query(db: String, projection: Array<String>, extras: Bundle, signal: CancellationSignal?): Cursor? = null
        fun query(db: Helper, projection: Array<String>, sort: String, signal: CancellationSignal?): Cursor? = null
        fun query(db: Helper, projection: Array<String>, where: String?, args: Array<String>?,
                  group: String?, having: String?, sort: String?, limit: String?, signal: CancellationSignal?): Cursor? = null
    }

    @Test fun rejectsUnrelatedOverloadsAndAcceptsHelperSubclasses() {
        val methods = Builder::class.java.declaredMethods.filter { it.name == "query" }
        val db = Child()
        val modern = methods.single { DeleteHooker.matchesQuery(it, db, true) }
        assertTrue(modern.parameterTypes[0] == Helper::class.java)
        assertTrue(modern.parameterTypes[2] == Bundle::class.java)
        val legacy = methods.single { DeleteHooker.matchesQuery(it, db, false) }
        assertTrue(legacy.parameterCount == 9)
    }
}
