package me.gm.cleaner.plugin.ui.screens.usagerecord

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.icu.text.DateFormat
import android.icu.util.TimeZone
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.plugin.R
import me.gm.cleaner.plugin.IMediaChangeObserver
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_DELETE
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_INSERT
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_QUERY
import me.gm.cleaner.plugin.dao.MediaProviderRecord
import me.gm.cleaner.plugin.dao.RootPreferences
import me.gm.cleaner.plugin.recording.RecordPolicy
import me.gm.cleaner.plugin.ui.components.AppIcon
import me.gm.cleaner.plugin.ui.components.EmptyStateCard
import me.gm.cleaner.plugin.ui.components.TopLevelTopBar
import me.gm.cleaner.plugin.ui.module.BinderViewModel
import me.gm.cleaner.plugin.ui.module.usagerecord.RecordStorageStatus
import me.gm.cleaner.plugin.ui.module.usagerecord.UsageRecordState
import me.gm.cleaner.plugin.ui.module.usagerecord.UsageRecordViewModel

@Composable
fun UsageRecordScreen(
    binderViewModel: BinderViewModel,
    onOpenDrawer: () -> Unit,
) {
    val context = LocalContext.current
    // 回调（复制）里需要格式化文案；用 LocalResources 而不是 LocalContext.current，
    // 配置变更后不会拿到过期的资源（同时满足 lint 的 LocalContextGetResourceValueCall）
    val resources = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    val viewModel = remember(binderViewModel) {
        UsageRecordViewModel(
            context.applicationContext as Application,
            binderViewModel,
        )
    }
    val recordsState by viewModel.recordsFlow.collectAsStateWithLifecycle(initialValue = null)
    val isSearching by viewModel.isSearchingFlow.collectAsStateWithLifecycle()
    val searchQuery by viewModel.queryTextFlow.collectAsStateWithLifecycle()
    val storageState by viewModel.storageState.collectAsStateWithLifecycle()
    var showClearConfirmation by remember { mutableStateOf(false) }
    val clearError = stringResource(R.string.record_clear_error)
    var showFilterMenu by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var detailRecord by remember { mutableStateOf<MediaProviderRecord?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val observer = remember(viewModel) {
        object : IMediaChangeObserver.Stub() {
            override fun onChange() {
                viewModel.reload()
            }
        }
    }

    LaunchedEffect(viewModel, binderViewModel, observer) {
        // 观察者登记挂在服务端连接上：模块重启、服务重建后旧登记随旧进程一起消失，
        // 新服务实例上没有它。所以每次连接换代都重新等就绪并登记一次，
        // 页面停留期间跨过换代也能继续收到变更通知。
        launch {
            binderViewModel.connectionGeneration.collect {
                while (!withContext(Dispatchers.IO) { binderViewModel.pingBinder() }) {
                    kotlinx.coroutines.delay(500)
                }
                withContext(Dispatchers.IO) {
                    binderViewModel.registerMediaChangeObserver(observer)
                }
                viewModel.reload()
            }
        }
        // 进入页面时 reload 已经取过一次存储状态；停留期间再定时补一次，
        // 因为维护任务在后台回收旧库时状态（maintenance/reader_busy…）会变化。
        launch {
            while (true) {
                kotlinx.coroutines.delay(STORAGE_STATUS_REFRESH_MS)
                viewModel.refreshStorage()
            }
        }
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                binderViewModel.unregisterMediaChangeObserver(observer)
            }
        }
    }

    if (showClearConfirmation) {
        AlertDialog(
            onDismissRequest = { showClearConfirmation = false },
            title = { Text(stringResource(R.string.menu_clear)) },
            text = { Text(stringResource(R.string.record_clear_explanation)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirmation = false
                        scope.launch {
                            val result = runCatching { binderViewModel.clearAllTables() }
                            if (result.isFailure) snackbarHostState.showSnackbar(clearError)
                            viewModel.reload()
                        }
                    },
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmation = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showDatePicker) {
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDatePicker = false
                        viewModel.reload()
                    },
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
        ) {
            val state = rememberDatePickerState(initialSelectedDateMillis = viewModel.selectedTime)
            DatePicker(state = state)
            LaunchedEffect(state.selectedDateMillis) {
                state.selectedDateMillis?.let { viewModel.selectedTime = it }
            }
        }
    }

    val hideQuery by RootPreferences.isHideQueryFlowable.asFlow().collectAsStateWithLifecycle(
        initialValue = RootPreferences.isHideQueryFlowable.value
    )
    val hideInsert by RootPreferences.isHideInsertFlowable.asFlow().collectAsStateWithLifecycle(
        initialValue = RootPreferences.isHideInsertFlowable.value
    )
    val hideDelete by RootPreferences.isHideDeleteFlowable.asFlow().collectAsStateWithLifecycle(
        initialValue = RootPreferences.isHideDeleteFlowable.value
    )

    val selectedDateStr = remember(viewModel.selectedTime) {
        DateFormat.getInstanceForSkeleton(
            DateFormat.YEAR_ABBR_MONTH_DAY,
            Locale.getDefault(),
        ).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(viewModel.selectedTime))
    }

    Scaffold(
        topBar = {
            Column {
                TopLevelTopBar(
                    title = stringResource(R.string.usage_record),
                    onOpenDrawer = onOpenDrawer,
                    actions = {
                        IconButton(onClick = { showDatePicker = true }) {
                            Icon(
                                imageVector = Icons.Default.DateRange,
                                contentDescription = stringResource(R.string.pick_date_title),
                            )
                        }
                        IconButton(onClick = { viewModel.isSearching = !viewModel.isSearching }) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = stringResource(R.string.search),
                            )
                        }
                        IconButton(onClick = { showFilterMenu = true }) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = stringResource(R.string.filter),
                            )
                        }
                        DropdownMenu(
                            expanded = showFilterMenu,
                            onDismissRequest = { showFilterMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_hide_query_title)) },
                                onClick = {
                                    RootPreferences.isHideQueryFlowable.value = !hideQuery
                                    showFilterMenu = false
                                },
                                trailingIcon = { Checkbox(checked = hideQuery, onCheckedChange = null) },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_hide_insert_title)) },
                                onClick = {
                                    RootPreferences.isHideInsertFlowable.value = !hideInsert
                                    showFilterMenu = false
                                },
                                trailingIcon = { Checkbox(checked = hideInsert, onCheckedChange = null) },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_hide_delete_title)) },
                                onClick = {
                                    RootPreferences.isHideDeleteFlowable.value = !hideDelete
                                    showFilterMenu = false
                                },
                                trailingIcon = { Checkbox(checked = hideDelete, onCheckedChange = null) },
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_clear)) },
                                onClick = {
                                    // 清空是不可撤销的破坏性操作，先弹二次确认再执行
                                    showClearConfirmation = true
                                    showFilterMenu = false
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.ClearAll,
                                        contentDescription = null,
                                    )
                                },
                            )
                        }
                    },
                )
                Surface {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = selectedDateStr,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            // 存储状态：行数 / 占用字节 / 是否仍在清理旧库
                            Text(
                                text = storageSummary(storageState),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            storageStateMessage(storageState.state)?.let { message ->
                                Text(
                                    text = message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = stringResource(R.string.record_policy_summary),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        AnimatedVisibility(visible = isSearching) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { viewModel.queryText = it },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text(stringResource(R.string.search)) },
                                singleLine = true,
                            )
                        }
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { paddingValues ->
        when (val state = recordsState) {
            null, UsageRecordState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }

            is UsageRecordState.Done -> {
                if (state.list.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues)
                            .padding(16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyStateCard(
                            title = stringResource(R.string.no_usage_records_found),
                            subtitle = selectedDateStr,
                            icon = Icons.Default.DateRange,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(
                            items = state.list,
                            key = { record ->
                                if (record.id != 0) {
                                    record.id
                                } else {
                                    "${record.timeMillis}:${record.packageName}:${record.operation}:${record.match}:${record.data.firstOrNull().orEmpty()}"
                                }
                            },
                        ) { record ->
                            UsageRecordItem(
                                record = record,
                                onClick = { detailRecord = record },
                            )
                        }
                    }
                }
            }
        }
    }

    detailRecord?.let { record ->
        UsageRecordDetailDialog(
            record = record,
            onDismiss = { detailRecord = null },
            onCopy = { data ->
                val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboardManager.setPrimaryClip(ClipData.newPlainText(null, data))
                detailRecord = null
                scope.launch {
                    snackbarHostState.showSnackbar(resources.getString(R.string.copied, data))
                }
            },
        )
    }
}

@Composable
private fun UsageRecordItem(
    record: MediaProviderRecord,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val operationLabel = when (record.operation) {
        OP_QUERY -> stringResource(R.string.queried_at)
        OP_INSERT -> stringResource(R.string.inserted_at)
        OP_DELETE -> stringResource(R.string.deleted_at)
        else -> ""
    }
    val timeStr = DateUtils.formatDateTime(
        context,
        record.timeMillis,
        DateUtils.FORMAT_NO_NOON or DateUtils.FORMAT_NO_MIDNIGHT or
            DateUtils.FORMAT_ABBREV_ALL or DateUtils.FORMAT_SHOW_TIME,
    )
    val isIntercepted = record.intercepted.any { it }
    val operationColor = when (record.operation) {
        OP_QUERY -> MaterialTheme.colorScheme.primary
        OP_INSERT -> Color(0xFF2E7D32)
        OP_DELETE -> Color(0xFFD32F2F)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    // 整行删除线只用于「插入被拦截」；查询记录的 intercepted 是逐行明细的过滤状态，
    // 删除则根本不会被拦截（有系统确认框），整行划掉会误导。
    val operationText = if (isIntercepted && record.operation == OP_INSERT) {
        buildAnnotatedString {
            pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
            append("$operationLabel$timeStr")
            pop()
        }
    } else {
        buildAnnotatedString { append("$operationLabel$timeStr") }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(
                    packageInfo = record.packageInfo,
                    modifier = Modifier.size(32.dp),
                    fallbackIcon = Icons.Outlined.Apps,
                )
                Column(
                    modifier = Modifier
                        .padding(start = 12.dp)
                        .weight(1f),
                ) {
                    Text(
                        text = record.label ?: record.packageName,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = operationText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = operationColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                // 列表里只放短标记，完整解释（查询采样语义）留给详情弹窗
                text = recordExplanation(record, detailed = false),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 44.dp),
            )
            record.data.firstOrNull()?.let { firstData ->
                Text(
                    text = firstData,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 44.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (record.data.size > 1) {
                Text(
                    text = stringResource(R.string.and_more, record.data.size - 1),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 44.dp),
                )
            }
        }
    }
}

@Composable
private fun UsageRecordDetailDialog(
    record: MediaProviderRecord,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = record.label ?: record.packageName)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = recordExplanation(record, detailed = true),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                record.data.forEachIndexed { index, data ->
                    val itemText = if (record.intercepted.getOrNull(index) == true) {
                        buildAnnotatedString {
                            pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                            append(data)
                            pop()
                        }
                    } else {
                        buildAnnotatedString { append(data) }
                    }
                    Text(
                        text = itemText,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .fillMaxWidth()
                            // 明细被截断时复制出来的是不完整路径，直接禁用
                            .clickable(enabled = !record.detailsTruncated) { onCopy(data) }
                            .padding(vertical = 12.dp),
                    )
                    if (index != record.data.lastIndex) {
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.cancel))
            }
        },
    )
}

/** 顶部存储状态摘要：行数 / 占用字节 / 是否仍在清理旧库 / 丢弃计数。 */
@Composable
private fun storageSummary(status: RecordStorageStatus): String {
    val context = LocalContext.current
    val parts = mutableListOf(
        stringResource(R.string.record_storage_rows, status.rows),
        stringResource(R.string.record_storage_bytes, Formatter.formatFileSize(context, status.bytes)),
    )
    if (status.legacy) {
        parts += stringResource(R.string.record_storage_legacy_cleanup)
    }
    if (status.dropped > 0) {
        parts += stringResource(R.string.record_storage_dropped, status.dropped)
    }
    return parts.joinToString(" · ")
}

/** 把 RecordWriter 的状态机映射成一句说明；ready 状态无需额外提示。 */
@Composable
private fun storageStateMessage(state: String): String? {
    val messageResId = when (state) {
        "starting" -> R.string.record_storage_starting
        "maintenance" -> R.string.record_storage_maintenance
        "low_space" -> R.string.record_storage_low_space
        "reader_busy" -> R.string.record_storage_busy
        "reusable_space" -> R.string.record_storage_reusable
        "error" -> R.string.record_storage_error
        else -> null
    } ?: return null
    return stringResource(messageResId)
}

/**
 * 一条记录的语义说明：代表多少次调用、明细采样于何时、是否被截断。
 *
 * 查询记录按「应用 + 媒体集合 + 过滤状态 + 一分钟窗口」聚合，明细只是其中一次采样，
 * 不代表每次调用实际返回的结果；旧库导入的摘要只有计数，没有明细和拦截状态。
 *
 * @param detailed 详情弹窗用完整解释；列表项用短标记，避免每条记录都撑成一段话。
 */
@Composable
private fun recordExplanation(record: MediaProviderRecord, detailed: Boolean): String {
    if (record.sampleKind == RecordPolicy.SAMPLE_LEGACY) {
        return stringResource(R.string.record_legacy_summary)
    }
    val parts = mutableListOf(stringResource(R.string.record_event_count, record.eventCount))
    if (record.operation == OP_QUERY) {
        if (detailed) {
            parts += stringResource(R.string.record_query_sample)
        }
        if (record.filterApplied) {
            parts += stringResource(R.string.record_filter_applied)
        }
    }
    if (record.sampleKind == RecordPolicy.SAMPLE_NONE) {
        parts += stringResource(R.string.record_no_details)
    } else {
        val sampleTime = DateUtils.formatDateTime(
            LocalContext.current,
            record.sampleTimeMillis,
            DateUtils.FORMAT_SHOW_TIME,
        )
        parts += stringResource(R.string.record_sample_time, sampleTime)
    }
    if (record.detailsTruncated) {
        parts += if (detailed) {
            stringResource(R.string.record_details_truncated)
        } else {
            stringResource(R.string.record_details_truncated_short)
        }
    }
    return parts.joinToString(" · ")
}

/** 存储状态的轮询间隔：模块侧只是读一个 volatile 字段，代价很低。 */
private const val STORAGE_STATUS_REFRESH_MS = 15_000L
