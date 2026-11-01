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

package me.gm.cleaner.plugin.model

/**
 * 一条已经解析成绝对路径的前缀映射（from → to）。
 *
 * 规则路径的解析（相对路径补存储根、去尾部分隔符）原本在每次匹配时重算，
 * 而查询结果逐行改写 _data 时每行都要匹配一遍。把解析结果预先算成 [PathMapping]，
 * 逐行匹配就退化成一次前缀比较，成本与规则数量成正比、与行数无关。
 */
data class PathMapping(val from: String, val to: String) {

    /** 按目录边界替换前缀（"/DCIM" 不匹配 "/DCIM2"）；不匹配返回 null */
    fun remap(path: String): String? {
        if (from.isEmpty()) return null
        if (path.equals(from, ignoreCase = true)) return to
        if (path.length <= from.length) return null
        if (!path.regionMatches(0, from, 0, from.length, ignoreCase = true)) return null
        val boundary = path[from.length]
        if (boundary != '/' && boundary != '\\') return null
        return to + path.substring(from.length)
    }

    companion object {

        /** 最长前缀优先（与 Templates 里 remapByRules 的语义一致），没有命中时原样返回 */
        fun remapAll(mappings: List<PathMapping>, path: String): String {
            if (path.isEmpty() || mappings.isEmpty()) return path
            var bestFromLength = -1
            var bestResult: String? = null
            for (mapping in mappings) {
                val mapped = mapping.remap(path) ?: continue
                if (mapping.from.length > bestFromLength) {
                    bestFromLength = mapping.from.length
                    bestResult = mapped
                }
            }
            return bestResult ?: path
        }
    }
}
