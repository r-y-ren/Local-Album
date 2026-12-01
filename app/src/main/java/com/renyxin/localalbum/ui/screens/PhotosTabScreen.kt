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
import androidx.compose.material.icons.automirrored.filled.Label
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
import com.renyxin.localalbum.core.model.SmartTagAvailability
import com.renyxin.localalbum.core.model.SmartTagKey
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.db.entity.LibraryPipelineState
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.edition.EditionSearchContribution
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.components.AddToCustomAlbumDialog
import com.renyxin.localalbum.ui.components.TagColorDot
import com.renyxin.localalbum.ui.components.TagManagerDialog
import com.renyxin.localalbum.ui.components.TagPickerDialog
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import java.io.File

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
    val userTags by viewModel.userTags.collectAsStateWithLifecycle()
    val smartTagAvailability by viewModel.smartTagAvailability.collectAsStateWithLifecycle()
    val customAlbumTree by viewModel.customAlbumTree.collectAsStateWithLifecycle()

    // 统一标签筛选态：自定义标签可多选叠加 + 可选 1 个智能标签 + 独立「隐藏截图」开关
    var selectedUserTagIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    var selectedSmartTagName by rememberSaveable { mutableStateOf<String?>(null) }
    var hideClutter by rememberSaveable { mutableStateOf(false) }
    // 0 表示自动按屏幕宽度适配，其余为手动指定的 3 / 4 / 5 / 6 列密度
    var gridColumnsPref by rememberSaveable { mutableIntStateOf(0) }

    var showTagManager by remember { mutableStateOf(false) }
    var batchTagPaths by remember { mutableStateOf<List<String>?>(null) }
    var batchAlbumPaths by remember { mutableStateOf<List<String>?>(null) }

    val selectedSmartTag = remember(selectedSmartTagName) {
        selectedSmartTagName?.let { runCatching { SmartTagKey.valueOf(it) }.getOrNull() }
    }
    val validUserTagIds = remember(selectedUserTagIds, userTags) {
        if (selectedUserTagIds.isEmpty()) emptyList()
        else {
            val existing = userTags.mapTo(HashSet()) { it.tagId }
            selectedUserTagIds.filter { it in existing }
        }
    }
    val hasActiveUnifiedFilter = validUserTagIds.isNotEmpty() || selectedSmartTag != null || hideClutter

    val activeSearchQuery = remember(validUserTagIds, selectedSmartTag, hideClutter) {
        MediaSearchQuery(
            text = "",
            mediaDomain = selectedSmartTag?.mediaDomain,
            onlyAigc = selectedSmartTag?.onlyAigc == true,
            excludeScreenshotsAndDocs = hideClutter,
            tagIds = validUserTagIds,
            tagMatchAll = true,
        )
    }

    if (showTagManager) {
        TagManagerDialog(
            tags = userTags,
            onCreateTag = { name, color, pinned -> viewModel.createOrGetUserTag(name, color, pinned) },
            onUpdateTag = { id, name, color, pinned -> viewModel.updateUserTagAndAwait(id, name, color, pinned) },
            onTogglePin = viewModel::setUserTagPinned,
            onDeleteTag = viewModel::deleteUserTag,
            onDismiss = { showTagManager = false },
        )
    }

    batchTagPaths?.let { paths ->
        TagPickerDialog(
            targetFilePaths = paths,
            allTags = userTags,
            loadInitialStates = viewModel::getBatchTagStates,
            onCreateTag = { name, color -> viewModel.createOrGetUserTag(name, color, false) },
            onApplyChanges = { added, removed -> viewModel.applyBatchTagChanges(paths, added, removed) },
            onDismiss = { batchTagPaths = null },
        )
    }

    batchAlbumPaths?.let { paths ->
        AddToCustomAlbumDialog(
            targetFilePaths = paths,
            customAlbumTree = customAlbumTree,
            loadInitialStates = viewModel::getBatchCustomAlbumStates,
            onCreateAlbum = { name, parentId, onCreated -> viewModel.createCustomAlbum(name, parentId, onCreated) },
            onApplyChanges = { added, removed -> viewModel.applyBatchCustomAlbumChanges(paths, added, removed) },
            onDismiss = { batchAlbumPaths = null },
        )
    }

    // Paging 3 是时间线唯一的媒体数据源，禁止维护全库 List 镜像。
    val pagedFlow = remember(hasActiveUnifiedFilter, activeSearchQuery) {
        if (!hasActiveUnifiedFilter) {
            viewModel.pagedMedia
        } else {
            viewModel.pagedSearch(activeSearchQuery)
        }
    }
    val pagedItems = pagedFlow.collectAsLazyPagingItems()

    var monthBuckets by remember { mutableStateOf<List<MediaDao.MonthBucket>>(emptyList()) }
    LaunchedEffect(activeSearchQuery, pagedItems.itemCount) {
        monthBuckets = viewModel.getTimelineMonthBuckets(
            mediaDomain = activeSearchQuery.mediaDomain,
            onlyAigc = activeSearchQuery.onlyAigc,
            excludeScreenshotsAndDocs = activeSearchQuery.excludeScreenshotsAndDocs,
            tagIds = activeSearchQuery.tagIds,
            tagMatchAll = activeSearchQuery.tagMatchAll,
        )
    }

    val contentMode = if (!hasActiveUnifiedFilter) {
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
            UnifiedHomeTagAndDensityBar(
                userTags = userTags,
                smartTagAvailability = smartTagAvailability,
                selectedUserTagIds = validUserTagIds,
                selectedSmartTag = selectedSmartTag,
                hideClutter = hideClutter,
                gridColumnsPref = gridColumnsPref,
                onClearAll = {
                    selectedUserTagIds = emptyList()
                    selectedSmartTagName = null
                    hideClutter = false
                },
                onToggleUserTag = { tagId ->
                    selectedUserTagIds = if (tagId in validUserTagIds) {
                        validUserTagIds - tagId
                    } else {
                        validUserTagIds + tagId
                    }
                },
                onToggleSmartTag = { key ->
                    selectedSmartTagName = if (selectedSmartTag == key) null else key.name
                },
                onToggleHideClutter = { hideClutter = !hideClutter },
                onCycleGridColumns = {
                    gridColumnsPref = when (gridColumnsPref) {
                        0 -> 3
                        3 -> 4
                        4 -> 5
                        5 -> 6
                        else -> 0
                    }
                },
                onOpenTagManager = { showTagManager = true },
            )
        }
    }

    // 筛选结果暂时为空时保留顶部统一标签条，方便一键取消或切回“全部”
    if (hasActiveUnifiedFilter &&
        pagedItems.itemCount == 0 &&
        pagedItems.loadState.refresh !is LoadState.Loading
    ) {
        val activeLabel = buildList {
            val tagNameById = userTags.associate { it.tagId to it.name }
            validUserTagIds.mapNotNull(tagNameById::get).forEach { add("#$it") }
            selectedSmartTag?.let { add(it.label) }
            if (hideClutter) add("隐藏截图")
        }.joinToString(" + ")
        Column(modifier = modifier.fillMaxSize()) {
            headerBlock()
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "「$activeLabel」条件下暂无媒体",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = {
                            selectedUserTagIds = emptyList()
                            selectedSmartTagName = null
                            hideClutter = false
                        },
                    ) {
                        Text("查看全部照片")
                    }
                }
            }
        }
        return
    }

    val viewerContext = remember(hasActiveUnifiedFilter, activeSearchQuery) {
        if (!hasActiveUnifiedFilter) {
            MediaQueryContext.Timeline
        } else {
            MediaQueryContext.Search(activeSearchQuery)
        }
    }

    // 顶部快捷入口卡片 + 统一标签快捷条 + 分页时间线网格（含快滚年月滑块与长按多选）
    com.renyxin.localalbum.ui.screen.PagedTimelineScreen(
        pagedItems = pagedItems,
        onItemClick = { item -> onMediaClick(item, viewerContext) },
        onThumbnailWindowChanged = viewModel::requestGridThumbnails,
        columnsOverride = gridColumnsPref.takeIf { it in 3..6 },
        monthBuckets = monthBuckets,
        enableMultiSelect = true,
        onBatchSetFavorite = viewModel::batchSetFavorite,
        onBatchTag = { paths -> batchTagPaths = paths },
        onBatchAddToAlbum = { paths -> batchAlbumPaths = paths },
        onBatchTrash = viewModel::deleteMediaItems,
        onBatchShare = { paths -> shareMultipleMediaFiles(context, paths) },
        modifier = modifier.fillMaxSize(),
        headerContent = { headerBlock() },
    )
}

@Composable
private fun UnifiedHomeTagAndDensityBar(
    userTags: List<UserTagDao.TagWithCount>,
    smartTagAvailability: SmartTagAvailability,
    selectedUserTagIds: List<Long>,
    selectedSmartTag: SmartTagKey?,
    hideClutter: Boolean,
    gridColumnsPref: Int,
    onClearAll: () -> Unit,
    onToggleUserTag: (Long) -> Unit,
    onToggleSmartTag: (SmartTagKey) -> Unit,
    onToggleHideClutter: () -> Unit,
    onCycleGridColumns: () -> Unit,
    onOpenTagManager: () -> Unit,
) {
    val availableSmartTags = remember(smartTagAvailability) {
        smartTagAvailability.availableHomeTags()
    }
    val isAllSelected = selectedUserTagIds.isEmpty() && selectedSmartTag == null && !hideClutter

    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item(key = "tag-all") {
            FilterChip(
                selected = isAllSelected,
                onClick = onClearAll,
                label = { Text("全部") },
            )
        }
        // 1. 用户自定义标签优先展示（置顶优先 + 频次排序），支持点击多选叠加
        items(userTags, key = { "utag-${it.tagId}" }) { tag ->
            val selected = tag.tagId in selectedUserTagIds
            FilterChip(
                selected = selected,
                onClick = { onToggleUserTag(tag.tagId) },
                label = {
                    Text(if (tag.mediaCount > 0) "${tag.name} ${tag.mediaCount}" else tag.name)
                },
                leadingIcon = {
                    TagColorDot(colorHex = tag.colorHex)
                },
            )
        }
        // 2. 智能标签（仅展示当前图库实际数量 > 0 的项，Lite 版和未扫描库零空芯片）
        items(availableSmartTags, key = { "stag-${it.name}" }) { key ->
            FilterChip(
                selected = selectedSmartTag == key,
                onClick = { onToggleSmartTag(key) },
                label = { Text(key.label) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                },
            )
        }
        // 3. 独立开关与工具芯片：隐藏截图（可与任意标签叠加）+ 密度 + 标签管理
        item(key = "hide-clutter") {
            FilterChip(
                selected = hideClutter,
                onClick = onToggleHideClutter,
                label = { Text("隐藏截图") },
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
        item(key = "manage-tags") {
            FilterChip(
                selected = false,
                onClick = onOpenTagManager,
                label = { Text("标签") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Label,
                        contentDescription = "管理自定义标签",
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
