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

/**
 * 标记「这次 `scan_file` 是模块自己的补扫（P3）」。
 *
 * 事件补扫在工作线程上调用 `ContentResolver.call(..., "scan_file", ...)`：虽然是本进程
 * 发起的，但**不能依赖调用方包名一定解析成系统包**（`mCallingIdentity` 取不到时会退化成
 * 空串，[ScanHooker] 就会把它当成普通应用再翻译一遍，扫错路径）。这里用一个显式标记，
 * 让补扫自己发起的扫描永远原样透传。
 */
object ScanOrigin {
    private val suppressed = ThreadLocal.withInitial { false }

    fun isSuppressed(): Boolean = suppressed.get()

    fun <T> suppressed(block: () -> T): T {
        val previous = suppressed.get()
        suppressed.set(true)
        try {
            return block()
        } finally {
            suppressed.set(previous)
        }
    }
}
