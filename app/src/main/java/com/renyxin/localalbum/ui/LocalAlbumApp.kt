package com.renyxin.localalbum.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.FolderSpecial
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import com.renyxin.localalbum.core.model.Album
import com.renyxin.localalbum.core.model.DirectoryMediaQuery
import com.renyxin.localalbum.core.model.DirectoryMediaSort
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.ProgressManager
import com.renyxin.localalbum.core.recommendation.Recommendation
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.edition.EditionFeatures
import com.renyxin.localalbum.edition.EditionSearchContribution
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.components.AddToCustomAlbumDialog
import com.renyxin.localalbum.ui.components.GlobalProgressIndicator
import com.renyxin.localalbum.ui.components.TagManagerDialog
import com.renyxin.localalbum.ui.components.TagPickerDialog
import com.renyxin.localalbum.ui.screens.AlbumDetailScreen
import com.renyxin.localalbum.ui.screens.AlbumsTab
import com.renyxin.localalbum.ui.screens.AnalysisMaintenanceScreen
import com.renyxin.localalbum.ui.screens.AnalysisPerformanceScreen
import com.renyxin.localalbum.ui.screens.CustomAlbumDetailScreen
import com.renyxin.localalbum.ui.screens.DuplicatePhotosScreen
import com.renyxin.localalbum.ui.screens.FaceSwapScreen
import com.renyxin.localalbum.ui.screens.FailedTasksScreen
import com.renyxin.localalbum.ui.screens.GestureGuideOverlay
import com.renyxin.localalbum.ui.screens.MediaFilter
import com.renyxin.localalbum.ui.screens.MediaViewerScreen
import com.renyxin.localalbum.ui.screens.OnboardingScreen
import com.renyxin.localalbum.ui.screens.PhotosTab
import com.renyxin.localalbum.ui.screens.PluginManagerScreen
import com.renyxin.localalbum.ui.screens.RecommendationDetailScreen
import com.renyxin.localalbum.ui.screens.RecommendationTab
import com.renyxin.localalbum.ui.screens.RememberRestoreEffect
import com.renyxin.localalbum.ui.screens.SearchScreen
import com.renyxin.localalbum.ui.screens.SortMode
import com.renyxin.localalbum.ui.screens.TagDetailScreen
import com.renyxin.localalbum.ui.screens.TrashScreen
import com.renyxin.localalbum.ui.screens.ViewMode
import com.renyxin.localalbum.ui.screens.settings.BackupRestoreSettingsScreen
import com.renyxin.localalbum.ui.screens.settings.ExternalStorageSettingsScreen
import com.renyxin.localalbum.ui.screens.settings.LocalLibrarySettingsScreen
import com.renyxin.localalbum.ui.screens.settings.RemoteCacheSettingsScreen
import com.renyxin.localalbum.ui.screens.settings.SettingsTab
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.FaceSwapViewModel
import com.renyxin.localalbum.ui.vm.PluginViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel
import kotlinx.coroutines.launch

private data class NavDestination(
    val title: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

// 精简为 4 个主 Tab，对齐谷歌相册等成熟相册应用的信息架构：
// 照片（时间线+快捷入口）/ 搜索 / 相册（网格）/ 设置（含回收站与备份）
private val navDestinations = listOf(
    NavDestination("照片", Icons.Filled.PhotoLibrary, Icons.Outlined.PhotoLibrary),
    NavDestination("搜索", Icons.Filled.Search, Icons.Outlined.Search),
    NavDestination("相册", Icons.Filled.FolderSpecial, Icons.Outlined.FolderSpecial),
    NavDestination("设置", Icons.Filled.Settings, Icons.Outlined.Settings),
)

/** 主 Tab 索引等共享常量与工具已提取至 UiCommon.kt（同包直接引用）。 */

sealed interface Screen {
    data object Main : Screen
    data class AlbumDetail(val album: Album, val sourceTab: Int = 0) : Screen
    data class CustomAlbumDetail(val albumId: Long, val albumName: String) : Screen
    data class MediaViewer(
        val initialPath: String,
        val queryContext: MediaQueryContext,
        val returnTo: Screen,
        val initialSeekMs: Long? = null,
    ) : Screen
    data object Search : Screen
    data class TagSearch(val tagId: Long) : Screen
    data class TagDetail(val tagId: Long, val fallbackName: String = "") : Screen
    data class SmartTagDetail(val smartTagKey: String) : Screen
    data object Timeline : Screen
    data object Trash : Screen
    data object FailedTasks : Screen
    data object AnalysisMaintenance : Screen
    data object DuplicatePhotos : Screen
    data object Favorites : Screen
    data object Recommendations : Screen
    data object PluginManager : Screen
    data object AnalysisPerformance : Screen
    data object SettingsLocalLibrary : Screen
    data object SettingsExternalStorage : Screen
    data object SettingsRemoteCache : Screen
    data object SettingsBackupRestore : Screen
    data object FaceSwap : Screen
    data class Edition(val destinationId: String) : Screen
    data class RecommendationDetail(val recommendation: Recommendation) : Screen
}

/**
 * edition 降级规则：当前 edition 功能开关不允许的 Screen 统一降级为 [Screen.Main]。
 *
 * 规则：插件管理/模型向导/JSON 编辑器受 [EditionFeatures.showPluginManager] 约束；
 * 换脸受 [EditionFeatures.showFaceSwap] 约束；[Screen.Edition] 仅在
 * EditionUiContribution 注册了对应 destinationId 时可达；其余 Screen 原样放行。
 * 导航宿主在入栈与渲染两处都经本函数过滤，确保降级后的返回栈行为一致。
 */
internal fun resolveEditionScreen(screen: Screen, features: EditionFeatures): Screen = when (screen) {
    Screen.PluginManager -> if (features.showPluginManager) screen else Screen.Main
    Screen.FaceSwap -> if (features.showFaceSwap) screen else Screen.Main
    is Screen.Edition -> if (EditionUiContribution.acceptsDestination(screen.destinationId)) screen else Screen.Main
    else -> screen
}

/* ---- 导航状态持久化编解码（审计 F-P1-5：旋转/进程重建后恢复返回栈） ---- */

/**
 * Screen ↔ 字符串 token 的可逆编码。无法无损重建的瞬态载荷（如 [Screen.RecommendationDetail]
 * 的推荐对象）返回 null，恢复时静默丢弃该层——比整栈重置回 Main 的损失小得多。
 */
internal fun encodeScreen(screen: Screen): List<String>? = when (screen) {
    Screen.Main -> listOf("main")
    is Screen.AlbumDetail -> listOf(
        "album",
        screen.album.id,
        screen.album.name,
        screen.album.directoryPath,
        screen.album.parentPath.orEmpty(),
    )
    is Screen.CustomAlbumDetail -> listOf(
        "custom-album",
        screen.albumId.toString(),
        screen.albumName,
    )
    is Screen.MediaViewer -> buildList {
        add("viewer-v2")
        add(screen.initialPath)
        add(screen.initialSeekMs?.toString().orEmpty())
        val contextTokens = encodeQueryContext(screen.queryContext) ?: return null
        addAll(contextTokens)
        // returnTo 编码直接拼接在尾部；解码端按上下文 token 数定长消费后再递归解码。
        addAll(encodeScreen(screen.returnTo) ?: return null)
    }
    Screen.Search -> listOf("search")
    is Screen.TagSearch -> listOf("tag-detail", screen.tagId.toString(), "")
    is Screen.TagDetail -> listOf("tag-detail", screen.tagId.toString(), screen.fallbackName)
    is Screen.SmartTagDetail -> listOf("smart-tag-detail", screen.smartTagKey)
    Screen.Timeline -> listOf("timeline")
    Screen.Trash -> listOf("trash")
    Screen.FailedTasks -> listOf("failed-tasks")
    Screen.AnalysisMaintenance -> listOf("analysis-maintenance")
    Screen.DuplicatePhotos -> listOf("duplicates")
    Screen.Favorites -> listOf("favorites")
    Screen.Recommendations -> listOf("recommendations")
    Screen.PluginManager -> listOf("plugins")
    Screen.AnalysisPerformance -> listOf("analysis-performance")
    Screen.SettingsLocalLibrary -> listOf("settings-local-library")
    Screen.SettingsExternalStorage -> listOf("settings-external-storage")
    Screen.SettingsRemoteCache -> listOf("settings-remote-cache")
    Screen.SettingsBackupRestore -> listOf("settings-backup-restore")
    Screen.FaceSwap -> listOf("face-swap")
    is Screen.Edition -> listOf("edition", screen.destinationId)
    is Screen.RecommendationDetail -> null
}

internal fun decodeScreen(tokens: List<String>): Screen? {
    val tag = tokens.firstOrNull() ?: return null
    return when (tag) {
        "main" -> Screen.Main
        "album" -> {
            if (tokens.size < 5) return null
            Screen.AlbumDetail(
                // 相册树是轻量摘要节点：id/名称/路径/父路径足以重建导航层，其余字段走默认值。
                Album(
                    id = tokens[1],
                    name = tokens[2],
                    directoryPath = tokens[3],
                    parentPath = tokens[4].ifBlank { null },
                ),
            )
        }
        "custom-album" -> {
            val id = tokens.getOrNull(1)?.toLongOrNull() ?: return null
            val name = tokens.getOrNull(2) ?: return null
            Screen.CustomAlbumDetail(albumId = id, albumName = name)
        }
        "viewer" -> {
            if (tokens.size < 3) return null
            val (context, next) = decodeQueryContext(tokens, from = 2) ?: return null
            val returnTo = decodeScreen(tokens.subList(next, tokens.size)) ?: Screen.Main
            Screen.MediaViewer(initialPath = tokens[1], queryContext = context, returnTo = returnTo)
        }
        "viewer-v2" -> {
            if (tokens.size < 4) return null
            val initialSeekMs = tokens[2].takeIf { it.isNotBlank() }?.toLongOrNull()
            val (context, next) = decodeQueryContext(tokens, from = 3) ?: return null
            val returnTo = decodeScreen(tokens.subList(next, tokens.size)) ?: Screen.Main
            Screen.MediaViewer(
                initialPath = tokens[1],
                queryContext = context,
                returnTo = returnTo,
                initialSeekMs = initialSeekMs,
            )
        }
        "search" -> Screen.Search
        "tag-search" -> tokens.getOrNull(1)?.toLongOrNull()?.let { Screen.TagDetail(tagId = it) }
        "tag-detail" -> tokens.getOrNull(1)?.toLongOrNull()?.let {
            Screen.TagDetail(tagId = it, fallbackName = tokens.getOrNull(2).orEmpty())
        }
        "smart-tag-detail" -> tokens.getOrNull(1)?.takeIf(String::isNotBlank)?.let {
            Screen.SmartTagDetail(smartTagKey = it)
        }
        "timeline" -> Screen.Timeline
        "trash" -> Screen.Trash
        "failed-tasks" -> Screen.FailedTasks
        "analysis-maintenance" -> Screen.AnalysisMaintenance
        "duplicates" -> Screen.DuplicatePhotos
        "favorites" -> Screen.Favorites
        "recommendations" -> Screen.Recommendations
        "plugins" -> Screen.PluginManager
        "analysis-performance" -> Screen.AnalysisPerformance
        "settings-local-library" -> Screen.SettingsLocalLibrary
        "settings-external-storage" -> Screen.SettingsExternalStorage
        "settings-remote-cache" -> Screen.SettingsRemoteCache
        "settings-backup-restore" -> Screen.SettingsBackupRestore
        "face-swap" -> Screen.FaceSwap
        "edition" -> tokens.getOrNull(1)?.let { Screen.Edition(it) }
        else -> null
    }
}

/** 查询上下文编码；每个标签的 token 数是定长的，供 MediaViewer 尾部拼接 returnTo 时定界。 */
private fun encodeQueryContext(context: MediaQueryContext): List<String>? = when (context) {
    MediaQueryContext.Single -> listOf("ctx-single")
    MediaQueryContext.Timeline -> listOf("ctx-timeline")
    MediaQueryContext.Favorites -> listOf("ctx-favorites")
    is MediaQueryContext.Directory -> listOf(
        "ctx-dir",
        context.query.directoryPath,
        context.query.mediaType?.name.orEmpty(),
        context.query.sort.name,
    )
    is MediaQueryContext.CustomAlbum -> listOf(
        "ctx-custom-album",
        context.albumId.toString(),
        if (context.includeSubAlbums) "1" else "0",
        context.mediaType?.name.orEmpty(),
    )
    is MediaQueryContext.Search -> listOf(
        "ctx-search-v4",
        context.query.text,
        context.query.mediaType?.name.orEmpty(),
        context.query.startMs?.toString().orEmpty(),
        context.query.endMs?.toString().orEmpty(),
        context.query.model.orEmpty(),
        context.query.mediaDomain.orEmpty(),
        context.query.aigcModel.orEmpty(),
        if (context.query.onlyAigc) "1" else "0",
        if (context.query.onlyFavorite) "1" else "0",
        if (context.query.excludeScreenshotsAndDocs) "1" else "0",
        context.query.tagIds.joinToString(","),
        if (context.query.tagMatchAll) "1" else "0",
        context.query.sourceScope.name,
    )
    is MediaQueryContext.Face -> listOf("ctx-face", context.clusterId)
    is MediaQueryContext.StablePaths -> listOf("ctx-stable", context.paths.size.toString()) + context.paths
}

/** 返回解码结果与下一个 token 的下标。 */
private fun decodeQueryContext(tokens: List<String>, from: Int): Pair<MediaQueryContext, Int>? {
    val tag = tokens.getOrNull(from) ?: return null
    return when (tag) {
        "ctx-single" -> MediaQueryContext.Single to from + 1
        "ctx-timeline" -> MediaQueryContext.Timeline to from + 1
        "ctx-favorites" -> MediaQueryContext.Favorites to from + 1
        "ctx-dir" -> {
            val path = tokens.getOrNull(from + 1)?.takeUnless(String::isBlank) ?: return null
            val mediaType = tokens.getOrNull(from + 2)?.takeIf(String::isNotBlank)
                ?.let { runCatching { MediaType.valueOf(it) }.getOrNull() }
            val sort = tokens.getOrNull(from + 3)
                ?.let { runCatching { DirectoryMediaSort.valueOf(it) }.getOrNull() }
                ?: DirectoryMediaSort.DATE_DESC
            MediaQueryContext.Directory(
                DirectoryMediaQuery(directoryPath = path, mediaType = mediaType, sort = sort),
            ) to from + 4
        }
        "ctx-custom-album" -> {
            val albumId = tokens.getOrNull(from + 1)?.toLongOrNull() ?: return null
            val includeSubAlbums = tokens.getOrNull(from + 2) != "0"
            val mediaType = tokens.getOrNull(from + 3)?.takeIf(String::isNotBlank)
                ?.let { runCatching { MediaType.valueOf(it) }.getOrNull() }
            MediaQueryContext.CustomAlbum(
                albumId = albumId,
                includeSubAlbums = includeSubAlbums,
                mediaType = mediaType,
            ) to from + 4
        }
        "ctx-search" -> {
            val text = tokens.getOrNull(from + 1) ?: return null
            val mediaType = tokens.getOrNull(from + 2)?.takeIf(String::isNotBlank)
                ?.let { runCatching { MediaType.valueOf(it) }.getOrNull() }
            MediaQueryContext.Search(
                MediaSearchQuery(
                    text = text,
                    mediaType = mediaType,
                    startMs = tokens.getOrNull(from + 3)?.takeIf(String::isNotBlank)?.toLongOrNull(),
                    endMs = tokens.getOrNull(from + 4)?.takeIf(String::isNotBlank)?.toLongOrNull(),
                    model = tokens.getOrNull(from + 5)?.takeIf(String::isNotBlank),
                ),
            ) to from + 6
        }
        "ctx-search-v2" -> {
            val text = tokens.getOrNull(from + 1) ?: return null
            val mediaType = tokens.getOrNull(from + 2)?.takeIf(String::isNotBlank)
                ?.let { runCatching { MediaType.valueOf(it) }.getOrNull() }
            MediaQueryContext.Search(
                MediaSearchQuery(
                    text = text,
                    mediaType = mediaType,
                    startMs = tokens.getOrNull(from + 3)?.takeIf(String::isNotBlank)?.toLongOrNull(),
                    endMs = tokens.getOrNull(from + 4)?.takeIf(String::isNotBlank)?.toLongOrNull(),
                    model = tokens.getOrNull(from + 5)?.takeIf(String::isNotBlank),
                    mediaDomain = tokens.getOrNull(from + 6)?.takeIf(String::isNotBlank),
                    aigcModel = tokens.getOrNull(from + 7)?.takeIf(String::isNotBlank),
                    onlyAigc = tokens.getOrNull(from + 8) == "1",
                    onlyFavorite = tokens.getOrNull(from + 9) == "1",
                    excludeScreenshotsAndDocs = tokens.getOrNull(from + 10) == "1",
                ),
            ) to from + 11
        }
        "ctx-search-v3" -> {
            val text = tokens.getOrNull(from + 1) ?: return null
            val mediaType = tokens.getOrNull(from + 2)?.takeIf(String::isNotBlank)
                ?.let { runCatching { MediaType.valueOf(it) }.getOrNull() }
            val tagIds = tokens.getOrNull(from + 11)
                ?.split(',')
                ?.mapNotNull { it.trim().toLongOrNull() }
                ?.distinct()
                .orEmpty()
            MediaQueryContext.Search(
                MediaSearchQuery(
                    text = text,
                    mediaType = mediaType,
                    startMs = tokens.getOrNull(from + 3)?.takeIf(String::isNotBlank)?.toLongOrNull(),
                    endMs = tokens.getOrNull(from + 4)?.takeIf(String::isNotBlank)?.toLongOrNull(),
                    model = tokens.getOrNull(from + 5)?.takeIf(String::isNotBlank),
                    mediaDomain = tokens.getOrNull(from + 6)?.takeIf(String::isNotBlank),
                    aigcModel = tokens.getOrNull(from + 7)?.takeIf(String::isNotBlank),
                    onlyAigc = tokens.getOrNull(from + 8) == "1",
                    onlyFavorite = tokens.getOrNull(from + 9) == "1",
                    excludeScreenshotsAndDocs = tokens.getOrNull(from + 10) == "1",
                    tagIds = tagIds,
                    tagMatchAll = tokens.getOrNull(from + 12) != "0",
                ),
            ) to from + 13
        }
        "ctx-search-v4" -> {
            val text = tokens.getOrNull(from + 1) ?: return null
            val mediaType = tokens.getOrNull(from + 2)?.takeIf(String::isNotBlank)
                ?.let { runCatching { MediaType.valueOf(it) }.getOrNull() }
            val tagIds = tokens.getOrNull(from + 11)
                ?.split(',')
                ?.mapNotNull { it.trim().toLongOrNull() }
                ?.distinct()
                .orEmpty()
            val scope = tokens.getOrNull(from + 13)?.takeIf(String::isNotBlank)
                ?.let { runCatching { com.renyxin.localalbum.data.repo.MediaSourceScope.valueOf(it) }.getOrNull() }
                ?: com.renyxin.localalbum.data.repo.MediaSourceScope.ALL
            MediaQueryContext.Search(
                MediaSearchQuery(
                    text = text,
                    mediaType = mediaType,
                    startMs = tokens.getOrNull(from + 3)?.takeIf(String::isNotBlank)?.toLongOrNull(),
                    endMs = tokens.getOrNull(from + 4)?.takeIf(String::isNotBlank)?.toLongOrNull(),
                    model = tokens.getOrNull(from + 5)?.takeIf(String::isNotBlank),
                    mediaDomain = tokens.getOrNull(from + 6)?.takeIf(String::isNotBlank),
                    aigcModel = tokens.getOrNull(from + 7)?.takeIf(String::isNotBlank),
                    onlyAigc = tokens.getOrNull(from + 8) == "1",
                    onlyFavorite = tokens.getOrNull(from + 9) == "1",
                    excludeScreenshotsAndDocs = tokens.getOrNull(from + 10) == "1",
                    tagIds = tagIds,
                    tagMatchAll = tokens.getOrNull(from + 12) != "0",
                    sourceScope = scope,
                ),
            ) to from + 14
        }
        "ctx-face" -> tokens.getOrNull(from + 1)?.let { MediaQueryContext.Face(it) to from + 2 }
        "ctx-stable" -> {
            val count = tokens.getOrNull(from + 1)?.toIntOrNull() ?: return null
            if (count < 0 || from + 2 + count > tokens.size) return null
            val paths = tokens.subList(from + 2, from + 2 + count)
            MediaQueryContext.StablePaths.of(paths) to from + 2 + count
        }
        else -> null
    }
}

/** 返回栈的 Saver：不可编码的层在保存/恢复两侧都可能被丢弃，栈空时兜底 Main。 */
private val screenListSaver = androidx.compose.runtime.saveable.Saver(
    save = { stack: List<Screen> -> stack.mapNotNull { encodeScreen(it) } },
    restore = { tokens: List<List<String>> ->
        val restored = tokens.mapNotNull { decodeScreen(it) }
        restored.ifEmpty { listOf(Screen.Main) }
    },
)

/* ---- 主要应用入口 ---- */

/**
 * 应用根 Composable：导航宿主 + 主题 + 全部 Screen 路由。
 *
 * 职责：维护 back stack（remember 的 `List<Screen>`，[Screen.Main] 为栈底）、
 * 当前主 Tab 索引、各相册的显示偏好（排序/过滤/视图模式，提升到宿主以便返回恢复）、
 * 首次引导（OnboardingScreen）与手势引导浮层，并把 back stack 栈顶经
 * [resolveEditionScreen] 做 edition 降级后分发到对应 Screen。
 *
 * @param pluginViewModel lite 版传 null（showPluginManager=false）：插件管理/模型向导/
 *   JSON 编辑器 Screen 在 lite 下不可达，宿主不需要该 ViewModel
 * @param progressManager 可空；null（或用户关闭进度显示）时不渲染全局进度指示器浮层，
 *   但后台扫描/分析不受影响
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun LocalAlbumApp(
    albumViewModel: AlbumViewModel,
    settingsViewModel: SettingsViewModel,
    pluginViewModel: PluginViewModel?,
    faceSwapViewModel: FaceSwapViewModel,
    editionFeatures: EditionFeatures,
    progressManager: ProgressManager? = null,
) {
    val settingsState by settingsViewModel.state.collectAsStateWithLifecycle()
    val themeMode = remember(settingsState.themeMode) {
        com.renyxin.localalbum.ui.theme.themeModeFromPersisted(settingsState.themeMode)
    }

    LaunchedEffect(settingsState.aiAnalysisPreferences) {
        com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime.update(
            settingsState.aiAnalysisPreferences,
        )
    }

    // 审计 F-P1-5：导航状态必须抗配置变更（旋转/深色切换/进程重建），普通 remember 会整栈重置。
    var currentTab by rememberSaveable { mutableIntStateOf(0) }
    var albumsSourceTab by rememberSaveable { mutableStateOf(AlbumSourceTab.FOLDERS) }
    var hasActiveMainTabSelection by remember { mutableStateOf(false) }
    LaunchedEffect(currentTab) {
        hasActiveMainTabSelection = false
    }
    // 相册详情页会在进入查看器时离开组合树；将显示偏好提升到导航宿主，返回时才能恢复。
    val albumSortModes = remember { mutableStateMapOf<String, SortMode>() }
    val albumFilters = remember { mutableStateMapOf<String, MediaFilter>() }
    val albumViewModes = remember { mutableStateMapOf<String, ViewMode>() }
    // 使用 back stack 管理导航历史，支持正确的返回行为
    var backStack by rememberSaveable(stateSaver = screenListSaver) { mutableStateOf(listOf<Screen>(Screen.Main)) }
    val screen by remember(editionFeatures) {
        derivedStateOf {
            resolveEditionScreen(backStack.lastOrNull() ?: Screen.Main, editionFeatures)
        }
    }
    val navigationStateHolder = rememberSaveableStateHolder()
    val appScope = rememberCoroutineScope()
    val scanState by albumViewModel.scanState.collectAsStateWithLifecycle()
    val pipelineState by albumViewModel.libraryPipelineState.collectAsStateWithLifecycle()
    val isPipelinePaused by albumViewModel.isPipelinePaused.collectAsStateWithLifecycle()
    val externalVolumePrefs by settingsViewModel.externalVolumePreferences.collectAsStateWithLifecycle()
    val albumTree by albumViewModel.albumTree.collectAsStateWithLifecycle()
    val userTags by albumViewModel.userTags.collectAsStateWithLifecycle()
    val customAlbumTree by albumViewModel.customAlbumTree.collectAsStateWithLifecycle()
    val smartTagAvailability by albumViewModel.smartTagAvailability.collectAsStateWithLifecycle()
    val coreScanActive = pipelineState.hasStartedOrRequestedScan
    val progressScanMessage = (scanState as? ScanState.Scanning)
        ?.message
        ?.takeIf { coreScanActive }

    // 跨页面共享的批量打标 / 加入自定义分类 / 标签管理弹窗状态
    var batchTagPaths by remember { mutableStateOf<List<String>?>(null) }
    var batchAlbumPaths by remember { mutableStateOf<List<String>?>(null) }
    var showTagManagerDialog by remember { mutableStateOf(false) }

    // 手势引导：仅首次安装后展示一次，之后持久化不再弹出
    val gestureGuideShown by settingsViewModel.gestureGuideShown.collectAsStateWithLifecycle()
    var showSwipeGuide by remember { mutableStateOf(false) }

    // 引导期间的主题选择临时状态
    var onboardingTheme by remember { mutableStateOf(themeMode) }
    val effectiveTheme = if (settingsState.onboardingCompleted) themeMode else onboardingTheme

    // 未完成引导：显示 OnboardingScreen（仅首次安装展示，完成后持久化不再弹出）
    if (!settingsState.onboardingCompleted) {
        LocalAlbumTheme(themeMode = effectiveTheme) {
            OnboardingScreen(
                currentTheme = effectiveTheme,
                onThemeSelected = { selected ->
                    onboardingTheme = selected
                    settingsViewModel.setThemeMode(
                        com.renyxin.localalbum.ui.theme.themeModePersistedValue(selected)
                    )
                },
                onComplete = {
                    settingsViewModel.setOnboardingCompleted(true)
                },
                onSkip = {
                    settingsViewModel.setOnboardingCompleted(true)
                },
            )
        }
        return
    }

    fun navigateTo(target: Screen) {
        val resolved = resolveEditionScreen(target, editionFeatures)
        backStack = if (resolved == Screen.Main && target != Screen.Main) {
            listOf(Screen.Main)
        } else {
            backStack + resolved
        }
    }

    fun goBack() {
        if (backStack.size > 1) {
            backStack = backStack.dropLast(1)
        }
    }

    fun goBackTo(target: Screen) {
        val resolved = resolveEditionScreen(target, editionFeatures)
        // 在当前页之前的栈帧中查找来源页面（优先精确匹配，再按类型回退），
        // 避免嵌套同类型页面（如 MediaViewer_1 -> 找相似 -> MediaViewer_2）匹配到栈顶自身导致返回键失效。
        val priorStack = backStack.dropLast(1)
        val idx = priorStack.indexOfLast { it == resolved }
            .takeIf { it >= 0 }
            ?: priorStack.indexOfLast { it.javaClass == resolved.javaClass }
        if (idx >= 0) {
            backStack = backStack.take(idx + 1)
        } else {
            // 若未在栈中找到（比如来源是 Main 但栈发生了变化），回退到 Main
            backStack = listOf(Screen.Main)
        }
    }

    // 拦截系统返回手势：在非主页面时返回上一级，而非直接退出应用
    BackHandler(enabled = backStack.size > 1) {
        goBack()
    }

    AnimatedContent(
        targetState = screen,
        transitionSpec = {
            (slideInHorizontally { it } + fadeIn()) togetherWith
                (slideOutHorizontally { -it } + fadeOut())
        },
        label = "screen_transition",
    ) { s ->
        navigationStateHolder.SaveableStateProvider(navigationStateKey(s)) {
        when (s) {
        is Screen.AlbumDetail -> {
            val albumStateKey = s.album.directoryPath
            val resolvedAlbum = remember(albumTree, s.album) {
                findAlbumByDirectoryPath(albumTree, s.album.directoryPath) ?: s.album
            }
            AlbumDetailScreen(
                album = resolvedAlbum,
                mediaPaging = albumViewModel::pagedMediaForDirectory,
                onBack = { goBack() },
                sortMode = albumSortModes[albumStateKey] ?: SortMode.DATE_NEWEST,
                onSortModeChange = { albumSortModes[albumStateKey] = it },
                filter = albumFilters[albumStateKey] ?: MediaFilter.ALL,
                onFilterChange = { albumFilters[albumStateKey] = it },
                viewMode = albumViewModes[albumStateKey] ?: ViewMode.GRID,
                onViewModeChange = { albumViewModes[albumStateKey] = it },
                onMediaClick = { item, directoryQuery ->
                    // 传递相册当前的目录、筛选及排序条件，使查看器能够重建完整媒体序列；
                    // initialPath 仍是定位点击项的唯一权威，Repository 会据此计算 initialKey。
                    navigateTo(Screen.MediaViewer(
                        initialPath = item.filePath,
                        queryContext = MediaQueryContext.Directory(directoryQuery),
                        returnTo = s,
                    ))
                },
                onDeleteMediaItems = { paths ->
                    albumViewModel.deleteMediaItems(paths)
                },
                onBatchSetFavorite = { paths, fav ->
                    albumViewModel.batchSetFavorite(paths, fav)
                },
                onBatchTag = { paths ->
                    if (paths.isNotEmpty()) batchTagPaths = paths
                },
                onBatchAddToAlbum = { paths ->
                    if (paths.isNotEmpty()) batchAlbumPaths = paths
                },
                onChildAlbumClick = { child ->
                    navigateTo(Screen.AlbumDetail(child, sourceTab = s.sourceTab))
                },
                onSetCover = { path ->
                    albumViewModel.updateAlbumCover(resolvedAlbum.id, path)
                },
            )
        }

        is Screen.CustomAlbumDetail -> {
            CustomAlbumDetailScreen(
                albumId = s.albumId,
                fallbackTitle = s.albumName,
                viewModel = albumViewModel,
                onBack = { goBack() },
                onOpenChildAlbum = { child ->
                    navigateTo(Screen.CustomAlbumDetail(albumId = child.albumId, albumName = child.name))
                },
                onMediaClick = { item, queryContext ->
                    navigateTo(
                        Screen.MediaViewer(
                            initialPath = item.filePath,
                            queryContext = queryContext,
                            returnTo = s,
                        ),
                    )
                },
            )
        }

        is Screen.MediaViewer -> {
            // 手势引导：仅首次安装后展示一次，之后持久化不再弹出
            LaunchedEffect(gestureGuideShown) {
                if (!gestureGuideShown) {
                    showSwipeGuide = true
                    // 立即持久化标记，确保只展示一次
                    settingsViewModel.setGestureGuideShown(true)
                }
            }
            val viewerPaging = remember(s.queryContext, s.initialPath) {
                albumViewModel.viewerMedia(s.queryContext, s.initialPath)
            }
            Box(modifier = Modifier.fillMaxSize()) {
                MediaViewerScreen(
                    mediaPaging = viewerPaging,
                    initialPath = s.initialPath,
                    onBack = {
                        goBackTo(s.returnTo)
                    },
                    onDeleteItem = { path ->
                        albumViewModel.deleteMediaItems(listOf(path))
                    },
                    onToggleFavorite = { path ->
                        albumViewModel.toggleFavorite(path)
                    },
                    resolvePreview = albumViewModel::resolvePreviewThumbnail,
                    onRecognizeOcr = if (editionFeatures.allowsCapabilitySlot("ocr")) {
                        albumViewModel::recognizeOcrOnDemand
                    } else {
                        null
                    },
                    onFindSimilar = if (editionFeatures.enableSemanticSearch) {
                        { path -> albumViewModel.findSimilarMedia(path, 30) }
                    } else {
                        null
                    },
                    loadFacesForPhoto = if (editionFeatures.showPeopleAlbums) {
                        albumViewModel::getFacesForPhoto
                    } else {
                        null
                    },
                    onOpenMediaPath = { targetPath, siblingPaths ->
                        navigateTo(
                            Screen.MediaViewer(
                                initialPath = targetPath,
                                queryContext = MediaQueryContext.StablePaths.of(siblingPaths),
                                returnTo = s,
                            ),
                        )
                    },
                    observeTagsForFile = albumViewModel::observeTagsForFile,
                    onEditTags = { path -> batchTagPaths = listOf(path) },
                    onAddToCustomAlbum = { path -> batchAlbumPaths = listOf(path) },
                    onRemoveTagFromFile = { path, tagId ->
                        albumViewModel.applyBatchTagChanges(
                            filePaths = listOf(path),
                            addedTagIds = emptySet(),
                            removedTagIds = setOf(tagId),
                        )
                    },
                    onPromoteAiTagToUserTag = { path, tagName ->
                        appScope.launch {
                            val tag = albumViewModel.createOrGetUserTag(tagName)
                            if (tag != null) {
                                albumViewModel.applyBatchTagChanges(
                                    filePaths = listOf(path),
                                    addedTagIds = setOf(tag.tagId),
                                    removedTagIds = emptySet(),
                                )
                            }
                        }
                    },
                    onFilterByTag = { tagId ->
                        val tagName = userTags.firstOrNull { it.tagId == tagId }?.name.orEmpty()
                        navigateTo(Screen.TagDetail(tagId = tagId, fallbackName = tagName))
                    },
                    initialSeekMs = s.initialSeekMs,
                    loadVideoMarkers = { path ->
                        EditionUiContribution.loadVideoMarkers(albumViewModel, path)
                    },
                    volumeAliases = albumViewModel.libraryVolumes
                        .collectAsStateWithLifecycle().value
                        .associate { it.libraryId to it.alias },
                    onRetryVolumeConnect = albumViewModel::triggerVolumeSyncNow,
                    onRecordVisit = albumViewModel::recordViewerVisit,
                    onDislikeMedia = albumViewModel::dislikeMedia,
                    onUndoDislikeMedia = albumViewModel::undoDislikeMedia,
                )

                // 手势引导浮层置于顶栏下方，避免遮挡底部元数据栏与视频播放控制栏（4秒后自动消失）
                AnimatedVisibility(
                    visible = showSwipeGuide,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 60.dp),
                ) {
                    GestureGuideOverlay(
                        onDismiss = { showSwipeGuide = false },
                    )
                }

                // 4 秒后自动关闭引导
                if (showSwipeGuide) {
                    LaunchedEffect(Unit) {
                        kotlinx.coroutines.delay(GESTURE_GUIDE_AUTO_DISMISS_MS)
                        showSwipeGuide = false
                    }
                }
            }
        }

        is Screen.Timeline -> {
            LaunchedEffect(Unit) {
                goBack()
            }
        }

        is Screen.Trash -> {
            val trashedItems = albumViewModel.pagedTrash.collectAsLazyPagingItems()
            val trashedCount by albumViewModel.trashedCount.collectAsStateWithLifecycle()
            val operationState by albumViewModel.trashOperationState.collectAsStateWithLifecycle()
            TrashScreen(
                trashedItems = trashedItems,
                totalCount = trashedCount,
                operationState = operationState,
                onOperationMessageConsumed = albumViewModel::consumeTrashOperationResult,
                onBack = { goBack() },
                onRestore = { paths -> albumViewModel.restoreFromTrash(paths) },
                onPermanentlyDelete = { paths -> albumViewModel.permanentlyDelete(paths) },
                onClearTrash = { albumViewModel.clearTrash() },
                loadAllTrashedPaths = { albumViewModel.getAllTrashedPaths() },
            )
        }

        is Screen.FailedTasks -> {
            val failedItems by albumViewModel.failedTaskItems.collectAsStateWithLifecycle()
            val failedOpState by albumViewModel.failedTaskOperationState.collectAsStateWithLifecycle()
            FailedTasksScreen(
                items = failedItems,
                operationState = failedOpState,
                onOperationMessageConsumed = albumViewModel::consumeFailedTaskOperationResult,
                onIgnore = { paths -> albumViewModel.ignoreFailedTaskFiles(paths) },
                onDelete = { paths -> albumViewModel.deleteFailedTaskFiles(paths) },
                onBack = { goBack() },
            )
        }

        is Screen.AnalysisMaintenance -> {
            val stageTargets by albumViewModel.analysisStageTargets.collectAsStateWithLifecycle()
            val rerunState by albumViewModel.stageRerunState.collectAsStateWithLifecycle()
            AnalysisMaintenanceScreen(
                targets = stageTargets,
                rerunState = rerunState,
                onRerun = albumViewModel::rerunAnalysisStage,
                onStateConsumed = albumViewModel::consumeStageRerunResult,
                onLoadTargets = albumViewModel::loadAnalysisStageTargets,
                onBack = { goBack() },
            )
        }

        is Screen.Favorites -> {
            val pagedFavorites = albumViewModel.pagedFavorites.collectAsLazyPagingItems()
            var isFavoritesSelecting by remember { mutableStateOf(false) }
            Scaffold(
                contentWindowInsets = if (isFavoritesSelecting) {
                    androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0)
                } else {
                    androidx.compose.material3.ScaffoldDefaults.contentWindowInsets
                },
                topBar = {
                    if (!isFavoritesSelecting) {
                        LocalAlbumSubScreenTopBar(
                            title = "收藏",
                            onBack = { goBack() },
                        )
                    }
                },
            ) { padding ->
                com.renyxin.localalbum.ui.screen.PagedTimelineScreen(
                    pagedItems = pagedFavorites,
                    onThumbnailWindowChanged = albumViewModel::requestGridThumbnails,
                    enableMultiSelect = true,
                    showSelectAll = true,
                    selectionTopBarUseStatusInsets = true,
                    batchFavoriteTarget = false,
                    onSelectionModeChanged = { isFavoritesSelecting = it },
                    onItemClick = { item ->
                        navigateTo(
                            Screen.MediaViewer(
                                initialPath = item.filePath,
                                queryContext = MediaQueryContext.Favorites,
                                returnTo = s,
                            )
                        )
                    },
                    onBatchSetFavorite = { paths, favorite ->
                        albumViewModel.batchSetFavorite(paths, favorite)
                    },
                    onBatchTag = { paths ->
                        if (paths.isNotEmpty()) batchTagPaths = paths
                    },
                    onBatchAddToAlbum = { paths ->
                        if (paths.isNotEmpty()) batchAlbumPaths = paths
                    },
                    onBatchTrash = { paths ->
                        if (paths.isNotEmpty()) albumViewModel.deleteMediaItems(paths)
                    },
                    modifier = Modifier.padding(padding),
                )
            }
        }

        is Screen.Recommendations -> {
            val recSettings by settingsViewModel.state.collectAsStateWithLifecycle()
            RecommendationTab(
                viewModel = albumViewModel,
                onNavigateToSettings = {
                    currentTab = MainTabIndex.SETTINGS
                    backStack = listOf(Screen.Main)
                },
                onBack = { goBack() },
                onRecommendationClick = { recommendation ->
                    navigateTo(Screen.RecommendationDetail(recommendation))
                },
                onDiscoveryMediaClick = { items, index ->
                    val maxWin = MediaQueryContext.StablePaths.MAX_PATHS
                    val windowPaths = if (items.size <= maxWin) {
                        items.map { it.filePath }
                    } else {
                        val half = maxWin / 2
                        val start = (index - half).coerceIn(0, items.size - maxWin)
                        items.subList(start, start + maxWin).map { it.filePath }
                    }
                    navigateTo(
                        Screen.MediaViewer(
                            initialPath = items[index].filePath,
                            queryContext = MediaQueryContext.StablePaths.of(windowPaths),
                            returnTo = s,
                        ),
                    )
                },
                onLocateDirectory = { dirPath ->
                    if (dirPath.isNotBlank()) {
                        val dirName = dirPath.substringAfterLast('/').ifBlank { dirPath }
                        navigateTo(
                            Screen.AlbumDetail(
                                com.renyxin.localalbum.core.model.Album(
                                    id = dirPath,
                                    name = dirName,
                                    directoryPath = dirPath,
                                ),
                            ),
                        )
                    }
                },
                onFindSimilar = if (editionFeatures.enableSemanticSearch) {
                    { path -> albumViewModel.findSimilarMedia(path, 30) }
                } else {
                    null
                },
                onOpenSimilarResult = { targetPath, siblings ->
                    navigateTo(
                        Screen.MediaViewer(
                            initialPath = targetPath,
                            queryContext = MediaQueryContext.StablePaths.of(siblings),
                            returnTo = s,
                        ),
                    )
                },
                showFindSimilar = editionFeatures.enableSemanticSearch,
                quadrantX = recSettings.recommendationTasteExploreX,
                quadrantY = recSettings.recommendationVarietyFocusY,
                hideUtilityMedia = recSettings.recommendationHideUtilityMedia,
                mediaFilter = recSettings.recommendationMediaFilter,
            )
        }

        is Screen.RecommendationDetail -> {
            RecommendationDetailScreen(
                recommendation = s.recommendation,
                onBack = { goBack() },
                onMediaClick = { items, index ->
                    navigateTo(Screen.MediaViewer(
                        initialPath = items[index].filePath,
                        queryContext = MediaQueryContext.StablePaths.of(items.map { it.filePath }),
                        returnTo = s,
                    ))
                },
            )
        }

        is Screen.DuplicatePhotos -> {
            val duplicateGroups by albumViewModel.duplicateGroups.collectAsStateWithLifecycle()
            val isDuplicateLoading by albumViewModel.isDuplicateLoading.collectAsStateWithLifecycle()
            val maintenanceRun by albumViewModel.duplicateMaintenanceRun.collectAsStateWithLifecycle()
            val similarGroups by albumViewModel.similarPhotoGroups.collectAsStateWithLifecycle()
            val isSimilarLoading by albumViewModel.isSimilarLoading.collectAsStateWithLifecycle()
            DuplicatePhotosScreen(
                duplicateGroups = duplicateGroups,
                isLoading = isDuplicateLoading,
                scannedCount = maintenanceRun?.scannedCount ?: 0,
                lastError = maintenanceRun?.error,
                onBack = { goBack() },
                onKeepOneDeleteRest = { groupId, keepPath ->
                    albumViewModel.keepOneDeleteRest(groupId, keepPath)
                },
                onRefresh = { albumViewModel.loadDuplicateGroups() },
                showSimilarTab = editionFeatures.enableSemanticSearch,
                similarGroups = similarGroups,
                isSimilarLoading = isSimilarLoading,
                onLoadSimilar = { albumViewModel.loadSimilarPhotoGroups() },
                onKeepBestDeleteSimilar = { group, keepPath ->
                    albumViewModel.keepBestDeleteSimilar(group, keepPath)
                },
            )
        }

        is Screen.Edition -> {
            check(
                EditionUiContribution.renderDestination(
                    destinationId = s.destinationId,
                    albumViewModel = albumViewModel,
                    settingsViewModel = settingsViewModel,
                    scanState = scanState,
                    showAnalysisProgressUi = settingsState.showAnalysisProgressUi,
                    onBack = { goBack() },
                    onMediaClick = { item, queryContext ->
                        navigateTo(
                            Screen.MediaViewer(
                                initialPath = item.filePath,
                                queryContext = queryContext,
                                returnTo = s,
                            ),
                        )
                    },
                ),
            ) { "Unregistered edition destination reached: ${s.destinationId}" }
        }

        is Screen.TagDetail -> {
            TagDetailScreen(
                tagId = s.tagId,
                smartTagKey = null,
                fallbackName = s.fallbackName,
                viewModel = albumViewModel,
                onBack = { goBack() },
                onMediaClick = { item, queryContext ->
                    navigateTo(
                        Screen.MediaViewer(
                            initialPath = item.filePath,
                            queryContext = queryContext,
                            returnTo = s,
                        ),
                    )
                },
                onBatchTag = { paths -> if (paths.isNotEmpty()) batchTagPaths = paths },
                onBatchAddToAlbum = { paths -> if (paths.isNotEmpty()) batchAlbumPaths = paths },
            )
        }

        is Screen.SmartTagDetail -> {
            val smartKey = remember(s.smartTagKey) {
                runCatching { com.renyxin.localalbum.core.model.SmartTagKey.valueOf(s.smartTagKey) }.getOrNull()
            }
            if (smartKey == null) {
                LaunchedEffect(Unit) { goBack() }
            } else {
                TagDetailScreen(
                    tagId = null,
                    smartTagKey = smartKey,
                    fallbackName = smartKey.label,
                    viewModel = albumViewModel,
                    onBack = { goBack() },
                    onMediaClick = { item, queryContext ->
                        navigateTo(
                            Screen.MediaViewer(
                                initialPath = item.filePath,
                                queryContext = queryContext,
                                returnTo = s,
                            ),
                        )
                    },
                    onBatchTag = { paths -> if (paths.isNotEmpty()) batchTagPaths = paths },
                    onBatchAddToAlbum = { paths -> if (paths.isNotEmpty()) batchAlbumPaths = paths },
                )
            }
        }

        is Screen.Search, is Screen.TagSearch -> {
            val optionalSearchMode = EditionSearchContribution.state(albumViewModel)
            var cameraModels by remember { mutableStateOf(emptyList<String>()) }
            var aigcModels by remember { mutableStateOf(emptyList<String>()) }
            LaunchedEffect(Unit) {
                cameraModels = albumViewModel.getSearchModels()
                aigcModels = albumViewModel.getSearchAigcModels()
            }
            SearchScreen(
                pagedSearch = albumViewModel::pagedSearch,
                cameraModels = cameraModels,
                aigcModels = aigcModels,
                userTags = userTags,
                smartTagAvailability = smartTagAvailability,
                initialTagId = (s as? Screen.TagSearch)?.tagId,
                isStandaloneScreen = true,
                onManageTags = { showTagManagerDialog = true },
                onOpenTagsHub = {
                    albumsSourceTab = AlbumSourceTab.TAGS
                    currentTab = MainTabIndex.ALBUMS
                    backStack = listOf(Screen.Main)
                },
                optionalSearchMode = optionalSearchMode,
                onBatchTag = { paths -> if (paths.isNotEmpty()) batchTagPaths = paths },
                onBatchAddToAlbum = { paths -> if (paths.isNotEmpty()) batchAlbumPaths = paths },
                onBatchSetFavorite = albumViewModel::batchSetFavorite,
                onBatchTrash = albumViewModel::deleteMediaItems,
                onRemoveTagFromFiles = { tagId, paths ->
                    albumViewModel.applyBatchTagChanges(paths, emptySet(), setOf(tagId))
                },
                onBack = { goBack() },
                onMediaClick = { item, query, stablePaths, initialSeekMs ->
                    navigateTo(Screen.MediaViewer(
                        initialPath = item.filePath,
                        queryContext = query?.let(MediaQueryContext::Search)
                            ?: MediaQueryContext.StablePaths.of(stablePaths.orEmpty()),
                        returnTo = s,
                        initialSeekMs = initialSeekMs,
                    ))
                },
            )
        }

        is Screen.PluginManager -> {
            PluginManagerScreen(
                viewModel = requireNotNull(pluginViewModel) { "Plugin manager is disabled for this edition" },
                onNavigateToFaceSwap = { navigateTo(Screen.FaceSwap) },
                onNavigateToAnalysisMaintenance = { navigateTo(Screen.AnalysisMaintenance) },
                onBack = { goBack() },
            )
        }

        is Screen.AnalysisPerformance -> {
            AnalysisPerformanceScreen(
                selectedMode = settingsState.analysisSchedulingMode,
                onModeSelected = settingsViewModel::setAnalysisSchedulingMode,
                analyzeOnlyWhenCharging = settingsState.analyzeOnlyWhenCharging,
                onAnalyzeOnlyWhenChargingChanged = settingsViewModel::setAnalyzeOnlyWhenCharging,
                onBack = { goBack() },
            )
        }

        is Screen.SettingsLocalLibrary -> {
            LocalLibrarySettingsScreen(
                viewModel = settingsViewModel,
                albumViewModel = albumViewModel,
                onNavigateToFailedTasks = { navigateTo(Screen.FailedTasks) },
                onNavigateToAnalysisMaintenance = { navigateTo(Screen.AnalysisMaintenance) },
                onBack = { goBack() },
            )
        }

        is Screen.SettingsExternalStorage -> {
            ExternalStorageSettingsScreen(
                viewModel = settingsViewModel,
                albumViewModel = albumViewModel,
                onBack = { goBack() },
            )
        }

        is Screen.SettingsRemoteCache -> {
            RemoteCacheSettingsScreen(
                viewModel = settingsViewModel,
                onBack = { goBack() },
            )
        }

        is Screen.SettingsBackupRestore -> {
            BackupRestoreSettingsScreen(
                viewModel = settingsViewModel,
                albumViewModel = albumViewModel,
                onBack = { goBack() },
            )
        }

        is Screen.FaceSwap -> {
            FaceSwapScreen(
                viewModel = faceSwapViewModel,
                onBack = { goBack() },
            )
        }

        is Screen.Main -> {
            // Attempt to restore from DB on first idle display
            RememberRestoreEffect(albumViewModel)

            val configuration = LocalConfiguration.current
            val isTablet = configuration.screenWidthDp >= 600

            // Tab 级状态保持器：切走 Tab 时保存其内部 rememberSaveable（横幅"已显示"标记、
            // 文件树展开状态等），切回时恢复；没有这层 Provider，Tab 内容离开组合即丢失。
            val tabStateHolder = rememberSaveableStateHolder()

            Scaffold(
                contentWindowInsets = mainScaffoldContentWindowInsets(
                    isTablet = isTablet,
                    hasActiveSelection = hasActiveMainTabSelection,
                    base = androidx.compose.material3.ScaffoldDefaults.contentWindowInsets,
                ),
                topBar = {
                    // 无标题头部：内容直接顶到状态栏下方，仅保留 4dp 扫描进度条。
                    // 当前 Tab 由底部导航标识，不需要页顶大标题；已有全局进度浮层。
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .statusBarsPadding(),
                    ) {
                        Box(modifier = Modifier.fillMaxWidth().height(LocalAlbumSpacing.XSmall)) {
                            if (coreScanActive) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxSize(),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                },
                bottomBar = if (isTablet || hasActiveMainTabSelection) {
                    @Composable {}
                } else {
                    @Composable {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            tonalElevation = 3.dp,
                        ) {
                            navDestinations.forEachIndexed { index, dest ->
                                val selected = currentTab == index
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { currentTab = index },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                            contentDescription = dest.title,
                                        )
                                    },
                                    label = { Text(dest.title) },
                                )
                            }
                        }
                    }
                },
            ) { padding ->
                if (isTablet) {
                    Row(modifier = Modifier.fillMaxSize().padding(padding)) {
                        NavigationRail(
                            modifier = Modifier.fillMaxHeight(),
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Spacer(Modifier.weight(1f))
                            navDestinations.forEachIndexed { index, dest ->
                                val selected = currentTab == index
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { currentTab = index },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                            contentDescription = dest.title,
                                        )
                                    },
                                    label = { Text(dest.title) },
                                )
                            }
                            Spacer(Modifier.weight(1f))
                        }
                        MainTabScaffoldBody(
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            tabStateHolder = tabStateHolder,
                            currentTab = currentTab,
                            albumsSourceTab = albumsSourceTab,
                            onAlbumsSourceTabChange = { albumsSourceTab = it },
                            albumViewModel = albumViewModel,
                            settingsViewModel = settingsViewModel,
                            editionFeatures = editionFeatures,
                            navigateTo = ::navigateTo,
                            onSwitchTab = { currentTab = it },
                            onOpenTagManager = { showTagManagerDialog = true },
                            onOpenTagsHub = {
                                albumsSourceTab = AlbumSourceTab.TAGS
                                currentTab = MainTabIndex.ALBUMS
                            },
                            onBatchTag = { paths -> if (paths.isNotEmpty()) batchTagPaths = paths },
                            onBatchAddToAlbum = { paths -> if (paths.isNotEmpty()) batchAlbumPaths = paths },
                            onSelectionModeChanged = { hasActiveMainTabSelection = it },
                            hasActiveMainTabSelection = hasActiveMainTabSelection,
                            showAnalysisProgressUi = settingsState.showAnalysisProgressUi,
                            progressManager = progressManager,
                            pipelineState = pipelineState,
                            isPipelinePaused = isPipelinePaused,
                            pcOnlyAiMode = externalVolumePrefs.pcOnlyAiMode,
                            progressScanMessage = progressScanMessage,
                        )
                    }
                } else {
                    MainTabScaffoldBody(
                        modifier = Modifier.fillMaxSize().padding(padding),
                        tabStateHolder = tabStateHolder,
                        currentTab = currentTab,
                        albumsSourceTab = albumsSourceTab,
                        onAlbumsSourceTabChange = { albumsSourceTab = it },
                        albumViewModel = albumViewModel,
                        settingsViewModel = settingsViewModel,
                        editionFeatures = editionFeatures,
                        navigateTo = ::navigateTo,
                        onSwitchTab = { currentTab = it },
                        onOpenTagManager = { showTagManagerDialog = true },
                        onOpenTagsHub = {
                            albumsSourceTab = AlbumSourceTab.TAGS
                            currentTab = MainTabIndex.ALBUMS
                        },
                        onBatchTag = { paths -> if (paths.isNotEmpty()) batchTagPaths = paths },
                        onBatchAddToAlbum = { paths -> if (paths.isNotEmpty()) batchAlbumPaths = paths },
                        onSelectionModeChanged = { hasActiveMainTabSelection = it },
                        hasActiveMainTabSelection = hasActiveMainTabSelection,
                        showAnalysisProgressUi = settingsState.showAnalysisProgressUi,
                        progressManager = progressManager,
                        pipelineState = pipelineState,
                        isPipelinePaused = isPipelinePaused,
                        pcOnlyAiMode = externalVolumePrefs.pcOnlyAiMode,
                        progressScanMessage = progressScanMessage,
                    )
                }
            }
        }
        }
        }
    }

    batchTagPaths?.let { targetPaths ->
        TagPickerDialog(
            targetFilePaths = targetPaths,
            allTags = userTags,
            loadInitialStates = albumViewModel::getBatchTagStates,
            onCreateTag = { name, colorHex ->
                albumViewModel.createOrGetUserTag(name, colorHex)
            },
            onApplyChanges = { added, removed ->
                albumViewModel.applyBatchTagChanges(targetPaths, added, removed)
            },
            onDismiss = { batchTagPaths = null },
        )
    }

    batchAlbumPaths?.let { targetPaths ->
        AddToCustomAlbumDialog(
            targetFilePaths = targetPaths,
            customAlbumTree = customAlbumTree,
            loadInitialStates = albumViewModel::getBatchCustomAlbumStates,
            onCreateAlbum = { name, parentId, onCreated ->
                albumViewModel.createCustomAlbum(name, parentId, onCreated)
            },
            onApplyChanges = { added, removed ->
                albumViewModel.applyBatchCustomAlbumChanges(targetPaths, added, removed)
            },
            onDismiss = { batchAlbumPaths = null },
        )
    }

    if (showTagManagerDialog) {
        TagManagerDialog(
            tags = userTags,
            onCreateTag = { name, colorHex, pinned ->
                albumViewModel.createOrGetUserTag(name, colorHex, pinned)
            },
            onUpdateTag = { tagId, newName, colorHex, pinned ->
                albumViewModel.updateUserTagAndAwait(tagId, newName, colorHex, pinned)
            },
            onTogglePin = { tagId, pinned ->
                albumViewModel.setUserTagPinned(tagId, pinned)
            },
            onDeleteTag = { tagId ->
                albumViewModel.deleteUserTag(tagId)
            },
            onDismiss = { showTagManagerDialog = false },
        )
    }
}

/**
 * 生成 [Screen] 在 SaveableStateHolder 中的状态 key。
 *
 * 稳定性要求：key = 类型前缀 + 身份字段（如 `album:{directoryPath}`、
 * `viewer:{initialPath}`），保证同一逻辑页面在重组/返回后命中同一保存状态，
 * 不同身份页面互不串状态；类型前缀避免不同 Screen 的身份字段碰撞。
 */
internal fun navigationStateKey(screen: Screen): String = when (screen) {
    Screen.Main -> "main"
    is Screen.AlbumDetail -> "album:${screen.album.directoryPath}"
    is Screen.CustomAlbumDetail -> "custom-album:${screen.albumId}"
    is Screen.MediaViewer -> "viewer:${screen.initialPath}"
    Screen.Search -> "search"
    is Screen.TagSearch -> "tag-detail:${screen.tagId}"
    is Screen.TagDetail -> "tag-detail:${screen.tagId}"
    is Screen.SmartTagDetail -> "smart-tag-detail:${screen.smartTagKey}"
    Screen.Timeline -> "timeline"
    Screen.Trash -> "trash"
    Screen.FailedTasks -> "failed-tasks"
    Screen.AnalysisMaintenance -> "analysis-maintenance"
    Screen.DuplicatePhotos -> "duplicates"
    Screen.Favorites -> "favorites"
    Screen.Recommendations -> "recommendations"
    Screen.PluginManager -> "plugins"
    Screen.AnalysisPerformance -> "analysis-performance"
    Screen.SettingsLocalLibrary -> "settings-local-library"
    Screen.SettingsExternalStorage -> "settings-external-storage"
    Screen.SettingsRemoteCache -> "settings-remote-cache"
    Screen.SettingsBackupRestore -> "settings-backup-restore"
    Screen.FaceSwap -> "face-swap"
    is Screen.Edition -> "edition:${screen.destinationId}"
    is Screen.RecommendationDetail ->
        "recommendation:${screen.recommendation.albumId}:${screen.recommendation.windowStart}"
}

private fun findAlbumByDirectoryPath(roots: List<Album>, directoryPath: String): Album? {
    for (node in roots) {
        if (node.directoryPath == directoryPath) return node
        findAlbumByDirectoryPath(node.children, directoryPath)?.let { return it }
    }
    return null
}

/**
 * 全局进度指示器的显示条件：用户开启进度 UI 且宿主注入了 [ProgressManager]。
 * 设置项仅控制 UI 显示，不中止后台扫描/识别。
 */
internal fun shouldShowGlobalProgressIndicator(
    showAnalysisProgressUi: Boolean,
    hasProgressManager: Boolean,
): Boolean = showAnalysisProgressUi && hasProgressManager

/**
 * 手机端主 Tab 进入多选模式时隐藏了 `NavigationBar`，由 `MediaSelectionBottomBar` 自行处理
 * `navigationBarsPadding()`；此处移除外层 Scaffold 的底部系统栏 inset，避免底栏悬空留白。
 */
internal fun mainScaffoldContentWindowInsets(
    isTablet: Boolean,
    hasActiveSelection: Boolean,
    base: androidx.compose.foundation.layout.WindowInsets,
): androidx.compose.foundation.layout.WindowInsets =
    if (!isTablet && hasActiveSelection) {
        base.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        base
    }


@Composable
private fun MainTabScaffoldBody(
    modifier: Modifier,
    tabStateHolder: SaveableStateHolder,
    currentTab: Int,
    albumsSourceTab: AlbumSourceTab,
    onAlbumsSourceTabChange: (AlbumSourceTab) -> Unit,
    albumViewModel: AlbumViewModel,
    settingsViewModel: SettingsViewModel,
    editionFeatures: EditionFeatures,
    navigateTo: (Screen) -> Unit,
    onSwitchTab: (Int) -> Unit,
    onOpenTagManager: () -> Unit,
    onOpenTagsHub: () -> Unit,
    onBatchTag: (List<String>) -> Unit,
    onBatchAddToAlbum: (List<String>) -> Unit,
    onSelectionModeChanged: (Boolean) -> Unit,
    hasActiveMainTabSelection: Boolean,
    showAnalysisProgressUi: Boolean,
    progressManager: ProgressManager?,
    pipelineState: com.renyxin.localalbum.data.db.entity.LibraryPipelineState,
    isPipelinePaused: Boolean = false,
    pcOnlyAiMode: Boolean = false,
    progressScanMessage: String?,
) {
    Box(modifier = modifier) {
        tabStateHolder.SaveableStateProvider("main-tab:$currentTab") {
            currentTabContent(
                currentTab = currentTab,
                albumsSourceTab = albumsSourceTab,
                onAlbumsSourceTabChange = onAlbumsSourceTabChange,
                albumViewModel = albumViewModel,
                settingsViewModel = settingsViewModel,
                editionFeatures = editionFeatures,
                navigateTo = navigateTo,
                onSwitchTab = onSwitchTab,
                onOpenTagManager = onOpenTagManager,
                onOpenTagsHub = onOpenTagsHub,
                onBatchTag = onBatchTag,
                onBatchAddToAlbum = onBatchAddToAlbum,
                onSelectionModeChanged = onSelectionModeChanged,
            )
        }
        // Phase 5.2: 全局进度指示器浮层；多选态避让底栏，设置仅隐藏 UI，不中止后台扫描/识别。
        Column(modifier = Modifier.align(Alignment.BottomCenter)) {
            com.renyxin.localalbum.edition.EditionUiContribution.LanUpgradeGlobalProgressOverlay(
                visible = !hasActiveMainTabSelection && showAnalysisProgressUi,
            )
            if (!hasActiveMainTabSelection && shouldShowGlobalProgressIndicator(
                showAnalysisProgressUi = showAnalysisProgressUi,
                hasProgressManager = progressManager != null,
            )) {
                GlobalProgressIndicator(
                    progressManager = requireNotNull(progressManager),
                    pipelineState = pipelineState,
                    automaticAnalysisEnabled = editionFeatures.scanFeaturePolicy
                        .stageIds(com.renyxin.localalbum.core.pipeline.AnalysisPlanType.ENHANCEMENT)
                        .isNotEmpty() && !pcOnlyAiMode,
                    isUserPaused = isPipelinePaused,
                    onCancel = albumViewModel::cancelTask,
                    scanMessage = progressScanMessage,
                )
            }
        }
    }
}

@Composable
private fun currentTabContent(
    currentTab: Int,
    albumsSourceTab: AlbumSourceTab,
    onAlbumsSourceTabChange: (AlbumSourceTab) -> Unit,
    albumViewModel: AlbumViewModel,
    settingsViewModel: SettingsViewModel,
    editionFeatures: EditionFeatures,
    navigateTo: (Screen) -> Unit,
    onSwitchTab: (Int) -> Unit,
    onOpenTagManager: () -> Unit,
    onOpenTagsHub: () -> Unit,
    onBatchTag: (List<String>) -> Unit,
    onBatchAddToAlbum: (List<String>) -> Unit,
    onSelectionModeChanged: (Boolean) -> Unit,
) {
    when (currentTab) {
        // Tab 0: 照片 — 时间线 + 顶部快捷入口卡片 + 统一标签筛选与快滚多选
        MainTabIndex.PHOTOS -> {
            val quickAccessOrder by settingsViewModel.quickAccessOrder.collectAsStateWithLifecycle()
            PhotosTab(
                viewModel = albumViewModel,
                onMediaClick = { item, queryContext ->
                    // 传递时间线（或当前标签筛选）查询上下文，让查看器在同一过滤集内左右滑动；
                    // initialPath 用于在分页窗口加载后精确定位用户点击的媒体。
                    navigateTo(
                        Screen.MediaViewer(
                            initialPath = item.filePath,
                            queryContext = queryContext,
                            returnTo = Screen.Timeline,
                        )
                    )
                },
                onNavigateToSearch = { onSwitchTab(MainTabIndex.SEARCH) },
                onNavigateToSettings = { onSwitchTab(MainTabIndex.SETTINGS) },
                onNavigateToFavorites = {
                    navigateTo(Screen.Favorites)
                },
                onNavigateToDuplicate = {
                    albumViewModel.loadDuplicateGroups()
                    navigateTo(Screen.DuplicatePhotos)
                },
                onNavigateToEditionDestination = { destinationId ->
                    navigateTo(Screen.Edition(destinationId))
                },
                onNavigateToRecommendations = {
                    navigateTo(Screen.Recommendations)
                },
                onOpenTagsHub = onOpenTagsHub,
                onOpenTagDetail = { tagId, name ->
                    navigateTo(Screen.TagDetail(tagId = tagId, fallbackName = name))
                },
                onSelectionModeChanged = onSelectionModeChanged,
                quickAccessOrder = quickAccessOrder,
                onQuickAccessOrderChange = settingsViewModel::setQuickAccessOrder,
            )
        }

        // Tab 1: 搜索
        MainTabIndex.SEARCH -> {
            val optionalSearchMode = EditionSearchContribution.state(albumViewModel)
            val userTags by albumViewModel.userTags.collectAsStateWithLifecycle()
            val smartTagAvailability by albumViewModel.smartTagAvailability.collectAsStateWithLifecycle()
            var cameraModels by remember { mutableStateOf(emptyList<String>()) }
            var aigcModels by remember { mutableStateOf(emptyList<String>()) }
            LaunchedEffect(Unit) {
                cameraModels = albumViewModel.getSearchModels()
                aigcModels = albumViewModel.getSearchAigcModels()
            }
            SearchScreen(
                pagedSearch = albumViewModel::pagedSearch,
                cameraModels = cameraModels,
                aigcModels = aigcModels,
                userTags = userTags,
                smartTagAvailability = smartTagAvailability,
                isStandaloneScreen = false,
                onManageTags = onOpenTagManager,
                onOpenTagsHub = onOpenTagsHub,
                optionalSearchMode = optionalSearchMode,
                onSelectionModeChanged = onSelectionModeChanged,
                onBatchTag = onBatchTag,
                onBatchAddToAlbum = onBatchAddToAlbum,
                onBatchSetFavorite = albumViewModel::batchSetFavorite,
                onBatchTrash = albumViewModel::deleteMediaItems,
                onRemoveTagFromFiles = { tagId, paths ->
                    albumViewModel.applyBatchTagChanges(paths, emptySet(), setOf(tagId))
                },
                onBack = { onSwitchTab(MainTabIndex.PHOTOS) },
                onMediaClick = { item, query, stablePaths, initialSeekMs ->
                    navigateTo(Screen.MediaViewer(
                        initialPath = item.filePath,
                        queryContext = query?.let(MediaQueryContext::Search)
                            ?: MediaQueryContext.StablePaths.of(stablePaths.orEmpty()),
                        returnTo = Screen.Search,
                        initialSeekMs = initialSeekMs,
                    ))
                },
            )
        }

        // Tab 2: 相册 — 统一整理中心（本地文件夹 / 自定义多级分类 / 标签）
        MainTabIndex.ALBUMS -> AlbumsTab(
            viewModel = albumViewModel,
            settingsViewModel = settingsViewModel,
            sourceTab = albumsSourceTab,
            onSourceTabChange = onAlbumsSourceTabChange,
            onNavigateToSettings = { onSwitchTab(MainTabIndex.SETTINGS) },
            onAlbumClick = { album ->
                navigateTo(Screen.AlbumDetail(album, sourceTab = MainTabIndex.ALBUMS))
            },
            onCustomAlbumClick = { node ->
                navigateTo(Screen.CustomAlbumDetail(albumId = node.albumId, albumName = node.name))
            },
            onTagClick = { tag ->
                navigateTo(Screen.TagDetail(tagId = tag.tagId, fallbackName = tag.name))
            },
            onSmartTagClick = { key ->
                navigateTo(Screen.SmartTagDetail(smartTagKey = key.name))
            },
            onSelectionModeChanged = onSelectionModeChanged,
        )

        // Tab 3: 设置（含回收站与子页面入口）
        MainTabIndex.SETTINGS -> SettingsTab(
            viewModel = settingsViewModel,
            albumViewModel = albumViewModel,
            editionFeatures = editionFeatures,
            onNavigateToTrash = { navigateTo(Screen.Trash) },
            onNavigateToFailedTasks = { navigateTo(Screen.FailedTasks) },
            onNavigateToAnalysisMaintenance = { navigateTo(Screen.AnalysisMaintenance) },
            onNavigateToPluginManager = { navigateTo(Screen.PluginManager) },
            onNavigateToFaceSwap = { navigateTo(Screen.FaceSwap) },
            onNavigateToAnalysisPerformance = { navigateTo(Screen.AnalysisPerformance) },
            onNavigateToLocalLibrary = { navigateTo(Screen.SettingsLocalLibrary) },
            onNavigateToExternalStorage = { navigateTo(Screen.SettingsExternalStorage) },
            onNavigateToRemoteCache = { navigateTo(Screen.SettingsRemoteCache) },
            onNavigateToBackupRestore = { navigateTo(Screen.SettingsBackupRestore) },
            onNavigateToEditionDestination = { destinationId ->
                navigateTo(Screen.Edition(destinationId))
            },
        )
    }
}

/* 照片 Tab 区块（PhotosTab/QuickAccessRow/QuickAccessCard/GestureGuideOverlay/RememberRestoreEffect）已提取至 ui/screens/PhotosTabScreen.kt。 */

/* 精选推荐区块（RecommendationTab/RecommendationDetailScreen/RecommendationCard/RecommendationThumbnailGrid）已提取至 ui/screens/RecommendationsSection.kt。 */
/* 相册 Tab 区块（AlbumsTab/AlbumTreeView/AlbumTreeRow/flattenAlbums/FlatAlbumRow/AlbumGridCard/AlbumCover）已提取至 ui/screens/AlbumsTabScreen.kt。 */


/* 设置 Tab（SettingsTab + MoreFeatureListItem + 7 个 Section）已提取并 Section 化至 ui/screens/settings/ 目录。 */



/* MediaEntity → MediaItem 转换扩展已提取至 UiCommon.kt。 */
