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

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.gm.cleaner.plugin.util.L

/**
 * 旧配置兼容层：把历史版本的模板 JSON 规整成当前 schema 后再解析。
 *
 * 升级兼容策略（「尽可能兼容配置升级，做不到就跳过该条」）：
 * 1. **键名别名**：历史版本用过的字段名映射到当前字段（见 [KEY_ALIASES]），新字段优先；
 * 2. **缺省值**：旧版本会剥离 `global_inject`（本地模板），也可能没有 `hook_operation`；
 *    这里补回当前语义的默认值（`global_inject=true`、`hook_operation=[query, insert]`），
 *    避免 Gson 绕过 Kotlin 构造器后拿到 false / null 导致规则静默失效；
 * 3. **逐条解析**：单条模板解析或校验失败只跳过该条并记日志，不让整份配置失效
 *    （旧实现用 require() 抛异常，一条坏模板会让所有规则被当成非法 JSON 清空）；
 * 4. 结构性错误（不是 JSON 数组）仍然抛出，由调用方决定是否整体禁用。
 */
internal object TemplateCompat {

    /** 历史字段名 → 当前字段名。只在新字段缺失时生效。 */
    private val KEY_ALIASES = mapOf(
        "hide_paths" to "filter_path",
        "allow_rules" to "allow_paths",
        "read_only_paths" to "read_only_path",
        "ro_rules" to "read_only_path",
        "media_types" to "permitted_media_types",
        "name" to "template_name",
        "operations" to "hook_operation",
    )

    private val DEFAULT_OPERATIONS = listOf("query", "insert")
    private val OPERATIONS = DEFAULT_OPERATIONS.toSet()

    /** STATIC 载荷里开关的取值。 */
    private const val SWITCH_ON = "ON"
    private const val SWITCH_OFF = "OFF"

    /**
     * 解析模板数组，逐条做兼容规整与校验。
     *
     * @throws IllegalArgumentException 内容不是合法 JSON 数组（结构性错误）
     */
    fun parse(json: String?): List<Template> {
        if (json.isNullOrBlank()) return emptyList()
        val root = try {
            JsonParser.parseString(json)
        } catch (t: Throwable) {
            throw IllegalArgumentException("Template document is not valid JSON", t)
        }
        if (!root.isJsonArray) {
            throw IllegalArgumentException("Template document must be a JSON array")
        }
        val result = mutableListOf<Template>()
        var skipped = 0
        for (element in root.asJsonArray) {
            if (!element.isJsonObject) {
                skipped++
                continue
            }
            val normalized = normalizeObject(element.asJsonObject)
            // 先在 JSON 层校验：Gson 会绕过 Kotlin 构造器，缺字段时非空类型也会变成 null，
            // 直接访问 template.templateName.isBlank() 会 NPE，所以校验必须在解析前做。
            if (!isValidJson(normalized)) {
                skipped++
                continue
            }
            val template = runCatching { Template.GSON.fromJson(normalized, Template::class.java) }
                .getOrElse { failure ->
                    L.e("TemplateCompat", "skipping unparsable template entry: ${failure.message}")
                    null
                }
            if (template == null) {
                skipped++
                continue
            }
            result += template
        }
        if (skipped > 0) {
            L.e("TemplateCompat", "skipped $skipped invalid template entr${if (skipped == 1) "y" else "ies"}")
        }
        return result
    }

    /**
     * 把配置规整成当前 schema 的 JSON 字符串（升级落盘用）。
     *
     * 与 [parse] 使用同一套兼容规则：旧键名改写、缺省值补齐、坏条目丢弃。
     * 用于「从剪贴板恢复」等写回配置的场景，避免把历史格式原样存下去。
     */
    fun normalize(json: String?): String {
        val templates = parse(json)
        val array = JsonArray()
        templates.forEach { array.add(Template.GSON.toJsonTree(it)) }
        return array.toString()
    }

    /** injector 的全局开关：取值缺失（旧广播 / 载荷不含该段）时为 null */
    data class GlobalSwitches(val globalInject: Boolean?, val skipSystemApps: Boolean?)

    /**
     * 从 injector 的 STATIC 载荷里读全局开关。
     *
     * GET 的模板里没有真实开关：GLOBAL 模板的 `global_inject` 是模板字段，
     * injector 一律填 false，开关本身在 STATIC 的 `global.switches` 里，取值 `"ON"` / `"OFF"`。
     * 载荷缺这段或取值认不出来时对应字段为 null，调用方据此保持原有行为
     * （兼容不认识 switches 的旧广播）。
     */
    fun switchesFromStatic(payload: String?): GlobalSwitches {
        if (payload.isNullOrBlank()) return GlobalSwitches(null, null)
        val root = runCatching { JsonParser.parseString(payload) }.getOrNull()
        if (root == null || !root.isJsonObject) return GlobalSwitches(null, null)
        val switches = root.asJsonObject.objectOrNull("global")?.objectOrNull("switches")
            ?: return GlobalSwitches(null, null)
        return GlobalSwitches(
            globalInject = readSwitch(switches, "global_inject"),
            skipSystemApps = readSwitch(switches, "skip_system_apps"),
        )
    }

    /**
     * 从 injector 的 STATIC 载荷里读全局注入开关。
     *
     * 见 [switchesFromStatic]；取不到时返回 null，调用方保持模板自带的值。
     */
    fun globalInjectFromStatic(payload: String?): Boolean? =
        switchesFromStatic(payload).globalInject

    private fun readSwitch(switches: JsonObject, name: String): Boolean? {
        val value = switches.get(name) ?: return null
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) return null
        return when (value.asString.trim().uppercase()) {
            SWITCH_ON -> true
            SWITCH_OFF -> false
            else -> null
        }
    }

    /**
     * 用全局注入开关覆盖模板里的 `global_inject`。
     *
     * 只有 `apply_to_app` 含 `*` 的是全局模板，其余模板的注入与否由所属应用段决定。
     * [enabled] 为 null（开关取不到）时原样返回。
     */
    fun applyGlobalInject(json: String, enabled: Boolean?): String {
        if (enabled == null || json.isBlank()) return json
        val root = runCatching { JsonParser.parseString(json) }.getOrNull() ?: return json
        if (!root.isJsonArray) return json
        var rewritten = false
        for (element in root.asJsonArray) {
            if (!element.isJsonObject) continue
            val template = element.asJsonObject
            if (!appliesToAllApps(template)) continue
            template.addProperty("global_inject", enabled)
            rewritten = true
        }
        return if (rewritten) root.asJsonArray.toString() else json
    }

    private fun appliesToAllApps(template: JsonObject): Boolean {
        val apps = template.get("apply_to_app") ?: return false
        if (!apps.isJsonArray) return false
        return apps.asJsonArray.any {
            it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString == "*"
        }
    }

    private fun JsonObject.objectOrNull(name: String): JsonObject? {
        val element = get(name) ?: return null
        return if (element.isJsonObject) element.asJsonObject else null
    }

    /** 兼容旧键名 + 补齐缺省值；就地修改传入的 JsonObject。 */
    private fun normalizeObject(obj: JsonObject): JsonObject {
        for ((legacy, current) in KEY_ALIASES) {
            if (!obj.has(current) && obj.has(legacy)) {
                obj.add(current, obj.remove(legacy))
            } else if (obj.has(legacy)) {
                // 新旧字段同时存在：以新字段为准，丢掉旧字段避免歧义
                obj.remove(legacy)
            }
        }
        if (!obj.has("global_inject") || obj.get("global_inject").isJsonNull) {
            obj.addProperty("global_inject", true)
        }
        val operations = obj.get("hook_operation")
        if (operations == null || operations.isJsonNull ||
            (operations.isJsonArray && operations.asJsonArray.size() == 0)
        ) {
            obj.add("hook_operation", JsonArray().apply { DEFAULT_OPERATIONS.forEach(::add) })
        }
        return obj
    }

    /**
     * 在 JSON 层校验单条模板，不满足的整条跳过。
     *
     * 必须基于 JsonObject 而不是解析后的 [Template]：Gson 反序列化会绕过 Kotlin 构造器，
     * 缺失的必填字段在对象里是 null，访问非空属性会直接 NPE。
     */
    private fun isValidJson(obj: JsonObject): Boolean {
        val name = obj.get("template_name")
        if (name == null || name.isJsonNull || !name.isJsonPrimitive || !name.asJsonPrimitive.isString) {
            L.e("TemplateCompat", "skipping template without a name")
            return false
        }
        val templateName = name.asString
        if (templateName.isBlank()) {
            L.e("TemplateCompat", "skipping template with blank name")
            return false
        }
        if (!isStringArray(obj.get("hook_operation"), allowEmpty = false)) {
            L.e("TemplateCompat", "skipping '$templateName': invalid hook_operation")
            return false
        }
        if (obj.get("hook_operation").asJsonArray.any { it.asString !in OPERATIONS }) {
            L.e("TemplateCompat", "skipping '$templateName': unsupported hook operation")
            return false
        }
        if (!isOptionalStringArray(obj.get("apply_to_app"), allowBlank = false)) {
            L.e("TemplateCompat", "skipping '$templateName': invalid apply_to_app")
            return false
        }
        if (!isOptionalStringArray(obj.get("filter_path"), allowBlank = false) ||
            !isOptionalStringArray(obj.get("allow_paths"), allowBlank = false) ||
            !isOptionalStringArray(obj.get("read_only_path"), allowBlank = false)
        ) {
            L.e("TemplateCompat", "skipping '$templateName': invalid path list")
            return false
        }
        if (!isOptionalIntArray(obj.get("permitted_media_types"), 0..6)) {
            L.e("TemplateCompat", "skipping '$templateName': unsupported media type")
            return false
        }
        return isValidRedirectRules(obj.get("redirect_rules"), templateName)
    }

    private fun isValidRedirectRules(element: JsonElement?, templateName: String): Boolean {
        if (element == null || element.isJsonNull) return true
        if (!element.isJsonArray) {
            L.e("TemplateCompat", "skipping '$templateName': redirect_rules is not an array")
            return false
        }
        for (rule in element.asJsonArray) {
            if (!rule.isJsonObject) return false
            val source = rule.asJsonObject.get("source")
            val target = rule.asJsonObject.get("target")
            // 只校验类型：空白 / 存储根 / 自映射这类「内容非法」的规则交给
            // Templates.sanitizeRedirectRules 逐条丢弃，不能因此把整条模板丢掉
            if (source == null || !source.isJsonPrimitive || !source.asJsonPrimitive.isString) return false
            if (target == null || !target.isJsonPrimitive || !target.asJsonPrimitive.isString) return false
        }
        return true
    }

    private fun isStringArray(element: JsonElement?, allowEmpty: Boolean): Boolean {
        if (element == null || element.isJsonNull || !element.isJsonArray) return false
        val array = element.asJsonArray
        if (!allowEmpty && array.size() == 0) return false
        return array.all { it.isJsonPrimitive && it.asJsonPrimitive.isString }
    }

    private fun isOptionalStringArray(element: JsonElement?, allowBlank: Boolean): Boolean {
        if (element == null || element.isJsonNull) return true
        if (!isStringArray(element, allowEmpty = true)) return false
        return allowBlank || element.asJsonArray.none { it.asString.isBlank() }
    }

    private fun isOptionalIntArray(element: JsonElement?, range: IntRange): Boolean {
        if (element == null || element.isJsonNull) return true
        if (!element.isJsonArray) return false
        return element.asJsonArray.all { item ->
            item.isJsonPrimitive && item.asJsonPrimitive.isNumber &&
                item.asInt in range
        }
    }
}
