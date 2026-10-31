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

package me.gm.cleaner.plugin.ui.module.usagerecord

import android.app.Application
import android.content.pm.PackageInfo
import android.provider.MediaStore
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_DELETE
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_INSERT
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_QUERY
import me.gm.cleaner.plugin.dao.MediaProviderRecord
import me.gm.cleaner.plugin.dao.RootPreferences
import me.gm.cleaner.plugin.ktx.getValue
import me.gm.cleaner.plugin.ktx.setValue
import me.gm.cleaner.plugin.ui.module.BinderViewModel
import org.json.JSONObject
import java.util.Calendar

class UsageRecordViewModel(
    application: Application,
    private val binderViewModel: BinderViewModel,
) : AndroidViewModel(application) {
    private val tag = "MPM/UsageRecordVM"

    /** 模块侧有界存储状态（行数 / 字节 / 是否还在清理旧库）。 */
    private val _storageState = MutableStateFlow(RecordStorageStatus())
    val storageState: StateFlow<RecordStorageStatus> = _storageState.asStateFlow()

    private val _isSearchingFlow: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val isSearchingFlow: StateFlow<Boolean> = _isSearchingFlow.asStateFlow()
    var isSearching: Boolean by _isSearchingFlow
    private val _queryTextFlow: MutableStateFlow<String> = MutableStateFlow("")
    val queryTextFlow: StateFlow<String> = _queryTextFlow.asStateFlow()
    var queryText: String by _queryTextFlow
    private val _selectedTimeFlow: MutableStateFlow<Long> =
        MutableStateFlow(System.currentTimeMillis())
    var selectedTime: Long by _selectedTimeFlow
    val calendar: Calendar = Calendar.getInstance()

    private val _recordsFlow = MutableStateFlow<UsageRecordState>(UsageRecordState.Loading)
    val recordsFlow =
        combine(_recordsFlow, _isSearchingFlow, _queryTextFlow) { source, isSearching, queryText ->
            when (source) {
                is UsageRecordState.Loading -> UsageRecordState.Loading
                is UsageRecordState.Done -> withContext(Dispatchers.Default) {
                    var sequence = source.list.asSequence()
                    if (isSearching) {
                        sequence = sequence.filter {
                            it.data.any { data -> data.contains(queryText, true) } ||
                                    it.label?.contains(queryText, true) == true ||
                                    it.packageName.contains(queryText, true)
                        }
                    }
                    UsageRecordState.Done(sequence.toList())
                }
            }
        }

    /**
     * Find the start and the end time millis of a day.
     * @param timeMillis any time millis in that day
     */
    private fun calculateSelectedTime(timeMillis: Long): Pair<Long, Long> =
        with(calendar) {
            timeInMillis = timeMillis
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            val start = timeInMillis
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
            val end = timeInMillis
            return start to end
        }

    private suspend inline fun queryRecord(
        start: Long, end: Long, operations: List<Int>
    ): List<MediaProviderRecord> = withContext(Dispatchers.IO) {
        if (!binderViewModel.pingBinder()) {
            Log.d(tag, "Skipping usage record query because module binder is unavailable")
            return@withContext emptyList()
        }
        val projection = operations.map { it.toString() }.toTypedArray()
        val selection = start.toString()
        val sortOrder = end.toString()

        runCatching {
            getApplication<Application>().contentResolver.query(
                MediaStore.Images.Media.INTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                MediaProviderRecord.convert(cursor)
            }
        }.onFailure { throwable ->
            Log.w(tag, "Usage record query failed, returning empty result", throwable)
        }.getOrNull()?.let { records ->
            return@withContext records
        }
        return@withContext emptyList()
    }

    // Cache for package info to avoid repeated Binder calls (thread-safe)
    private val packageInfoCache = java.util.concurrent.ConcurrentHashMap<String, PackageInfo?>()

    private suspend fun load(
        start: Long, end: Long,
        isHideQuery: Boolean, isHideInsert: Boolean, isHideDelete: Boolean
    ): UsageRecordState = withContext(Dispatchers.IO) {
        refreshStorageInternal()
        val packageManager = getApplication<Application>().packageManager
        val operations = mutableListOf<Int>()
        if (!isHideQuery) {
            operations += OP_QUERY
        }
        if (!isHideInsert) {
            operations += OP_INSERT
        }
        if (!isHideDelete) {
            operations += OP_DELETE
        }
        val records = queryRecord(start, end, operations).mapNotNull { record ->
            // 注意：不能直接用 getOrPut —— ConcurrentHashMap 不允许 null 值，
            // 而这里解析不到的包名（已卸载应用、root/shell 之类的调用方）会返回 null，
            // 那样 putIfAbsent(key, null) 会抛 NPE 把整个页面崩掉（真机验证时复现过）。
            val cached = packageInfoCache[record.packageName]
            val pi = cached ?: run {
                val resolved = runCatching {
                    // Try local PackageManager first (faster than Binder)
                    packageManager.getPackageInfo(record.packageName, 0)
                }.getOrNull() ?: binderViewModel.getPackageInfo(record.packageName)
                // 只缓存成功结果；解析失败不写缓存（避免 null 值，也避免反复走 Binder 时踩坑）
                if (resolved != null) packageInfoCache[record.packageName] = resolved
                resolved
            }
            if (pi != null) {
                record.packageInfo = pi
                record.label = packageManager.getApplicationLabel(pi.applicationInfo!!).toString()
                record
            } else null
        }
        UsageRecordState.Done(records)
    }

    private val isHideQueryFlow: StateFlow<Boolean> = RootPreferences.isHideQueryFlowable.asFlow()
    private val isHideInsertFlow: StateFlow<Boolean> = RootPreferences.isHideInsertFlowable.asFlow()
    private val isHideDeleteFlow: StateFlow<Boolean> = RootPreferences.isHideDeleteFlowable.asFlow()

    /** 拉取一次存储状态；跨进程调用在 BinderViewModel 里已经切到 IO 线程。 */
    private suspend fun refreshStorageInternal() {
        _storageState.value = RecordStorageStatus.parse(binderViewModel.recordStorageStatus())
    }

    /** 供界面定时刷新存储状态（维护任务回收旧库期间状态会变化）。 */
    fun refreshStorage() {
        viewModelScope.launch { refreshStorageInternal() }
    }

    fun reload() {
        _recordsFlow.value = UsageRecordState.Loading
        viewModelScope.launch {
            val (start, end) = calculateSelectedTime(selectedTime)
            _recordsFlow.value = load(
                start, end,
                isHideQueryFlow.value,
                isHideInsertFlow.value,
                isHideDeleteFlow.value
            )
        }
    }

    // Listen to filter preferences changes and reload data automatically
    private var filterPreferencesJob = viewModelScope.launch {
        combine(
            isHideQueryFlow,
            isHideInsertFlow,
            isHideDeleteFlow,
            _selectedTimeFlow,
        ) { isHideQuery, isHideInsert, isHideDelete, selectedTime ->
            val (start, end) = calculateSelectedTime(selectedTime)
            load(start, end, isHideQuery, isHideInsert, isHideDelete)
        }.collect {
            _recordsFlow.value = it
        }
    }

    override fun onCleared() {
        super.onCleared()
        // Clear package info cache to free memory
        packageInfoCache.clear()
        // Cancel filter preferences job
        filterPreferencesJob.cancel()
    }

    companion object {
        fun provideFactory(
            application: Application, binderViewModel: BinderViewModel
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return UsageRecordViewModel(application, binderViewModel) as T
            }
        }
    }
}

sealed class UsageRecordState {
    data object Loading : UsageRecordState()
    data class Done(val list: List<MediaProviderRecord>) : UsageRecordState()
}

/**
 * 用量记录有界存储的状态快照。
 *
 * 来自模块进程 RecordWriter.statusJson：
 * state / rows / bytes / wal_bytes / legacy / dropped。
 * 解析失败或模块未激活时退化为 state=error，界面据此提示「存储暂不可用」。
 */
data class RecordStorageStatus(
    val state: String = "starting",
    val rows: Long = 0,
    val bytes: Long = 0,
    val walBytes: Long = 0,
    val legacy: Boolean = false,
    val dropped: Long = 0,
) {
    companion object {
        fun parse(json: String?): RecordStorageStatus = runCatching {
            val obj = JSONObject(json ?: "")
            RecordStorageStatus(
                state = obj.optString("state", "error"),
                rows = obj.optLong("rows", 0),
                bytes = obj.optLong("bytes", 0),
                walBytes = obj.optLong("wal_bytes", 0),
                legacy = obj.optBoolean("legacy", false),
                dropped = obj.optLong("dropped", 0),
            )
        }.getOrElse { RecordStorageStatus(state = "error") }
    }
}
