package me.gm.cleaner.plugin.ui.navigation

import kotlinx.serialization.Serializable

sealed interface AppRoute {
    @Serializable
    data object AppList : AppRoute

    @Serializable
    data object UsageRecord : AppRoute

    @Serializable
    data object Settings : AppRoute

    @Serializable
    data object About : AppRoute

    @Serializable
    data class AppDetail(
        val packageName: String,
        val label: String? = null,
    ) : AppRoute

    @Serializable
    data class CreateTemplate(
        /** 正在编辑的模板名；为空表示新建。用于区分「改名」和「新建」以及未保存提示。 */
        val originalTemplateName: String? = null,
        /** 正在编辑的那一段所属用户；同名的另一用户段不是同一条模板，编辑不能改到它 */
        val originalUserId: Int? = null,
        val templateName: String? = null,
        val hookOperation: List<String>? = null,
        val packageNames: List<String>? = null,
        val permittedMediaTypes: List<String>? = null,
        val filterPaths: List<String>? = null,
        val redirectRules: String? = null,
        val readOnlyPaths: List<String>? = null,
        val allowPaths: List<String>? = null,
        val enableSandbox: Boolean = false,
    ) : AppRoute

    @Serializable
    data object Templates : AppRoute

    @Serializable
    data object RemoteConfig : AppRoute
}

val topLevelDestinations = setOf(
    AppRoute.AppList,
    AppRoute.UsageRecord,
    AppRoute.Settings,
    AppRoute.About,
)
