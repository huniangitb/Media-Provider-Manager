/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.gm.cleaner.plugin.xposed.util

import android.annotation.SuppressLint
import android.os.Environment
import java.io.File

object FileUtils {
    fun contains(parent: File, child: File): Boolean = contains(parent.path, child.path)
    fun contains(parent: String, child: File): Boolean = contains(parent, child.path)
    fun contains(parent: File, child: String): Boolean = contains(parent.path, child)
    fun contains(parent: String, child: String): Boolean =
        child.equals(parent, true) || parent.equals(File.separator, true) ||
                child.startsWith(parent + File.separator, true)

    /**
     * 确保 [path] 的父目录存在，返回父目录是否可用。
     *
     * 重定向只做字符串替换，落盘方（MediaProvider）不会替调用方建目录：目标父目录不存在时
     * 写入必然失败，且失败点埋在系统代码里、调用方只能看到「保存失败」。所以改写落点之前
     * 先把父目录准备好；建不出来（父级是普通文件、无权限等）就返回 false，由调用方回退原路径。
     *
     * 任何 IO 异常都收敛成 false，绝不让准备目录这件事把插入流程打断。
     */
    internal fun ensureParentDir(path: String): Boolean {
        val parent = File(path).parentFile ?: return true
        return try {
            parent.isDirectory || parent.mkdirs()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 规范化路径：去掉 "." / ".." / 重复分隔符与结尾分隔符。
     * 与上游 e8d527a 的实现保持一致，供规则匹配（QueryFilter 等）复用。
     */
    internal fun normalizePath(path: String): String {
        val normalized = File(path).normalize().path
        return normalized.trimEnd(File.separatorChar).ifEmpty { File.separator }
    }

    /** 单元测试环境下 Environment 返回 null，退回到默认用户存储根，避免类初始化崩溃 */
    val externalStorageDirPath: String by lazy {
        @Suppress("SENSELESS_COMPARISON")
        Environment.getExternalStorageDirectory()?.path ?: DEFAULT_EXTERNAL_STORAGE
    }

    private const val DEFAULT_EXTERNAL_STORAGE = "/storage/emulated/0"
    val androidDir: File = File(externalStorageDirPath, "Android")
    @get:SuppressLint("SoonBlockedPrivateApi")
    val standardDirs: List<String> by lazy {
        runCatching {
            val dirs = Environment::class.java.getDeclaredField("STANDARD_DIRECTORIES")
                .apply { isAccessible = true }[null] as Array<*>
            dirs.filterIsInstance<String>().filter { it.isNotBlank() }.ifEmpty { null }
        }.getOrNull() ?: listOf(
            "Music", "Podcasts", "Ringtones", "Alarms", "Notifications", "Pictures",
            "Movies", "Download", "DCIM", "Documents", "Audiobooks", "Recordings",
        )
    }
}
