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

package me.gm.cleaner.plugin.xposed.hooker

import android.os.Environment
import io.github.libxposed.api.XposedInterface
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.util.FileUtils
import java.io.File

/**
 * File.mkdir / File.mkdirs hook。
 *
 * 唯一注入点是 com.android.providers.downloads 进程（见 XposedInit），该进程没有
 * ManagerService，因此这里只做「拒绝在非标准目录下创建目录」这一件事：
 * 外置存储下的 mkdir 只允许落在 Environment.STANDARD_DIRECTORIES 与 Android/ 内。
 *
 * 路径重定向 / 只读路径不在这里处理：
 * - 落盘重定向由 InsertHooker 改写 MediaStore 的 _data 完成；
 * - 只读校验在 InsertHooker / DeleteHooker 里按调用应用作用域完成。
 * 如果将来要在该进程也做规则拦截，需要先接入 ManagerService，再按进程包名过滤模板。
 */
class FileHooker : XposedInterface.Hooker {
    companion object {
        private val reentryGuard = ThreadLocal.withInitial { false }
    }

    private val standardParents: List<File> =
        FileUtils.standardDirs.map { type -> Environment.getExternalStoragePublicDirectory(type) } +
                FileUtils.androidDir

    @Throws(Throwable::class)
    override fun intercept(chain: XposedInterface.Chain): Any? {
        // 防止递归：拒绝逻辑本身可能触发同一个 Xposed hook
        if (reentryGuard.get() == true) return chain.proceed()
        try {
            reentryGuard.set(true)
            val file = chain.thisObject as? File ?: return chain.proceed()

            if (FileUtils.contains(FileUtils.externalStorageDirPath, file) &&
                standardParents.none { FileUtils.contains(it, file) }
            ) {
                L.d("rejected ${chain.executable.name}: $file")
                return false
            }

            return chain.proceed()
        } finally {
            reentryGuard.set(false)
        }
    }
}
