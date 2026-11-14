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

package me.gm.cleaner.plugin.ui.module

import android.content.Context
import android.content.pm.PackageInfo
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.provider.MediaStore
import android.util.Log
import android.util.SparseArray
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import me.gm.cleaner.plugin.IManagerService
import me.gm.cleaner.plugin.IMediaChangeObserver
import me.gm.cleaner.plugin.model.SpIdentifiers.ROOT_PREFERENCES
import me.gm.cleaner.plugin.model.SpIdentifiers.TEMPLATE_PREFERENCES
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class BinderViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context
) : ViewModel() {
    private val tag = "MPM/BinderVM"
    private val connectionLock = Any()
    private val spCacheLock = Any()
    private val spOperationLock = Any()

    // Mutable state to allow refresh after module activation
    private var _binder: IBinder? = null
    private var binderQueried = false

    private val connectionTracker = ConnectionGeneration()

    /**
     * 连接代际：每拿到一个新的远程连接、或已知连接失效时自增。
     *
     * 服务端按连接登记观察者，模块重启或服务重建后新的服务实例上没有旧登记。
     * 界面按这个值决定要不要重新登记，而不是假设登记能跨连接存活。
     */
    val connectionGeneration: StateFlow<Long> = connectionTracker.generation

    /** 记录一次成功拿到的连接；同一连接重复上报不推进代际。 */
    private fun noteConnected(candidate: IBinder?) {
        if (connectionTracker.connected(candidate)) {
            Log.d(tag, "Connection generation -> ${connectionGeneration.value}")
        }
    }

    private fun noteDisconnected() {
        connectionTracker.disconnected()
        Log.d(tag, "Connection lost, generation -> ${connectionGeneration.value}")
    }

    private val binder: IBinder?
        get() = synchronized(connectionLock) {
            if (!binderQueried) {
                _binder = queryBinder()
                if (_binder != null) {
                    binderQueried = true
                    Log.d(tag, "Binder acquired, locking cache")
                    noteConnected(_binder)
                } else {
                    Log.d(tag, "Binder is null, NOT locking — allowing retry on next access")
                }
            }
            _binder
        }
    
    private fun queryBinder(): IBinder? = runCatching {
        Log.d(tag, "Executing contentResolver.query for binder...")
        val cursor = context.contentResolver.query(
            MediaStore.Images.Media.INTERNAL_CONTENT_URI, null, null, null, null
        )
        Log.d(tag, "Query returned cursor: ${cursor != null}")
        cursor?.use {
            Log.d(tag, "Cursor extras keys: ${it.extras?.keySet()?.joinToString()}")
            val binderResult = it.extras.getBinder(BINDER_EXTRA_KEY)
            Log.d(tag, "Extracted binder from extras: ${binderResult != null}")
            binderResult
        }
    }.onFailure { e ->
        Log.e(tag, "queryBinder failed", e)
    }.getOrNull()
    
    /**
     * Refresh binder connection. Call this when user activates the Xposed module
     * and wants to verify the connection without restarting the app.
     */
    fun refreshBinder() {
        synchronized(connectionLock) {
            Log.d(tag, "refreshBinder called: previous binderQueried=$binderQueried, previous _binder=${_binder != null}")
            // 主动刷新视为放弃当前连接：即使重新拿到的是同一个对象，也要让观察者重新登记一次
            noteDisconnected()
            invalidateBinderCache()
            _binder = queryBinder()
            binderQueried = _binder != null
            noteConnected(_binder)
            Log.d(tag, "After refreshBinder: binderQueried=$binderQueried, _binder=${_binder != null}")
        }
    }
    
    private var _service: IManagerService? = null
    private val service: IManagerService?
        get() = synchronized(connectionLock) {
            if (_service == null) {
                _service = binder?.let { IManagerService.Stub.asInterface(it) }
            }
            _service
        }

    private fun invalidateBinderCache() {
        synchronized(connectionLock) {
            binderQueried = false
            _binder = null
            _service = null
        }
    }

    private fun handleRemoteFailure(operation: String, throwable: Throwable) {
        when (throwable) {
            is SecurityException,
            is DeadObjectException,
            is RemoteException -> {
                Log.w(tag, "$operation failed, invalidating binder cache", throwable)
                noteDisconnected()
                invalidateBinderCache()
            }
            else -> {
                Log.e(tag, "$operation failed", throwable)
            }
        }
    }

    private inline fun <T> serviceCall(
        operation: String,
        block: IManagerService.() -> T
    ): T? {
        val remoteService = service ?: return null
        return runCatching {
            remoteService.block()
        }.onFailure { throwable ->
            handleRemoteFailure(operation, throwable)
        }.getOrNull()
    }
    
    private val _remoteSpCacheLiveData = MutableLiveData(SparseArray<String>())
    private val remoteSpCache = SparseArray<String>()
    val remoteSpCacheLiveData: LiveData<SparseArray<String>>
        get() = _remoteSpCacheLiveData

    private fun updateRemoteSpCache(who: Int, value: String) {
        val copy = synchronized(spCacheLock) {
            remoteSpCache.put(who, value)
            SparseArray<String>(remoteSpCache.size()).also { copy ->
                for (i in 0 until remoteSpCache.size()) {
                    copy.put(remoteSpCache.keyAt(i), remoteSpCache.valueAt(i))
                }
            }
        }
        _remoteSpCacheLiveData.postValue(copy)
    }

    fun pingBinder(): Boolean = serviceCall("getModuleVersion") { moduleVersion > 0 } == true

    val moduleVersion: Int
        get() = serviceCall("getModuleVersion") { moduleVersion } ?: 0

    fun getInstalledPackages(flags: Int): List<PackageInfo> =
        serviceCall("getInstalledPackages") {
            getInstalledPackages(Process.myUid() / AID_USER_OFFSET, flags).list
        } ?: emptyList()

    fun getPackageInfo(packageName: String): PackageInfo? =
        serviceCall("getPackageInfo") {
            getPackageInfo(packageName, 0, Process.myUid() / AID_USER_OFFSET)
        }

    fun readSp(who: Int): String? = synchronized(spOperationLock) {
        serviceCall("readSp($who)") { readSp(who) }
            ?.also { updateRemoteSpCache(who, it) }
    }

    fun writeSp(who: Int, what: String) = synchronized(spOperationLock) {
        val cacheValue = synchronized(spCacheLock) { remoteSpCache[who] }
        if (cacheValue != what) {
            val isWritten = serviceCall("writeSp($who)") {
                writeSp(who, what)
                true
            } == true
            if (isWritten) {
                updateRemoteSpCache(who, what)
            }
        }
    }
    
    fun readRootSp(): String? = readSp(ROOT_PREFERENCES)
    fun readTemplateSp(): String? = readSp(TEMPLATE_PREFERENCES)
    fun writeRootSp(what: String) = writeSp(ROOT_PREFERENCES, what)
    fun writeTemplateSp(what: String) = writeSp(TEMPLATE_PREFERENCES, what)

    // 供 UI 调用：把跨进程写入放到 IO 线程，避免阻塞主线程
    fun writeRootSpAsync(what: String) {
        viewModelScope.launch(Dispatchers.IO) { writeRootSp(what) }
    }

    fun writeTemplateSpAsync(what: String) {
        viewModelScope.launch(Dispatchers.IO) { writeTemplateSp(what) }
    }

    // ----- 远程配置接口 -----

    fun readRemoteSp(): String? =
        serviceCall("readRemoteSp") { readRemoteSp() }

    fun readRuleSp(): String? =
        serviceCall("readRuleSp") { readRuleSp() }

    fun writeRemoteSp(what: String) {
        // 远程配置只读，写入静默忽略（由服务端 enforce）
        serviceCall("writeRemoteSp") { writeRemoteSp(what); true }
    }

    fun triggerRemotePull(): Boolean =
        serviceCall("triggerRemotePull") { triggerRemotePull() } ?: false

    /**
     * 让模块重读设置、本地规则与远程配置缓存并重建模板（不主动拉取，自动同步由模块侧处理）。
     *
     * 重读后同步客户端缓存，界面上的设置与模板才会跟着变；远程子系统未就绪时设置与本地模板仍已重读。
     */
    fun reloadFromDisk(): Boolean {
        val reloaded = serviceCall("reloadFromDisk") { reloadFromDisk() } ?: false
        readRootSp()
        readTemplateSp()
        return reloaded
    }

    fun getRemoteConfigStatus(): String? =
        serviceCall("getRemoteConfigStatus") { getRemoteConfigStatus() }

    fun getRemoteConfigLogs(): String? =
        serviceCall("getRemoteConfigLogs") { getRemoteConfigLogs() }

    /** FUSE 扫描查询通道状态（JSON）：可用性 / 冷却剩余 / 各类计数。 */
    fun getScanQueryStatus(): String? =
        serviceCall("getScanQueryStatus") { getScanQueryStatus() }

    /** FUSE 事件补扫状态（P3）：连接性、补扫次数、缓存命中。 */
    fun getFuseEventStatus(): String? =
        serviceCall("getFuseEventStatus") { getFuseEventStatus() }

    /**
     * 读取用量记录存储状态（JSON）。
     *
     * 跨进程调用统一放到 IO 线程（本仓库约定：主线程不发起 Binder 往返）；
     * 模块侧只是读一个 volatile 字段，代价很低，可以安全地定时轮询。
     */
    suspend fun recordStorageStatus(): String = withContext(Dispatchers.IO) {
        serviceCall("getRecordStorageStatus") { getRecordStorageStatus() }
            ?: "{\"state\":\"error\"}"
    }

    /**
     * 清空用量记录。
     *
     * 与读接口不同，这里的失败要能被 UI 看见（清空是用户显式动作，静默失败会让用户
     * 误以为记录已删除），因此不再用 [serviceCall] 吞掉异常，而是交给调用方展示提示。
     */
    suspend fun clearAllTables(): Unit = withContext(Dispatchers.IO) {
        val remote = service ?: error("Module service is unavailable")
        try {
            remote.clearAllTables()
        } catch (failure: Exception) {
            handleRemoteFailure("clearAllTables", failure)
            throw failure
        }
    }

    fun packageUsageTimes(operation: Int, packageNames: List<String>): Int =
        serviceCall("packageUsageTimes") {
            packageUsageTimes(operation, packageNames)
        } ?: 0

    fun registerMediaChangeObserver(observer: IMediaChangeObserver) {
        serviceCall("registerMediaChangeObserver") {
            registerMediaChangeObserver(observer)
        }
    }

    fun unregisterMediaChangeObserver(observer: IMediaChangeObserver) {
        serviceCall("unregisterMediaChangeObserver") {
            unregisterMediaChangeObserver(observer)
        }
    }

    companion object {
        const val AID_USER_OFFSET = 100000
        const val BINDER_EXTRA_KEY = "me.gm.cleaner.plugin.cursor.extra.BINDER"
    }
}
