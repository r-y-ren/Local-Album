package com.renyxin.localalbum.ui.screens

/**
 * 精选推荐区块（项目 2 重构为双区融合内容发现页）：
 *
 * - 顶部横向「精选主题」卡片行（品味挖宝 / 相似延展 / 视频遗珠 / 人物精选 / 语义微主题 / 主题盲盒 / 往日切片）
 * - 中部筛选与象限状态条（`全部 / 图片 / 视频` + 当前象限胶囊）
 * - 下方 3 列无限探索网格（`MediaGridCell` 直达全屏预览、长按「找更多相似 / 少推此类 / 定位目录」、曝光批量上报）
 * - 顶栏「推荐偏好」打开可拖拽二维象限图面板 [RecommendationQuadrantSheet]
 */
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ThumbDownOffAlt
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.recommendation.CuratedThemeCard
import com.renyxin.localalbum.core.recommendation.DiscoveryMediaFilter
import com.renyxin.localalbum.core.recommendation.DiscoveryState
import com.renyxin.localalbum.core.recommendation.Recommendation
import com.renyxin.localalbum.core.recommendation.RecommendationQuadrantPolicy
import com.renyxin.localalbum.core.storage.MediaCoilModel
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.LoadingStateView
import com.renyxin.localalbum.ui.LocalAlbumSubScreenTopBar
import com.renyxin.localalbum.ui.THUMB_REQUEST_SIZE_CARD
import com.renyxin.localalbum.ui.THUMB_REQUEST_SIZE_GRID
import com.renyxin.localalbum.ui.components.MediaGridCell
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecommendationTab(
    viewModel: AlbumViewModel,
    onNavigateToSettings: () -> Unit,
    onRecommendationClick: (Recommendation) -> Unit,
    onDiscoveryMediaClick: (items: List<MediaItem>, index: Int) -> Unit = { items, index ->
        if (items.isNotEmpty()) {
            onRecommendationClick(
                Recommendation(
                    albumId = "discovery-preview",
                    albumName = "探索发现",
                    directoryPath = "精选探索",
                    windowStart = items.minOf { it.capturedAt },
                    windowEnd = items.maxOf { it.capturedAt },
                    mediaItems = items,
                    reason = "探索发现预览",
                    score = 1.0,
                ),
            )
        }
    },
    onLocateDirectory: ((String) -> Unit)? = null,
    onFindSimilar: (suspend (String) -> List<MediaItem>)? = null,
    onOpenSimilarResult: ((targetPath: String, siblingPaths: List<String>) -> Unit)? = null,
    showFindSimilar: Boolean = onFindSimilar != null,
    onBack: (() -> Unit)? = null,
    quadrantX: Float = 0f,
    quadrantY: Float = 0f,
    hideUtilityMedia: Boolean = true,
    mediaFilter: DiscoveryMediaFilter = DiscoveryMediaFilter.ALL,
    onQuadrantCommit: (Float, Float) -> Unit = { x, y -> viewModel.setRecommendationQuadrant(x, y) },
    onHideUtilityChange: (Boolean) -> Unit = { hide -> viewModel.setRecommendationHideUtilityMedia(hide) },
    onMediaFilterChange: (DiscoveryMediaFilter) -> Unit = { filter -> viewModel.setRecommendationMediaFilter(filter) },
    onClearHistoryConfirmed: () -> Unit = { viewModel.clearRecommendationHistory() },
    modifier: Modifier = Modifier,
) {
    val discoveryState by viewModel.discoveryState.collectAsStateWithLifecycle()
    val scanState by viewModel.scanState.collectAsStateWithLifecycle()
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    var autoRefreshedOnce by remember { mutableStateOf(false) }

    LaunchedEffect(discoveryState.feed.isEmpty(), discoveryState.themes.isEmpty(), stats.totalCount, scanState) {
        if (discoveryState.feed.isEmpty() &&
            discoveryState.themes.isEmpty() &&
            stats.totalCount > 0 &&
            scanState !is ScanState.Scanning &&
            !autoRefreshedOnce
        ) {
            autoRefreshedOnce = true
            viewModel.refreshDiscovery(incrementEpoch = false)
        }
    }

    RecommendationDiscoveryContent(
        discoveryState = discoveryState,
        totalLibraryCount = stats.totalCount,
        isScanning = scanState is ScanState.Scanning,
        scanningMessage = (scanState as? ScanState.Scanning)?.message.orEmpty(),
        quadrantX = quadrantX,
        quadrantY = quadrantY,
        hideUtilityMedia = hideUtilityMedia,
        mediaFilter = mediaFilter,
        showFindSimilar = showFindSimilar,
        onBack = onBack,
        onRefresh = { viewModel.refreshDiscovery(incrementEpoch = true) },
        onLoadMore = { viewModel.loadMoreDiscovery() },
        onNavigateToSettings = onNavigateToSettings,
        onThemeClick = { onRecommendationClick(it.toRecommendation()) },
        onMediaClick = onDiscoveryMediaClick,
        onDislike = { viewModel.dislikeMedia(it) },
        onUndoDislike = { viewModel.undoDislikeMedia(it) },
        onExpose = { viewModel.recordDiscoveryExposure(it) },
        onFlushExposures = { viewModel.flushDiscoveryExposures() },
        onLocateDirectory = onLocateDirectory,
        onFindSimilar = onFindSimilar,
        onOpenSimilarResult = onOpenSimilarResult,
        onQuadrantCommit = onQuadrantCommit,
        onHideUtilityChange = onHideUtilityChange,
        onMediaFilterChange = onMediaFilterChange,
        onClearHistoryConfirmed = onClearHistoryConfirmed,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun RecommendationDiscoveryContent(
    discoveryState: DiscoveryState,
    totalLibraryCount: Int,
    isScanning: Boolean,
    scanningMessage: String = "",
    quadrantX: Float,
    quadrantY: Float,
    hideUtilityMedia: Boolean,
    mediaFilter: DiscoveryMediaFilter,
    showFindSimilar: Boolean,
    onBack: (() -> Unit)?,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onThemeClick: (CuratedThemeCard) -> Unit,
    onMediaClick: (items: List<MediaItem>, index: Int) -> Unit,
    onDislike: (String) -> Unit,
    onUndoDislike: (String) -> Unit,
    onExpose: (String) -> Unit,
    onFlushExposures: () -> Unit,
    onLocateDirectory: ((String) -> Unit)? = null,
    onFindSimilar: (suspend (String) -> List<MediaItem>)? = null,
    onOpenSimilarResult: ((targetPath: String, siblingPaths: List<String>) -> Unit)? = null,
    onQuadrantCommit: (Float, Float) -> Unit,
    onHideUtilityChange: (Boolean) -> Unit,
    onMediaFilterChange: (DiscoveryMediaFilter) -> Unit,
    onClearHistoryConfirmed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showQuadrantSheet by remember { mutableStateOf(false) }
    var activeMenuPath by remember { mutableStateOf<String?>(null) }
    var similarDialogTarget by remember { mutableStateOf<String?>(null) }
    var similarItems by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var similarLoading by remember { mutableStateOf(false) }

    val params = remember(quadrantX, quadrantY) {
        RecommendationQuadrantPolicy.resolve(quadrantX, quadrantY)
    }

    DisposableEffect(Unit) {
        onDispose { onFlushExposures() }
    }

    if (showQuadrantSheet) {
        RecommendationQuadrantSheet(
            x = quadrantX,
            y = quadrantY,
            hideUtilityMedia = hideUtilityMedia,
            onQuadrantCommit = onQuadrantCommit,
            onHideUtilityChange = onHideUtilityChange,
            onClearHistoryConfirmed = {
                onClearHistoryConfirmed()
                showQuadrantSheet = false
            },
            onDismiss = { showQuadrantSheet = false },
        )
    }

    if (similarDialogTarget != null) {
        AlertDialog(
            onDismissRequest = { similarDialogTarget = null },
            title = { Text("相似内容") },
            text = {
                Box(modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 380.dp)) {
                    when {
                        similarLoading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        similarItems.isEmpty() -> Text(
                            "暂无相似内容（该媒体可能尚未建立语义向量）。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center),
                        )
                        else -> {
                            val siblings = remember(similarItems) { similarItems.map { it.filePath } }
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(3),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.fillMaxWidth().height(340.dp),
                            ) {
                                items(similarItems, key = { it.filePath }) { sim ->
                                    MediaGridCell(
                                        item = sim,
                                        onClick = {
                                            similarDialogTarget = null
                                            if (onOpenSimilarResult != null) {
                                                onOpenSimilarResult(sim.filePath, siblings)
                                            } else {
                                                val idx = similarItems.indexOfFirst { it.filePath == sim.filePath }.coerceAtLeast(0)
                                                onMediaClick(similarItems, idx)
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { similarDialogTarget = null }) { Text("关闭") }
            },
        )
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (onBack != null) {
                LocalAlbumSubScreenTopBar(
                    title = "精选推荐",
                    onBack = onBack,
                    actions = {
                        IconButton(onClick = { showQuadrantSheet = true }) {
                            MiniQuadrantIndicatorIcon(x = quadrantX, y = quadrantY)
                        }
                        IconButton(onClick = onRefresh) {
                            Icon(imageVector = Icons.Default.Refresh, contentDescription = "刷新推荐")
                        }
                    },
                )
            }
        },
    ) { padding ->
        if (isScanning && discoveryState.feed.isEmpty() && discoveryState.themes.isEmpty()) {
            LoadingStateView(
                message = "$scanningMessage\n已扫描内容将自动显示",
                modifier = Modifier.padding(padding),
            )
            return@Scaffold
        }

        if (discoveryState.feed.isEmpty() && discoveryState.themes.isEmpty()) {
            if (totalLibraryCount > 0) {
                EmptyStateView(
                    icon = Icons.Outlined.AutoAwesome,
                    title = "暂无精选推荐",
                    description = "已索引 $totalLibraryCount 项媒体，可点击下方按钮立即生成精选发现。",
                    buttonText = "立即生成推荐",
                    onButtonClick = onRefresh,
                    modifier = Modifier.padding(padding),
                )
            } else {
                EmptyStateView(
                    icon = Icons.Outlined.AutoAwesome,
                    title = "暂无推荐精选",
                    description = "尚未进行全量媒体扫描，请先在设置中添加扫描根目录。",
                    buttonText = "前往添加扫描目录",
                    onButtonClick = onNavigateToSettings,
                    modifier = Modifier.padding(padding),
                )
            }
            return@Scaffold
        }

        val gridState = rememberLazyGridState()
        val feedItems = remember(discoveryState.feed) { discoveryState.feed.map { it.item } }

        // 接近底部自动触发无限续加载
        val shouldLoadMore by remember(discoveryState.hasMore, discoveryState.isLoadingMore) {
            derivedStateOf {
                val total = gridState.layoutInfo.totalItemsCount
                val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                discoveryState.hasMore && !discoveryState.isLoadingMore && total > 0 && lastVisible >= total - 6
            }
        }
        LaunchedEffect(shouldLoadMore) {
            if (shouldLoadMore) onLoadMore()
        }

        // 停留可见 >= 500ms 上报曝光（内存去重缓冲批量落库）
        val visiblePathsKey by remember {
            derivedStateOf {
                gridState.layoutInfo.visibleItemsInfo
                    .mapNotNull { info -> info.key as? String }
                    .filter { it.startsWith("feed:") }
            }
        }
        LaunchedEffect(visiblePathsKey) {
            if (visiblePathsKey.isEmpty()) return@LaunchedEffect
            delay(500L)
            visiblePathsKey.forEach { key -> onExpose(key.removePrefix("feed:")) }
        }

        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(3),
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = LocalAlbumSpacing.Large),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (discoveryState.themes.isNotEmpty()) {
                item(key = "header-themes", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = "精选主题",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(
                            start = LocalAlbumSpacing.Standard,
                            end = LocalAlbumSpacing.Standard,
                            top = LocalAlbumSpacing.Small,
                            bottom = LocalAlbumSpacing.XSmall,
                        ),
                    )
                }
                item(key = "row-themes", span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.XSmall),
                        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
                    ) {
                        items(discoveryState.themes, key = { it.id }) { card ->
                            ThemePreviewCard(card = card, onClick = { onThemeClick(card) })
                        }
                    }
                }
            }

            item(key = "bar-filters", span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            DiscoveryMediaFilter.ALL to "全部",
                            DiscoveryMediaFilter.PHOTO to "图片",
                            DiscoveryMediaFilter.VIDEO to "视频",
                        ).forEach { (filter, label) ->
                            FilterChip(
                                selected = mediaFilter == filter,
                                onClick = { onMediaFilterChange(filter) },
                                label = { Text(label) },
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(LocalAlbumRadius.Button),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f),
                        modifier = Modifier.clickable { showQuadrantSheet = true },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            MiniQuadrantIndicatorIcon(x = quadrantX, y = quadrantY, modifier = Modifier.size(16.dp))
                            Text(
                                text = RecommendationQuadrantPolicy.moodSummary(params),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            itemsIndexed(
                items = discoveryState.feed,
                key = { _, entry -> "feed:${entry.item.filePath}" },
            ) { index, entry ->
                val item = entry.item
                Box {
                    MediaGridCell(
                        item = item,
                        onClick = { onMediaClick(feedItems, index) },
                        onLongClick = { activeMenuPath = item.filePath },
                    )
                    DropdownMenu(
                        expanded = activeMenuPath == item.filePath,
                        onDismissRequest = { activeMenuPath = null },
                    ) {
                        if (showFindSimilar && onFindSimilar != null) {
                            DropdownMenuItem(
                                text = { Text("找更多相似") },
                                leadingIcon = { Icon(Icons.Default.ImageSearch, contentDescription = null) },
                                onClick = {
                                    activeMenuPath = null
                                    val target = item.filePath
                                    similarDialogTarget = target
                                    similarItems = emptyList()
                                    similarLoading = true
                                    scope.launch {
                                        similarItems = runCatching { onFindSimilar(target) }.getOrDefault(emptyList())
                                        similarLoading = false
                                    }
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("少推此类") },
                            leadingIcon = { Icon(Icons.Default.ThumbDownOffAlt, contentDescription = null) },
                            onClick = {
                                activeMenuPath = null
                                val target = item.filePath
                                onDislike(target)
                                scope.launch {
                                    val res = snackbarHostState.showSnackbar(
                                        message = "已减少推荐此类内容",
                                        actionLabel = "撤销",
                                        duration = SnackbarDuration.Short,
                                    )
                                    if (res == SnackbarResult.ActionPerformed) {
                                        onUndoDislike(target)
                                    }
                                }
                            },
                        )
                        if (onLocateDirectory != null) {
                            DropdownMenuItem(
                                text = { Text("定位到所在目录") },
                                leadingIcon = { Icon(Icons.Default.FolderOpen, contentDescription = null) },
                                onClick = {
                                    activeMenuPath = null
                                    onLocateDirectory(item.filePath.substringBeforeLast('/', ""))
                                },
                            )
                        }
                    }
                }
            }

            if (discoveryState.isLoadingMore) {
                item(key = "footer-loading-more", span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(LocalAlbumSpacing.Standard),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("正在加载更多…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemePreviewCard(
    card: CuratedThemeCard,
    onClick: () -> Unit,
) {
    val thumbPaths = remember(card.items) {
        card.items
            .sortedWith(compareByDescending<MediaItem> { it.qualityScore }.thenByDescending { it.capturedAt })
            .take(4)
            .map { it.thumbnailPath ?: it.filePath }
    }
    ElevatedCard(
        modifier = Modifier
            .width(196.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(LocalAlbumRadius.Section),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column {
            RecommendationThumbnailGrid(
                thumbnailPaths = thumbPaths,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f),
            )
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = card.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = card.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 精选推荐详情页：点击顶部主题卡后以 3 列缩略图网格展示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecommendationDetailScreen(
    recommendation: Recommendation,
    onBack: () -> Unit,
    onMediaClick: (List<MediaItem>, Int) -> Unit,
) {
    Scaffold(
        topBar = {
            LocalAlbumSubScreenTopBar(
                title = recommendation.albumName,
                subtitle = recommendation.reason,
                onBack = onBack,
            )
        },
    ) { padding ->
        if (recommendation.mediaItems.isEmpty()) {
            EmptyStateView(
                icon = Icons.Outlined.AutoAwesome,
                title = "该推荐没有媒体项",
                description = "当前推荐分组内暂无可展示的媒体文件。",
                modifier = Modifier.padding(padding),
            )
            return@Scaffold
        }

        val items = recommendation.mediaItems
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(LocalAlbumSpacing.XSmall),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(items.size, key = { index -> items[index].filePath }) { index ->
                val item = items[index]
                MediaGridCell(
                    item = item,
                    onClick = { onMediaClick(items, index) },
                )
            }
        }
    }
}

@Composable
private fun RecommendationThumbnailGrid(
    thumbnailPaths: List<String>,
    modifier: Modifier = Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(topStart = LocalAlbumRadius.Section, topEnd = LocalAlbumRadius.Section))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        if (thumbnailPaths.isEmpty()) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.3f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(36.dp),
            )
        } else if (thumbnailPaths.size == 1) {
            AsyncImage(
                model = coil.request.ImageRequest.Builder(context)
                    .data(MediaCoilModel.forPath(thumbnailPaths[0], ThumbnailIdentity.SIZE_GRID))
                    .crossfade(true)
                    .size(THUMB_REQUEST_SIZE_GRID)
                    .build(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else if (thumbnailPaths.size == 2) {
            Row(modifier = Modifier.fillMaxSize()) {
                thumbnailPaths.forEach { path ->
                    AsyncImage(
                        model = coil.request.ImageRequest.Builder(context)
                            .data(MediaCoilModel.forPath(path, ThumbnailIdentity.SIZE_GRID))
                            .crossfade(true)
                            .size(THUMB_REQUEST_SIZE_CARD)
                            .build(),
                        contentDescription = null,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                val rows = thumbnailPaths.take(4).chunked(2)
                rows.forEach { rowPaths ->
                    Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        rowPaths.forEach { path ->
                            AsyncImage(
                                model = coil.request.ImageRequest.Builder(context)
                                    .data(MediaCoilModel.forPath(path, ThumbnailIdentity.SIZE_GRID))
                                    .crossfade(true)
                                    .size(THUMB_REQUEST_SIZE_CARD)
                                    .build(),
                                contentDescription = null,
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                contentScale = ContentScale.Crop,
                            )
                        }
                        repeat(2 - rowPaths.size) {
                            Spacer(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            )
                        }
                    }
                }
                repeat(2 - rows.size) {
                    Spacer(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    )
                }
            }
        }
    }
}

