package com.renyxin.localalbum.ui.screens

/**
 * 照片 Tab 区块（自 LocalAlbumApp.kt 纯 cut-paste 提取，行为不变）。
 *
 * 内容：时间线 + 顶部快捷入口卡片的照片 Tab（[PhotosTab]、[QuickAccessRow]、
 * [QuickAccessCard]）、手势引导浮层（[GestureGuideOverlay]）
 * 与冷启动恢复副作用（[RememberRestoreEffect]）。
 */
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SwipeLeft
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.edition.EditionSearchContribution
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.LoadingStateView
import com.renyxin.localalbum.ui.components.AddToCustomAlbumDialog
import com.renyxin.localalbum.ui.components.DisplayMenuOption
import com.renyxin.localalbum.ui.components.DisplayMenuSection
import com.renyxin.localalbum.ui.components.DisplayOptionsButton
import com.renyxin.localalbum.ui.components.PortableSyncStatusCard
import com.renyxin.localalbum.ui.components.TagColorDot
import com.renyxin.localalbum.ui.components.TagCreateEditDialog
import com.renyxin.localalbum.ui.components.TagPickerDialog
import com.renyxin.localalbum.ui.components.formatSyncProgressDetail
import com.renyxin.localalbum.ui.shareMultipleMediaFiles
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget
import com.renyxin.localalbum.ui.vm.AlbumViewModel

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
    onOpenTagsHub: () -> Unit = {},
    onOpenTagDetail: (Long, String) -> Unit = { _, _ -> },
    onSelectionModeChanged: (Boolean) -> Unit = {},
    quickAccessOrder: List<String> = SettingsStore.DEFAULT_QUICK_ACCESS_ORDER,
    onQuickAccessOrderChange: (List<String>) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val favoriteCount by viewModel.favoriteCount.collectAsStateWithLifecycle()
    val pipelineState by viewModel.libraryPipelineState.collectAsStateWithLifecycle()
    val userTags by viewModel.userTags.collectAsStateWithLifecycle()
    val smartTagAvailability by viewModel.smartTagAvailability.collectAsStateWithLifecycle()
    val customAlbumTree by viewModel.customAlbumTree.collectAsStateWithLifecycle()
    val libraryVolumes by viewModel.libraryVolumes.collectAsStateWithLifecycle()
    val activePortableSyncs by viewModel.activePortableSyncs.collectAsStateWithLifecycle()
    val hasOnlineExternalMedia by viewModel.hasOnlineExternalMedia.collectAsStateWithLifecycle()
    val dualBackedUpPaths by viewModel.dualBackedUpPaths.collectAsStateWithLifecycle()

    // 统一标签筛选态：自定义标签可多选叠加 + 可选 1 个智能标签 + 独立「隐藏截图与文档」开关
    var selectedUserTagIds by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    var selectedSmartTagName by rememberSaveable { mutableStateOf<String?>(null) }
    var hideClutter by rememberSaveable { mutableStateOf(false) }
    var selectedSourceScopeName by rememberSaveable {
        mutableStateOf(com.renyxin.localalbum.data.repo.MediaSourceScope.ALL.name)
    }
    // 0 表示自动按屏幕宽度适配，其余为手动指定的 3 / 4 / 5 / 6 列密度
    var gridColumnsPref by rememberSaveable { mutableIntStateOf(0) }
    var isTimelineSelecting by remember { mutableStateOf(false) }

    var editingTag by remember { mutableStateOf<UserTagDao.TagWithCount?>(null) }
    var deletingTag by remember { mutableStateOf<UserTagDao.TagWithCount?>(null) }
    var batchTagPaths by remember { mutableStateOf<List<String>?>(null) }
    var batchAlbumPaths by remember { mutableStateOf<List<String>?>(null) }
    var batchColdArchivePaths by remember { mutableStateOf<List<String>?>(null) }
    val onlineExternalVolumes = remember(libraryVolumes) { libraryVolumes.filter { it.isOnline } }

    val selectedSmartTag = remember(selectedSmartTagName) {
        selectedSmartTagName?.let { runCatching { SmartTagKey.valueOf(it) }.getOrNull() }
    }
    val selectedSourceScope = remember(selectedSourceScopeName) {
        runCatching {
            com.renyxin.localalbum.data.repo.MediaSourceScope.valueOf(selectedSourceScopeName)
        }.getOrDefault(com.renyxin.localalbum.data.repo.MediaSourceScope.ALL)
    }
    val validUserTagIds = remember(selectedUserTagIds, userTags) {
        if (selectedUserTagIds.isEmpty()) emptyList()
        else {
            val existing = userTags.mapTo(HashSet()) { it.tagId }
            selectedUserTagIds.filter { it in existing }
        }
    }
    val hasActiveUnifiedFilter = validUserTagIds.isNotEmpty() ||
        selectedSmartTag != null ||
        hideClutter ||
        selectedSourceScope != com.renyxin.localalbum.data.repo.MediaSourceScope.ALL

    // 首页已选标签或隐藏截图时，按系统返回键一键退回「全部」
    BackHandler(enabled = hasActiveUnifiedFilter && !isTimelineSelecting) {
        selectedUserTagIds = emptyList()
        selectedSmartTagName = null
        hideClutter = false
        selectedSourceScopeName = com.renyxin.localalbum.data.repo.MediaSourceScope.ALL.name
    }

    val activeSearchQuery = remember(validUserTagIds, selectedSmartTag, hideClutter, selectedSourceScope) {
        MediaSearchQuery(
            text = "",
            mediaDomain = selectedSmartTag?.mediaDomain,
            onlyAigc = selectedSmartTag?.onlyAigc == true,
            excludeScreenshotsAndDocs = hideClutter,
            tagIds = validUserTagIds,
            tagMatchAll = true,
            sourceScope = selectedSourceScope,
        )
    }

    editingTag?.let { target ->
        TagCreateEditDialog(
            title = "编辑标签",
            confirmText = "保存",
            initialName = target.name,
            initialColorHex = target.colorHex,
            initialPinned = target.pinned,
            onSubmit = { name, color, pinned ->
                viewModel.updateUserTagAndAwait(target.tagId, name, color, pinned)
            },
            onDismiss = { editingTag = null },
        )
    }

    deletingTag?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingTag = null },
            title = { Text("删除标签「${target.name}」？") },
            text = { Text("将移除该标签与 ${target.mediaCount} 项媒体的关联。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteUserTag(target.tagId)
                        selectedUserTagIds = selectedUserTagIds - target.tagId
                        deletingTag = null
                    },
                ) { Text("删除标签", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingTag = null }) { Text("取消") }
            },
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

    batchColdArchivePaths?.let { paths ->
        com.renyxin.localalbum.ui.screens.settings.ColdArchiveMigrationDialog(
            onlineVolumes = onlineExternalVolumes,
            initialLocalPaths = paths,
            onDismiss = { batchColdArchivePaths = null },
            onConfirm = { localPaths, targetLibraryId, targetSubdir, cleanupPolicy ->
                batchColdArchivePaths = null
                viewModel.coldArchiveLocalPathsToVolume(
                    localPaths = localPaths,
                    targetLibraryId = targetLibraryId,
                    targetSubdir = targetSubdir,
                    cleanupPolicy = cleanupPolicy,
                )
            },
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
            sourceScope = activeSearchQuery.sourceScope,
        )
    }

    val contentMode = if (!hasActiveUnifiedFilter) {
        resolveHomeContentMode(
            pipelineState = pipelineState,
            itemCount = pagedItems.itemCount,
            refresh = pagedItems.loadState.refresh.toHomeRefreshState(),
            hasActiveExternalSync = activePortableSyncs.isNotEmpty(),
        )
    } else {
        HomeContentMode.GRID
    }

    when (contentMode) {
        HomeContentMode.GRID -> Unit
        HomeContentMode.SYNCING_EXTERNAL -> {
            ExternalSyncingState(
                activeSyncs = activePortableSyncs,
                onNavigateToSettings = onNavigateToSettings,
                modifier = modifier,
            )
            return
        }
        HomeContentMode.BUILDING -> {
            HomeBuildingState(pipelineState = pipelineState, modifier = modifier)
            return
        }
        HomeContentMode.LOADING -> {
            LoadingStateView(
                message = "正在加载时间线…",
                modifier = modifier,
            )
            return
        }
        HomeContentMode.ERROR -> {
            val error = (pagedItems.loadState.refresh as? LoadState.Error)?.error
            EmptyStateView(
                icon = Icons.Outlined.PhotoLibrary,
                title = "加载失败",
                description = error?.message ?: "未知错误",
                modifier = modifier,
            )
            return
        }
        HomeContentMode.EMPTY -> {
            EmptyStateView(
                icon = Icons.Outlined.PhotoLibrary,
                title = "暂无媒体文件",
                description = "请在设置中添加本地扫描目录，或挂载外置硬盘 / NAS 便携库。",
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
                order = quickAccessOrder,
                onOrderChange = onQuickAccessOrderChange,
                onNavigateToSearch = onNavigateToSearch,
                onNavigateToFavorites = onNavigateToFavorites,
                onNavigateToDuplicate = onNavigateToDuplicate,
                onNavigateToEditionDestination = onNavigateToEditionDestination,
                onNavigateToRecommendations = onNavigateToRecommendations,
            )
            activePortableSyncs.forEach { sync ->
                PortableSyncStatusCard(
                    progress = sync,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = LocalAlbumSpacing.Medium, vertical = 4.dp)
                        .testTag("home_portable_sync_banner_${sync.libraryId}"),
                )
            }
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
                    selectedSourceScopeName = com.renyxin.localalbum.data.repo.MediaSourceScope.ALL.name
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
                onSelectGridColumns = { gridColumnsPref = it },
                onOpenTagsHub = onOpenTagsHub,
                onOpenTagDetail = onOpenTagDetail,
                onEditTag = { editingTag = it },
                onTogglePinTag = viewModel::setUserTagPinned,
                onDeleteTag = { deletingTag = it },
            )
            if (libraryVolumes.isNotEmpty() ||
                hasOnlineExternalMedia ||
                selectedSourceScope != com.renyxin.localalbum.data.repo.MediaSourceScope.ALL
            ) {
                // 非滚动 Row：避免与 UnifiedHomeTagAndDensityBar 的 hasHorizontalScrollAxis() 锚点冲突
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = LocalAlbumSpacing.Medium, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterChip(
                        selected = selectedSourceScope == com.renyxin.localalbum.data.repo.MediaSourceScope.ALL,
                        onClick = {
                            selectedSourceScopeName =
                                com.renyxin.localalbum.data.repo.MediaSourceScope.ALL.name
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Storage,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                        },
                        label = { Text("全部来源", maxLines = 1, softWrap = false) },
                        modifier = Modifier.testTag("source_scope_all"),
                    )
                    FilterChip(
                        selected = selectedSourceScope == com.renyxin.localalbum.data.repo.MediaSourceScope.LOCAL_ONLY,
                        onClick = {
                            selectedSourceScopeName =
                                com.renyxin.localalbum.data.repo.MediaSourceScope.LOCAL_ONLY.name
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Smartphone,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                        },
                        label = { Text("仅本机", maxLines = 1, softWrap = false) },
                        modifier = Modifier.testTag("source_scope_local"),
                    )
                    FilterChip(
                        selected = selectedSourceScope == com.renyxin.localalbum.data.repo.MediaSourceScope.EXTERNAL_ONLY,
                        onClick = {
                            selectedSourceScopeName =
                                com.renyxin.localalbum.data.repo.MediaSourceScope.EXTERNAL_ONLY.name
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.SdStorage,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                        },
                        label = { Text("仅外置", maxLines = 1, softWrap = false) },
                        modifier = Modifier.testTag("source_scope_external"),
                    )
                }
            }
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
            when (selectedSourceScope) {
                com.renyxin.localalbum.data.repo.MediaSourceScope.LOCAL_ONLY -> add("仅本机")
                com.renyxin.localalbum.data.repo.MediaSourceScope.EXTERNAL_ONLY -> add("仅外置")
                com.renyxin.localalbum.data.repo.MediaSourceScope.ALL -> Unit
            }
        }.joinToString(" + ")
        Column(modifier = modifier.fillMaxSize()) {
            headerBlock()
            EmptyStateView(
                icon = Icons.Outlined.PhotoLibrary,
                title = "「$activeLabel」条件下暂无媒体",
                description = "当前筛选条件下没有匹配的媒体，可调整顶部标签或查看全部照片。",
                actionLabel = "查看全部照片",
                onAction = {
                    selectedUserTagIds = emptyList()
                    selectedSmartTagName = null
                    hideClutter = false
                    selectedSourceScopeName = com.renyxin.localalbum.data.repo.MediaSourceScope.ALL.name
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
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

    // 顶部快捷入口卡片 + 统一标签快捷条 + 固定右侧显示菜单 + 分页时间线网格（含快滚年月滑块与长按多选）
    com.renyxin.localalbum.ui.screen.PagedTimelineScreen(
        pagedItems = pagedItems,
        onItemClick = { item -> onMediaClick(item, viewerContext) },
        onThumbnailWindowChanged = viewModel::requestGridThumbnails,
        columnsOverride = gridColumnsPref.takeIf { it in 3..6 },
        monthBuckets = monthBuckets,
        dualBackedUpPaths = dualBackedUpPaths,
        enableMultiSelect = true,
        showSelectAll = false,
        onSelectionModeChanged = { selecting ->
            isTimelineSelecting = selecting
            onSelectionModeChanged(selecting)
        },
        onBatchSetFavorite = viewModel::batchSetFavorite,
        onBatchTag = { paths -> batchTagPaths = paths },
        onBatchAddToAlbum = { paths -> batchAlbumPaths = paths },
        onBatchTrash = viewModel::deleteMediaItems,
        onBatchShare = { paths -> shareMultipleMediaFiles(context, paths) },
        onBatchColdArchive = if (onlineExternalVolumes.isNotEmpty()) {
            { localPaths -> batchColdArchivePaths = localPaths }
        } else {
            null
        },
        modifier = modifier.fillMaxSize(),
        headerContent = { headerBlock() },
    )
}

@OptIn(ExperimentalFoundationApi::class)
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
    onSelectGridColumns: (Int) -> Unit,
    onOpenTagsHub: () -> Unit,
    onOpenTagDetail: (Long, String) -> Unit,
    onEditTag: (UserTagDao.TagWithCount) -> Unit,
    onTogglePinTag: (Long, Boolean) -> Unit,
    onDeleteTag: (UserTagDao.TagWithCount) -> Unit,
) {
    val availableSmartTags = remember(smartTagAvailability) {
        smartTagAvailability.availableHomeTags()
    }
    val isAllSelected = selectedUserTagIds.isEmpty() && selectedSmartTag == null && !hideClutter

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = LocalAlbumSpacing.XSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = LocalAlbumSpacing.Medium, end = LocalAlbumSpacing.XSmall),
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            item(key = "tag-all") {
                FilterChip(
                    selected = isAllSelected,
                    onClick = onClearAll,
                    label = { Text("全部") },
                )
            }
            // 1. 用户自定义标签（置顶优先），单击原地筛选，长按弹出详情/编辑/置顶/删除菜单
            items(userTags, key = { "utag-${it.tagId}" }) { tag ->
                val selected = tag.tagId in selectedUserTagIds
                var menuExpanded by remember { mutableStateOf(false) }
                val interactionSource = remember { MutableInteractionSource() }
                val pillShape = RoundedCornerShape(LocalAlbumRadius.Compact)
                Box {
                    Box(
                        modifier = Modifier
                            .widthIn(min = LocalAlbumTouchTarget.MinSize)
                            .heightIn(min = LocalAlbumTouchTarget.MinSize)
                            .combinedClickable(
                                interactionSource = interactionSource,
                                indication = null,
                                onClick = { onToggleUserTag(tag.tagId) },
                                onLongClick = { menuExpanded = true },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = pillShape,
                            color = if (selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surface
                            },
                            border = if (selected) {
                                null
                            } else {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            },
                            modifier = Modifier
                                .height(32.dp)
                                .clip(pillShape)
                                .indication(interactionSource, LocalIndication.current),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                TagColorDot(colorHex = tag.colorHex)
                                Text(
                                    text = if (tag.mediaCount > 0) "${tag.name} ${tag.mediaCount}" else tag.name,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("查看标签详情") },
                            onClick = {
                                menuExpanded = false
                                onOpenTagDetail(tag.tagId, tag.name)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("编辑标签") },
                            onClick = {
                                menuExpanded = false
                                onEditTag(tag)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(if (tag.pinned) "取消首页置顶" else "置顶到首页") },
                            onClick = {
                                menuExpanded = false
                                onTogglePinTag(tag.tagId, !tag.pinned)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("删除标签", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                menuExpanded = false
                                onDeleteTag(tag)
                            },
                        )
                    }
                }
            }
            // 2. 智能标签（仅展示当前图库实际数量 > 0 的项，Lite 版零空芯片）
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
            // 3. 跳转相册「标签」整理中心
            item(key = "manage-tags") {
                FilterChip(
                    selected = false,
                    onClick = onOpenTagsHub,
                    label = { Text("标签页") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Label,
                            contentDescription = "进入标签页",
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )
            }
        }

        // 右侧固定统一「显示方式」按钮：收拢网格密度、隐藏截图开关与标签管理入口
        DisplayOptionsButton(
            icon = Icons.Default.GridView,
            hasActiveIndicator = hideClutter || gridColumnsPref in 3..6,
            sections = listOf(
                DisplayMenuSection(
                    title = "网格列数",
                    options = listOf(
                        DisplayMenuOption("自动", gridColumnsPref == 0) { onSelectGridColumns(0) },
                        DisplayMenuOption("3列", gridColumnsPref == 3) { onSelectGridColumns(3) },
                        DisplayMenuOption("4列", gridColumnsPref == 4) { onSelectGridColumns(4) },
                        DisplayMenuOption("5列", gridColumnsPref == 5) { onSelectGridColumns(5) },
                        DisplayMenuOption("6列", gridColumnsPref == 6) { onSelectGridColumns(6) },
                    ),
                ),
                DisplayMenuSection(
                    title = "显示过滤",
                    options = listOf(
                        DisplayMenuOption(
                            label = "隐藏截图与文档",
                            selected = hideClutter,
                            onClick = onToggleHideClutter,
                        ),
                    ),
                ),
                DisplayMenuSection(
                    title = "标签",
                    options = listOf(
                        DisplayMenuOption(
                            label = "管理全部标签",
                            selected = false,
                            icon = Icons.AutoMirrored.Filled.Label,
                            onClick = onOpenTagsHub,
                        ),
                    ),
                ),
            ),
            modifier = Modifier.padding(end = LocalAlbumSpacing.XSmall),
        )
    }
}

internal enum class HomeRefreshState { LOADING, ERROR, NOT_LOADING }

internal enum class HomeContentMode { GRID, SYNCING_EXTERNAL, BUILDING, LOADING, ERROR, EMPTY }

/** 已加载项目最高优先；外置库首次同步中优先展示同步进度而非空态。 */
internal fun resolveHomeContentMode(
    pipelineState: LibraryPipelineState,
    itemCount: Int,
    refresh: HomeRefreshState,
    hasActiveExternalSync: Boolean = false,
): HomeContentMode = when {
    itemCount > 0 -> HomeContentMode.GRID
    hasActiveExternalSync -> HomeContentMode.SYNCING_EXTERNAL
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

@Composable
private fun ExternalSyncingState(
    activeSyncs: List<com.renyxin.localalbum.core.portable.PortableSyncProgress>,
    onNavigateToSettings: () -> Unit,
    modifier: Modifier,
) {
    val primary = activeSyncs.firstOrNull()
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = LocalAlbumSpacing.Large),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(LocalAlbumSpacing.XSmall))
            Text(
                text = if (primary != null) "正在同步「${primary.alias}」" else "正在同步外置库索引",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            if (primary != null) {
                Text(
                    text = primary.stageLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                )
                val detail = formatSyncProgressDetail(primary)
                if (detail.isNotEmpty()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (primary.totalBytes > 0L || primary.totalShards > 0) {
                    LinearProgressIndicator(
                        progress = { primary.fraction },
                        modifier = Modifier
                            .fillMaxWidth(0.75f)
                            .padding(top = 4.dp),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth(0.75f)
                            .padding(top = 4.dp),
                    )
                }
            }
            Text(
                text = "照片目录同步完成后会立刻显示，随后在后台补齐人脸与语义搜索索引。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            TextButton(onClick = onNavigateToSettings) {
                Text("管理外置卷")
            }
        }
    }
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
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(LocalAlbumSpacing.Large),
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(LocalAlbumSpacing.Standard))
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(LocalAlbumSpacing.Small))
            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * 顶部快捷入口横向卡片行，支持长按卡片后左右拖动调整显示顺序。
 */
@Composable
internal fun QuickAccessRow(
    favoritesCount: Int,
    order: List<String> = SettingsStore.DEFAULT_QUICK_ACCESS_ORDER,
    onOrderChange: (List<String>) -> Unit = {},
    onNavigateToSearch: () -> Unit,
    onNavigateToFavorites: () -> Unit,
    onNavigateToDuplicate: () -> Unit,
    onNavigateToEditionDestination: (String) -> Unit,
    onNavigateToRecommendations: () -> Unit,
) {
    val visibleSyncedOrder = remember(order) {
        SettingsStore.normalizeQuickAccessOrder(order).filter { key ->
            key != SettingsStore.QUICK_ACCESS_EDITION_PRIMARY ||
                EditionUiContribution.hasPrimaryQuickAccessEntry
        }
    }
    var lastSyncedOrder by remember { mutableStateOf(visibleSyncedOrder) }
    var localOrder by remember { mutableStateOf(visibleSyncedOrder) }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var draggedDistancePx by remember { mutableFloatStateOf(0f) }
    var orderAtDragStart by remember { mutableStateOf<List<String>?>(null) }

    LaunchedEffect(visibleSyncedOrder, draggingKey) {
        if (draggingKey == null && visibleSyncedOrder != lastSyncedOrder) {
            localOrder = visibleSyncedOrder
            lastSyncedOrder = visibleSyncedOrder
        }
    }

    val scrollState = androidx.compose.foundation.lazy.rememberLazyListState()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val latestOnOrderChange by rememberUpdatedState(onOrderChange)

    fun trySwapDraggedItem() {
        val key = draggingKey ?: return
        val layoutInfo = scrollState.layoutInfo
        val currentItem = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        val fromIdx = localOrder.indexOf(key)
        if (fromIdx !in localOrder.indices || fromIdx != currentItem.index) return
        val draggedCenter = currentItem.offset + draggedDistancePx + currentItem.size / 2f
        val target = when {
            draggedDistancePx > 0f -> {
                layoutInfo.visibleItemsInfo
                    .filter { it.index > currentItem.index && draggedCenter > it.offset + it.size * 0.5f }
                    .maxByOrNull { it.index }
            }
            draggedDistancePx < 0f -> {
                layoutInfo.visibleItemsInfo
                    .filter { it.index < currentItem.index && draggedCenter < it.offset + it.size * 0.5f }
                    .minByOrNull { it.index }
            }
            else -> null
        } ?: return

        val targetKey = target.key as? String ?: return
        val toIdx = localOrder.indexOf(targetKey)
        if (toIdx !in localOrder.indices || fromIdx == toIdx) return

        val savedFirstIndex = scrollState.firstVisibleItemIndex
        val savedFirstOffset = scrollState.firstVisibleItemScrollOffset
        val shouldKeepAnchor = fromIdx == savedFirstIndex || toIdx == savedFirstIndex
        val slotDeltaPx = (target.offset - currentItem.offset).toFloat()

        localOrder = SettingsStore.reorderQuickAccessOrder(localOrder, fromIdx, toIdx)
        draggedDistancePx -= slotDeltaPx
        if (shouldKeepAnchor) {
            scrollState.requestScrollToItem(savedFirstIndex, savedFirstOffset)
        }
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    val edgeZonePx = with(density) { 48.dp.toPx() }
    val maxStepPx = with(density) { 10.dp.toPx() }
    val isEdgeScrolling by remember(edgeZonePx) {
        derivedStateOf {
            val activeKey = draggingKey ?: return@derivedStateOf false
            val layoutInfo = scrollState.layoutInfo
            val currentItem = layoutInfo.visibleItemsInfo.firstOrNull { it.key == activeKey }
                ?: return@derivedStateOf false
            val itemLeft = currentItem.offset - layoutInfo.viewportStartOffset + draggedDistancePx
            val itemRight = itemLeft + currentItem.size
            val viewportWidth = layoutInfo.viewportSize.width.toFloat()
            (itemRight > viewportWidth - edgeZonePx && scrollState.canScrollForward) ||
                (itemLeft < edgeZonePx && scrollState.canScrollBackward)
        }
    }

    LaunchedEffect(draggingKey, isEdgeScrolling) {
        val activeKey = draggingKey ?: return@LaunchedEffect
        if (!isEdgeScrolling) return@LaunchedEffect
        while (draggingKey == activeKey && isEdgeScrolling) {
            withFrameNanos { }
            val layoutInfo = scrollState.layoutInfo
            val currentItem = layoutInfo.visibleItemsInfo.firstOrNull { it.key == activeKey }
                ?: continue
            val itemLeft = currentItem.offset - layoutInfo.viewportStartOffset + draggedDistancePx
            val itemRight = itemLeft + currentItem.size
            val viewportWidth = layoutInfo.viewportSize.width.toFloat()
            val delta = when {
                itemRight > viewportWidth - edgeZonePx && scrollState.canScrollForward -> {
                    val ratio = ((itemRight - (viewportWidth - edgeZonePx)) / edgeZonePx).coerceIn(0.2f, 1f)
                    maxStepPx * ratio
                }
                itemLeft < edgeZonePx && scrollState.canScrollBackward -> {
                    val ratio = ((edgeZonePx - itemLeft) / edgeZonePx).coerceIn(0.2f, 1f)
                    -maxStepPx * ratio
                }
                else -> 0f
            }
            if (delta != 0f) {
                val consumed = scrollState.scrollBy(delta)
                if (consumed != 0f) {
                    draggedDistancePx += consumed
                    trySwapDraggedItem()
                }
            }
        }
    }

    LazyRow(
        state = scrollState,
        userScrollEnabled = draggingKey == null,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("quick_access_row")
            .pointerInput(scrollState) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { downOffset ->
                        val layoutInfo = scrollState.layoutInfo
                        val pointerContentX = downOffset.x + layoutInfo.viewportStartOffset
                        val hit = layoutInfo.visibleItemsInfo.firstOrNull { info ->
                            pointerContentX >= info.offset && pointerContentX <= (info.offset + info.size)
                        }
                        val hitKey = hit?.key as? String
                        if (hitKey != null && hitKey in localOrder) {
                            draggingKey = hitKey
                            draggedDistancePx = 0f
                            orderAtDragStart = localOrder
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                    },
                    onDrag = { change, dragAmount ->
                        if (draggingKey != null) {
                            change.consume()
                            draggedDistancePx += dragAmount.x
                            trySwapDraggedItem()
                        }
                    },
                    onDragEnd = {
                        if (draggingKey != null) {
                            val finalOrder = localOrder
                            val startOrder = orderAtDragStart
                            draggingKey = null
                            draggedDistancePx = 0f
                            orderAtDragStart = null
                            if (startOrder != null && finalOrder != startOrder) {
                                latestOnOrderChange(finalOrder)
                            }
                        }
                    },
                    onDragCancel = {
                        if (draggingKey != null) {
                            val finalOrder = localOrder
                            val startOrder = orderAtDragStart
                            draggingKey = null
                            draggedDistancePx = 0f
                            orderAtDragStart = null
                            if (startOrder != null && finalOrder != startOrder) {
                                latestOnOrderChange(finalOrder)
                            }
                        }
                    },
                )
            },
        contentPadding = PaddingValues(
            horizontal = LocalAlbumSpacing.Medium,
            vertical = LocalAlbumSpacing.Small,
        ),
        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
    ) {
        items(
            items = localOrder,
            key = { it },
        ) { key ->
            val isDragging = key == draggingKey
            val scale by animateFloatAsState(
                targetValue = if (isDragging) 1.06f else 1f,
                label = "quick_access_drag_scale",
            )
            val clickEnabled = draggingKey == null
            Box(
                modifier = Modifier
                    .testTag("quick_access_card_$key")
                    .zIndex(if (isDragging) 1f else 0f)
                    .then(if (isDragging) Modifier else Modifier.animateItem())
                    .graphicsLayer {
                        translationX = if (isDragging) draggedDistancePx else 0f
                        scaleX = scale
                        scaleY = scale
                    },
            ) {
                when (key) {
                    SettingsStore.QUICK_ACCESS_FAVORITES -> QuickAccessCard(
                        icon = Icons.Filled.Favorite,
                        title = "收藏",
                        subtitle = if (favoritesCount > 0) "$favoritesCount 张" else "查看收藏",
                        onClick = { if (clickEnabled) onNavigateToFavorites() },
                        isDragging = isDragging,
                        enabled = clickEnabled,
                    )
                    SettingsStore.QUICK_ACCESS_RECOMMENDATIONS -> QuickAccessCard(
                        icon = Icons.Filled.AutoAwesome,
                        title = "精选",
                        subtitle = "智能推荐",
                        onClick = { if (clickEnabled) onNavigateToRecommendations() },
                        isDragging = isDragging,
                        enabled = clickEnabled,
                    )
                    SettingsStore.QUICK_ACCESS_DUPLICATE -> QuickAccessCard(
                        icon = Icons.Filled.CleaningServices,
                        title = "重复照片",
                        subtitle = "清理重复",
                        onClick = { if (clickEnabled) onNavigateToDuplicate() },
                        isDragging = isDragging,
                        enabled = clickEnabled,
                    )
                    SettingsStore.QUICK_ACCESS_EDITION_PRIMARY -> EditionUiContribution.primaryQuickAccessEntry(
                        onNavigate = onNavigateToEditionDestination,
                        isDragging = isDragging,
                        onClickEnabled = clickEnabled,
                    )
                    SettingsStore.QUICK_ACCESS_SEARCH -> QuickAccessCard(
                        icon = Icons.Filled.Search,
                        title = "搜索",
                        subtitle = EditionSearchContribution.quickAccessSubtitle,
                        onClick = { if (clickEnabled) onNavigateToSearch() },
                        isDragging = isDragging,
                        enabled = clickEnabled,
                    )
                }
            }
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
    isDragging: Boolean = false,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(width = 108.dp, height = 108.dp),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        color = if (isDragging) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        tonalElevation = if (isDragging) 4.dp else 1.dp,
        shadowElevation = if (isDragging) 10.dp else 0.dp,
        border = if (isDragging) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(LocalAlbumSpacing.Medium),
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
        onClick = onDismiss,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.XSmall),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = LocalAlbumSpacing.Medium, end = LocalAlbumSpacing.XSmall, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(34.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.SwipeLeft,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Spacer(Modifier.width(LocalAlbumSpacing.Small))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "左右滑动切换媒体",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "双指捏合或双击缩放 · 轻触关闭提示",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(LocalAlbumTouchTarget.MinSize),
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
