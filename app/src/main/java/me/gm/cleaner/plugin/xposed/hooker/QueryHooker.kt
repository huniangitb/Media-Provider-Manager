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

import android.content.ContentResolver
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns
import androidx.core.os.bundleOf
import io.github.libxposed.api.XposedInterface
import me.gm.cleaner.plugin.BuildConfig
import me.gm.cleaner.plugin.dao.MediaProviderOperation.Companion.OP_QUERY
import me.gm.cleaner.plugin.dao.MediaProviderRecord
import me.gm.cleaner.plugin.model.PathMapping
import me.gm.cleaner.plugin.model.Template
import me.gm.cleaner.plugin.recording.RecordPolicy
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.InvokerCache
import me.gm.cleaner.plugin.xposed.ManagerService
import me.gm.cleaner.plugin.xposed.ServiceHolder
import me.gm.cleaner.plugin.xposed.util.FilteringCursor
import me.gm.cleaner.plugin.xposed.util.RedirectCursorWrapper
import java.lang.reflect.Method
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
        @Suppress("UNCHECKED_CAST")
        val projection = args.getOrNull(1) as? Array<String>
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
        // 诊断采样与用量记录。阈值按实测成本定：单个应用 380 次/秒
        // 就能把 hook 开销放大到 MediaProvider 188% CPU。
        // 过滤本身不降级：图片墙这类应用一秒几十次查询，若在熔断期放行原始查询，
        // 规则要求隐藏的目录会整段可见（HIDE 形同失效）。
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

        /** FILTER PUSHDOWN */
        // 关键顺序：过滤条件必须在 getQueryBuilder / 分页之前合进 Bundle，
        // 这样 MediaProvider 的 LIMIT/OFFSET 作用在「已过滤」的结果集上，
        // 而不是像旧的 FilteredCursor 那样先分页再丢行（漏行、页长不足）。
        val sqlFilter = templates.getQueryFilter(scopedTemplates, table, callingPkg)

        // 让系统负责投影、分页、通知和厂商扩展参数。只改传入的 Bundle 副本。
        val base = if (queryArgs.containsKey(INCLUDED_DEFAULT_DIRECTORIES)) {
            Bundle(queryArgs).apply { remove(INCLUDED_DEFAULT_DIRECTORIES) }
        } else queryArgs
        val cursor = if (sqlFilter == null) {
            if (base === queryArgs) chain.proceed() as? Cursor
            else chain.proceed(args.toTypedArray().apply { this[2] = base }) as? Cursor
        } else {
            val query = Bundle(base)
            val merged = QueryFilter.merge(
                query.getString(ContentResolver.QUERY_ARG_SQL_SELECTION),
                query.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS),
                sqlFilter,
            )
            query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, merged.clause)
            query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, merged.arguments.toTypedArray())
            try {
                chain.proceed(args.toTypedArray().apply { this[2] = query }) as? Cursor
            } catch (e: RuntimeException) {
                // 权限、取消以及其它非 SQL 错误原样上抛，不重复执行查询。
                if (!isSelectionError(e) || signal?.isCanceled == true) throw e
                if (lightweight || !canFilterRows(projection)) return null
                return filteredFallback(chain, base, projection, table, scopedTemplates, callingPkg, redirectMappings)
            }
        } ?: return null

        if (shouldRecord) {
            try {
                recordQueryUsage(service, callingPkg, chain, table, uri, base, scopedTemplates,
                    sqlFilter != null, cursor, signal)
            } catch (t: Throwable) {
                L.e("QueryHooker", "Failed to record query usage", t)
            }
        }
        return wrapRedirects(cursor, redirectMappings)
    }

    private fun wrapRedirects(cursor: Cursor, redirectMappings: List<PathMapping>): Cursor =
        if (redirectMappings.isEmpty()) cursor else RedirectCursorWrapper(cursor, redirectMappings)

    /** 仅当系统拒绝下推时补列。未验证列或无法构造过滤器时，关闭游标并结束查询。 */
    private fun filteredFallback(
        chain: XposedInterface.Chain, base: Bundle, projection: Array<String>?, table: Int,
        templates: List<Template>, callingPackage: String, redirectMappings: List<PathMapping>,
    ): Cursor? {
        val args = chain.args.toTypedArray()
        val extended = extendProjection(projection, table)
        args[1] = extended
        args[2] = Bundle(base)
        val cursor = try {
            chain.proceed(args) as? Cursor ?: return null
        } catch (e: RuntimeException) {
            if (!isSelectionError(e)) throw e
            L.e("QueryHooker", "Row filter query rejected", e)
            return null
        }
        return try {
            if (extended !== projection) require(cursor.columnCount == extended!!.size)
            val visible = if (extended === projection) cursor.columnCount else projection!!.size
            wrapRedirects(FilteringCursor(cursor, templates, table, callingPackage, visible), redirectMappings)
        } catch (e: RuntimeException) {
            cursor.close()
            L.e("QueryHooker", "Cannot enforce query filter", e)
            null
        }
    }

    /**
     * 熔断状态变化必须留痕：被熔断的应用会暂停记录，用户至少能在日志里看到原因。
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
     *   [QueryFilter.RowFilter]（与 SQL 条件同源）反推 shouldIntercept。
     *
     * 记录永远不改变媒体操作的结果：这里任何异常都只影响诊断数据。
     */
    private fun recordQueryUsage(
        service: ManagerService,
        callingPkg: String,
        chain: XposedInterface.Chain,
        table: Int,
        uri: Uri,
        unfilteredQuery: Bundle,
        scopedTemplates: List<Template>,
        filterApplied: Boolean,
        cursor: Cursor,
        signal: CancellationSignal?,
    ) {
        val ticket = service.queryRecordTicket(callingPkg, table, filterApplied) ?: return
        // 只有本轮采样的第一条需要付出辅助查询的代价；其余命中只累加计数。
        val sample = if (ticket.capture) try {
            if (filterApplied || cursor.getColumnIndex(FileColumns.DATA) < 0) {
                val sampleArgs = Bundle(unfilteredQuery)
                resolveQueryArgs(service, chain, sampleArgs, Consumer<String> { })
                recoverAbusiveQueryArgs(service, chain, uri, sampleArgs, callingPkg)
                querySampleRows(chain.thisObject, table, uri, sampleArgs, signal)
            } else {
                readRowsFromCursor(cursor, MAX_SAMPLE_ROWS)
            }
        } catch (t: Throwable) {
            L.e("QueryHooker", "Could not collect diagnostic sample", t)
            null
        } else null
        val rows = sample.orEmpty().take(RecordPolicy.MAX_DETAILS)
        // 规则只编译一次：逐行判定复用一个 [QueryFilter.RowFilter]，不再每行重编译一遍规则
        val rowFilter = if (filterApplied) {
            QueryFilter.rowFilter(scopedTemplates, table, callingPkg)
        } else {
            null
        }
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
                    rowFilter?.rejects(row.data, row.mimeType, row.mediaType) ?: false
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
        thisObj: Any?,
        table: Int,
        uri: Uri,
        unfilteredQuery: Bundle,
        signal: CancellationSignal?,
    ): List<SampleRow>? {
        // 采样要按路径/类型反推拦截：没有 _data 的表（artists / albums / genres …）取不到样本，
        // 也不该为它拼一条连 provider 都不认的投影
        val projectionExtras = QueryFilter.projectionExtras(table)
        if (FileColumns.DATA !in projectionExtras) return null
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
        thisObj ?: return null
        val helper = findMethodUp(thisObj.javaClass, "getDatabaseForUri", Uri::class.java)
            ?.invoke(thisObj, uri) ?: return null
        val qb = callGetQueryBuilder(
            thisObj, TYPE_QUERY, table, uri, sampleQuery, Consumer<String> { },
        ) ?: return null
        val cursor = executeQuery(
            qb, helper, table, uri, sampleQuery, projectionExtras.toTypedArray(), signal, limit,
        ) ?: return null
        return cursor.use { readRowsFromCursor(it, MAX_SAMPLE_ROWS) }
    }

    /** 执行 QueryBuilder.query；R 走 Bundle 重载，Q 走 9 参数重载。失败返回 null。 */
    private fun executeQuery(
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
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                queryBuilderQueryR(qb, helper, projection, query, signal)

            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q ->
                queryBuilderQueryQ(qb, helper, table, uri, query, projection, signal, limitOverride)

            else -> null
        }
    } catch (t: Throwable) {
        L.e("QueryHooker", "qb.query threw for $uri", t)
        null
    }

    /**
     * R+：`QueryBuilder.query(DatabaseHelper, String[] projection, Bundle queryArgs, CancellationSignal)`。
     *
     * 不能按精确参数类型取方法：helper 的声明类型在不同版本 / ROM 上是 DatabaseHelper 或
     * SQLiteDatabase，个别 ROM 还重载了 query。按形状（第 2 参是投影数组、第 3 参是 Bundle、
     * 第 4 参是 CancellationSignal）先挑，再退回按参数个数取；形状对不上时宁可不用（返回
     * null 走兜底），也不要把参数按错位传进去。
     */
    private fun queryBuilderQueryR(
        qb: Any,
        helper: Any?,
        projection: Array<String>?,
        query: Bundle,
        signal: CancellationSignal?,
    ): Cursor? {
        val methods = findMethodsUp(qb.javaClass, "query")
        helper ?: return null
        val qbQuery = methods.firstOrNull { DeleteHooker.matchesQuery(it, helper, true) }
            ?: run {
                L.e("QueryHooker", "qb.query(4 params) not found on ${qb.javaClass.name}")
                return null
            }
        qbQuery.isAccessible = true
        return invokers.invokeOrigin(qbQuery, qb, helper, projection, query, signal) as Cursor
    }

    /** Q：`QueryBuilder.query(SQLiteDatabase, projection, selection, args, groupBy, having, orderBy, limit, signal)`。 */
    private fun queryBuilderQueryQ(
        qb: Any,
        helper: Any?,
        table: Int,
        uri: Uri,
        query: Bundle,
        projection: Array<String>?,
        signal: CancellationSignal?,
        limitOverride: String?,
    ): Cursor? {
        val selection = query.getString(ContentResolver.QUERY_ARG_SQL_SELECTION)
        val selectionArgs = query.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)
        val sortOrder = query.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER) ?: let {
            if (query.containsKey(ContentResolver.QUERY_ARG_SORT_COLUMNS)) {
                val createSqlSortClause = findMethodsUp(ContentResolver::class.java, "createSqlSortClause")
                    .firstOrNull { m -> m.parameterCount == 1 }
                if (createSqlSortClause != null) {
                    createSqlSortClause.isAccessible = true
                    createSqlSortClause.invoke(null, query) as String?
                } else null
            } else {
                null
            }
        }
        val groupBy = if (table == MediaTables.AUDIO_ARTISTS_ID_ALBUMS) "audio.album_id" else null
        val having = null
        val limit = limitOverride ?: uri.getQueryParameter("limit")
        val db = databaseForQuery(helper) ?: return null
        val methods = findMethodsUp(qb.javaClass, "query")
        val qbQuery = methods.firstOrNull { DeleteHooker.matchesQuery(it, db, false) }
            ?: run {
                L.e("QueryHooker", "qb.query(9 params) not found on ${qb.javaClass.name}")
                return null
            }
        qbQuery.isAccessible = true
        return invokers.invokeOrigin(
            qbQuery, qb, db, projection, selection, selectionArgs,
            groupBy, having, sortOrder, limit, signal,
        ) as Cursor
    }

    /** Q 的 getDatabaseForUri 直接返回 SQLiteDatabase；个别版本返回 helper，则取它的可写库。 */
    private fun databaseForQuery(helper: Any?): Any? = when {
        helper == null -> null
        SQLiteDatabase::class.java.isInstance(helper) -> helper
        else -> findMethodsUp(helper.javaClass, "getWritableDatabase")
            .firstOrNull { it.parameterCount == 0 }
            ?.let { method ->
                method.isAccessible = true
                try {
                    method.invoke(helper)
                } catch (t: Throwable) {
                    L.e("QueryHooker", "getWritableDatabase failed", t)
                    null
                }
            }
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
            // 参数类型按版本有出入（Collator 子树、额外的 Collator 参数）：先按严格签名找，
            // 找不到再按「第 1 参是 Bundle 的 3 参重载」兜底，而不是直接用不到就放弃规范化。
            val candidates = findMethodsUp(databaseUtilsClass, "resolveQueryArgs")
            val resolveQueryArgs = candidates.firstOrNull { isResolveQueryArgsStrict(it) }
                ?: candidates.firstOrNull { isResolveQueryArgsRelaxed(it) }
                ?: return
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

        /**
         * 给调用方的投影补上过滤 / 记录 / 重定向需要的列（按表能力，见
         * [QueryFilter.projectionExtras]）。
         *
         * - 元数据表（artists / albums / genres / volumes …）没有 _data，补进去会让 provider
         *   抛 "no such column: _data"（Android 16 的 music artist 表就是这样），而兜底查询与
         *   行级过滤都会因此失败，规则过滤整份丢掉，所以这些表一律不补；
         * - 调用方自己要过这个列就沿用，不重复追加（重复列会让按列名取值的调用方读到第一个）。
         */
        internal fun extendProjection(projection: Array<String>?, table: Int): Array<String>? {
            // null 投影 = 要全部列，本来就在结果里
            if (projection == null) return null
            val extras = QueryFilter.projectionExtras(table)
            if (extras.isEmpty()) return projection
            val missing = extras.filterNot { extra ->
                projection.any { it.equals(extra, ignoreCase = true) }
            }
            return if (missing.isEmpty()) projection else projection + missing
        }

        private fun isSelectionError(error: RuntimeException): Boolean =
            error is IllegalArgumentException || error is android.database.sqlite.SQLiteException

        // 聚合、别名、DISTINCT 和通配投影不能通过追加列安全地逐行过滤。
        internal fun canFilterRows(projection: Array<String>?): Boolean = projection == null ||
            (projection.isNotEmpty() && projection.all { name ->
                name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '_' }
            })

        /** DatabaseUtils.resolveQueryArgs 的严格签名：Bundle, Consumer, Function */
        private fun isResolveQueryArgsStrict(method: Method): Boolean {
            val params = method.parameterTypes
            return params.size == 3 &&
                params[0] == Bundle::class.java &&
                params[1] == Consumer::class.java &&
                params[2] == Function::class.java
        }

        /** 同一方法的宽松形状：3 个参数且第 1 参是 Bundle（后两参按版本有出入） */
        private fun isResolveQueryArgsRelaxed(method: Method): Boolean {
            val params = method.parameterTypes
            return params.size == 3 && params[0] == Bundle::class.java
        }
    }

}
