package me.gm.cleaner.plugin.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 模板编辑器状态与保存合并逻辑（从 CreateTemplateScreen 抽出来的部分）。 */
class TemplateEditorTest {

    private fun template(
        name: String,
        applyToApp: List<String>? = listOf("example.app"),
    ) = Template(name, listOf("query"), applyToApp, null, null)

    private fun draft(
        name: String,
        operations: Set<String> = setOf("query"),
    ) = TemplateDraft(templateName = name, hookOperation = operations)

    // ------------------------------------------------------------------ 保存

    @Test
    fun createAppendsWithoutChangingExistingRules() {
        val existing = listOf(template("one"))
        val result = TemplateEditor.save(existing, null, draft("two"), listOf("new.app"))
        assertEquals(listOf(template("one"), template("two", listOf("new.app"))), result)
    }

    @Test
    fun renameReplacesOnlyTheOriginalAndPreservesCurrentAssignments() {
        val current = template("old", applyToApp = listOf("new.assignment"))
        val other = template("unrelated")
        val result = TemplateEditor.save(listOf(current, other), "old", draft("renamed"), listOf("stale.pkg"))
        assertEquals(listOf(template("renamed", listOf("new.assignment")), other), result)
    }

    @Test
    fun prefilledNameCannotOverwriteAnExistingTemplate() {
        assertThrows(TemplateEditor.NameConflict::class.java) {
            TemplateEditor.save(listOf(template("Photos")), null, draft("Photos"))
        }
    }

    @Test
    fun renameCannotOverwriteAnotherTemplate() {
        assertThrows(TemplateEditor.NameConflict::class.java) {
            TemplateEditor.save(listOf(template("one"), template("two")), "one", draft("two"))
        }
    }

    @Test
    fun editingKeepsSegmentScopedFields() {
        val remote = template("Photos").copy(
            userId = 10,
            injectEnable = false,
            sandboxExplicit = true,
        )
        val result = TemplateEditor.save(listOf(remote), "Photos", draft("Photos"), originalUserId = 10)

        val saved = result.single()
        assertEquals(10, saved.userId)
        assertEquals(false, saved.injectEnable)
        assertEquals(true, saved.sandboxExplicit)
    }

    @Test
    fun editingPicksTheSegmentOfTheGivenUser() {
        val mine = template("Photos").copy(userId = 10)
        val theirs = template("Photos").copy(userId = 20)
        val result = TemplateEditor.save(
            listOf(theirs, mine),
            "Photos",
            draft("Photos"),
            originalUserId = 10,
        )

        // 同名的另一用户段原样保留，只替换被编辑那一段
        assertEquals(theirs, result[0])
        assertEquals(10, result[1].userId)
    }

    @Test
    fun editingAnUnscopedSegmentLeavesUserScopedNamesakesUntouched() {
        val theirs = template("Photos").copy(userId = 20)
        val unscoped = template("Photos")
        val result = TemplateEditor.save(listOf(theirs, unscoped), "Photos", draft("Photos"))

        assertEquals(theirs, result[0])
        assertEquals(unscoped.applyToApp, result[1].applyToApp)
    }

    @Test
    fun deletedTemplateCannotBeResurrectedByAnOldEditor() {
        assertThrows(TemplateEditor.MissingTemplate::class.java) {
            TemplateEditor.save(emptyList(), "deleted", draft("new"))
        }
    }

    @Test
    fun unsavableDraftIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            TemplateEditor.save(emptyList(), null, draft(""))
        }
    }

    // -------------------------------------------------------------- 编辑状态

    @Test
    fun validationRequiresNameAndAtLeastOneOperation() {
        assertEquals(TemplateEditor.Validation.MISSING_NAME, TemplateEditor.validation(draft("")))
        assertEquals(TemplateEditor.Validation.MISSING_NAME, TemplateEditor.validation(draft("   ")))
        assertEquals(
            TemplateEditor.Validation.MISSING_OPERATION,
            TemplateEditor.validation(draft("name", operations = emptySet())),
        )
        assertEquals(TemplateEditor.Validation.OK, TemplateEditor.validation(draft("name")))
        assertTrue(TemplateEditor.canSave(draft("name")))
        assertFalse(TemplateEditor.canSave(draft("")))
    }

    @Test
    fun isEditingDependsOnTheOriginalNameOnly() {
        assertTrue(TemplateEditor.isEditing("existing"))
        assertFalse(TemplateEditor.isEditing(null))
    }

    @Test
    fun hasChangesIgnoresSetOrdering() {
        val initial = draft("name", operations = setOf("query", "insert"))
        assertFalse(TemplateEditor.hasChanges(initial, initial))
        assertFalse(
            TemplateEditor.hasChanges(
                initial,
                draft("name", operations = setOf("insert", "query")),
            ),
        )
        assertTrue(TemplateEditor.hasChanges(initial, draft("renamed")))
        assertTrue(
            TemplateEditor.hasChanges(initial, initial.copy(filterPaths = listOf("/Pictures"))),
        )
        assertTrue(
            TemplateEditor.hasChanges(initial, initial.copy(enableSandbox = true)),
        )
    }

    // ------------------------------------------------------------- 草稿转换

    @Test
    fun toTemplateTrimsNameAndMapsEmptyListsToNull() {
        val template = TemplateDraft(
            templateName = "  Photos  ",
            hookOperation = setOf("query"),
            permittedMediaTypes = emptySet(),
            filterPaths = emptyList(),
            readOnlyPaths = emptyList(),
            allowPaths = emptyList(),
            enableSandbox = false,
            redirectRules = emptyList(),
        ).toTemplate(applyToApp = null)
        assertEquals("Photos", template.templateName)
        assertEquals(listOf("query"), template.hookOperation)
        assertEquals(null, template.applyToApp)
        assertEquals(null, template.permittedMediaTypes)
        assertEquals(null, template.filterPath)
        assertEquals(null, template.readOnlyPaths)
        assertEquals(null, template.allowPaths)
        assertEquals(null, template.redirectRules)
    }
}
