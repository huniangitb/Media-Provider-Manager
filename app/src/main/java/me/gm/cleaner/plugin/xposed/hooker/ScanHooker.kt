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
package me.gm.cleaner.plugin.xposed.hooker

import android.content.ContentProvider
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import io.github.libxposed.api.XposedInterface
import me.gm.cleaner.plugin.model.ScanTranslation
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.InvokerCache
import me.gm.cleaner.plugin.xposed.ServiceHolder
import java.io.File

/**
 * 扫描路径改写（FUSE-EVENTS.md v5 的 P2a）。
 *
 * 应用保存完图片会调 scanFile(虚拟路径)。Fuse-Proxy 接管 FUSE 层后，这条路径在
 * MediaProvider 视图里可能不存在（被只读规则拒绝）或文件在别处（被重定向），于是扫描
 * 返回空、相册只能等 idle 维护扫描。这里在 [android.content.ContentProvider.call] 的
 * `scan_file` 分支上，用**本地规则**把虚拟路径换成真实路径再交给 MediaProvider 扫。
 *
 * 分工边界：本地规则只是 P2a 的降级路径。等 Fuse-Proxy 的 `nsp_fs_query` 上线（P2b），
 * 翻译改由 daemon 权威裁定（规则含变量/通配/多层作用域，本地复刻必然漂移），
 * 本地翻译保留为通道不可用时的兜底。
 *
 * 两条硬约束：
 * - 不改写系统调用方（MediaProvider 自己的扫描）：否则会自激；
 * - 不在 FUSE 线程上干活：那里是 daemon 的对应端，反查/反写有自锁风险。
 */
class ScanHooker(
    private val services: ServiceHolder,
    override val invokers: InvokerCache,
) : XposedInterface.Hooker, MediaProviderHooker {

    companion object {
        /** [android.content.ContentProvider.call] 里触发媒体扫描的 method。 */
        private const val METHOD_SCAN_FILE = "scan_file"

        internal fun scanExtras(path: String, original: Bundle? = null): Bundle =
            (if (original == null) Bundle() else Bundle(original)).apply {
                putParcelable(Intent.EXTRA_STREAM, Uri.fromFile(File(path)))
            }

        /**
         * 改写后的扫描会再进来（扫描过程可能再次 call scan_file，例如探测器/缩略图路径）。
         * 用 ThreadLocal 标记，避免同一次请求被重复翻译。
         */
        private val reentryGuard = ThreadLocal.withInitial { false }
    }

    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (chain.isFuseThread) {
            return chain.proceed()
        }

        // call(String method, String arg, Bundle extras)：只认 scan_file 这一支
        val method = chain.getArg(0) as? String ?: return chain.proceed()
        if (method != METHOD_SCAN_FILE) {
            return chain.proceed()
        }
        // Android 10 的 MediaProvider 从 EXTRA_STREAM 读取路径。R 起改用 arg。
        val extras = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) chain.getArg(2) as? Bundle else null
        @Suppress("DEPRECATION")
        val stream = try {
            extras?.getParcelable<Uri>(Intent.EXTRA_STREAM)
        } catch (_: RuntimeException) {
            return chain.proceed()
        }
        if (stream != null && stream.scheme != "file") return chain.proceed()
        val streamPath = stream?.path
        val original = if (stream == null) chain.getArg(1) as? String else streamPath
        if (original.isNullOrEmpty()) {
            return chain.proceed()
        }
        // 系统调用方（MediaProvider 自身的扫描入口）放行：改写只会制造自激
        if (chain.isSystemCallingPackage) {
            return chain.proceed()
        }
        if (reentryGuard.get() == true) {
            return chain.proceed()
        }
        // 模块自己的补扫（P3）：路径已经是真实路径，再翻译一次只会扫错
        if (ScanOrigin.isSuppressed()) {
            return chain.proceed()
        }

        // 热加载后新代码不继承旧 generation 的服务：首次拦截时按 provider 的 Context 重建
        val service = try {
            services.get((chain.thisObject as? ContentProvider)?.context)
        } catch (t: Throwable) {
            L.e("ScanHooker", "ManagerService unavailable, passing scan through", t)
            return chain.proceed()
        }
        if (!service.scanRedirectEnabled) {
            return chain.proceed()
        }

        // 先问 daemon（P2b）：规则含变量/通配/多层作用域，daemon 是唯一真相源。
        // 通道不可用/拥塞时退回本地规则；本地也没有规则就直接透传（连 stat 都不必做）。
        val callingUid = try {
            chain.callingUid
        } catch (t: Throwable) {
            dlog("Error getting calling uid: $t")
            -1
        }
        val query = if (callingUid >= 0) service.scanQuery.query(original, callingUid) else null

        val decision = try {
            if (query != null && !query.busy) {
                ScanTranslation.decideWithQuery(original, query)
            } else {
                val callingPkg = try {
                    chain.callingPackage
                } catch (t: Throwable) {
                    dlog("Error getting calling package: $t")
                    ""
                }
                val templates = service.ruleSp.templates
                val applicableTemplates = templates.getApplicableTemplates(callingPkg)
                if (applicableTemplates.isEmpty()) null else {
                    val applicableRules = templates.ruleSnapshot(applicableTemplates, callingPkg)
                    val readOnly = applicableRules.isReadOnlyPath(original)
                    val translated = applicableRules.resolveRedirect(original)
                    // 只在真正需要翻译时才做存在性检查（stat）：无规则/无命中时就省掉这次 IO
                    val targetExists = translated != original && !readOnly && File(translated).exists()
                    ScanTranslation.decide(original, translated, readOnly, targetExists).let {
                        // 通道不可用时是「降级会话」：标记出来，日志里能区分「规则说不用扫」与「问不到」
                        if (query == null) {
                            it.copy(reason = ScanTranslation.REASON_FALLBACK_LOCAL + ":" + it.reason)
                        } else {
                            it
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            // 翻译失败一律 fail-open：不能让模块把应用正常的保存流程弄坏
            L.e("ScanHooker", "Failed to translate '$original', passing scan through", t)
            return chain.proceed()
        }

        if (decision == null) return chain.proceed()
        if (!decision.rewritten) {
            if (L.isDebug) dlog("scan_file passthrough(${decision.reason}): $original")
            return chain.proceed()
        }
        if (L.isDebug) dlog("scan_file rewrite(${decision.reason}): $original -> ${decision.path}")

        // 保留其它参数（不同 ROM 的 call 可能多一个 userId），只替换路径那一位
        val args = chain.args.toMutableList()
        if (streamPath != null) {
            args[2] = scanExtras(decision.path, extras)
        } else {
            args[1] = decision.path
        }
        reentryGuard.set(true)
        try {
            return chain.proceed(args.toTypedArray())
        } finally {
            reentryGuard.set(false)
        }
    }
}
