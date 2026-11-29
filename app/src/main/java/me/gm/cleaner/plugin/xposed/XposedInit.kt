/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *     Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.gm.cleaner.plugin.xposed

import android.annotation.SuppressLint
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import me.gm.cleaner.plugin.BuildConfig
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.hooker.DeleteHooker
import me.gm.cleaner.plugin.xposed.hooker.FileHooker
import me.gm.cleaner.plugin.xposed.hooker.InsertHooker
import me.gm.cleaner.plugin.xposed.hooker.QueryHooker
import me.gm.cleaner.plugin.xposed.hooker.ScanHooker
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class XposedInit : XposedModule() {

    /**
     * 本 generation 的 ManagerService 持有者。
     * 热加载后新代码拿不到旧 generation 的实例（classloader 不同），只能惰性重建，
     * 所以 hooker 一律通过它取服务，而不是在安装 hook 时就把实例塞进构造参数。
     */
    private val services = ServiceHolder { context -> createManagerService(context) }

    /**
     * 本 generation 的 ORIGIN 调用器缓存（key 是 Method，O(1) 取用）。
     *
     * 热路径（每次 query/insert/delete 拦截）原先都靠 Method.invoke 反射调用 MediaProvider
     * 内部方法：每次都要过访问检查，而且对已 hook 的方法还会重新进入 hook 链。改成
     * Invoker(Type.ORIGIN) 之后是直接调原始方法，语义与旧 Xposed 的
     * XposedHelpers.callMethod 一致。缓存属于本 generation，热加载时在
     * [onHotReloading] 里清空，避免旧 classloader 的 Method 被长期持有。
     */
    private val invokers = InvokerCache(this)

    /** hook id：热加载时靠它把旧 hook 原子替换成新代码的 hooker */
    private object HookIds {
        const val ATTACH_INFO = "attachInfo"
        const val QUERY_INTERNAL = "queryInternal"
        const val INSERT_FILE = "insertFile"
        const val DELETE_INTERNAL = "deleteInternal"
        const val SCAN_CALL = "scanCall"
        const val FILE_MKDIR = "file.mkdir"
        const val FILE_MKDIRS = "file.mkdirs"
    }

    /** 本 generation 安装的 hook 句柄（热加载时由框架交给新代码，这里保留用于诊断/卸载） */
    private val installedHandles = java.util.concurrent.CopyOnWriteArrayList<XposedInterface.HookHandle>()

    /** attachInfo 可能被多次调用（多 authority / 重复 attach），只允许安装一次业务 hook */
    private val mediaProviderHooksInstalled = AtomicBoolean(false)

    @Throws(Throwable::class)
    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        super.onModuleLoaded(param)
        // 记录框架能力：hook id / 热加载都要求 API 102，排查时一眼能看出来框架到底支持到哪
        L.d(
            "Module loaded: process=" + param.processName +
                ", isSystemServer=" + param.isSystemServer +
                ", apiVersion=" + getApiVersion() +
                ", framework=" + frameworkName + " " + frameworkVersion,
        )
    }

    /**
     * onPackageLoaded — 早于 installContentProviders，此时 ContentProvider 尚未实例化。
     * 在此 hook ContentProvider.attachInfo 基类，确保在 attachInfo 被调用前 hook 已就绪。
     *
     * onPackageReady 在 AppComponentFactory 实例化类加载器后被调用，此时
     * installContentProviders 已经执行完毕，ContentProvider.attachInfo 已调用过，
     * 再 hook 已经太晚。
     */
    @Throws(Throwable::class)
    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        super.onPackageLoaded(param)
        val packageName = param.getPackageName()
        L.d("Package loaded: $packageName")

        when (packageName) {
            // MediaProvider 相关包：在 installContentProviders 之前 hook attachInfo
            "com.android.providers.media.module",
            "com.android.providers.media",
            "com.google.android.providers.media.module" -> {
                hookContentProviderAttachInfo()
            }
        }
    }

    @Throws(Throwable::class)
    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        super.onPackageReady(param)
        val packageName = param.getPackageName()
        val classLoader = param.getClassLoader()
        L.d("Package ready: $packageName")

        // onPackageReady 在 installContentProviders 之后调用，不用于 hook attachInfo
        // 仅用于 DownloadManager 的 File.mkdir/mkdirs hook（不依赖 ContentProvider 时序）
        when (packageName) {
            BuildConfig.APPLICATION_ID -> {
                L.d("Module app package ready")
            }

            "com.android.providers.media.module",
            "com.android.providers.media",
            "com.google.android.providers.media.module" -> {
                L.d("MediaProvider package ready (attachInfo hook already installed in onPackageLoaded)")
            }

            "com.android.providers.downloads" -> {
                onDownloadManagerPackageReady(classLoader)
            }
        }
    }

    /**
     * Hook ContentProvider.attachInfo（基类，系统类，始终可用）。
     * 在 attachInfo 调用时（before阶段），MediaProvider 类已加载到 classLoader，
     * 此时可以安全地用 Class.forName 查找并 hook 其业务方法。
     *
     * 这是对迁移前 handleLoadPackage 中 hook ContentProvider.attachInfo beforeHookedMethod 的还原。
     */
    // 模块必须反射调用 ContentProvider.attachInfo 才能在 installContentProviders 之前装好 hook；
    // 这是 Xposed 模块的固有做法（API 36 起该反射被标记为受限），故显式抑制这条 lint。
    @SuppressLint("SoonBlockedPrivateApi")
    @Throws(Throwable::class)
    private fun hookContentProviderAttachInfo() {
        L.d("Hooking ContentProvider.attachInfo for MediaProvider")
        try {
            // attachInfo 有两个重载：3参(Context, ProviderInfo, boolean) 和 2参(Context, ProviderInfo)
            // 优先 3参版本，找不到再回退 2参
            val attachInfoMethod = try {
                ContentProvider::class.java.getDeclaredMethod(
                    "attachInfo",
                    Context::class.java,
                    ProviderInfo::class.java,
                    java.lang.Boolean.TYPE
                )
            } catch (e: NoSuchMethodException) {
                ContentProvider::class.java.getDeclaredMethod(
                    "attachInfo",
                    Context::class.java,
                    ProviderInfo::class.java
                )
            }
            attachInfoMethod.isAccessible = true

            // setId：热加载时新 generation 能按 id 原子替换这个 hook（attachInfo 不会重放）
            installHook(attachInfoMethod, HookIds.ATTACH_INFO, attachInfoHooker())
            L.d("Hooked ContentProvider.attachInfo")
        } catch (t: Throwable) {
            L.e("Error hooking ContentProvider.attachInfo", t)
        }
    }

    /**
     * attachInfo 的拦截器。
     *
     * 单独抽出来是为了热加载：新 generation 通过 [onHotReloaded] 用同一个 hook id 原子替换掉
     * 旧 generation 的这个 hooker（attachInfo 本身不会再被调用）。
     */
    private fun attachInfoHooker(): XposedInterface.Hooker = XposedInterface.Hooker { chain ->
        val providerInfo = chain.getArg(1) as ProviderInfo

        // 按 authority 分流：MediaStore authority → 安装 MediaProvider 业务 hook
        // downloads authority → 安装 DownloadManager File.mkdir hook
        when (providerInfo.authority) {
            MediaStore.AUTHORITY,
            "media",
            "com.android.providers.media.module",
            "com.google.android.providers.media.module" -> {
                val thisObj = chain.getThisObject()
                if (thisObj == null) {
                    L.e("attachInfo hook: thisObject is null, cannot install hooks")
                    return@Hooker chain.proceed()
                }
                val context = chain.getArg(0) as Context
                L.d("MediaProvider.attachInfo called, authority=" + providerInfo.authority)
                try {
                    // 用 chain.getThisObject().javaClass 获取 MediaProvider.class，
                    // 不需要 Class.forName，避免 classLoader 问题
                    onMediaProviderLoaded(thisObj.javaClass, context)
                } catch (t: Throwable) {
                    L.e("Error installing MediaProvider hooks", t)
                }
            }

            "downloads" -> {
                L.d("DownloadManager.attachInfo called, authority=downloads")
            }

            else -> {
                // 其他 provider 放行
            }
        }

        // 执行原始 attachInfo
        chain.proceed()
    }

    /**
     * 建一个 MediaProvider 进程内的 [ManagerService]。
     *
     * 抽成工厂是为了让 [services] 能在热加载后按新代码重建：新 generation 拿不到旧实例
     * （classloader 不同），但配置文件都在磁盘上，重建即可恢复全部规则。
     */
    private fun createManagerService(context: Context): ManagerService {
        val mgr = ManagerService()
        mgr.classLoader = context.classLoader
        mgr.onCreate(context)
        mgr.resources = try {
            val moduleAppInfo = getModuleApplicationInfo()
            context.packageManager.getResourcesForApplication(moduleAppInfo)
        } catch (t: Throwable) {
            L.e("Could not get module Resources, trying module package name", t)
            context.packageManager.getResourcesForApplication(BuildConfig.APPLICATION_ID)
        }
        return mgr
    }

    /**
     * 热加载第一阶段：旧代码必须退休自己占用的资源。
     *
     * 返回 true 表示允许这次热加载。必须在这里停掉后台线程与文件句柄，
     * 否则旧 generation 的 worker 会继续跑旧逻辑（框架不会替我们 dlclose / 停线程）。
     */
    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        L.d("Hot reloading: retiring the previous generation")
        return try {
            services.shutdown()
            mediaProviderHooksInstalled.set(false)
            installedHandles.clear()
            // 旧 generation 的 Method/Invoker 全部丢弃，新代码重新解析
            invokers.clear()
            true
        } catch (t: Throwable) {
            L.e("onHotReloading failed, refusing the reload", t)
            false
        }
    }

    /**
     * 热加载第二阶段：新代码接管旧的 hook。
     *
     * 包生命周期回调不会重放，所以必须在这里把旧句柄换成新 generation 的 hooker：
     * 不换 = hook 仍在跑旧代码（引用旧 classloader 的实例，内存也回收不掉）。
     * 替换是原子的（同一 executable + id），in-flight 调用不受影响。
     */
    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        L.d("Hot reloaded: taking over " + param.oldHookHandles.size + " hook(s)")
        for (handle in param.oldHookHandles) {
            val id = handle.id ?: continue
            val hooker: XposedInterface.Hooker = when {
                id == HookIds.ATTACH_INFO -> attachInfoHooker()
                id.startsWith(HookIds.QUERY_INTERNAL) -> QueryHooker(services, invokers)
                id.startsWith(HookIds.INSERT_FILE) -> InsertHooker(services, invokers)
                id.startsWith(HookIds.DELETE_INTERNAL) -> DeleteHooker(services, invokers)
                id.startsWith(HookIds.SCAN_CALL) -> ScanHooker(services, invokers)
                id == HookIds.FILE_MKDIR || id == HookIds.FILE_MKDIRS -> FileHooker()
                else -> continue
            }
            try {
                installedHandles += handle.replaceHook(hooker)
            } catch (t: Throwable) {
                L.e("Failed to replace hook " + id + " during hot reload", t)
            }
        }
    }

    /**
     * 安装 MediaProvider 业务 hook（queryInternal / insertFile / deleteInternal）。
     *
     * 对应迁移前 onMediaProviderLoaded 的核心逻辑：
     * - 此时 classLoader 已完整初始化（attachInfo 调用时类加载器已就绪）
     * - Class.forName("...MediaProvider", false, classLoader) 必然成功
     * - 遍历 declaredMethods 按方法名 hook（等价于 XposedBridge.hookAllMethods 按名 hook 所有重载）
     *   含父类继承链查找，确保 hook 到从父类继承的方法
     */
    @Throws(Throwable::class)
    private fun onMediaProviderLoaded(mediaProvider: Class<*>, context: Context) {
        // 幂等：重复 attach 不再重复安装 hook（否则同一个调用会被拦截多次）
        if (!mediaProviderHooksInstalled.compareAndSet(false, true)) {
            L.d("MediaProviderLoaded", "Hooks already installed, skipping duplicate init")
            return
        }

        // 服务在 attachInfo 阶段就建好：失败要立刻暴露，而不是等到第一次拦截。
        // 注意此时 provider.context 还没赋值（hook 在 attachInfo 之前），只能用 attachInfo 的入参 context。
        services.get(context)
        L.d("MediaProviderLoaded", "ManagerService initialized for " + mediaProvider.name)

        // hook 业务方法：遍历类继承链每层 declaredMethods，**先校验参数签名再 hook**。
        // 只按方法名 hook 会在签名不同的 ROM 上把 hooker 挂到参数布局不符的重载上，
        // 而 hooker 是按固定下标取参数的 —— 那会读错参数（过滤/重定向错乱）而不是报错。
        // 因此只挂签名可识别的重载；识别不到就放弃（fail-open：宁可模块不生效，也不能改坏
        // MediaProvider 的查询），并把方法签名 dump 出来便于定位。
        try {
            var hookedQuery = 0
            var hookedInsert = 0
            var hookedDelete = 0
            var hookedScanCall = 0
            var skippedQuery = 0
            var skippedInsert = 0
            var skippedDelete = 0
            var skippedScanCall = 0
            var c: Class<*>? = mediaProvider
            while (c != null && c != Any::class.java && c != Object::class.java) {
                for (method in c.declaredMethods) {
                    when (method.name) {
                        "queryInternal" -> if (isQueryInternalSignature(method.parameterTypes)) {
                            if (tryHook(method, HookIds.QUERY_INTERNAL, QueryHooker(services, invokers))) {
                                hookedQuery++
                                L.d("MediaProviderLoaded", "Hooked queryInternal: " + method.toGenericString())
                            }
                        } else {
                            skippedQuery++
                        }

                        "insertFile" -> if (isInsertFileSignature(method.parameterTypes)) {
                            if (tryHook(method, HookIds.INSERT_FILE, InsertHooker(services, invokers))) {
                                hookedInsert++
                                L.d("MediaProviderLoaded", "Hooked insertFile: " + method.toGenericString())
                            }
                        } else {
                            skippedInsert++
                        }

                        "deleteInternal" -> if (isDeleteInternalSignature(method.parameterTypes)) {
                            if (tryHook(method, HookIds.DELETE_INTERNAL, DeleteHooker(services, invokers))) {
                                hookedDelete++
                                L.d("MediaProviderLoaded", "Hooked deleteInternal: " + method.toGenericString())
                            }
                        } else {
                            skippedDelete++
                        }

                        // 扫描入口：应用保存后调 ContentResolver.call(authority, "scan_file", path, null)
                        // 基类 ContentProvider.call 只在子类没重写时由 fallback 处理，
                        // 否则同一次调用会被拦两次（改写结果再被 base hook 看一遍）。
                        "call" -> if (method.declaringClass == ContentProvider::class.java) {
                            skippedScanCall++
                        } else if (isScanCallSignature(method.parameterTypes)) {
                            if (tryHook(method, HookIds.SCAN_CALL, ScanHooker(services, invokers))) {
                                hookedScanCall++
                                L.d("MediaProviderLoaded", "Hooked call: " + method.toGenericString())
                            }
                        } else {
                            skippedScanCall++
                        }
                    }
                }
                c = c.superclass
            }
            L.d(
                "MediaProviderLoaded",
                "Hook installation summary: queryInternal=$hookedQuery (skipped $skippedQuery), " +
                    "insertFile=$hookedInsert (skipped $skippedInsert), " +
                    "deleteInternal=$hookedDelete (skipped $skippedDelete), " +
                    "scanCall=$hookedScanCall (skipped $skippedScanCall)",
            )
            if (hookedQuery == 0) {
                L.e("MediaProviderLoaded", "queryInternal NOT hooked on ${mediaProvider.name} — fail-open, query hooks disabled")
                dumpMediaProviderMethods(mediaProvider)
            }
            if (hookedInsert == 0) {
                L.e("MediaProviderLoaded", "insertFile NOT hooked on ${mediaProvider.name} — fail-open, insert hooks disabled")
            }
            if (hookedDelete == 0) {
                L.e("MediaProviderLoaded", "deleteInternal NOT hooked on ${mediaProvider.name} — fail-open, delete hooks disabled")
            }
            if (hookedScanCall == 0) {
                // 少数 ROM 的 MediaProvider 不重写 call（直接用 ContentProvider 的实现）。
                // 此时退回 hook 基类：本进程只有 MediaProvider 一个 provider，影响面可控。
                L.e("MediaProviderLoaded", "call(scan_file) not found — trying ContentProvider.call fallback")
                hookContentProviderCallFallback()
            }
        } catch (t: Throwable) {
            L.e("Error hooking MediaProvider methods", t)
        }
    }

    /**
     * MediaProvider 没重写 `call` 时的兜底：hook `ContentProvider.call` 基类。
     *
     * 只装在 MediaProvider 进程里（该进程只有它一个 provider），所以不会误伤其它 provider；
     * 若 MediaProvider 自己重写过 call，就不会走到这里，避免同一次调用被拦两次。
     */
    private fun hookContentProviderCallFallback() {
        try {
            val call = ContentProvider::class.java.getDeclaredMethod(
                "call",
                String::class.java,
                String::class.java,
                Bundle::class.java,
            )
            call.isAccessible = true
            installHook(call, HookIds.SCAN_CALL + "#base", ScanHooker(services, invokers))
            L.d("MediaProviderLoaded", "Hooked ContentProvider.call (fallback for scan_file)")
        } catch (t: Throwable) {
            L.e("MediaProviderLoaded", "ContentProvider.call fallback failed — scan rewrite disabled", t)
        }
    }

    /**
     * 单个重载 hook 失败不应影响其它重载。
     *
     * 每个 hook 都带 id：热加载时新 generation 用同一个 id 原子替换（[onHotReloaded]），
     * 目标是同一个 executable + id，不需要再靠反射重新找方法。
     */
    private fun tryHook(
        method: java.lang.reflect.Method,
        id: String,
        hooker: XposedInterface.Hooker,
    ): Boolean = try {
        installHook(method, id + "#" + method.toGenericString(), hooker)
        true
    } catch (t: Throwable) {
        L.e("MediaProviderLoaded", "Failed to hook " + method.toGenericString(), t)
        false
    }

    /**
     * 安装单个 hook（统一处理 id、异常模式与句柄登记）。
     *
     * hook id 与「按 id 原子替换」都是 API 102 才有的能力：低版本框架上退回不带 id 的普通
     * hook（此时框架也不会回调热加载，行为与旧版本一致），保持 minApiVersion=101 的兼容性。
     */
    private fun installHook(
        executable: java.lang.reflect.Executable,
        id: String,
        hooker: XposedInterface.Hooker,
    ): XposedInterface.HookHandle {
        val builder = hook(executable)
            // 官方推荐：hooker 自己抛异常时不要让调用方崩溃，按「没有这个 hook」继续
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
        if (getApiVersion() >= XposedInterface.API_102) {
            builder.setId(id)
        }
        return builder.intercept(hooker).also { installedHandles += it }
    }

    /**
     * queryInternal(Uri, String[], Bundle, CancellationSignal)
     * 与 QueryHooker 读取的参数下标一致（0=uri, 1=projection, 2=queryArgs, 3=signal）。
     */
    private fun isQueryInternalSignature(params: Array<Class<*>>): Boolean =
        params.size >= 4 &&
            params[0] == Uri::class.java &&
            params[1].isArray &&
            params[2] == Bundle::class.java &&
            params[3] == CancellationSignal::class.java

    /**
     * insertFile：
     * - R+：(?, ?, int match, Uri, Bundle extras, ContentValues, int mediaType) —— 与 InsertHooker 下标一致
     * - Q：(?, int match, Uri, ContentValues, int mediaType)
     */
    private fun isInsertFileSignature(params: Array<Class<*>>): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            params.size >= 7 &&
                params[2] == Int::class.javaPrimitiveType &&
                params[3] == Uri::class.java &&
                params[4] == Bundle::class.java &&
                params[5] == ContentValues::class.java &&
                params[6] == Int::class.javaPrimitiveType

        else ->
            params.size >= 5 &&
                params[1] == Int::class.javaPrimitiveType &&
                params[2] == Uri::class.java &&
                params[3] == ContentValues::class.java &&
                params[4] == Int::class.javaPrimitiveType
    }

    /**
     * call(String method, String arg, Bundle extras)
     * 与 ScanHooker 读取的参数下标一致（0=method, 1=path）；多余参数（如 userId）由 hooker 原样带过。
     */
    private fun isScanCallSignature(params: Array<Class<*>>): Boolean =
        params.size >= 3 &&
            params[0] == String::class.java &&
            params[1] == String::class.java &&
            params[2] == Bundle::class.java

    /** deleteInternal：R+ 是 (Uri, Bundle)；Q 是 (Uri, String selection, String[] selectionArgs) */
    private fun isDeleteInternalSignature(params: Array<Class<*>>): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            params.size >= 2 && params[0] == Uri::class.java && params[1] == Bundle::class.java

        else ->
            params.size >= 3 && params[0] == Uri::class.java && params[1] == String::class.java
    }

    @Throws(Throwable::class)
    private fun dumpMediaProviderMethods(mediaProvider: Class<*>) {
        val lines = mutableListOf<String>()
        var c: Class<*>? = mediaProvider
        while (c != null) {
            val methods = c.declaredMethods.map { it.name }.distinct().sorted()
            lines.add("${c.name} declaredMethods: ${methods.joinToString(", ")}")
            c = c.superclass
        }
        L.e("MediaProviderLoaded", "MediaProvider method dump:\n  ${lines.joinToString("\n  ")}")
    }

    @Throws(Throwable::class)
    private fun onDownloadManagerPackageReady(classLoader: ClassLoader) {
        L.d("DownloadManager package ready, hooking File.mkdir/mkdirs")
        val fileClass = File::class.java
        try {
            val mkdir = fileClass.getDeclaredMethod("mkdir")
            installHook(mkdir, HookIds.FILE_MKDIR, FileHooker())
            L.d("Hooked File.mkdir")

            val mkdirs = fileClass.getDeclaredMethod("mkdirs")
            installHook(mkdirs, HookIds.FILE_MKDIRS, FileHooker())
            L.d("Hooked File.mkdirs")
        } catch (t: Throwable) {
            L.e("Error hooking File operations", t)
        }
    }
}