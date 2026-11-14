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

package me.gm.cleaner.plugin.xposed

import me.gm.cleaner.plugin.model.Templates
import me.gm.cleaner.plugin.util.L
import java.io.File

class TemplatesJsonFileSpImpl(src: File) : JsonFileSpImpl(src) {
    @Volatile
    var templates: Templates = parseTemplates(read())
        internal set

    override fun validateContent(what: String) {
        Templates(what)
    }

    /**
     * 重新从磁盘读取规则文件并重建 [templates]。
     *
     * [JsonFileSpImpl.read] 带内容缓存，外部删除或改写文件不会自己传导进来；刷新时必须显式作废缓存再重读。
     * 这里只重建本地部分，远程模板由 `ManagerService.refreshTemplates` 合并。
     */
    @Synchronized
    override fun reload() {
        super.reload()
        templates = parseTemplates(read())
    }

    override fun write(what: String) {
        super.write(what)
        // Clear cache; the caller (ManagerService.writeSp) reassigns
        // templates with remoteValues immediately after, so we skip
        // creating an intermediate Templates without remote data.
        templates.clearCache()
    }

    private fun parseTemplates(content: String?): Templates = try {
        Templates(content)
    } catch (t: Throwable) {
        L.e("Invalid template JSON in ${file.path}; disabling templates", t)
        Templates(null)
    }
}
