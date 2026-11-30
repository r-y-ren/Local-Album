package com.renyxin.localalbum.ui.screens

/**
 * 照片 Tab 区块（自 LocalAlbumApp.kt 纯 cut-paste 提取，行为不变）。
 *
 * 内容：时间线 + 顶部快捷入口卡片的照片 Tab（[PhotosTab]、[QuickAccessRow]、
 * [QuickAccessCard]）、手势引导浮层（[GestureGuideOverlay]）
 * 与冷启动恢复副作用（[RememberRestoreEffect]）。
 */
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwipeLeft
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.entity.LibraryPipelineState
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.edition.EditionSearchContribution
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import java.io.File

internal enum class HomeTimelineFilter(
    val label: String,
    val mediaDomain: String? = null,
    val onlyAigc: Boolean = false,
    val excludeScreenshotsAndDocs: Boolean = false,
) {
    ALL("全部"),
    PHOTO("实拍", mediaDomain = "photo"),
    ILLUSTRATION("插画", mediaDomain = "illustration"),
    COMIC("漫画", mediaDomain = "comic"),
    COSPLAY("Cosplay", mediaDomain = "cosplay"),
    RENDER3D("3D渲染", mediaDomain = "render3d"),
    AIGC("AIGC", onlyAigc = true),
    HIDE_CLUTTER("隐藏截图", excludeScreenshotsAndDocs = true),
    ;

    fun toSearchQuery(): MediaSearchQuery = MediaSearchQuery(
        text = "",
        mediaDomain = mediaDomain,
        onlyAigc = onlyAigc,
        excludeScreenshotsAndDocs = excludeScreenshotsAndDocs,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PhotosTab(
    viewModel: AlbumViewModel,
    onMediaClick: (MediaItem, MediaQueryContext) -> Unit,
    onNavigateToSearch: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToFavorites: () -> Unit,
    onNavigateToDuplicate: () -> Unit,
    onNavigateToEditionDestination: (String) -> Unit,
    onNavigateToRecommendations: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val favoriteCount by viewModel.favoriteCount.collectAsStateWithLifecycle()
    val pipelineState by viewModel.libraryPipelineState.collectAsStateWithLifecycle()

    var selectedFilter by rememberSaveable { mutableStateOf(HomeTimelineFilter.ALL) }
    // 0 表示自动按屏幕宽度适配，其余为手动指定的 3 / 4 / 5 / 6 列密度
    var gridColumnsPref by rememberSaveable { mutableIntStateOf(0) }

    // Paging 3 是时间线唯一的媒体数据源，禁止维护全库 List 镜像。
    val pagedFlow = remember(selectedFilter) {
        if (selectedFilter == HomeTimelineFilter.ALL) {
            viewModel.pagedMedia
        } else {
            viewModel.pagedSearch(selectedFilter.toSearchQuery())
        }
    }
    val pagedItems = pagedFlow.collectAsLazyPagingItems()

    var monthBuckets by remember { mutableStateOf<List<MediaDao.MonthBucket>>(emptyList()) }
    LaunchedEffect(selectedFilter, pagedItems.itemCount) {
        monthBuckets = viewModel.getTimelineMonthBuckets(
            mediaDomain = selectedFilter.mediaDomain,
            onlyAigc = selectedFilter.onlyAigc,
            excludeScreenshotsAndDocs = selectedFilter.excludeScreenshotsAndDocs,
        )
    }

    val contentMode = if (selectedFilter == HomeTimelineFilter.ALL) {
        resolveHomeContentMode(
            pipelineState = pipelineState,
            itemCount = pagedItems.itemCount,
            refresh = pagedItems.loadState.refresh.toHomeRefreshState(),
        )
    } else {
        HomeContentMode.GRID
    }

    when (contentMode) {
        HomeContentMode.GRID -> Unit
        HomeContentMode.BUILDING -> {
            HomeBuildingState(pipelineState = pipelineState, modifier = modifier)
            return
        }
        HomeContentMode.LOADING -> {
            Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text("正在加载时间线…", style = MaterialTheme.typography.bodyLarge)
                }
            }
            return
        }
        HomeContentMode.ERROR -> {
            val error = (pagedItems.loadState.refresh as? LoadState.Error)?.error
            Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "加载失败: ${error?.message ?: "未知错误"}",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            return
        }
        HomeContentMode.EMPTY -> {
            EmptyStateView(
                icon = Icons.Outlined.PhotoLibrary,
                title = "暂无媒体文件",
                description = "请在设置中添加扫描目录并开始扫描。",
                buttonText = "前往设置",
                onButtonClick = onNavigateToSettings,
                modifier = modifier,
            )
            return
        }
    }

    val headerBlock: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            QuickAccessRow(
                favoritesCount = favoriteCount,
                onNavigateToSearch = onNavigateToSearch,
                onNavigateToFavorites = onNavigateToFavorites,
                onNavigateToDuplicate = onNavigateToDuplicate,
                onNavigateToEditionDestination = onNavigateToEditionDestination,
                onNavigateToRecommendations = onNavigateToRecommendations,
            )
            HomeFilterAndDensityBar(
                selectedFilter = selectedFilter,
                onFilterSelected = { selectedFilter = it },
                gridColumnsPref = gridColumnsPref,
                onCycleGridColumns = {
                    gridColumnsPref = when (gridColumnsPref) {
                        0 -> 3
                        3 -> 4
                        4 -> 5
                        5 -> 6
                        else -> 0
                    }
                },
            )
        }
    }

    // 筛选分类暂时为空时仍保留顶部芯片栏，方便一键切回“全部”
    if (selectedFilter != HomeTimelineFilter.ALL &&
        pagedItems.itemCount == 0 &&
        pagedItems.loadState.refresh !is LoadState.Loading
    ) {
        Column(modifier = modifier.fillMaxSize()) {
            headerBlock()
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "「${selectedFilter.label}」分类下暂无媒体",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { selectedFilter = HomeTimelineFilter.ALL }) {
                        Text("查看全部照片")
                    }
                }
            }
        }
        return
    }

    val viewerContext = remember(selectedFilter) {
        if (selectedFilter == HomeTimelineFilter.ALL) {
            MediaQueryContext.Timeline
        } else {
            MediaQueryContext.Search(selectedFilter.toSearchQuery())
        }
    }

    // 顶部快捷入口卡片 + 内容域/AIGC 芯片条 + 分页时间线网格（含快滚年月滑块与长按多选）
    com.renyxin.localalbum.ui.screen.PagedTimelineScreen(
        pagedItems = pagedItems,
        onItemClick = { item -> onMediaClick(item, viewerContext) },
        onThumbnailWindowChanged = viewModel::requestGridThumbnails,
        columnsOverride = gridColumnsPref.takeIf { it in 3..6 },
        monthBuckets = monthBuckets,
        enableMultiSelect = true,
        onBatchSetFavorite = viewModel::batchSetFavorite,
        onBatchTrash = viewModel::deleteMediaItems,
        onBatchShare = { paths -> shareMultipleMediaFiles(context, paths) },
        modifier = modifier.fillMaxSize(),
        headerContent = { headerBlock() },
    )
}

@Composable
private fun HomeFilterAndDensityBar(
    selectedFilter: HomeTimelineFilter,
    onFilterSelected: (HomeTimelineFilter) -> Unit,
    gridColumnsPref: Int,
    onCycleGridColumns: () -> Unit,
) {
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(HomeTimelineFilter.entries, key = { it.name }) { filter ->
            FilterChip(
                selected = selectedFilter == filter,
                onClick = { onFilterSelected(filter) },
                label = { Text(filter.label) },
            )
        }
        item(key = "grid-density") {
            FilterChip(
                selected = gridColumnsPref in 3..6,
                onClick = onCycleGridColumns,
                label = { Text(if (gridColumnsPref in 3..6) "${gridColumnsPref}列" else "密度") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.GridView,
                        contentDescription = "切换网格列数",
                        modifier = Modifier.size(16.dp),
                    )
                },
            )
        }
    }
}

private fun shareMultipleMediaFiles(context: Context, paths: List<String>) {
    val uris = ArrayList(
        paths.mapNotNull { path ->
            val file = File(path)
            if (!file.exists()) return@mapNotNull null
            runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }.getOrNull()
        },
    )
    if (uris.isEmpty()) return
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_STREAM, uris.first())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "分享 ${uris.size} 项媒体"))
    }
}

internal enum class HomeRefreshState { LOADING, ERROR, NOT_LOADING }

internal enum class HomeContentMode { GRID, BUILDING, LOADING, ERROR, EMPTY }

/** 已加载项目最高优先；首次门禁仅在真实已启动/请求的流水线构建时覆盖空态。 */
internal fun resolveHomeContentMode(
    pipelineState: LibraryPipelineState,
    itemCount: Int,
    refresh: HomeRefreshState,
): HomeContentMode = when {
    itemCount > 0 -> HomeContentMode.GRID
    !pipelineState.hasPublishedBaseline && (
        pipelineState.hasStartedOrRequestedScan ||
            pipelineState.activeRunId != null && (
                pipelineState.stage.isThumbnail || pipelineState.stage.isPublish ||
                    pipelineState.stage.isAnalysis
                )
        ) -> HomeContentMode.BUILDING
    refresh == HomeRefreshState.LOADING -> HomeContentMode.LOADING
    refresh == HomeRefreshState.ERROR -> HomeContentMode.ERROR
    else -> HomeContentMode.EMPTY
}

private fun LoadState.toHomeRefreshState(): HomeRefreshState = when (this) {
    is LoadState.Loading -> HomeRefreshState.LOADING
    is LoadState.Error -> HomeRefreshState.ERROR
    is LoadState.NotLoading -> HomeRefreshState.NOT_LOADING
}

@Composable
private fun HomeBuildingState(
    pipelineState: LibraryPipelineState,
    modifier: Modifier,
) {
    val (title, description) = when {
        pipelineState.stage.isThumbnail || pipelineState.stage.isPublish ->
            "正在准备主页缩略图" to if (pipelineState.progressTotal > 0) {
                "已完成 ${pipelineState.progressCompleted} / ${pipelineState.progressTotal}，全部进入终态后将一次性显示。"
            } else {
                "正在生成缩略图，完成后将一次性显示主页。"
            }
        pipelineState.hasStartedOrRequestedScan ->
            "正在构建媒体库" to "扫描完成后将生成主页缩略图，请稍候。"
        else -> "正在发布主页" to "媒体快照即将可见，请稍候。"
    }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 顶部快捷入口横向卡片行，对齐谷歌相册的"回忆/收藏/实用工具"入口区。
 */
@Composable
private fun QuickAccessRow(
    favoritesCount: Int,
    onNavigateToSearch: () -> Unit,
    onNavigateToFavorites: () -> Unit,
    onNavigateToDuplicate: () -> Unit,
    onNavigateToEditionDestination: (String) -> Unit,
    onNavigateToRecommendations: () -> Unit,
) {
    val scrollState = androidx.compose.foundation.lazy.rememberLazyListState()
    androidx.compose.foundation.lazy.LazyRow(
        state = scrollState,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "favorites") {
            QuickAccessCard(
                icon = Icons.Filled.Favorite,
                title = "收藏",
                subtitle = if (favoritesCount > 0) "$favoritesCount 张" else "查看收藏",
                onClick = onNavigateToFavorites,
            )
        }
        item(key = "recommendations") {
            QuickAccessCard(
                icon = Icons.Filled.AutoAwesome,
                title = "精选",
                subtitle = "智能推荐",
                onClick = onNavigateToRecommendations,
            )
        }
        item(key = "duplicate") {
            QuickAccessCard(
                icon = Icons.Filled.CleaningServices,
                title = "重复照片",
                subtitle = "清理重复",
                onClick = onNavigateToDuplicate,
            )
        }
        item(key = "edition-primary") {
            EditionUiContribution.primaryQuickAccessEntry(
                onNavigate = onNavigateToEditionDestination,
            )
        }
        item(key = "search") {
            QuickAccessCard(
                icon = Icons.Filled.Search,
                title = "搜索",
                subtitle = EditionSearchContribution.quickAccessSubtitle,
                onClick = onNavigateToSearch,
            )
        }
    }
}

/**
 * 单个快捷入口卡片。
 */
@Composable
internal fun QuickAccessCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(width = 112.dp, height = 132.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(36.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/* ---- 手势引导浮层 ---- */

@Composable
internal fun GestureGuideOverlay(
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        shadowElevation = 12.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 左滑图标
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.SwipeLeft,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            // 中间说明文字
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "左右滑动切换图片",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "双指捏合可缩放·双击快速切换缩放",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 关闭按钮
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "关闭提示",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/* ---- 冷启动恢复 ---- */

@Composable
internal fun RememberRestoreEffect(viewModel: AlbumViewModel) {
    val scanState by viewModel.scanState.collectAsStateWithLifecycle()
    val tree by viewModel.albumTree.collectAsStateWithLifecycle()

    var didRestore by remember { mutableStateOf(false) }

    LaunchedEffect(scanState, tree) {
        if (!didRestore && scanState == ScanState.Idle && tree.isEmpty()) {
            viewModel.restoreFromDbIfNeeded()
            didRestore = true
        }
    }
}
