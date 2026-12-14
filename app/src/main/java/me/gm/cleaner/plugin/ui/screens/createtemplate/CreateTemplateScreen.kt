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

package me.gm.cleaner.plugin.ui.screens.createtemplate

import android.provider.MediaStore.Files.FileColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.plugin.R
import me.gm.cleaner.plugin.model.FilterPathDisplay
import me.gm.cleaner.plugin.model.SpIdentifiers.TEMPLATE_PREFERENCES
import me.gm.cleaner.plugin.model.Template
import me.gm.cleaner.plugin.model.TemplateDraft
import me.gm.cleaner.plugin.model.TemplateEditor
import me.gm.cleaner.plugin.model.Templates
import me.gm.cleaner.plugin.ui.components.PreferenceGroup
import me.gm.cleaner.plugin.ui.components.SecondaryTopBar
import me.gm.cleaner.plugin.ui.components.SectionHeader
import me.gm.cleaner.plugin.ui.module.BinderViewModel
import me.gm.cleaner.plugin.ui.screens.templating.hookOperationLabel
import me.gm.cleaner.plugin.ui.screens.templating.mediaTypeLabel

private const val MEDIA_TYPE_PLAYLIST = 4

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateTemplateScreen(
    originalTemplateName: String? = null,
    originalUserId: Int? = null,
    templateName: String? = null,
    hookOperation: List<String>? = null,
    packageNames: List<String>? = null,
    permittedMediaTypes: List<String>? = null,
    filterPaths: List<String>? = null,
    redirectRules: String? = null,
    readOnlyPaths: List<String>? = null,
    allowPaths: List<String>? = null,
    enableSandbox: Boolean = false,
    onNavigateBack: () -> Unit,
    onSave: () -> Unit,
    binderViewModel: BinderViewModel,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 初始草稿：既作为编辑起点，也作为「是否有未保存改动」的基准
    val initialDraft = remember(
        originalTemplateName, templateName, hookOperation, packageNames,
        permittedMediaTypes, filterPaths, redirectRules, readOnlyPaths, allowPaths, enableSandbox,
    ) {
        TemplateDraft(
            templateName = templateName.orEmpty(),
            hookOperation = hookOperation?.toSet() ?: TemplateDraft.DEFAULT_OPERATIONS,
            permittedMediaTypes = permittedMediaTypes?.mapNotNull { it.toIntOrNull() }?.toSet().orEmpty(),
            filterPaths = filterPaths?.distinct().orEmpty(),
            readOnlyPaths = readOnlyPaths?.distinct().orEmpty(),
            allowPaths = allowPaths?.distinct().orEmpty(),
            enableSandbox = enableSandbox,
            redirectRules = parseRedirectRules(redirectRules),
        )
    }
    var draft by remember(initialDraft) { mutableStateOf(initialDraft) }
    var isSaving by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var errorResource by remember { mutableStateOf<Int?>(null) }
    var showRedirectDialog by remember { mutableStateOf(false) }
    var dialogSource by remember { mutableStateOf("") }
    var dialogTarget by remember { mutableStateOf("") }

    val isEditing = TemplateEditor.isEditing(originalTemplateName)
    val hasChanges = TemplateEditor.hasChanges(initialDraft, draft)
    val pickerFailureMessage = stringResource(R.string.path_picker_failed)

    val hookOperations = listOf("query", "insert")
    val mediaTypes = listOf(
        MEDIA_TYPE_PLAYLIST,
        FileColumns.MEDIA_TYPE_SUBTITLE,
        FileColumns.MEDIA_TYPE_AUDIO,
        FileColumns.MEDIA_TYPE_VIDEO,
        FileColumns.MEDIA_TYPE_IMAGE,
        FileColumns.MEDIA_TYPE_DOCUMENT,
        FileColumns.MEDIA_TYPE_NONE,
    )

    // 选择器返回的路径原样保存；解析失败时给一次明确提示，而不是静默什么都不发生
    val openDocumentTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = runCatching { treeUriToFile(uri, context)?.path }.getOrNull()
        if (path == null) {
            Toast.makeText(context, pickerFailureMessage, Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        draft = draft.copy(filterPaths = (draft.filterPaths + path).distinct().sorted())
    }
    val openReadOnlyTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = runCatching { treeUriToFile(uri, context)?.path }.getOrNull()
        if (path == null) {
            Toast.makeText(context, pickerFailureMessage, Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        draft = draft.copy(readOnlyPaths = (draft.readOnlyPaths + path).distinct().sorted())
    }
    val openAllowTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = runCatching { treeUriToFile(uri, context)?.path }.getOrNull()
        if (path == null) {
            Toast.makeText(context, pickerFailureMessage, Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        draft = draft.copy(allowPaths = (draft.allowPaths + path).distinct().sorted())
    }

    /** 显式保存：校验 -> 合并（TemplateEditor）-> 写回 Sp，失败给出可见的错误文案。 */
    fun saveTemplate() {
        if (isSaving) return
        if (!TemplateEditor.canSave(draft)) {
            errorResource = R.string.template_save_validation
            Toast.makeText(context, R.string.template_save_validation, Toast.LENGTH_SHORT).show()
            return
        }
        // 保留既有能力：模板未绑定应用时规则不会生效，保存前给出明确警告（仍允许保存）
        if (packageNames.isNullOrEmpty()) {
            Toast.makeText(context, R.string.template_no_app_warning, Toast.LENGTH_LONG).show()
        }
        errorResource = null
        isSaving = true
        val draftToSave = draft
        scope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    val existingJson = binderViewModel.readTemplateSp()
                        ?: throw IllegalStateException("Template storage is unavailable")
                    val merged = TemplateEditor.save(
                        existing = Templates(existingJson).values,
                        originalName = originalTemplateName,
                        draft = draftToSave,
                        applyToApp = packageNames,
                        originalUserId = originalUserId,
                    )
                    serializeLocalTemplates(merged)
                }
                withContext(Dispatchers.IO) { binderViewModel.writeSp(TEMPLATE_PREFERENCES, json) }
                Toast.makeText(context, R.string.template_saved, Toast.LENGTH_SHORT).show()
                onSave()
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: TemplateEditor.NameConflict) {
                errorResource = R.string.template_name_exists
            } catch (_: TemplateEditor.MissingTemplate) {
                errorResource = R.string.template_missing
            } catch (_: Exception) {
                errorResource = R.string.save_template_failed
            } finally {
                isSaving = false
            }
        }
    }

    // 返回前先确认：有未保存改动时弹确认框（系统返回键与顶栏返回键走同一条路径）
    val requestBack: () -> Unit = {
        when {
            isSaving -> Unit
            hasChanges -> showDiscardDialog = true
            else -> onNavigateBack()
        }
    }
    BackHandler { requestBack() }

    Scaffold(
        topBar = {
            SecondaryTopBar(
                title = if (isEditing) {
                    stringResource(R.string.edit_template_title)
                } else {
                    stringResource(R.string.create_template_title)
                },
                onNavigateBack = requestBack,
                actions = {
                    if (hasChanges) {
                        Text(
                            text = stringResource(R.string.unsaved_changes),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(onClick = { saveTemplate() }, enabled = !isSaving) {
                        Text(
                            stringResource(
                                if (isSaving) R.string.saving else R.string.template_save_button
                            )
                        )
                    }
                },
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier.fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            errorResource?.let {
                Text(
                    text = stringResource(it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeader(title = stringResource(R.string.template_name_title))
                PreferenceGroup(contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
                    OutlinedTextField(
                        enabled = !isSaving,
                        value = draft.templateName,
                        onValueChange = { draft = draft.copy(templateName = it) },
                        label = { Text(stringResource(R.string.template_name_title)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeader(title = stringResource(R.string.hook_operation_title))
                PreferenceGroup {
                    hookOperations.forEachIndexed { index, operation ->
                        TemplateToggleRow(
                            enabled = !isSaving,
                            checked = operation in draft.hookOperation,
                            label = hookOperationLabel(context, operation),
                            onClick = {
                                draft = draft.copy(
                                    hookOperation = if (operation in draft.hookOperation) {
                                        draft.hookOperation - operation
                                    } else {
                                        draft.hookOperation + operation
                                    },
                                )
                            },
                        )
                        if (index != hookOperations.lastIndex) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeader(title = stringResource(R.string.filter_path_title))
                PreferenceGroup {
                    PathPickerRow(
                        title = stringResource(R.string.add_path),
                        enabled = !isSaving,
                        onClick = { openDocumentTreeLauncher.launch(null) },
                    )
                    if (draft.filterPaths.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                    draft.filterPaths.forEachIndexed { index, path ->
                        FilterPathRow(
                            enabled = !isSaving,
                            path = path,
                            onRemove = {
                                draft = draft.copy(filterPaths = draft.filterPaths.filterNot { it == path })
                            },
                        )
                        if (index != draft.filterPaths.lastIndex) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }

            // 沙盒模式开关 + 允许的媒体类型（子级）
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeader(title = stringResource(R.string.enable_sandbox_title))
                PreferenceGroup {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Shield,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = if (draft.enableSandbox) MaterialTheme.colorScheme.tertiary
                                   else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.enable_sandbox_title),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = stringResource(R.string.enable_sandbox_summary),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            enabled = !isSaving,
                            checked = draft.enableSandbox,
                            onCheckedChange = { draft = draft.copy(enableSandbox = it) },
                        )
                    }
                    if (!draft.enableSandbox) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        Text(
                            text = stringResource(R.string.permitted_media_types_title),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 16.dp, top = 8.dp),
                        )
                        mediaTypes.forEachIndexed { index, value ->
                            TemplateToggleRow(
                                enabled = !isSaving,
                                checked = value in draft.permittedMediaTypes,
                                label = mediaTypeLabel(context, value),
                                onClick = {
                                    draft = draft.copy(
                                        permittedMediaTypes =
                                            if (value in draft.permittedMediaTypes) {
                                                draft.permittedMediaTypes - value
                                            } else {
                                                draft.permittedMediaTypes + value
                                            },
                                    )
                                },
                            )
                            if (index != mediaTypes.lastIndex) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            }
                        }
                    }
                }
            }

            // 只读路径
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeader(title = stringResource(R.string.read_only_path_title))
                PreferenceGroup {
                    PathPickerRow(
                        title = stringResource(R.string.add_path),
                        enabled = !isSaving,
                        onClick = { openReadOnlyTreeLauncher.launch(null) },
                    )
                    if (draft.readOnlyPaths.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                    draft.readOnlyPaths.forEachIndexed { index, path ->
                        FilterPathRow(
                            enabled = !isSaving,
                            path = path,
                            onRemove = {
                                draft = draft.copy(readOnlyPaths = draft.readOnlyPaths.filterNot { it == path })
                            },
                        )
                        if (index != draft.readOnlyPaths.lastIndex) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }

            // 放行路径
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeader(title = stringResource(R.string.allow_path_title))
                Text(
                    text = stringResource(R.string.allow_path_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp),
                )
                PreferenceGroup {
                    PathPickerRow(
                        title = stringResource(R.string.add_path),
                        enabled = !isSaving,
                        onClick = { openAllowTreeLauncher.launch(null) },
                    )
                    if (draft.allowPaths.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                    draft.allowPaths.forEachIndexed { index, path ->
                        FilterPathRow(
                            enabled = !isSaving,
                            path = path,
                            onRemove = {
                                draft = draft.copy(allowPaths = draft.allowPaths.filterNot { it == path })
                            },
                        )
                        if (index != draft.allowPaths.lastIndex) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }

            // 重定向规则（可编辑）
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeader(title = stringResource(R.string.redirect_rules_title))
                PreferenceGroup {
                    PathPickerRow(
                        title = stringResource(R.string.add_redirect_rule),
                        enabled = !isSaving,
                        onClick = {
                            dialogSource = ""
                            dialogTarget = ""
                            showRedirectDialog = true
                        },
                    )
                    if (draft.redirectRules.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                    draft.redirectRules.forEachIndexed { index, rule ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${rule.source} → ${rule.target}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                // 规则里的路径同样要揭示不可见字符，否则「看着一样」的规则会落到别处
                                PathCharacterWarning(rule.source)
                                PathCharacterWarning(rule.target)
                                Text(
                                    text = "↳ ${Template.resolveDisplayPath(rule.source)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "↳ ${Template.resolveDisplayPath(rule.target)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                enabled = !isSaving,
                                onClick = {
                                    draft = draft.copy(
                                        redirectRules = draft.redirectRules.filterIndexed { i, _ -> i != index },
                                    )
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = stringResource(R.string.delete),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        if (index != draft.redirectRules.lastIndex) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }

            // 添加重定向规则对话框
            if (showRedirectDialog) {
                // 源路径是存储根会把所有应用的文件一起重定向，禁止保存
                val dialogSourceIsRoot = dialogSource.isNotBlank() &&
                        Template.resolveDisplayPath(dialogSource).trimEnd('/') ==
                        Template.resolveDisplayPath("/").trimEnd('/')
                AlertDialog(
                    onDismissRequest = { showRedirectDialog = false },
                    title = { Text(stringResource(R.string.add_redirect_rule)) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(
                                value = dialogSource,
                                onValueChange = { dialogSource = it },
                                label = { Text("Source") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                            )
                            if (dialogSource.isNotBlank()) {
                                Text(
                                    text = "↳ ${Template.resolveDisplayPath(dialogSource)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                                PathCharacterWarning(dialogSource)
                            }
                            if (dialogSourceIsRoot) {
                                Text(
                                    text = stringResource(R.string.redirect_source_invalid),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            OutlinedTextField(
                                value = dialogTarget,
                                onValueChange = { dialogTarget = it },
                                label = { Text("Target") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                            )
                            if (dialogTarget.isNotBlank()) {
                                Text(
                                    text = "↳ ${Template.resolveDisplayPath(dialogTarget)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                                PathCharacterWarning(dialogTarget)
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (dialogSource.isNotBlank() && dialogTarget.isNotBlank() && !dialogSourceIsRoot) {
                                draft = draft.copy(
                                    redirectRules = draft.redirectRules + Template.RedirectRule(
                                        source = dialogSource,
                                        target = dialogTarget,
                                    ),
                                )
                                showRedirectDialog = false
                            }
                        }) {
                            Text(stringResource(android.R.string.ok))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showRedirectDialog = false }) {
                            Text(stringResource(android.R.string.cancel))
                        }
                    },
                )
            }
        }
    }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text(stringResource(R.string.unsaved_changes)) },
            text = { Text(stringResource(R.string.quit_without_save)) },
            confirmButton = {
                TextButton(onClick = {
                    showDiscardDialog = false
                    onNavigateBack()
                }) {
                    Text(stringResource(R.string.discard))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/** 本地模板不写入 global_inject 字段（仅远程模板使用）；保留 disableHtmlEscaping 的序列化。 */
private fun serializeLocalTemplates(templates: List<Template>): String {
    val jsonRaw = Template.GSON.toJson(templates)
    return try {
        val array = JsonParser.parseString(jsonRaw).asJsonArray
        for (index in 0 until array.size()) {
            array.get(index).asJsonObject.remove("global_inject")
        }
        Template.GSON.toJson(array)
    } catch (_: Exception) {
        jsonRaw
    }
}

private fun parseRedirectRules(json: String?): List<Template.RedirectRule> {
    if (json.isNullOrBlank()) return emptyList()
    return runCatching {
        Template.GSON.fromJson(json, Array<Template.RedirectRule>::class.java)?.toList()
    }.getOrNull().orEmpty()
}

@Composable
private fun PathPickerRow(
    title: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Folder,
            contentDescription = null,
            tint = if (enabled) MaterialTheme.colorScheme.primary
                   else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

@Composable
private fun FilterPathRow(
    enabled: Boolean,
    path: String,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = path,
                style = MaterialTheme.typography.bodyMedium,
            )
            // 只读展示：保存的仍然是原始 path，这里只是把不可见字符标出来
            PathCharacterWarning(path)
        }
        IconButton(onClick = onRemove, enabled = enabled) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = stringResource(R.string.delete),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun TemplateToggleRow(
    enabled: Boolean,
    checked: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            enabled = enabled,
            checked = checked,
            onCheckedChange = null,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/**
 * 路径里含不可见 / 易混淆字符时的红字提示。
 *
 * 展示用 [FilterPathDisplay.revealed]，规则与保存用的原始字符串都不变。
 */
@Composable
private fun PathCharacterWarning(path: String) {
    val revealed = remember(path) { FilterPathDisplay.revealed(path) }
    if (revealed != path) {
        Text(
            text = stringResource(R.string.path_invisible_warning, revealed),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}
