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

import android.app.RecoverableSecurityException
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
import me.gm.cleaner.plugin.xposed.ManagerService
import me.gm.cleaner.plugin.xposed.ServiceHolder
import me.gm.cleaner.plugin.xposed.util.MimeUtils
import java.io.File
import java.lang.reflect.InvocationTargetException

class DeleteHooker(
    private val services: ServiceHolder,
    override val invokers: InvokerCache,
) : XposedInterface.Hooker, MediaProviderHooker {
    @Throws(Throwable::class)
    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (chain.isFuseThread || chain.isSystemCallingPackage) {
            return chain.proceed()
        }
        /** ARGUMENTS */
        val uri = chain.getArg(0) as Uri
        val extras = chain.getArgs().getOrNull(1) as? Bundle ?: Bundle.EMPTY
        dlog("deleteInternal called: uri=$uri, callingPackage=${chain.callingPackage}")
        val userWhere: String? = try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> extras?.getString(
                    QUERY_ARG_SQL_SELECTION
                )

                Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> chain.getArg(1) as? String
                else -> throw UnsupportedOperationException()
            }
        } catch (t: Throwable) {
            dlog("Error getting userWhere: $t")
            null
        }
        val userWhereArgs: Array<String>? = try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> extras?.getStringArray(
                    QUERY_ARG_SQL_SELECTION_ARGS
                )

                Build.VERSION.SDK_INT == Build.VERSION_CODES.Q ->
                    (chain.getArgs().getOrNull(2) as? Array<*>)?.mapNotNull { it as? String }?.toTypedArray()
                else -> throw UnsupportedOperationException()
            }
        } catch (t: Throwable) {
            dlog("Error getting userWhereArgs: $t")
            null
        }

        // 热加载后新代码不会继承旧 generation 的 ManagerService：首次拦截时按 provider 的 Context 重建
        val service = try {
            services.get((chain.thisObject as? android.content.ContentProvider)?.context)
        } catch (t: Throwable) {
            L.e("DeleteHooker", "ManagerService unavailable, passing delete through", t)
            return chain.proceed()
        }

        /** RULES SNAPSHOT + FAST PATH */
        // 删除前本来要先自己查一遍「要删哪些行」才能判断只读规则（多一次 query + 反射），
        // 该应用没有任何生效规则、也没开用量记录时这些代价都是白付的：直接放行。
        val callingPkg = try {
            chain.callingPackage
        } catch (t: Throwable) {
            dlog("Error getting calling package: $t")
            ""
        }
        val templates = service.ruleSp.templates
        val applicableTemplates = templates.getApplicableTemplates(callingPkg)
        // 预编译规则集：批量删除时逐行只剩已编译匹配器
        val applicableRules = templates.ruleSnapshot(applicableTemplates, callingPkg)
        val recording = service.recordingEnabled
        if (applicableTemplates.isEmpty() && !recording) {
            return chain.proceed()
        }

        /** PARSE */
        val thisObj = chain.thisObject ?: return chain.proceed()
        val match = try {
            chain.matchUri(uri, chain.isCallingPackageAllowedHidden)
        } catch (t: Throwable) {
            dlog("Error matching URI: $t")
            return chain.proceed()
        }
        dlog("Matched table: $match")
        val data = mutableListOf<String>()
        val mimeType = mutableListOf<String>()
        when (match) {
            MediaTables.AUDIO_MEDIA_ID, MediaTables.VIDEO_MEDIA_ID, MediaTables.IMAGES_MEDIA_ID -> {
                try {
                    when {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                            val enforceCallingPermission = findMethodUp(
                                thisObj.javaClass, "enforceCallingPermission",
                                Uri::class.java, Bundle::class.java, java.lang.Boolean.TYPE
                            )
                            if (enforceCallingPermission != null) {
                                enforceCallingPermission.invoke(thisObj, uri, extras, true)
                            }
                        }

                        Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                            val enforceCallingPermission = findMethodUp(
                                thisObj.javaClass, "enforceCallingPermission",
                                Uri::class.java, java.lang.Boolean.TYPE
                            )
                            if (enforceCallingPermission != null) {
                                enforceCallingPermission.invoke(thisObj, uri, true)
                            }
                        }
                    }
                } catch (e: InvocationTargetException) {
                    if (e.targetException is RecoverableSecurityException) {
                        // Give callers interacting with a specific media item a chance to
                        // escalate access if they don't already have it
                        return chain.proceed()
                    }
                }

                val qb = callGetQueryBuilderDelete(thisObj, TYPE_DELETE, match, uri, extras)
                if (qb == null) {
                    L.e("DeleteHooker", "QueryBuilder is null (getQueryBuilder reflection failed), skipping delete hook. uri=$uri")
                    return chain.proceed()
                }
                val helper = try {
                    val getDbForUri = findMethodUp(thisObj.javaClass, "getDatabaseForUri", Uri::class.java)
                    if (getDbForUri != null) getDbForUri.invoke(thisObj, uri) else null
                } catch (t: Throwable) {
                    dlog("Error calling getDatabaseForUri in DeleteHooker: $t")
                    null
                }
                if (helper == null) return chain.proceed()
                val projection = arrayOf(
                    FileColumns.MEDIA_TYPE,
                    FileColumns.DATA,
                    FileColumns._ID,
                    FileColumns.IS_DOWNLOAD,
                    FileColumns.MIME_TYPE,
                )

                val c = try {
                    when {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                            // On R+, QB.query uses Bundle-based signature: (DatabaseHelper, String[], Bundle, CancellationSignal)
                            val deleteQueryArgs = Bundle().apply {
                                userWhere?.let { putString(QUERY_ARG_SQL_SELECTION, it) }
                                userWhereArgs?.let { putStringArray(QUERY_ARG_SQL_SELECTION_ARGS, it) }
                            }
                            // 不能按精确签名 getDeclaredMethod：Android 16 起 query 的首参是 DatabaseHelper
                            // （不是 Object），精确匹配会抛 NoSuchMethodException，让整段删除检查被静默跳过。
                            // 与 QueryHooker 一致，按名 + 参数个数解析真实方法，再走 ORIGIN 调用。
                            val qbQuery = findMethodsUp(qb.javaClass, "query")
                                .firstOrNull { it.parameterCount == 4 }
                                ?: throw NoSuchMethodException("query(4 params) not found on " + qb.javaClass.name)
                            invokers.invokeOrigin(qbQuery, qb, helper, projection, deleteQueryArgs, null)
                        }

                        Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                            val getWritableDb = helper.javaClass.getDeclaredMethod("getWritableDatabase")
                            getWritableDb.isAccessible = true
                            val db = getWritableDb.invoke(helper)
                            val qbQuery = findMethodsUp(qb.javaClass, "query")
                                .firstOrNull { it.parameterCount == 9 }
                                ?: throw NoSuchMethodException("query(9 params) not found on " + qb.javaClass.name)
                            invokers.invokeOrigin(
                                qbQuery, qb, db, projection, userWhere, userWhereArgs,
                                null, null, null, null, null
                            )
                        }

                        else -> throw UnsupportedOperationException()
                    } as Cursor
                } catch (t: Throwable) {
                    dlog("Error in qb.query (DeleteHooker): $t")
                    return chain.proceed()
                }
                try {
                    if (c.count == 0) {
                        return chain.proceed()
                    }
                    while (c.moveToNext()) {
                        data += c.getString(1)
                        mimeType += c.getString(4)
                    }
                } finally {
                    c.close()
                }
            }

            MediaTables.FILES -> if (userWhereArgs != null) {
                data += userWhereArgs
                data.mapTo(mimeType) { MimeUtils.resolveMimeType(File(it)) }
            }

            else -> return chain.proceed() // We don't care about these data, just ignore.
        }

        // 只读路径检查：阻止删除 readOnlyPaths 中的文件。
        // 批量删除时这里会逐行匹配：先廉价判断「有没有任何只读规则」，没有就整段跳过。
        try {
            val hasReadOnly = applicableRules.hasReadOnlyRules &&
                    data.any { d -> applicableRules.isReadOnlyPath(d) }
            if (hasReadOnly) {
                return 0
            }
        } catch (e: Exception) {
            L.e("DeleteHooker", "isReadOnlyPath failed", e)
        }

        // There is a system confirm dialog before deletion, thus we don't intercept delete operation.

        /** RECORD - use async insert */
        // 写库的明细必须有界：删除前的 data 列表仍按原逻辑完整收集（只读路径检查要用全部
        // 路径），但记录只带最多 MAX_DETAILS 条样本，并显式标记为「已截断的前置样本」。
        if (recording) {
            val sampleSize = minOf(data.size, RecordPolicy.MAX_DETAILS)
            service.insertRecordAsync(
                MediaProviderRecord(
                    0,
                    System.currentTimeMillis(),
                    callingPkg,
                    match,
                    OP_DELETE,
                    data.take(sampleSize),
                    mimeType.take(sampleSize),
                    MutableList(sampleSize) { false },
                    sampleKind = if (sampleSize == 0) RecordPolicy.SAMPLE_NONE else RecordPolicy.SAMPLE_DETAILS,
                    detailsTruncated = true,
                )
            )
        }

        return chain.proceed()
    }

    private val TYPE_DELETE: Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> 3
        Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> 2
        else -> throw UnsupportedOperationException()
    }
}