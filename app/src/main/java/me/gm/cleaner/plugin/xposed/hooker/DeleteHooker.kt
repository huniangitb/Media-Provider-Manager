/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *     required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.gm.cleaner.plugin.xposed.hooker

import android.content.ContentResolver.QUERY_ARG_SQL_SELECTION
import android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore.Files.FileColumns
import io.github.libxposed.api.XposedInterface
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_DELETE
import me.gm.cleaner.plugin.dao.MediaProviderRecord
import me.gm.cleaner.plugin.recording.RecordPolicy
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.InvokerCache
import me.gm.cleaner.plugin.xposed.ServiceHolder
import java.lang.reflect.Method

class DeleteHooker(
    private val services: ServiceHolder,
    override val invokers: InvokerCache,
) : XposedInterface.Hooker, MediaProviderHooker {
    @Throws(Throwable::class)
    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (chain.isFuseThread) return chain.proceed()
        val callingPkg = chain.callingPackage
        if (callingPkg in MediaTables.SYSTEM_CALLING_PACKAGES) return chain.proceed()
        val thisObj = chain.thisObject ?: return chain.proceed()
        val service = try {
            services.get((thisObj as? android.content.ContentProvider)?.context)
        } catch (t: Throwable) {
            L.e("DeleteHooker", "ManagerService unavailable, passing delete through", t)
            return chain.proceed()
        }
        val templates = service.ruleSp.templates
        val rules = templates.ruleSnapshot(templates.getApplicableTemplates(callingPkg), callingPkg)
        val recording = service.recordingEnabled
        if (!rules.hasReadOnlyRules && !recording) return chain.proceed()

        val args = chain.args
        val uri = args.getOrNull(0) as? Uri ?: return chain.proceed()
        val match = try {
            chain.matchUri(uri, chain.isCallingPackageAllowedHidden)
        } catch (t: Throwable) {
            dlog("Error matching URI: $t")
            return chain.proceed()
        }
        if (!MediaTables.deletesFiles(match)) return chain.proceed()

        val data = mutableListOf<String>()
        val mimeType = mutableListOf<String>()
        val blocked = try {
            val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            val extras = (args.getOrNull(1) as? Bundle)?.let { Bundle(it) } ?: Bundle()
            if (MediaTables.promptsForDelete(match)) {
                if (modern) {
                    findMethodUp(thisObj.javaClass, "enforceCallingPermission",
                        Uri::class.java, Bundle::class.java, java.lang.Boolean.TYPE
                    )?.invoke(thisObj, uri, extras, true)
                } else {
                    findMethodUp(thisObj.javaClass, "enforceCallingPermission",
                        Uri::class.java, java.lang.Boolean.TYPE
                    )?.invoke(thisObj, uri, true)
                }
            }
            // selectionArgs 可能是行 ID 或通配符，必须用删除操作自己的条件查出实际路径。
            val projection = if (recording) arrayOf(FileColumns.DATA, FileColumns.MIME_TYPE)
                else arrayOf(FileColumns.DATA)
            val cursor = queryTargets(thisObj, match, uri, extras, args, projection, modern)
            var denied = false
            cursor?.use {
                while (it.moveToNext()) {
                    val path = it.getString(0) ?: continue
                    if (rules.hasReadOnlyRules && rules.isReadOnlyPath(path)) {
                        denied = true
                        break
                    }
                    if (recording && data.size < RecordPolicy.MAX_DETAILS) {
                        data += path
                        mimeType += it.getString(1).orEmpty()
                        if (!rules.hasReadOnlyRules && data.size == RecordPolicy.MAX_DETAILS) break
                    }
                }
            }
            denied
        } catch (t: Throwable) {
            // 由原始 deleteInternal 处理权限请求和异常。
            dlog("Delete prequery unavailable: $t")
            return chain.proceed()
        }
        if (blocked) return 0
        if (data.isNotEmpty()) {
            try {
                service.insertRecordAsync(
                    MediaProviderRecord(
                        0, System.currentTimeMillis(), callingPkg, match, OP_DELETE,
                        data, mimeType, List(data.size) { false },
                        sampleKind = RecordPolicy.SAMPLE_DETAILS, detailsTruncated = true,
                    )
                )
            } catch (t: Throwable) {
                dlog("Failed to record delete usage: $t")
            }
        }
        return chain.proceed()
    }

    private fun queryTargets(
        provider: Any, match: Int, uri: Uri, extras: Bundle, args: List<*>,
        projection: Array<String>, modern: Boolean,
    ): Cursor? {
        val helper = findMethodUp(provider.javaClass, "getDatabaseForUri", Uri::class.java)
            ?.invoke(provider, uri) ?: return null
        val qb = callGetQueryBuilderDelete(provider, TYPE_DELETE, match, uri, extras) ?: return null
        val db = if (modern) helper else {
            // Q 的 DatabaseHelper 从 SQLiteOpenHelper 继承 getWritableDatabase。
            findMethodUp(helper.javaClass, "getWritableDatabase")?.invoke(helper) ?: return null
        }
        val query = findMethodsUp(qb.javaClass, "query").firstOrNull { matchesQuery(it, db, modern) }
            ?: return null
        return if (modern) {
            val selection = Bundle().apply {
                putString(QUERY_ARG_SQL_SELECTION, extras.getString(QUERY_ARG_SQL_SELECTION))
                putStringArray(QUERY_ARG_SQL_SELECTION_ARGS, extras.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS))
            }
            invokers.invokeOrigin(query, qb, db, projection, selection, null)
        } else {
            invokers.invokeOrigin(query, qb, db, projection, args.getOrNull(1), args.getOrNull(2),
                null, null, null, null, null)
        } as? Cursor
    }

    companion object {
        internal fun matchesQuery(method: Method, db: Any, modern: Boolean): Boolean {
            val params = method.parameterTypes
            if (params.size != (if (modern) 4 else 9) || !params[0].isInstance(db) ||
                params[1] != Array<String>::class.java || params.last() != CancellationSignal::class.java ||
                !Cursor::class.java.isAssignableFrom(method.returnType)) return false
            return if (modern) params[2] == Bundle::class.java else
                params[2] == String::class.java && params[3] == Array<String>::class.java &&
                    (4..7).all { params[it] == String::class.java }
        }
    }

    private val TYPE_DELETE: Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> 3
        Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> 2
        else -> throw UnsupportedOperationException()
    }
}