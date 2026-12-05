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

import android.content.ClipDescription
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.FileUtils
import android.provider.MediaStore
import android.text.TextUtils
import io.github.libxposed.api.XposedInterface
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_INSERT
import me.gm.cleaner.plugin.dao.MediaProviderRecord
import me.gm.cleaner.plugin.xposed.InvokerCache
import me.gm.cleaner.plugin.xposed.ManagerService
import me.gm.cleaner.plugin.xposed.ServiceHolder
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.util.FileUtils as NspFileUtils
import me.gm.cleaner.plugin.xposed.util.MimeUtils
import java.io.File
import java.util.*

class InsertHooker(
    private val services: ServiceHolder,
    override val invokers: InvokerCache,
) : XposedInterface.Hooker, MediaProviderHooker {
    @Throws(Throwable::class)
    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (chain.isFuseThread || chain.isSystemCallingPackage) {
            return chain.proceed()
        }
        /** ARGUMENTS */
        // 参数转储只在 debug 下做：每次 insert 都拼 N+1 个字符串、调 N+1 次 getArgs()
        if (L.isDebug) {
            val args = chain.args
            L.d("InsertHooker", "insertFile called. Args size: " + args.size)
            args.forEachIndexed { index, arg ->
                L.d("InsertHooker", "arg[" + index + "]: " + arg?.javaClass?.name + " = " + arg)
            }
        }

        val match = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) chain.getArg(2) else chain.getArg(1)
        } catch (t: Throwable) {
            dlog("Error getting match arg: $t")
            null
        } as? Int ?: return chain.proceed()

        val uri = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) chain.getArg(3) else chain.getArg(2)
        } catch (t: Throwable) {
            dlog("Error getting uri arg: $t")
            null
        } as? Uri ?: return chain.proceed()

        val extras = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) chain.getArg(4) else Bundle.EMPTY
        } catch (t: Throwable) {
            dlog("Error getting extras arg: $t")
            Bundle.EMPTY
        } as Bundle

        val values = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) chain.getArg(5) else chain.getArg(3)
        } catch (t: Throwable) {
            dlog("Error getting values arg: $t")
            null
        } as? ContentValues ?: return chain.proceed()

        val mediaType = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) chain.getArg(6) else chain.getArg(4)
        } catch (t: Throwable) {
            dlog("Error getting mediaType arg: $t")
            return chain.proceed()
        } as Int

        // Android 16 compatibility: Skip if this is an Android/data directory operation
        val relativePath = values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)
        if (isAndroidDataOperation(relativePath)) {
            dlog("Skipping Android/data directory operation: $relativePath")
            return chain.proceed()
        }

        // 热加载后新代码不会继承旧 generation 的 ManagerService：首次拦截时按 provider 的 Context 重建
        val service = try {
            services.get((chain.thisObject as? android.content.ContentProvider)?.context)
        } catch (t: Throwable) {
            L.e("InsertHooker", "ManagerService unavailable, passing insert through", t)
            return chain.proceed()
        }

        /** RULES SNAPSHOT + FAST PATH */
        // 规则可能被热替换：一次拦截只取一份快照，过滤 / 只读 / 重定向共用，
        // 不再各自去查一次 LRU 缓存（每次查询都要抢同一把锁）。
        val callingPkg = try {
            chain.callingPackage
        } catch (t: Throwable) {
            dlog("Error getting calling package: $t")
            ""
        }
        val templates = service.ruleSp.templates
        val applicableTemplates = templates.getApplicableTemplates(callingPkg)
        val insertTemplates = templates.getFilteredTemplates(javaClass, callingPkg)
        // 预编译规则集：拦截判定 / 只读 / 重定向共用同一份，逐条路径只剩已编译的匹配器
        val applicableRules = templates.ruleSnapshot(applicableTemplates, callingPkg)
        val insertRules = templates.ruleSnapshot(insertTemplates, callingPkg)
        val recording = service.recordingEnabled
        // 快速放行：这个应用没有任何生效规则、且记录关闭时，连 ensureUniqueFileColumns 的
        // 反射链（6-8 次 findMethodUp + invoke）都不必跑 —— MediaProvider 自己会补这些列。
        if (insertTemplates.isEmpty() && applicableTemplates.isEmpty() && !recording) {
            return chain.proceed()
        }

        /** PARSE */
        var mimeType = values.getAsString(MediaStore.MediaColumns.MIME_TYPE)
        val wasPathEmpty = wasPathEmpty(values)
        val thisObj = chain.thisObject ?: return chain.proceed()
        if (wasPathEmpty) {
            // Generate path when undefined
            ensureUniqueFileColumns(service, thisObj, match, uri, values, mimeType)
        }
        val data = values.getAsString(MediaStore.MediaColumns.DATA)
        if (mimeType.isNullOrEmpty()) {
            mimeType = values.getAsString(MediaStore.MediaColumns.MIME_TYPE)
            // Restore to support apps not targeting sdk R or higher
            values.remove(MediaStore.MediaColumns.MIME_TYPE)
        }
        if (wasPathEmpty) {
            // Restore to allow mkdir
            values.remove(MediaStore.MediaColumns.DATA)
        }

        /** INTERCEPT */
        val shouldIntercept = insertRules.shouldIntercept(data, mimeType)
        if (shouldIntercept) {
            return null
        }

        // 只读路径检查：若 data 在 readOnlyPaths 中则拒绝写入
        if (!data.isNullOrEmpty()) {
            try {
                if (applicableRules.isReadOnlyPath(data)) {
                    return null
                }
            } catch (_: Exception) {}

            // 重定向：只应用当前应用自己的模板，改写 values[DATA] 为 target。
            // 落盘方不会替我们建目录，目标父目录建不出来时保持原路径——
            // 让这次插入按原语义落盘，而不是悄悄写失败。
            try {
                val redirectData = applicableRules.resolveRedirect(data)
                when {
                    redirectData == data -> {}
                    NspFileUtils.ensureParentDir(redirectData) -> {
                        values.put(MediaStore.MediaColumns.DATA, redirectData)
                    }
                    else -> L.e(
                        "InsertHooker",
                        "重定向目标目录不可用，保持原路径: $data -> $redirectData"
                    )
                }
            } catch (_: Exception) {}
        }

        /** RECORD - use async insert */
        // 记录失败不能影响已经算好的拦截结果（fail-open 只针对记录本身）
        try {
            if (recording) {
                service.insertRecordAsync(
                    MediaProviderRecord(
                        0,
                        System.currentTimeMillis(),
                        callingPkg,
                        match,
                        OP_INSERT,
                        listOf(data.orEmpty()),
                        listOf(mimeType),
                        listOf(shouldIntercept)
                    )
                )
            }
        } catch (t: Throwable) {
            dlog("Failed to record insert usage: $t")
        }

        return chain.proceed()
    }

    private fun wasPathEmpty(values: ContentValues) =
        !values.containsKey(MediaStore.MediaColumns.DATA)
                || values.getAsString(MediaStore.MediaColumns.DATA).isEmpty()

    private fun isAndroidDataOperation(relativePath: String?): Boolean {
        if (relativePath.isNullOrEmpty()) return false
        val normalizedPath = relativePath.lowercase().trimEnd('/')
        return normalizedPath.startsWith("android/data/") ||
               normalizedPath.startsWith("android/obb/") ||
               normalizedPath == "android/data" ||
               normalizedPath == "android/obb"
    }

    private fun ensureUniqueFileColumns(
        service: ManagerService,
        thisObject: Any, match: Int, uri: Uri, values: ContentValues, mimeType: String?,
    ) {
        var defaultMimeType = ClipDescription.MIMETYPE_UNKNOWN
        var defaultPrimary = Environment.DIRECTORY_DOWNLOADS
        var defaultSecondary: String? = null
        when (match) {
            MediaTables.AUDIO_MEDIA, MediaTables.AUDIO_MEDIA_ID -> {
                defaultMimeType = "audio/mpeg"
                defaultPrimary = Environment.DIRECTORY_MUSIC
            }

            MediaTables.VIDEO_MEDIA, MediaTables.VIDEO_MEDIA_ID -> {
                defaultMimeType = "video/mp4"
                defaultPrimary = Environment.DIRECTORY_MOVIES
            }

            MediaTables.IMAGES_MEDIA, MediaTables.IMAGES_MEDIA_ID -> {
                defaultMimeType = "image/jpeg"
                defaultPrimary = Environment.DIRECTORY_PICTURES
            }

            MediaTables.AUDIO_ALBUMART, MediaTables.AUDIO_ALBUMART_ID -> {
                defaultMimeType = "image/jpeg"
                defaultPrimary = Environment.DIRECTORY_MUSIC
                defaultSecondary = DIRECTORY_THUMBNAILS
            }

            MediaTables.VIDEO_THUMBNAILS, MediaTables.VIDEO_THUMBNAILS_ID -> {
                defaultMimeType = "image/jpeg"
                defaultPrimary = Environment.DIRECTORY_MOVIES
                defaultSecondary = DIRECTORY_THUMBNAILS
            }

            MediaTables.IMAGES_THUMBNAILS, MediaTables.IMAGES_THUMBNAILS_ID -> {
                defaultMimeType = "image/jpeg"
                defaultPrimary = Environment.DIRECTORY_PICTURES
                defaultSecondary = DIRECTORY_THUMBNAILS
            }

            MediaTables.AUDIO_PLAYLISTS, MediaTables.AUDIO_PLAYLISTS_ID -> {
                defaultMimeType = "audio/mpegurl"
                defaultPrimary = Environment.DIRECTORY_MUSIC
            }

            MediaTables.DOWNLOADS, MediaTables.DOWNLOADS_ID -> {
                defaultPrimary = Environment.DIRECTORY_DOWNLOADS
            }
        }
        // Give ourselves reasonable defaults when missing
        if (TextUtils.isEmpty(values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))) {
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, System.currentTimeMillis().toString())
        }
        // Use default directories when missing
        if (TextUtils.isEmpty(values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))) {
            if (defaultSecondary != null) {
                values.put(
                    MediaStore.MediaColumns.RELATIVE_PATH, "$defaultPrimary/$defaultSecondary/"
                )
            } else {
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, "$defaultPrimary/")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val resolveVolumeName = findMethodUp(thisObject.javaClass, "resolveVolumeName", Uri::class.java)
                    ?: return
                val resolvedVolumeName = resolveVolumeName.invoke(thisObject, uri) as String

                val getVolumePath = findMethodUp(thisObject.javaClass, "getVolumePath", String::class.java)
                    ?: return
                val volumePath = getVolumePath.invoke(thisObject, resolvedVolumeName) as File

                val fileUtilsClass = MediaProviderHooker.findClassCached(
                    "com.android.providers.media.util.FileUtils", service.classLoader
                )
                val isFuseThread = findMethodUp(thisObject.javaClass, "isFuseThread")
                    ?: return
                val isFuse = isFuseThread.invoke(thisObject) as Boolean

                val sanitizeValues = findMethodUp(fileUtilsClass, "sanitizeValues", ContentValues::class.java, java.lang.Boolean.TYPE)
                    ?: return
                sanitizeValues.invoke(null, values, !isFuse)

                val computeDataFromValues = findMethodUp(fileUtilsClass, "computeDataFromValues", ContentValues::class.java, File::class.java, java.lang.Boolean.TYPE)
                    ?: return
                computeDataFromValues.invoke(null, values, volumePath, isFuse)

                var res = File(values.getAsString(MediaStore.MediaColumns.DATA))

                val buildUniqueFile = findMethodUp(fileUtilsClass, "buildUniqueFile", File::class.java, String::class.java, String::class.java)
                    ?: return
                res = buildUniqueFile.invoke(null, res.parentFile, mimeType, res.name) as File

                values.put(MediaStore.MediaColumns.DATA, res.absolutePath)
            } catch (t: Throwable) {
                // Android 16 compatibility: If internal methods fail or behave differently,
                // return early to let the original implementation handle it
                dlog("ensureUniqueFileColumns failed, letting original implementation handle: $t")
                return
            }
        } else {
            val resolveVolumeName = findMethodUp(thisObject.javaClass, "resolveVolumeName", Uri::class.java)
                ?: return
            val resolvedVolumeName = resolveVolumeName.invoke(thisObject, uri) as String

            val sanitizePath = findMethodUp(thisObject.javaClass, "sanitizePath", String::class.java)
                ?: return
            val relativePath = sanitizePath.invoke(thisObject,
                values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)
            )

            val sanitizeDisplayName = findMethodUp(thisObject.javaClass, "sanitizeDisplayName", String::class.java)
                ?: return
            val displayName = sanitizeDisplayName.invoke(thisObject,
                values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
            )

            val getVolumePath = findMethodUp(thisObject.javaClass, "getVolumePath", String::class.java)
                ?: return
            var res = getVolumePath.invoke(thisObject, resolvedVolumeName) as File

            val buildPath = findMethodUp(Environment::class.java, "buildPath", File::class.java, Array<String>::class.java)
                ?: return
            res = buildPath.invoke(null, res, arrayOf(relativePath as? String ?: "")) as File

            val buildUniqueFile = findMethodUp(FileUtils::class.java, "buildUniqueFile", File::class.java, String::class.java, String::class.java)
                ?: return
            res = buildUniqueFile.invoke(null, res, mimeType, displayName) as File

            values.put(MediaStore.MediaColumns.DATA, res.absolutePath)
        }

        val displayName = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
        val mimeTypeFromExt = if (TextUtils.isEmpty(displayName)) null
        else MimeUtils.resolveMimeType(File(displayName))
        if (TextUtils.isEmpty(values.getAsString(MediaStore.MediaColumns.MIME_TYPE))) {
            if (mimeTypeFromExt != null) {
                values.put(MediaStore.MediaColumns.MIME_TYPE, mimeTypeFromExt)
            } else {
                values.put(MediaStore.MediaColumns.MIME_TYPE, defaultMimeType)
            }
        }
    }

    companion object {
        private const val DIRECTORY_THUMBNAILS = ".thumbnails"
    }
}