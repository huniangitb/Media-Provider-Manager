package me.gm.cleaner.plugin.xposed.hooker

import me.gm.cleaner.plugin.model.Template
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QueryFilter 的单测：把模板语义编译成 SQL 条件，必须与 Templates.applyTemplates 一致。
 *
 * 规则路径会按存储根补全（单测里 Environment 返回 null，退回 /storage/emulated/0）。
 */
class QueryFilterTest {

    @Test
    fun sandboxWithoutAllowPathsRejectsEverything() {
        val filter = QueryFilter.build(listOf(template(enableSandbox = true)), MediaTables.FILES)!!

        assertEquals("0", filter.clause)
        assertTrue(filter.arguments.isEmpty())
        assertFalse(filter.filtersMediaTypes)
    }

    @Test
    fun sandboxOnlyKeepsTheAllowPaths() {
        val filter = QueryFilter.build(
            listOf(template(enableSandbox = true, allowPaths = listOf("/storage/emulated/0/Public"))),
            MediaTables.FILES,
        )!!

        assertEquals(
            listOf("/storage/emulated/0/Public", "/storage/emulated/0/Public/%"),
            filter.arguments,
        )
        assertTrue(filter.clause.contains("_data IS NOT NULL"))
        assertTrue(filter.clause.contains("LOWER(_data) = LOWER(?)"))
        assertFalse(filter.filtersMediaTypes)
    }

    @Test
    fun allowPathsWinOverEveryRejectionRule() {
        val filter = QueryFilter.build(
            listOf(
                template(
                    permittedMediaTypes = listOf(1),
                    filterPath = listOf("/storage/emulated/0/Private"),
                    allowPaths = listOf("/storage/emulated/0/Public"),
                ),
            ),
            MediaTables.FILES,
        )!!

        // 放行条件在前（参数顺序必须与子句顺序一致）
        assertTrue(filter.clause.startsWith("((_data IS NOT NULL"))
        assertTrue(filter.clause.contains(") OR ("))
        assertTrue(filter.clause.contains("media_type IN (?)"))
        assertTrue(filter.clause.contains("NOT LIKE"))
        assertEquals(
            listOf(
                "/storage/emulated/0/Public",
                "/storage/emulated/0/Public/%",
                "1",
                "/storage/emulated/0/Private",
                "/storage/emulated/0/Private/%",
            ),
            filter.arguments,
        )
    }

    @Test
    fun pathRulesMatchOnlyTheDirectoryAndItsChildren() {
        val filter = QueryFilter.build(
            listOf(template(filterPath = listOf("/storage/emulated/0/Pictures/Private/"))),
            MediaTables.IMAGES_MEDIA,
        )!!

        assertTrue(filter.clause.contains("LOWER(_data) != LOWER(?)"))
        assertTrue(filter.clause.contains("LOWER(_data) NOT LIKE LOWER(?)"))
        assertEquals(
            listOf(
                "/storage/emulated/0/Pictures/Private",
                "/storage/emulated/0/Pictures/Private/%",
            ),
            filter.arguments,
        )
    }

    @Test
    fun pathRulesEscapeSqlLikeWildcards() {
        val filter = QueryFilter.build(
            listOf(template(filterPath = listOf("/storage/emulated/0/Pictures/100%_Private"))),
            MediaTables.FILES,
        )!!

        assertEquals(
            "/storage/emulated/0/Pictures/100\\%\\_Private/%",
            filter.arguments.last(),
        )
    }

    @Test
    fun relativeRulePathsResolveAgainstTheStorageRoot() {
        val filter = QueryFilter.build(
            listOf(template(filterPath = listOf("/DCIM/Private", "?/Pictures/Private"))),
            MediaTables.FILES,
        )!!

        assertEquals(
            listOf(
                "/storage/emulated/0/DCIM/Private",
                "/storage/emulated/0/DCIM/Private/%",
                "/storage/emulated/0/Pictures/Private",
                "/storage/emulated/0/Pictures/Private/%",
            ),
            filter.arguments,
        )
    }

    @Test
    fun permittedTypesUseTheMediaTypeColumn() {
        val filter = QueryFilter.build(
            listOf(template(permittedMediaTypes = listOf(3, 1))),
            MediaTables.FILES,
        )!!

        assertEquals("(media_type IN (?, ?))", filter.clause)
        assertEquals(listOf("1", "3"), filter.arguments)
        assertTrue(filter.filtersMediaTypes)
    }

    @Test
    fun allPermittedTypesAddNoRestriction() {
        val filter = QueryFilter.build(
            listOf(
                template(
                    permittedMediaTypes = (0..6).toList(),
                    filterPath = listOf("/storage/emulated/0/Pictures/Private"),
                ),
            ),
            MediaTables.FILES,
        )!!

        assertFalse(filter.clause.contains("media_type"))
        assertEquals(2, filter.arguments.size)
        assertTrue(filter.filtersMediaTypes)
    }

    @Test
    fun collectionTablesUseTheirFixedMediaType() {
        assertNull(
            QueryFilter.build(
                listOf(template(permittedMediaTypes = listOf(1))),
                MediaTables.IMAGES_MEDIA,
            ),
        )
        assertEquals(
            "0",
            QueryFilter.build(
                listOf(template(permittedMediaTypes = listOf(3))),
                MediaTables.IMAGES_MEDIA,
            )!!.clause,
        )
    }

    @Test
    fun unsupportedMediaTypeChecksKeepPathFilteringWithoutInvalidSql() {
        val partialFilter = QueryFilter.build(
            listOf(
                template(
                    permittedMediaTypes = listOf(1),
                    filterPath = listOf("/storage/emulated/0/Download/Private"),
                ),
            ),
            MediaTables.DOWNLOADS,
        )!!
        assertFalse(partialFilter.clause.contains("media_type"))
        assertFalse(partialFilter.filtersMediaTypes)

        val pathOnly = QueryFilter.build(
            listOf(
                template(
                    permittedMediaTypes = (0..6).toList(),
                    filterPath = listOf("/storage/emulated/0/Download/Private"),
                ),
            ),
            MediaTables.DOWNLOADS,
        )!!
        assertFalse(pathOnly.clause.contains("media_type"))
        assertTrue(pathOnly.filtersMediaTypes)

        assertNull(
            QueryFilter.build(
                listOf(template(permittedMediaTypes = listOf(1))),
                MediaTables.DOWNLOADS,
            ),
        )
    }

    @Test
    fun aggregateTablesOnlyEnforceSandbox() {
        // 没有 _data / media_type 可用的元数据表：不能拼出会抛异常的 SQL
        assertNull(
            QueryFilter.build(
                listOf(template(filterPath = listOf("/storage/emulated/0/Private"))),
                MediaTables.AUDIO_ARTISTS,
            ),
        )
        assertEquals(
            "0",
            QueryFilter.build(
                listOf(template(enableSandbox = true)),
                MediaTables.AUDIO_ARTISTS,
            )!!.clause,
        )
    }

    @Test
    fun globalSandboxIsOverriddenByAnExplicitTemplate() {
        val globalSandbox = template(enableSandbox = true, applyToApp = listOf("*"))
        val explicit = template(permittedMediaTypes = listOf(1))

        val filter = QueryFilter.build(listOf(globalSandbox, explicit), MediaTables.FILES)!!

        assertEquals("(media_type IN (?))", filter.clause)
        assertEquals(listOf("1"), filter.arguments)
    }

    @Test
    fun everyTemplatesRestrictionMustPass() {
        // 与上游的「并集」不同：我们的 applyTemplates 是「任一模板拒绝即拦截」，
        // 所以多个模板的 permittedMediaTypes 是 AND（交集）关系，这里刻意保持与之一致。
        val filter = QueryFilter.build(
            listOf(
                template(permittedMediaTypes = listOf(1)),
                template(permittedMediaTypes = listOf(3)),
            ),
            MediaTables.FILES,
        )!!

        assertEquals("((media_type IN (?)) AND (media_type IN (?)))", filter.clause)
        assertEquals(listOf("1", "3"), filter.arguments)
    }

    @Test
    fun templatesWithoutRejectingRulesProduceNoFilter() {
        assertNull(
            QueryFilter.build(
                listOf(template(allowPaths = listOf("/storage/emulated/0/Public"))),
                MediaTables.FILES,
            ),
        )
        assertNull(QueryFilter.build(listOf(template()), MediaTables.FILES))
        assertNull(QueryFilter.build(emptyList(), MediaTables.FILES))
    }

    @Test
    fun needsMediaTypeColumnFollowsTheTableCapabilities() {
        assertTrue(QueryFilter.needsMediaTypeColumn(MediaTables.FILES))
        assertFalse(QueryFilter.needsMediaTypeColumn(MediaTables.IMAGES_MEDIA))
        assertFalse(QueryFilter.needsMediaTypeColumn(MediaTables.DOWNLOADS))
    }

    @Test
    fun mergesWithCallerSelectionWithoutChangingArgumentOrder() {
        val merged = QueryFilter.merge(
            "owner_package_name = ?",
            arrayOf("com.example.owner"),
            SqlSelection("_data != ?", listOf("/private/file.jpg")),
        )

        assertEquals("(owner_package_name = ?) AND (_data != ?)", merged.clause)
        assertEquals(
            listOf("com.example.owner", "/private/file.jpg"),
            merged.arguments,
        )
    }

    @Test
    fun sandboxKeepsRedirectTargetsAndStillHidesTheirSources() {
        val redirect = template(
            enableSandbox = true,
            redirectRules = listOf(Template.RedirectRule("Pictures", "Pictures/@AI/app")),
        )
        val filter = QueryFilter.build(listOf(redirect), MediaTables.FILES)!!

        // 落点下的行照常放行（展示层再反向改写成 source）
        assertEquals(
            listOf("/storage/emulated/0/Pictures/@AI/app", "/storage/emulated/0/Pictures/@AI/app/%"),
            filter.arguments,
        )
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(redirect), MediaTables.FILES,
                "/storage/emulated/0/Pictures/@AI/app/a.jpg", "image/jpeg", 1,
            ),
        )
        // 源路径本身不因此变成沙盒里的可访问目录
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(redirect), MediaTables.FILES,
                "/storage/emulated/0/Pictures/Screenshots/a.jpg", "image/jpeg", 1,
            ),
        )
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(redirect), MediaTables.FILES,
                "/storage/emulated/0/Movies/a.mp4", "video/mp4", 3,
            ),
        )
    }

    @Test
    fun rejectsSampleMirrorsThePushedDownFilter() {
        val sandbox = template(enableSandbox = true)
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(sandbox), MediaTables.FILES, "/storage/emulated/0/a.jpg", "image/jpeg", 1,
            ),
        )

        val sandboxWithAllow = template(
            enableSandbox = true,
            allowPaths = listOf("/storage/emulated/0/Public"),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(sandboxWithAllow), MediaTables.FILES,
                "/storage/emulated/0/Public/a.jpg", "image/jpeg", 1,
            ),
        )
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(sandboxWithAllow), MediaTables.FILES,
                "/storage/emulated/0/Private/a.jpg", "image/jpeg", 1,
            ),
        )

        val imagesOnly = template(permittedMediaTypes = listOf(1))
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(imagesOnly), MediaTables.FILES, "/storage/emulated/0/a.mp4", "video/mp4", 3,
            ),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(imagesOnly), MediaTables.FILES, "/storage/emulated/0/a.jpg", "image/jpeg", 1,
            ),
        )

        // 固定媒体类型的表：模板不允许该类型 → 全拒
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(template(permittedMediaTypes = listOf(2))), MediaTables.IMAGES_MEDIA,
                "/storage/emulated/0/a.jpg", "image/jpeg", 1,
            ),
        )
        // DOWNLOADS 的媒体类型没法用 SQL 表达，样本也不按类型判定
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(template(permittedMediaTypes = listOf(1))), MediaTables.DOWNLOADS,
                "/storage/emulated/0/a.mp4", "video/mp4", 3,
            ),
        )
    }

    @Test
    fun rejectsSampleHonoursAllowPathsBeforePathRules() {
        val rule = template(
            filterPath = listOf("/storage/emulated/0/Private"),
            allowPaths = listOf("/storage/emulated/0/Private/Public"),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(rule), MediaTables.FILES,
                "/storage/emulated/0/Private/Public/a.jpg", "image/jpeg", 1,
            ),
        )
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(rule), MediaTables.FILES,
                "/storage/emulated/0/Private/a.jpg", "image/jpeg", 1,
            ),
        )
    }

    @Test
    fun rejectsSampleUsesDirectoryBoundariesAndAsciiCaseFolding() {
        val rule = template(filterPath = listOf("/storage/emulated/0/Private"))
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(rule), MediaTables.FILES,
                "/storage/emulated/0/private/a.jpg", "image/jpeg", 1,
            ),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(rule), MediaTables.FILES,
                "/storage/emulated/0/Private2/a.jpg", "image/jpeg", 1,
            ),
        )
        // SQLite 的 LOWER 只折叠 ASCII，样本必须与 SQL 一致
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(template(filterPath = listOf("/storage/emulated/0/Ä"))), MediaTables.FILES,
                "/storage/emulated/0/ä/a.jpg", "image/jpeg", 1,
            ),
        )
    }

    @Test
    fun sandboxIsOverriddenOnlyByExplicitTemplates() {
        assertTrue(
            QueryFilter.isSandboxEffective(
                listOf(template(enableSandbox = true, applyToApp = listOf("*"))),
            ),
        )
        assertFalse(
            QueryFilter.isSandboxEffective(
                listOf(
                    template(enableSandbox = true, applyToApp = listOf("*")),
                    template(permittedMediaTypes = listOf(1)),
                ),
            ),
        )
    }

    // ------------------------------------------------ 规则裁决：作用域优先

    @Test
    fun appSpecificFilterPathOutranksGlobalAllowPaths() {
        val appRule = template(filterPath = listOf("/storage/emulated/0/Pictures"))
        val globalRule = template(
            allowPaths = listOf("/storage/emulated/0/Pictures"),
            applyToApp = listOf("*"),
        )
        val filter = QueryFilter.build(listOf(appRule, globalRule), MediaTables.FILES)!!

        // 只剩应用层的 filterPath：不能出现全局 allowPaths 的放行条件
        assertFalse(filter.clause.contains("LOWER(_data) = LOWER(?)"))
        assertTrue(filter.clause.contains("LOWER(_data) NOT LIKE LOWER(?)"))
        assertEquals(
            listOf("/storage/emulated/0/Pictures", "/storage/emulated/0/Pictures/%"),
            filter.arguments,
        )
        // 样本判定必须与 SQL 同源
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(appRule, globalRule), MediaTables.FILES,
                "/storage/emulated/0/Pictures/a.jpg", "image/jpeg", 1,
            ),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(appRule, globalRule), MediaTables.FILES,
                "/storage/emulated/0/DCIM/a.jpg", "image/jpeg", 1,
            ),
        )
    }

    @Test
    fun appSpecificAllowPathsOutrankGlobalFilterPath() {
        val appRule = template(allowPaths = listOf("/storage/emulated/0/Pictures"))
        val globalRule = template(
            filterPath = listOf("/storage/emulated/0/Pictures", "/storage/emulated/0/Movies"),
            applyToApp = listOf("*"),
        )
        val filter = QueryFilter.build(listOf(appRule, globalRule), MediaTables.FILES)!!

        // 应用层的放行条件在前，全局层的「不拒绝」条件同时成立
        assertTrue(filter.clause.startsWith("((_data IS NOT NULL"))
        assertTrue(filter.clause.contains(") OR ("))
        assertEquals(
            listOf(
                "/storage/emulated/0/Pictures",
                "/storage/emulated/0/Pictures/%",
                "/storage/emulated/0/Pictures",
                "/storage/emulated/0/Pictures/%",
                "/storage/emulated/0/Movies",
                "/storage/emulated/0/Movies/%",
            ),
            filter.arguments,
        )
        assertFalse(
            QueryFilter.rejectsSample(
                listOf(appRule, globalRule), MediaTables.FILES,
                "/storage/emulated/0/Pictures/a.jpg", "image/jpeg", 1,
            ),
        )
        assertTrue(
            QueryFilter.rejectsSample(
                listOf(appRule, globalRule), MediaTables.FILES,
                "/storage/emulated/0/Movies/a.mp4", "video/mp4", 3,
            ),
        )
    }

    @Test
    fun rejectsSampleFollowsThePushedDownPathRules() {
        val templates = listOf(template(filterPath = listOf("/Pictures")))
        val table = MediaTables.IMAGES_MEDIA

        assertTrue(QueryFilter.rejectsSample(templates, table, "/storage/emulated/0/Pictures/a.jpg", "image/jpeg", 1))
        assertTrue(QueryFilter.rejectsSample(templates, table, "/storage/emulated/0/Pictures/sub/b.png", "image/png", 1))
        assertFalse(QueryFilter.rejectsSample(templates, table, "/storage/emulated/0/DCIM/a.jpg", "image/jpeg", 1))
        // 目录边界：同前缀的兄弟目录不算命中
        assertFalse(QueryFilter.rejectsSample(templates, table, "/storage/emulated/0/Pictures2/a.jpg", "image/jpeg", 1))
        // 行没有路径时无法判定，按不拦截处理
        assertFalse(QueryFilter.rejectsSample(templates, table, null, "image/jpeg", 1))
    }

    @Test
    fun rejectsSampleKeepsAllowedPathsAndRejectsSandboxRows() {
        val allowed = listOf(
            template(enableSandbox = true, allowPaths = listOf("/storage/emulated/0/Pictures")),
        )
        val table = MediaTables.IMAGES_MEDIA

        assertFalse(QueryFilter.rejectsSample(allowed, table, "/storage/emulated/0/Pictures/a.jpg", "image/jpeg", 1))
        assertTrue(QueryFilter.rejectsSample(allowed, table, "/storage/emulated/0/DCIM/a.jpg", "image/jpeg", 1))
    }

    @Test
    fun severalAllowPathsInALowerScopeDoNotLeakPastAppHide() {
        // 应用段 HIDE 三个目录，全局段沙盒只留三条 ALLOW：低层的 OR 链必须整体作为一个条件
        // 与上层 AND 结合，否则 SQL 的 AND 优先级会让后两条 ALLOW 直接绕开应用段的 HIDE
        val appRule = template(
            filterPath = listOf("/Pictures", "/Download", "/DCIM"),
            applyToApp = listOf("com.example.app"),
        ).copy(source = Template.SOURCE_REMOTE)
        val globalRule = template(
            enableSandbox = true,
            allowPaths = listOf("/Pictures", "/Download", "/DCIM"),
            applyToApp = listOf("*"),
        ).copy(source = Template.SOURCE_REMOTE)

        val filter = QueryFilter.build(listOf(appRule, globalRule), MediaTables.FILES)!!

        assertFalse(hasTopLevelOr(filter.clause))
        // 三条 HIDE 与三条 ALLOW 各两个参数
        assertEquals(12, filter.arguments.size)
    }

    @Test
    fun severalAllowPathsStayOneGroupedCondition() {
        val filter = QueryFilter.build(
            listOf(
                template(
                    enableSandbox = true,
                    allowPaths = listOf("/Pictures", "/Download", "/DCIM"),
                ),
            ),
            MediaTables.FILES,
        )!!

        assertFalse(hasTopLevelOr(filter.clause))
        assertEquals(6, filter.arguments.size)
    }

    @Test
    fun wildcardHideRuleCompilesToGlobAndRejectsWholePathMatches() {
        val templates = listOf(template(filterPath = listOf("/DCIM/*")))
        val filter = QueryFilter.build(templates, MediaTables.FILES)!!

        assertTrue(filter.clause.contains("GLOB LOWER(?)"))
        assertEquals(listOf("/storage/emulated/0/DCIM/*"), filter.arguments)
        assertTrue(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/DCIM/a.jpg", "image/jpeg", 1,
            ),
        )
        // 模式按整条路径整体匹配，* 可以跨越分隔符
        assertTrue(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/DCIM/sub/a.jpg", "image/jpeg", 1,
            ),
        )
        // 同前缀的兄弟目录不构成整条路径匹配
        assertFalse(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/DCIM2/a.jpg", "image/jpeg", 1,
            ),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/DCIM", "image/jpeg", 1,
            ),
        )
    }

    @Test
    fun wildcardRulesKeepSingleCharacterAndCharacterClassSemantics() {
        val templates = listOf(template(filterPath = listOf("?/DCIM/IMG_??.jpg", "?/Music/[abc]*")))
        val filter = QueryFilter.build(templates, MediaTables.FILES)!!

        assertEquals(
            listOf("/storage/emulated/0/DCIM/IMG_??.jpg", "/storage/emulated/0/Music/[abc]*"),
            filter.arguments,
        )
        assertTrue(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/DCIM/IMG_01.jpg", "image/jpeg", 1,
            ),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/DCIM/IMG_001.jpg", "image/jpeg", 1,
            ),
        )
        assertTrue(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/Music/b-track.mp3", "audio/mpeg", 2,
            ),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/Music/d-track.mp3", "audio/mpeg", 2,
            ),
        )
    }

    @Test
    fun negatedCharacterClassesCompileToGlobNegation() {
        val filter = QueryFilter.build(
            listOf(template(filterPath = listOf("/Music/[!a]*"))),
            MediaTables.FILES,
        )!!

        assertEquals(listOf("/storage/emulated/0/Music/[^a]*"), filter.arguments)
    }

    @Test
    fun wildcardAllowPathsLetMatchingRowsThrough() {
        val templates = listOf(
            template(enableSandbox = true, allowPaths = listOf("/Pictures/*.jpg")),
        )

        assertFalse(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/Pictures/a.jpg", "image/jpeg", 1,
            ),
        )
        assertTrue(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES, "/storage/emulated/0/Pictures/a.png", "image/png", 1,
            ),
        )
    }

    @Test
    fun packageVariableExpandsWithTheCallingPackage() {
        val rule = "?/Android/data/\$package/*"
        val templates = listOf(template(filterPath = listOf(rule)))

        // 包名未知时这条规则没有取值来源：与 RuleSnapshot 一样按「不支持」整条丢弃
        assertNull(QueryFilter.build(templates, MediaTables.FILES))
        assertFalse(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES,
                "/storage/emulated/0/Android/data/com.example.app/files/a.jpg", "image/jpeg", 1,
            ),
        )

        val filter = QueryFilter.build(templates, MediaTables.FILES, "com.example.app")!!
        assertEquals(listOf("/storage/emulated/0/Android/data/com.example.app/*"), filter.arguments)
        assertTrue(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES,
                "/storage/emulated/0/Android/data/com.example.app/files/a.jpg", "image/jpeg", 1,
                "com.example.app",
            ),
        )
        assertFalse(
            QueryFilter.rejectsSample(
                templates, MediaTables.FILES,
                "/storage/emulated/0/Android/data/other.app/files/a.jpg", "image/jpeg", 1,
                "com.example.app",
            ),
        )

        // 同层里不带变量的规则照常生效，不会被「不支持」的那条拖累
        val mixed = listOf(template(filterPath = listOf("/Private", rule)))
        assertEquals(
            listOf("/storage/emulated/0/Private", "/storage/emulated/0/Private/%"),
            QueryFilter.build(mixed, MediaTables.FILES)!!.arguments,
        )
    }
    // ------------------------------------------------ 表能力驱动的投影与逐行判定

    @Test
    fun projectionExtrasFollowTheTableCapabilities() {
        // 只有真有的列才补：补错列会让 provider 抛 "no such column"
        assertEquals(
            listOf("_data", "mime_type", "media_type"),
            QueryFilter.projectionExtras(MediaTables.FILES),
        )
        assertEquals(
            listOf("_data", "mime_type"),
            QueryFilter.projectionExtras(MediaTables.IMAGES_MEDIA),
        )
        assertEquals(
            listOf("_data", "mime_type"),
            QueryFilter.projectionExtras(MediaTables.DOWNLOADS),
        )
        assertEquals(
            listOf("_data"),
            QueryFilter.projectionExtras(MediaTables.IMAGES_THUMBNAILS),
        )
        assertEquals(
            listOf("_data"),
            QueryFilter.projectionExtras(MediaTables.AUDIO_PLAYLISTS),
        )
        // 元数据表一列都没有：Android 16 的 music artist 表加 _data 直接抛异常
        assertEquals(emptyList<String>(), QueryFilter.projectionExtras(MediaTables.AUDIO_ARTISTS))
        assertEquals(emptyList<String>(), QueryFilter.projectionExtras(MediaTables.AUDIO_GENRES))
    }

    @Test
    fun rowFilterIsCompiledOnceAndReusedForEveryRow() {
        val templates = listOf(template(filterPath = listOf("/storage/emulated/0/Private")))
        val filter = QueryFilter.rowFilter(templates, MediaTables.FILES)

        assertFalse(filter.rejectsNothing)
        // 同一份编译结果上反复判定：结果必须稳定，且与一次性 rejectsSample 等价
        repeat(5) { index ->
            val hidden = "/storage/emulated/0/Private/$index.jpg"
            assertTrue(filter.rejects(hidden, "image/jpeg", 1))
            assertTrue(
                QueryFilter.rejectsSample(templates, MediaTables.FILES, hidden, "image/jpeg", 1),
            )
            assertFalse(filter.rejects("/storage/emulated/0/DCIM/$index.jpg", "image/jpeg", 1))
        }
    }

    @Test
    fun rejectsNothingMarksFiltersThatCannotRejectAnyRow() {
        // 没有拒绝规则：逐行判定可以整段跳过
        assertTrue(QueryFilter.rowFilter(emptyList(), MediaTables.FILES).rejectsNothing)
        assertTrue(
            QueryFilter.rowFilter(
                listOf(template(allowPaths = listOf("/storage/emulated/0/Public"))),
                MediaTables.FILES,
            ).rejectsNothing,
        )
        // 元数据表表达不了路径规则：不拒绝任何行
        assertTrue(
            QueryFilter.rowFilter(
                listOf(template(filterPath = listOf("/storage/emulated/0/Private"))),
                MediaTables.AUDIO_ARTISTS,
            ).rejectsNothing,
        )
        assertFalse(
            QueryFilter.rowFilter(listOf(template(enableSandbox = true)), MediaTables.FILES).rejectsNothing,
        )
    }

    @Test
    fun metadataTablesOnlyEnforceTheSandboxForRows() {
        val filter = QueryFilter.rowFilter(listOf(template(enableSandbox = true)), MediaTables.AUDIO_ARTISTS)

        assertFalse(filter.rejectsNothing)
        // 没有 _data 列：沙盒的全拒语义照样成立
        assertTrue(filter.rejects(null, null, null))
        assertTrue(filter.rejects("/storage/emulated/0/a.jpg", "image/jpeg", 1))
    }

    @Test
    fun nullMediaTypeIsResolvedFromTheMimeType() {
        val filter = QueryFilter.rowFilter(
            listOf(template(permittedMediaTypes = listOf(1))),
            MediaTables.FILES,
        )

        // media_type 为 NULL（旧数据 / 列缺失）时按 mime_type 推导，不能混同 MEDIA_TYPE_NONE(0)
        assertFalse(filter.rejects("/storage/emulated/0/a.jpg", "image/jpeg", null))
        assertTrue(filter.rejects("/storage/emulated/0/a.mp4", "video/mp4", null))
        // 真正的 0（确实不是媒体文件）仍按 0 判定
        assertTrue(filter.rejects("/storage/emulated/0/a.bin", null, 0))
    }

    @Test
    fun fixedMediaTypeTablesRejectAtCompileTime() {
        val filter = QueryFilter.rowFilter(
            listOf(template(permittedMediaTypes = listOf(3))),
            MediaTables.IMAGES_MEDIA,
        )

        assertFalse(filter.rejectsNothing)
        // 整张表都是 image：编译期就能定下「全拒」，不依赖行里的列
        assertTrue(filter.rejects("/storage/emulated/0/a.jpg", "image/jpeg", 1))
        assertTrue(filter.rejects(null, null, null))
    }

    /** 顶层（括号外）出现 OR 说明条件没有被整体括起来，会被 SQL 的 AND 优先级拆开 */
    private fun hasTopLevelOr(clause: String): Boolean {
        var depth = 0
        var index = 0
        while (index < clause.length) {
            when (clause[index]) {
                '(' -> depth++
                ')' -> depth--
                ' ' -> if (depth == 0 && clause.startsWith(" OR ", index)) return true
            }
            index++
        }
        return false
    }

    @Test fun globalAllowAndKeepAreGroupedInsideTheAppRestriction() {
        val templates = listOf(
            template(filterPath = listOf("Secret")),
            template(applyToApp = listOf("*"), allowPaths = listOf("Public"), filterPath = listOf("Other")),
        )
        val sql = QueryFilter.build(templates, MediaTables.FILES)!!
        assertFalse(hasTopLevelOr(sql.clause.removeSurrounding("(", ")")))
        assertTrue(QueryFilter.rowFilter(templates, MediaTables.FILES).rejects("/storage/emulated/0/Secret/a", null, 1))
    }

    @Test fun enforcementRequiresRuleColumnsAndRejectsNullTypesLikeSql() {
        val filter = QueryFilter.rowFilter(listOf(template(filterPath = listOf("Secret"),
            permittedMediaTypes = listOf(0, 1))), MediaTables.FILES)
        assertFalse(filter.canEvaluate(-1, 1))
        assertFalse(filter.canEvaluate(1, -1))
        assertTrue(filter.canEvaluate(1, 2))
        assertTrue(filter.rejectsRow(null, null))
        assertFalse(filter.rejectsRow(null, 0))
        assertFalse(filter.rejectsRow(null, 1))
    }

    private fun template(
        permittedMediaTypes: List<Int>? = null,
        filterPath: List<String>? = null,
        allowPaths: List<String>? = null,
        enableSandbox: Boolean = false,
        applyToApp: List<String> = listOf("com.example.app"),
        redirectRules: List<Template.RedirectRule>? = null,
    ) = Template(
        templateName = "test",
        hookOperation = listOf("query"),
        applyToApp = applyToApp,
        permittedMediaTypes = permittedMediaTypes,
        filterPath = filterPath,
        enableSandbox = enableSandbox,
        allowPaths = allowPaths,
        redirectRules = redirectRules,
    )
}
