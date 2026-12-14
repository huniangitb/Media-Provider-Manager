package me.gm.cleaner.plugin.model

/**
 * 模板编辑器里的「草稿」。
 *
 * 只描述用户在当前页面能改的东西；applyToApp（模板绑定的应用）不在这里，
 * 它由应用管理页维护，保存时再合入（见 [TemplateEditor.save]）。
 */
data class TemplateDraft(
    val templateName: String = "",
    val hookOperation: Set<String> = DEFAULT_OPERATIONS,
    val permittedMediaTypes: Set<Int> = emptySet(),
    val filterPaths: List<String> = emptyList(),
    val readOnlyPaths: List<String> = emptyList(),
    val allowPaths: List<String> = emptyList(),
    val enableSandbox: Boolean = false,
    val redirectRules: List<Template.RedirectRule> = emptyList(),
) {
    /** 转成可落库的模板；空列表统一写成 null，与既有 JSON 约定保持一致。 */
    fun toTemplate(applyToApp: List<String>?): Template = Template(
        templateName = templateName.trim(),
        hookOperation = hookOperation.toList(),
        applyToApp = applyToApp,
        permittedMediaTypes = permittedMediaTypes.toList().ifEmpty { null },
        filterPath = filterPaths.ifEmpty { null },
        enableSandbox = enableSandbox,
        readOnlyPaths = readOnlyPaths.ifEmpty { null },
        allowPaths = allowPaths.ifEmpty { null },
        redirectRules = redirectRules.ifEmpty { null },
    )

    companion object {
        val DEFAULT_OPERATIONS: Set<String> = setOf("query", "insert")
    }
}

/**
 * 模板编辑器的纯逻辑：编辑态、未保存改动、能否保存、保存合并。
 *
 * 抽成普通对象是为了能脱离 Compose 单测（见 TemplateEditorTest）；
 * 界面只负责把这里的结果映射成文案和按钮状态。
 */
object TemplateEditor {

    /** 草稿校验结果；只有 [OK] 允许保存。 */
    enum class Validation { OK, MISSING_NAME, MISSING_OPERATION }

    /** 保存时模板名和另一条模板冲突。 */
    class NameConflict : IllegalArgumentException("Template name already exists")

    /** 正在编辑的模板已不存在（编辑期间被删除 / 存储被还原）。 */
    class MissingTemplate : IllegalStateException("Template was deleted")

    /** 是否在编辑已有模板（有原始模板名），否则是新建。 */
    fun isEditing(originalName: String?): Boolean = originalName != null

    /** 草稿相对初始值是否有未保存改动。 */
    fun hasChanges(initial: TemplateDraft, draft: TemplateDraft): Boolean = initial != draft

    fun validation(draft: TemplateDraft): Validation = when {
        draft.templateName.isBlank() -> Validation.MISSING_NAME
        draft.hookOperation.isEmpty() -> Validation.MISSING_OPERATION
        else -> Validation.OK
    }

    fun canSave(draft: TemplateDraft): Boolean = validation(draft) == Validation.OK

    /**
     * 把一次保存合并进现有模板列表。
     *
     * - 新建：追加到末尾（[applyToApp] 即当前页面的应用绑定，可能为空）；
     * - 编辑：只替换 [originalName] 那一条，并保留存储里最新的 applyToApp ——
     *   编辑期间应用分配可能已在「应用管理」里被改过，不能被旧页面覆盖回去；
     * - 模板名与别的模板重复：[NameConflict]；
     * - 要编辑的模板已经不存在：[MissingTemplate]（不能让旧编辑器把它“复活”）。
     */
    fun save(
        existing: List<Template>,
        originalName: String?,
        draft: TemplateDraft,
        applyToApp: List<String>? = null,
        originalUserId: Int? = null,
    ): List<Template> {
        require(canSave(draft)) { "Draft is not savable: " + validation(draft) }
        val template = draft.toTemplate(applyToApp)
        if (existing.any { it.templateName == template.templateName && it.templateName != originalName }) {
            throw NameConflict()
        }
        if (originalName == null) return existing + template
        // 同名不同用户是两条模板：只认「名 + 用户号」都对上的那一段
        val index = existing.indexOfFirst {
            it.templateName == originalName && it.userId == originalUserId
        }
        if (index < 0) throw MissingTemplate()
        val original = existing[index]
        // 草稿只描述编辑器能改的字段：用户维、注入使能、沙盒是否段内显式写都留在原段上。
        // 丢掉用户维等于把这一段改成全用户段，工作资料/应用分身的规则会互相顶掉；
        // 丢掉注入使能则会让写过 OFF 的段在编辑后重新生效。
        val saved = template.copy(
            applyToApp = original.applyToApp,
            injectEnable = original.injectEnable,
            sandboxExplicit = original.sandboxExplicit,
            userId = original.userId,
        )
        // 按位置替换：同名同用户键的段可能存在多条，按名字替换会连带改掉别的用户那一段
        return existing.toMutableList().also { it[index] = saved }
    }
}
