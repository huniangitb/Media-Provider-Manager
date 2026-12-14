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

package me.gm.cleaner.plugin.ui.screens.appdetail

import android.content.Intent
import android.content.pm.PackageInfo
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.gm.cleaner.plugin.R
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_DELETE
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_INSERT
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_QUERY
import me.gm.cleaner.plugin.model.SpIdentifiers.TEMPLATE_PREFERENCES
import me.gm.cleaner.plugin.model.Template
import me.gm.cleaner.plugin.model.Templates
import me.gm.cleaner.plugin.model.sandboxEffective
import me.gm.cleaner.plugin.model.sandboxExplicitlyOff
import me.gm.cleaner.plugin.ui.components.AppIcon
import me.gm.cleaner.plugin.ui.components.EmptyStateCard
import me.gm.cleaner.plugin.ui.components.SectionHeader
import me.gm.cleaner.plugin.ui.components.SecondaryTopBar
import me.gm.cleaner.plugin.ui.module.BinderViewModel
import me.gm.cleaner.plugin.ui.screens.templating.templateAllowPathSummary
import me.gm.cleaner.plugin.ui.screens.templating.templateFilterPathSummary
import me.gm.cleaner.plugin.ui.screens.templating.templateIsGlobal
import me.gm.cleaner.plugin.ui.screens.templating.templateMediaTypeSummary
import me.gm.cleaner.plugin.ui.screens.templating.templateOperationSummary
import me.gm.cleaner.plugin.ui.screens.templating.templateRuleCount
import me.gm.cleaner.plugin.ui.screens.templating.templateScopeLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class AppDetailOverview(
    val packageInfo: PackageInfo?,
    val usageCounts: List<UsageCount>,
)

private data class UsageCount(
    val resourceId: Int,
    val count: Int,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppDetailScreen(
    packageName: String,
    label: String?,
    templates: List<Template> = emptyList(),
    systemGlobalSkipped: Boolean = false,
    onNavigateBack: () -> Unit,
    onCreateTemplate: () -> Unit,
    onEditTemplate: (Template) -> Unit,
    binderViewModel: BinderViewModel,
) {
    // injector 应用段写 OFF（inject_enable=false）时该应用不再被任何规则影响：全局模板也不套过来
    val activeTemplates = templates.filter { it.injectEnable != false }
    val injectionDisabled = templates.any { template ->
        template.injectEnable == false && packageName in (template.applyToApp ?: emptyList())
    }
    val hasExplicitTemplate = activeTemplates.any { t ->
        t.applyToApp?.contains(packageName) == true
    }
    val appTemplates = if (injectionDisabled) {
        emptyList()
    } else {
        activeTemplates.filter { template ->
            val apps = template.applyToApp ?: emptyList()
            // SKIP_SYSTEM_APPS 开着时系统应用只认应用段点名的模板，全局模板一律不套
            (packageName in apps || (!systemGlobalSkipped && ("*" in apps &&
                    (template.globalInject || !template.globalInject && hasExplicitTemplate))))
        }
    }
    // 沙盒生效状态与过滤判定同源：应用模板显式开启，或应用段没写 SANDBOX 时继承 [GLOBAL]
    val sandboxEnabled = sandboxEffective(appTemplates)
    // 段内显式写了 SANDBOX 才算显式；没写的继承 [GLOBAL]，不能按生效值反推
    val sandboxExplicit = appTemplates.any { template ->
        template.sandboxExplicit == true && packageName in (template.applyToApp ?: emptyList())
    }
    // 应用段显式关闭沙盒时全局沙盒对它不生效，这里要明确显示「已关闭」——
    // 留空会让人分不清是关掉了还是没读到配置
    val sandboxExplicitOff = appTemplates.any { it.sandboxExplicitlyOff() }
    val sandboxStatusText = when {
        !sandboxEnabled && sandboxExplicitOff -> stringResource(R.string.app_sandbox_state_disabled)
        sandboxEnabled && sandboxExplicit -> stringResource(R.string.app_sandbox_state_explicit)
        sandboxEnabled -> stringResource(R.string.app_sandbox_state_inherited)
        else -> null
    }
    val injectionNotice = if (injectionDisabled) {
        stringResource(R.string.app_injection_disabled_notice)
    } else {
        null
    }
    val systemSkipNotice = if (systemGlobalSkipped) {
        stringResource(R.string.app_system_global_skipped_notice)
    } else {
        null
    }
    val availableTemplates = templates.filter { template ->
        val apps = template.applyToApp ?: emptyList()
        packageName !in apps && "*" !in apps && template.source != "remote"
    }
    val scope = rememberCoroutineScope()
    val overview by produceState<AppDetailOverview?>(
        initialValue = null,
        key1 = packageName,
        key2 = binderViewModel,
    ) {
        value = withContext(Dispatchers.IO) {
            AppDetailOverview(
                packageInfo = binderViewModel.getPackageInfo(packageName),
                usageCounts = listOf(
                    OP_QUERY to R.string.query_times,
                    OP_INSERT to R.string.insert_times,
                    OP_DELETE to R.string.delete_times,
                ).mapNotNull { (operation, resId) ->
                    val count = binderViewModel.packageUsageTimes(operation, listOf(packageName))
                    if (count == 0) null else UsageCount(resId, count)
                },
            )
        }
    }
    val packageInfo = overview?.packageInfo
    val usageTimes = overview?.usageCounts.orEmpty().map { usageCount ->
        stringResource(usageCount.resourceId, usageCount.count)
    }

    Scaffold(
        topBar = {
            SecondaryTopBar(
                title = label ?: packageName,
                onNavigateBack = onNavigateBack,
            )
        },
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                AppOverviewCard(
                    packageName = packageName,
                    label = label,
                    packageInfo = packageInfo,
                    usageTimes = usageTimes,
                )
            }
            item {
                SectionHeader(
                    title = stringResource(R.string.applied_templates_count, appTemplates.size),
                    supporting = packageName,
                )
            }
            if (injectionNotice != null || systemSkipNotice != null ||
                sandboxStatusText != null
            ) {
                item {
                    AppRuleStatusCard(
                        injectionNotice = injectionNotice,
                        systemSkipNotice = systemSkipNotice,
                        sandboxStatus = sandboxStatusText,
                    )
                }
            }
            if (appTemplates.isEmpty()) {
                item {
                    EmptyStateCard(
                        title = stringResource(R.string.applied_templates_count, 0),
                        subtitle = stringResource(R.string.add_to_template),
                        icon = Icons.Default.Check,
                    )
                }
            } else {
                items(appTemplates, key = { it.templateName }) { template ->
                    AppliedTemplateCard(
                        template = template,
                        onClick = { onEditTemplate(template) },
                        onRemove = {
                            scope.launch(Dispatchers.IO) {
                                updateTemplateApplyToApp(
                                    binderViewModel,
                                    template,
                                    packageName,
                                    remove = true,
                                )
                            }
                        },
                    )
                }
            }
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onCreateTemplate),
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.padding(start = 8.dp))
                        Text(
                            text = stringResource(R.string.create_new_template),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
            item {
                SectionHeader(
                    title = stringResource(R.string.add_to_template),
                    supporting = if (availableTemplates.isEmpty()) {
                        stringResource(R.string.no_templates)
                    } else {
                        stringResource(R.string.template_count, availableTemplates.size)
                    },
                )
            }
            if (availableTemplates.isEmpty()) {
                item {
                    EmptyStateCard(
                        title = stringResource(R.string.no_templates),
                        subtitle = stringResource(R.string.create_template_title),
                        icon = Icons.Default.Add,
                    )
                }
            } else {
                items(availableTemplates, key = { it.templateName }) { template ->
                    AvailableTemplateCard(
                        template = template,
                        onAdd = {
                            scope.launch(Dispatchers.IO) {
                                updateTemplateApplyToApp(
                                    binderViewModel = binderViewModel,
                                    template = template,
                                    packageName = packageName,
                                    remove = false,
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun updateTemplateApplyToApp(
    binderViewModel: BinderViewModel,
    template: Template,
    packageName: String,
    remove: Boolean,
) {
    val existingTemplates = Templates(binderViewModel.readTemplateSp()).values.toMutableList()
    // 同名不同用户是两条模板：只认名字与用户号都对上的那一段，并且从磁盘上的那一段
    // 出发改 applyToApp，界面传进来的对象可能是合并过远程的副本
    val index = existingTemplates.indexOfFirst {
        it.templateName == template.templateName && it.userId == template.userId
    }
    if (index == -1) return

    val stored = existingTemplates[index]
    val currentPackages = stored.applyToApp?.toMutableList() ?: mutableListOf()
    if (remove) {
        currentPackages.remove(packageName)
    } else {
        if (packageName !in currentPackages) {
            currentPackages.add(packageName)
        }
    }

    existingTemplates[index] = stored.copy(
        applyToApp = currentPackages.ifEmpty { null },
    )

    val json = me.gm.cleaner.plugin.model.Template.GSON.toJson(existingTemplates)
    binderViewModel.writeSp(TEMPLATE_PREFERENCES, json)
}

@Composable
private fun AppOverviewCard(
    packageName: String,
    label: String?,
    packageInfo: android.content.pm.PackageInfo?,
    usageTimes: List<String>,
) {
    val context = LocalContext.current
    Card(
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(
                    packageInfo = packageInfo,
                    modifier = Modifier.size(52.dp),
                )
                Column(
                    modifier = Modifier
                        .padding(start = 14.dp)
                        .weight(1f),
                ) {
                    Text(
                        text = buildString {
                            append(label ?: packageName)
                            packageInfo?.versionName?.let {
                                append(" ")
                                append(it)
                            }
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        text = packageName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                AssistChip(
                    onClick = {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", packageName, null)
                        }
                        context.startActivity(intent)
                    },
                    label = { Text(stringResource(R.string.app_info)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                        )
                    },
                )
            }
            packageInfo?.applicationInfo?.targetSdkVersion?.let {
                Text(
                    text = "SDK $it",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
            if (usageTimes.isNotEmpty()) {
                Text(
                    text = usageTimes.joinToString(stringResource(R.string.delimiter)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(top = 6.dp),
                )
                // packageUsageTimes 统计的是「保留期内（最多 7 天）event_count 之和」，不是历史累计：
                // 关闭记录、清空记录或超出保留期都会让数字变小，补一句说明避免被当成完整累计。
                Text(
                    text = stringResource(R.string.usage_counts_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/**
 * 应用当前的规则生效状态：注入开关（injector 侧的 OFF）、系统应用跳过全局模板（SKIP_SYSTEM_APPS）
 * 与沙盒结果（含继承 [GLOBAL]）
 */
@Composable
private fun AppRuleStatusCard(
    injectionNotice: String?,
    systemSkipNotice: String?,
    sandboxStatus: String?,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            injectionNotice?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            systemSkipNotice?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            sandboxStatus?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.tertiary,
                    )
                    Spacer(Modifier.size(6.dp))
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun AppliedTemplateCard(
    template: Template,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val isGlobal = "*" in (template.applyToApp ?: emptyList())
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = template.source != "remote" && !isGlobal, onClick = onClick),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = template.templateName,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (template.source == "remote") {
                        Spacer(Modifier.size(8.dp))
                        SuggestionChip(
                            onClick = {},
                            label = { Text(stringResource(R.string.remote_label)) },
                            border = null,
                        )
                    }
                    // 全局范围标签
                    templateScopeLabel(context, template)?.let { label ->
                        if (template.source != "remote") Spacer(Modifier.size(8.dp))
                        Spacer(Modifier.size(8.dp))
                        SuggestionChip(
                            onClick = {},
                            label = { Text(label) },
                            border = null,
                        )
                    }
                }
                Text(
                    text = templateOperationSummary(context, template),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isGlobal) {
                    // 全局模板：保留具体路径展示，便于核对覆盖范围
                    templateMediaTypeSummary(context, template)?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    templateFilterPathSummary(context, template)?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    templateAllowPathSummary(context, template)?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 4.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    // 非全局模板：不展示放行/过滤等具体路径以节约空间，改用规则数量摘要
                    Text(
                        text = stringResource(R.string.template_rule_count, templateRuleCount(template)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            if (template.source != "remote" && !isGlobal) {
                IconButton(onClick = onRemove) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.remove_from_template),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun AvailableTemplateCard(
    template: Template,
    onAdd: () -> Unit,
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = template.source != "remote", onClick = onAdd),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    )
    {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = template.templateName,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    // 全局范围标签
                    templateScopeLabel(context, template)?.let { label ->
                        Spacer(Modifier.size(8.dp))
                        SuggestionChip(
                            onClick = {},
                            label = { Text(label) },
                            border = null,
                        )
                    }
                }
                Text(
                    text = templateOperationSummary(context, template),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}