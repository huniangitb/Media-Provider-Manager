/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *     required by applicable law or agreed to in writing, software
 *     distributed under the License is distributed on an "AS IS" BASIS,
 *     WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.gm.cleaner.plugin.xposed.hooker

import android.content.ContentResolver
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns
import android.util.ArraySet
import androidx.core.os.bundleOf
import io.github.libxposed.api.XposedInterface
import me.gm.cleaner.plugin.BuildConfig
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_QUERY
import me.gm.cleaner.plugin.dao.MediaProviderRecord
import me.gm.cleaner.plugin.model.Template
import me.gm.cleaner.plugin.recording.RecordPolicy
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.InvokerCache
import me.gm.cleaner.plugin.xposed.ManagerService
import me.gm.cleaner.plugin.xposed.ServiceHolder
import me.gm.cleaner.plugin.xposed.util.FilteringCursor
import me.gm.cleaner.plugin.xposed.util.RedirectCursorWrapper
import java.util.function.Consumer
import java.util.function.Function

class QueryHooker(
    private val services: ServiceHolder,
    override val invokers: InvokerCache,
) : XposedInterface.Hooker, MediaProviderHooker {
    @Throws(Throwable::class)
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val isFuse = try { chain.isFuseThread } catch (t: Throwable) { L.e("QueryHooker", "isFuseThread threw", t); false }
        if (isFuse) {
            return chain.proceed()
        }
        val callingPkg = try { chain.callingPackage } catch (t: Throwable) { L.e("QueryHooker", "callingPackage threw", t); "" }
        /** ARGUMENTS */
        val uri = try { chain.getArg(0) as Uri } catch (t: Throwable) { L.e("QueryHooker", "getArg(0) failed", t); return chain.proceed() }
        val args = chain.getArgs()
        val projection = (args.getOrNull(1) as? Array<*>)?.mapNotNull { it as? String }?.toTypedArray()
        val queryArgs = args.getOrNull(2) as? Bundle ?: Bundle.EMPTY
        val signal = args.getOrNull(3) as? CancellationSignal

        val isSystemMaintenance = callingPkg in MediaTables.SYSTEM_CALLING_PACKAGES &&
                projection != null &&
                projection.none { it.equals(FileColumns.DATA, ignoreCase = true) || it.equals("_data", ignoreCase = true) }

        if (isSystemMaintenance) {
            return chain.proceed()
        }
        // 热加载后新代码不会继承旧 generation 的 ManagerService：首次拦截时按 provider 的 Context 重建
        val service = try {
            services.get((chain.thisObject as? android.content.ContentProvider)?.context)
        } catch (t: Throwable) {
            L.e("QueryHooker", "ManagerService unavailable, passing query through", t)
            return chain.proceed()
        }

        if (isClientQuery(callingPkg, uri)) {
            return handleClientQuery(service, projection, queryArgs)
        }

        // 按包查询熔断：某应用查询频率异常时降级成「只下推过滤」的轻量路径——过滤条件合进
        // 调用方的查询参数，交回 provider 自己执行，不再反射取 QueryBuilder、不采样、不改写
        // 反向重定向、不做参数规范化与用量记录。阈值按实测成本定：单个应用 380 次/秒
        // 就能把 hook 开销放大到 MediaProvider 188% CPU。
        // 过滤本身不降级：图片墙这类应用一秒几十次查询，若在熔断期放行原始查询，
        // 规则要求隐藏的目录会整段可见（HIDE 形同失效）。
        // 必须排在 matchUri / 模板快照 / Bundle 拷贝之前，被熔断的调用只碰自己的计数器。
        val breakerVerdict = service.queryCircuitBreaker.record(callingPkg)
        val lightweight = breakerVerdict == QueryCircuitBreaker.TRIPPED ||
                breakerVerdict == QueryCircuitBreaker.TRIPPED_NOW
        when (breakerVerdict) {
            QueryCircuitBreaker.TRIPPED -> logCircuitEvent(service, callingPkg, tripped = true)
            QueryCircuitBreaker.RECOVERED -> logCircuitEvent(service, callingPkg, tripped = false)
        }

        val table = try {
            chain.matchUri(uri, chain.isCallingPackageAllowedHidden)
        } catch (t: Throwable) {
            L.e("QueryHooker", "matchUri failed for $uri, callingPackage=$callingPkg", t)
            return chain.proceed()
        }

        // 规则快照：一次查询内模板保持一致；取用按调用应用作用域（应用专属 → 传统全局 → 被动全局）
        val templates = service.ruleSp.templates
        val applicableTemplates = templates.getApplicableTemplates(callingPkg)
        val scopedTemplates = templates.getFilteredTemplates(javaClass, callingPkg)
        // 预编译规则集：反向映射表与沙盒开关一次算好，逐行不再重复解析规则
        val applicableRules = templates.ruleSnapshot(applicableTemplates, callingPkg)
        val scopedRules = templates.ruleSnapshot(scopedTemplates, callingPkg)
        // 记录开关跟随记录写者：写者未就绪/不可写/被关掉时，查询不再为记录付出任何代价
        val shouldRecord = service.recordingEnabled && !lightweight
        // 反向重定向与 hook_operation 无关：insert-only 模板也可能有 redirect_rules，
        // 查询结果仍要把 target 路径映射回 source，否则应用会看到重定向后的真实路径。
        // 沙盒生效时不做改写：沙盒放行的行就是重定向落点上的真实文件，source 只有 MediaProvider
        // 认识，应用拿它去 stat / open 一定是 ENOENT（选图后报「图片不存在」即此）。
        val redirectMappings = applicableRules.reverseMappingsForDisplay(scopedRules.sandboxActive)
        if (scopedTemplates.isEmpty() && !shouldRecord && redirectMappings.isEmpty()) {
            return chain.proceed()
        }

        /** PARSE */
        val query = Bundle(queryArgs)
        query.remove(INCLUDED_DEFAULT_DIRECTORIES)
        val honoredArgsSet = ArraySet<String>()
        val honoredArgs = Consumer<String> { t ->
            honoredArgsSet.add(t)
        }
        if (!lightweight) {
            resolveQueryArgs(service, chain, query, honoredArgs)
            recoverAbusiveQueryArgs(service, chain, uri, query, callingPkg)
        }

        /** FILTER PUSHDOWN */
        // 关键顺序：过滤条件必须在 getQueryBuilder / 分页之前合进 Bundle，
        // 这样 MediaProvider 的 LIMIT/OFFSET 作用在「已过滤」的结果集上，
        // 而不是像旧的 FilteredCursor 那样先分页再丢行（漏行、页长不足）。
        val sqlFilter = templates.getQueryFilter(scopedTemplates, table, callingPkg)
        val unfilteredQuery = if (sqlFilter == null) query else Bundle(query)
        if (sqlFilter != null) {
            val merged = QueryFilter.merge(
                query.getString(ContentResolver.QUERY_ARG_SQL_SELECTION),
                query.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS),
                sqlFilter,
            )
            query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, merged.clause)
            query.putStringArray(
                ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                merged.arguments.toTypedArray(),
            )
        }

        val dataProjection = when {
            projection == null -> null
            THUMBNAIL_TABLES.contains(table) -> projection + FileColumns.DATA
            else -> projection + arrayOf(FileColumns.DATA, FileColumns.MIME_TYPE)
        }

        // 熔断期：规则已经在 query 里，直接交回 provider 执行。这一步不需要任何反射，
        // 也不会为被限流的应用再跑采样查询。
        if (lightweight) {
            if (sqlFilter == null) return chain.proceed()
            val degradedArgs = chain.getArgs().toMutableList()
            if (degradedArgs.size < 3) return chain.proceed()
            // 只换查询参数：没有行级过滤，就不必给调用方多塞 _data 列。
            degradedArgs[2] = query
            return chain.proceed(degradedArgs.toTypedArray())
        }

        val thisObj = chain.thisObject ?: return chain.proceed().also { L.e("QueryHooker", "SKIP: thisObject is null") }
        val helper = try {
            val getDbForUri = findMethodUp(thisObj.javaClass, "getDatabaseForUri", Uri::class.java)
            if (getDbForUri != null) getDbForUri.invoke(thisObj, uri) else null
        } catch (t: Throwable) {
            L.e("QueryHooker", "getDatabaseForUri failed: $t")
            null
        }
        val qb = callGetQueryBuilder(thisObj, TYPE_QUERY, table, uri, query, honoredArgs)

        if (qb == null) {
            // 反射没拿到 QueryBuilder：查询条件已经合进 Bundle，但走不到自己执行的路径。
            // 退回原始查询等于把本次的规则过滤整份丢掉，所以这里和 qb.query 失败一样
            // 退到「不过滤的查询 + 结果集行级过滤」，代价只是分页精度。
            L.e("QueryHooker", "QueryBuilder is null (getQueryBuilder reflection failed), filtering the result set instead. uri=$uri, callingPackage=$callingPkg")
            if (sqlFilter == null) return chain.proceed()
            val fallbackArgs = chain.getArgs().toMutableList()
            if (fallbackArgs.size < 3) return chain.proceed()
            fallbackArgs[1] = dataProjection
            fallbackArgs[2] = unfilteredQuery
            val unfiltered = try {
                chain.proceed(fallbackArgs.toTypedArray()) as? Cursor
            } catch (t: Throwable) {
                L.e("QueryHooker", "row filtering fallback failed", t)
                null
            } ?: return chain.proceed()
            val filtered = FilteringCursor(unfiltered, scopedTemplates, table, callingPkg)
            return if (redirectMappings.isNotEmpty()) RedirectCursorWrapper(filtered, redirectMappings) else filtered
        }

        val c = executeQuery(service, qb, helper, table, uri, query, dataProjection, signal)
        if (c == null) {
            // 下推失败（provider 刚启动时数据库还没就绪、或 QueryBuilder 拒绝这条条件）。
            // 这个分支以前直接退回原始查询，等于让被规则拦下的行全部漏出去；
            // 现在退回「不过滤的查询 + 结果集行级过滤」，只是分页精度差一点，不会漏。
            if (sqlFilter == null) {
                L.e("QueryHooker", "qb.query failed, falling back to the unfiltered query. uri=$uri, callingPackage=$callingPkg")
                return chain.proceed()
            }
            L.e("QueryHooker", "qb.query failed, filtering the result set instead. uri=$uri, callingPackage=$callingPkg")
            val fallbackArgs = chain.getArgs().toMutableList()
            if (fallbackArgs.size < 3) return chain.proceed()
            fallbackArgs[1] = dataProjection
            fallbackArgs[2] = unfilteredQuery
            val unfiltered = try {
                chain.proceed(fallbackArgs.toTypedArray()) as? Cursor
            } catch (t: Throwable) {
                L.e("QueryHooker", "row filtering fallback failed", t)
                null
            } ?: return chain.proceed()
            val filtered = FilteringCursor(unfiltered, scopedTemplates, table, callingPkg)
            return if (redirectMappings.isNotEmpty()) RedirectCursorWrapper(filtered, redirectMappings) else filtered
        }

        // 过滤已经下推到 SQL：此时的空结果是「全被拦截」，不能 proceed（proceed 会跑未过滤的原始查询）
        if (c.count == 0 && sqlFilter == null) {
            c.close()
            return chain.proceed()
        }
        if (L.isDebug) dlog("Query returned ${c.count} items")

        try {
            if (shouldRecord) {
                recordQueryUsage(
                    service, chain, thisObj, helper, table, uri, unfilteredQuery,
                    scopedTemplates, sqlFilter != null, c, signal,
                )
            }
        } catch (t: Throwable) {
            L.e("QueryHooker", "Failed to record query usage", t)
        }

        // 反向重定向：只使用当前调用应用自己的模板（hasRedirect 已在入口按作用域算好）
        return if (redirectMappings.isNotEmpty()) RedirectCursorWrapper(c, redirectMappings) else c
    }

    /**
     * 熔断状态变化必须留痕：被熔断的应用会「悄悄」失去过滤，用户至少能在日志里看到原因。
     *
     * 只在 trip / recover 的瞬间调用（TRIPPED_NOW 是静默的），所以热路径上没有额外分配。
     * 本分支的 MediaProviderRecord 没有 trip/recover 的 sample kind，故这里只打日志、
     * 不写用量记录（与上游的差异，见移植报告）。
     */
    private fun logCircuitEvent(
        service: ManagerService, callingPackage: String, tripped: Boolean,
    ) {
        val breaker = service.queryCircuitBreaker
        if (tripped) {
            L.e(
                "QueryHooker",
                "Circuit breaker tripped for '$callingPackage' after " +
                    "${breaker.takeTripWindowCount(callingPackage)} queries in one minute; " +
                    "keeping filtering but skipping recording for ${breaker.cooldownMillis / 1000}s",
            )
        } else {
            L.e(
                "QueryHooker",
                "Circuit breaker recovered for '$callingPackage'; " +
                    "${breaker.takeSuppressed(callingPackage)} queries ran through the degraded path while tripped",
            )
        }
    }

    /**
     * 用量记录。
     *
     * 有界化（移植上游 5c59a53 的核心）：
     * - 每个「包 + 媒体集合 + 过滤状态 + 分钟窗口」只采一次明细样本（ticket.capture），
     *   其余命中只累加事件计数，不再每次都跑一遍辅助查询；
     * - 样本最多 [RecordPolicy.MAX_DETAILS] 条，路径/MIME 长度由 RecordPolicy 统一截断；
     * - 过滤下推到 SQL 之后，主游标里只剩「放行」的行，被拦截的行看不到；所以下推时
     *   用**未过滤**的查询另取一份样本（最多 MAX_DETAILS+1 行，代价有界），再用
     *   [QueryFilter.rejectsSample]（与 SQL 条件同源）反推 shouldIntercept。
     *
     * 记录永远不改变媒体操作的结果：这里任何异常都只影响诊断数据。
     */
    private fun recordQueryUsage(
        service: ManagerService,
        chain: XposedInterface.Chain,
        thisObj: Any,
        helper: Any?,
        table: Int,
        uri: Uri,
        unfilteredQuery: Bundle,
        scopedTemplates: List<Template>,
        filterApplied: Boolean,
        cursor: Cursor,
        signal: CancellationSignal?,
    ) {
        val callingPkg = chain.callingPackage
        val ticket = service.queryRecordTicket(callingPkg, table, filterApplied) ?: return
        // 只有本轮采样的第一条需要付出辅助查询的代价；其余命中只累加计数。
        val sample = if (ticket.capture) try {
            if (filterApplied) {
                querySampleRows(thisObj, helper, table, uri, unfilteredQuery, signal)
            } else {
                readRowsFromCursor(cursor, MAX_SAMPLE_ROWS)
            }
        } catch (t: Throwable) {
            L.e("QueryHooker", "Could not collect diagnostic sample", t)
            null
        } else null
        val rows = sample.orEmpty().take(RecordPolicy.MAX_DETAILS)
        service.insertRecordAsync(
            MediaProviderRecord(
                id = 0,
                timeMillis = ticket.time,
                packageName = callingPkg,
                match = table,
                operation = OP_QUERY,
                data = rows.map { it.data },
                mimeType = rows.map { it.mimeType },
                intercepted = rows.map { row ->
                    filterApplied && QueryFilter.rejectsSample(
                        scopedTemplates, table, row.data, row.mimeType, row.mediaType, callingPkg,
                    )
                },
                sampleKind = if (sample != null) RecordPolicy.SAMPLE_DETAILS else RecordPolicy.SAMPLE_NONE,
                // 下推路径按采样行数判断；直接读游标时按结果集行数判断
                detailsTruncated = if (filterApplied) {
                    sample.orEmpty().size > RecordPolicy.MAX_DETAILS
                } else {
                    cursor.count > RecordPolicy.MAX_DETAILS
                },
                filterApplied = filterApplied,
            ),
            ticket,
        )
    }

    /** 未下推过滤（例如只有重定向规则）时，直接从结果游标取记录样本，读完把游标位置还原。 */
    private fun readRowsFromCursor(cursor: Cursor, maxRows: Int): List<SampleRow> {
        val dataColumn = cursor.getColumnIndex(FileColumns.DATA)
        val mimeTypeColumn = cursor.getColumnIndex(FileColumns.MIME_TYPE)
        val mediaTypeColumn = cursor.getColumnIndex(FileColumns.MEDIA_TYPE)
        val rows = ArrayList<SampleRow>(minOf(cursor.count, maxRows))
        val startPosition = cursor.position
        try {
            cursor.moveToPosition(-1)
            while (rows.size < maxRows && cursor.moveToNext()) {
                rows += SampleRow(
                    data = if (dataColumn >= 0) cursor.getString(dataColumn).orEmpty() else "",
                    mimeType = if (mimeTypeColumn >= 0) cursor.getString(mimeTypeColumn).orEmpty() else "",
                    mediaType = if (mediaTypeColumn >= 0 && !cursor.isNull(mediaTypeColumn)) {
                        cursor.getInt(mediaTypeColumn)
                    } else {
                        null
                    },
                )
            }
        } finally {
            cursor.moveToPosition(startPosition)
        }
        return rows
    }

    /** 用未过滤的查询参数另取一份样本，供用量记录判断哪些行被拦截。 */
    private fun querySampleRows(
        thisObj: Any,
        helper: Any?,
        table: Int,
        uri: Uri,
        unfilteredQuery: Bundle,
        signal: CancellationSignal?,
    ): List<SampleRow>? {
        val requestedLimit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            unfilteredQuery.getString(ContentResolver.QUERY_ARG_SQL_LIMIT)
        } else {
            uri.getQueryParameter("limit")
        }
        // 保留调用方的偏移，只把行数压到采样上限：诊断查询不能放大调用方请求的代价
        val limit = RecordPolicy.capSqlLimit(requestedLimit, MAX_SAMPLE_ROWS) ?: return null
        val sampleQuery = Bundle(unfilteredQuery)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sampleQuery.putString(ContentResolver.QUERY_ARG_SQL_LIMIT, limit)
            sampleQuery.remove(ContentResolver.QUERY_ARG_LIMIT)
            sampleQuery.remove(ContentResolver.QUERY_ARG_OFFSET)
        }
        val qb = callGetQueryBuilder(
            thisObj, TYPE_QUERY, table, uri, sampleQuery, Consumer<String> { },
        ) ?: return null
        val projection = buildList {
            add(FileColumns.DATA)
            add(FileColumns.MIME_TYPE)
            if (QueryFilter.needsMediaTypeColumn(table)) add(FileColumns.MEDIA_TYPE)
        }.toTypedArray()
        val cursor = executeQuery(
            services.current() ?: return null,
            qb, helper, table, uri, sampleQuery, projection, signal, limit,
        ) ?: return null
        return cursor.use { readRowsFromCursor(it, MAX_SAMPLE_ROWS) }
    }

    /** 执行 QueryBuilder.query；R 走 Bundle 重载，Q 走 9 参数重载。失败返回 null。 */
    private fun executeQuery(
        service: ManagerService,
        qb: Any,
        helper: Any?,
        table: Int,
        uri: Uri,
        query: Bundle,
        projection: Array<String>?,
        signal: CancellationSignal?,
        limitOverride: String? = null,
    ): Cursor? = try {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                // 不能直接用 getDeclaredMethod 精确匹配参数类型，因为 QB 的 query 方法
                // 参数类型在不同 Android 版本上可能不同（如 DatabaseHelper/SQLiteDatabase）。
                // 用 findMethodsUp 按名查找 + 参数个数匹配，还原 XposedHelpers.callMethod 行为
                val qbQuery = findMethodsUp(qb.javaClass, "query").firstOrNull { m ->
                    m.parameterCount == 4
                }
                if (qbQuery == null) {
                    L.e("QueryHooker", "qb.query(4 params) not found on ${qb.javaClass.name}")
                    null
                } else {
                    qbQuery.isAccessible = true
                    invokers.invokeOrigin(qbQuery, qb, helper, projection, query, signal) as Cursor
                }
            }

            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                val selection = query.getString(ContentResolver.QUERY_ARG_SQL_SELECTION)
                val selectionArgs =
                    query.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)
                val sortOrder =
                    query.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER) ?: let {
                        if (query.containsKey(ContentResolver.QUERY_ARG_SORT_COLUMNS)) {
                            val createSqlSortClause = findMethodsUp(ContentResolver::class.java, "createSqlSortClause").firstOrNull { m ->
                                m.parameterCount == 1
                            }
                            if (createSqlSortClause != null) {
                                createSqlSortClause.isAccessible = true
                                createSqlSortClause.invoke(null, query) as String?
                            } else null
                        } else {
                            null
                        }
                    }
                val groupBy = if (table == MediaTables.AUDIO_ARTISTS_ID_ALBUMS) "audio.album_id"
                else null
                val having = null
                val limit = limitOverride ?: uri.getQueryParameter("limit")

                val getWritableDb = findMethodsUp(helper?.javaClass ?: return null, "getWritableDatabase").firstOrNull()
                val db = getWritableDb?.let { it.isAccessible = true; it.invoke(helper) }

                val qbQuery = findMethodsUp(qb.javaClass, "query").firstOrNull { m ->
                    m.parameterCount == 9
                }
                if (qbQuery == null) {
                    L.e("QueryHooker", "qb.query(9 params) not found on ${qb.javaClass.name}")
                    null
                } else {
                    qbQuery.isAccessible = true
                    invokers.invokeOrigin(
                        qbQuery, qb, db, projection, selection, selectionArgs,
                        groupBy, having, sortOrder, limit, signal
                    ) as Cursor
                }
            }

            else -> null
        }
    } catch (t: Throwable) {
        L.e("QueryHooker", "qb.query threw for $uri", t)
        null
    }

    /** 把调用方提供的 query Bundle 规范化成 MediaProvider 期望的形式（R+）。 */
    private fun resolveQueryArgs(
        service: ManagerService,
        chain: XposedInterface.Chain,
        query: Bundle,
        honoredArgs: Consumer<String>,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val databaseUtilsClass = MediaProviderHooker.findClassCached(
                "com.android.providers.media.util.DatabaseUtils", service.classLoader
            )
            val resolveQueryArgs = findMethodUp(
                databaseUtilsClass, "resolveQueryArgs",
                Bundle::class.java, Consumer::class.java, Function::class.java,
            ) ?: return
            val thisObj = chain.thisObject ?: return
            resolveQueryArgs.invoke(null, query, honoredArgs,
                Function<String, String> { t ->
                    val ensureCustomCollator = findMethodUp(thisObj.javaClass, "ensureCustomCollator", String::class.java)
                        ?: return@Function t
                    ensureCustomCollator.invoke(thisObj, t) as String
                }
            )
        } catch (t: Throwable) {
        }
    }

    /**
     * 调用方的 targetSdkVersion：应用安装期间不会变，按包缓存一次即可。
     * 没有缓存时，每次被拦截的查询都要付一次反射调用。
     */
    private fun callingTargetSdkVersion(chain: XposedInterface.Chain, callingPkg: String): Int? {
        val thisObj = chain.thisObject ?: return null
        if (callingPkg.isNotEmpty()) targetSdkCache[callingPkg]?.let { return it }
        val getTargetSdk = findMethodUp(thisObj.javaClass, "getCallingPackageTargetSdkVersion")
            ?: return null
        val version = try {
            getTargetSdk.invoke(thisObj) as Int
        } catch (t: Throwable) {
            L.e("QueryHooker", "getCallingPackageTargetSdkVersion failed", t)
            return null
        }
        if (callingPkg.isNotEmpty()) {
            if (targetSdkCache.size >= TARGET_SDK_CACHE_LIMIT) targetSdkCache.clear()
            targetSdkCache[callingPkg] = version
        }
        return version
    }

    /** 老 targetSdk 应用可能提交「滥用型」sortOrder/limit/selection，按系统规则回收。 */
    private fun recoverAbusiveQueryArgs(
        service: ManagerService,
        chain: XposedInterface.Chain, uri: Uri, query: Bundle, callingPkg: String,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val targetSdkVersion = callingTargetSdkVersion(chain, callingPkg) ?: return
            val databaseUtilsClass = MediaProviderHooker.findClassCached(
                "com.android.providers.media.util.DatabaseUtils", service.classLoader
            )
            if (targetSdkVersion < Build.VERSION_CODES.R) {
                findMethodUp(databaseUtilsClass, "recoverAbusiveSortOrder", Bundle::class.java)
                    ?.invoke(null, query)

                findMethodUp(databaseUtilsClass, "recoverAbusiveLimit", Uri::class.java, Bundle::class.java)
                    ?.invoke(null, uri, query)
            }
            if (targetSdkVersion < Build.VERSION_CODES.Q) {
                findMethodUp(databaseUtilsClass, "recoverAbusiveSelection", Bundle::class.java)
                    ?.invoke(null, query)
            }
        } catch (t: Throwable) {
            dlog("Error in targetSdkVersion processing: $t")
        }
    }

    private fun isClientQuery(callingPackage: String, uri: Uri): Boolean {
        val pkgMatch = callingPackage == BuildConfig.APPLICATION_ID
        val uriMatch = uri == MediaStore.Images.Media.INTERNAL_CONTENT_URI

        if (!pkgMatch || !uriMatch) {
            return false
        }
        return true
    }

    /**
     * This function handles queries from the client. It takes effect when calling package is
     * [BuildConfig.APPLICATION_ID] and query Uri is [MediaStore.Images.Media.INTERNAL_CONTENT_URI].
     */
    private fun handleClientQuery(
        service: ManagerService, table: Array<String>?, queryArgs: Bundle,
    ): Cursor {
        if (table == null || queryArgs.isEmpty) {
            return MatrixCursor(arrayOf("binder")).apply {
                extras = bundleOf("me.gm.cleaner.plugin.cursor.extra.BINDER" to service)
            }
        }
        val start = queryArgs.getString(ContentResolver.QUERY_ARG_SQL_SELECTION)!!.toLong()
        val end = queryArgs.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER)!!.toLong()
        val packageNames = queryArgs.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)
        val operations = table.map { it.toInt() }.toIntArray()
        // 三个操作类型都被隐藏时不要生成 "IN ()" 这种非法 SQL
        if (operations.isEmpty()) return MatrixCursor(arrayOf("id"))
        // 记录写者还没就绪时不要在这里打开/迁移数据库（会占用 MediaProvider 的 Binder 线程）
        return service.loadRecords(start, end, operations)
    }

    private data class SampleRow(
        val data: String,
        val mimeType: String,
        val mediaType: Int?,
    )

    companion object {
        private const val INCLUDED_DEFAULT_DIRECTORIES = "android:included-default-directories"
        private const val TYPE_QUERY = 0

        /** 采样多取一行，用来判断「还有更多行被截断」。 */
        private const val MAX_SAMPLE_ROWS = RecordPolicy.MAX_DETAILS + 1

        /** targetSdk 缓存上限（键是包名） */
        private const val TARGET_SDK_CACHE_LIMIT = 256

        /** 按包缓存的调用方 targetSdkVersion：应用安装期间不会变 */
        private val targetSdkCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

        /** 缩略图表集合：写成常量，避免每次查询都新建一个 Set */
        private val THUMBNAIL_TABLES = setOf(
            MediaTables.IMAGES_THUMBNAILS, MediaTables.VIDEO_THUMBNAILS,
        )
    }

}
