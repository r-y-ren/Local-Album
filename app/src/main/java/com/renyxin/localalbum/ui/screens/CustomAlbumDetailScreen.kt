package com.renyxin.localalbum.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOff
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.core.model.CustomAlbumNode
import com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.LoadingStateView
import com.renyxin.localalbum.ui.LocalAlbumSubScreenTopBar
import com.renyxin.localalbum.ui.THUMB_REQUEST_SIZE_COVER
import com.renyxin.localalbum.ui.components.CustomAlbumNameDialog
import com.renyxin.localalbum.ui.components.DisplayMenuOption
import com.renyxin.localalbum.ui.components.DisplayMenuSection
import com.renyxin.localalbum.ui.components.DisplayOptionsButton
import com.renyxin.localalbum.ui.components.MediaGridCell
import com.renyxin.localalbum.ui.components.MediaSelectionBottomBar
import com.renyxin.localalbum.ui.components.MediaSelectionTopBar
import com.renyxin.localalbum.ui.components.PickTargetCustomAlbumDialog
import com.renyxin.localalbum.ui.components.SelectionAction
import com.renyxin.localalbum.ui.components.TagPickerDialog
import com.renyxin.localalbum.ui.shareMultipleMediaFiles
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import java.io.File

/**
 * 自定义多级虚拟相册详情页：
 * - 上方以网格呈现子分类卡片（支持点击继续下钻与一键新建子分类）；
 * - 支持「含子分类全部 / 仅本级」切换与图片/视频过滤，全程 Room Paging 3 分页；
 * - 多选操作支持虚拟移出分类、虚拟移至其他分类、批量打标、收藏、移入回收站。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun CustomAlbumDetailScreen(
    albumId: Long,
    fallbackTitle: String,
    viewModel: AlbumViewModel,
    onBack: () -> Unit,
    onOpenChildAlbum: (CustomAlbumNode) -> Unit,
    onMediaClick: (MediaItem, MediaQueryContext.CustomAlbum) -> Unit,
) {
    val customTree by viewModel.customAlbumTree.collectAsStateWithLifecycle()
    val allUserTags by viewModel.userTags.collectAsStateWithLifecycle()

    val breadcrumbPath = remember(customTree, albumId) {
        CustomAlbumTreeBuilder.findPathToNode(customTree, albumId)
    }
    val currentNode = breadcrumbPath.lastOrNull()
    val title = currentNode?.name ?: fallbackTitle
    val children = currentNode?.children.orEmpty()

    val context = LocalContext.current
    var includeSubAlbums by rememberSaveable(albumId) { mutableStateOf(true) }
    var mediaFilter by rememberSaveable(albumId) { mutableStateOf(MediaFilter.ALL) }
    var gridColumns by rememberSaveable(albumId) { mutableIntStateOf(3) }
    val mediaType = when (mediaFilter) {
        MediaFilter.ALL -> null
        MediaFilter.IMAGES_ONLY -> MediaType.IMAGE
        MediaFilter.VIDEOS_ONLY -> MediaType.VIDEO
    }

    val effectiveIncludeSub = includeSubAlbums && children.isNotEmpty()
    val pagingFlow = remember(albumId, effectiveIncludeSub, mediaType) {
        viewModel.pagedCustomAlbumMedia(albumId, effectiveIncludeSub, mediaType)
    }
    val pagedItems = pagingFlow.collectAsLazyPagingItems()
    val loadedItems = pagedItems.itemSnapshotList.items

    var isSelectionMode by remember { mutableStateOf(false) }
    val selectedPaths = remember { mutableStateMapOf<String, Boolean>() }

    androidx.activity.compose.BackHandler(enabled = isSelectionMode) {
        selectedPaths.clear()
        isSelectionMode = false
    }
    var showMoreMenu by remember { mutableStateOf(false) }
    var showCreateChildDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showMoveParentDialog by remember { mutableStateOf(false) }
    var showDeleteAlbumDialog by remember { mutableStateOf(false) }
    var showMoveMediaDialog by remember { mutableStateOf(false) }
    var showBatchTagDialog by remember { mutableStateOf(false) }
    var showTrashConfirm by remember { mutableStateOf(false) }

    if (showCreateChildDialog) {
        CustomAlbumNameDialog(
            title = "新建子分类",
            subtitle = "将在「$title」下创建子分类。",
            confirmText = "创建",
            onConfirm = { newName -> viewModel.createCustomAlbum(newName, parentId = albumId) },
            onDismiss = { showCreateChildDialog = false },
        )
    }

    if (showRenameDialog) {
        CustomAlbumNameDialog(
            title = "重命名分类",
            initialName = title,
            confirmText = "保存",
            onConfirm = { newName -> viewModel.renameCustomAlbum(albumId, newName) },
            onDismiss = { showRenameDialog = false },
        )
    }

    if (showMoveParentDialog && currentNode != null) {
        val excluded = remember(currentNode) {
            buildSet {
                fun collect(n: CustomAlbumNode) {
                    add(n.albumId)
                    n.children.forEach(::collect)
                }
                collect(currentNode)
            }
        }
        PickTargetCustomAlbumDialog(
            title = "移动「$title」到…",
            customAlbumTree = customTree,
            excludedAlbumIds = excluded,
            allowRootOption = true,
            onSelect = { newParentId -> viewModel.moveCustomAlbum(albumId, newParentId) },
            onDismiss = { showMoveParentDialog = false },
        )
    }

    if (showDeleteAlbumDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteAlbumDialog = false },
            title = { Text("删除分类「$title」？") },
            text = {
                Text(
                    if (children.isNotEmpty()) {
                        "将删除本分类及其 ${currentNode?.childAlbumCount ?: children.size} 个子分类。"
                    } else {
                        "确认删除该分类？"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteCustomAlbum(albumId)
                        showDeleteAlbumDialog = false
                        onBack()
                    },
                ) { Text("删除分类", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAlbumDialog = false }) { Text("取消") }
            },
        )
    }

    if (showMoveMediaDialog && selectedPaths.isNotEmpty()) {
        val paths = selectedPaths.keys.toList()
        PickTargetCustomAlbumDialog(
            title = "将 ${paths.size} 项移至其他分类",
            customAlbumTree = customTree,
            excludedAlbumIds = setOf(albumId),
            allowRootOption = false,
            onSelect = { targetId ->
                if (targetId != null) {
                    viewModel.moveMediaBetweenCustomAlbums(
                        fromAlbumId = albumId,
                        toAlbumId = targetId,
                        filePaths = paths,
                        includeSubAlbums = effectiveIncludeSub,
                    )
                    selectedPaths.clear()
                    isSelectionMode = false
                }
            },
            onDismiss = { showMoveMediaDialog = false },
        )
    }

    if (showBatchTagDialog && selectedPaths.isNotEmpty()) {
        val paths = selectedPaths.keys.toList()
        TagPickerDialog(
            targetFilePaths = paths,
            allTags = allUserTags,
            loadInitialStates = viewModel::getBatchTagStates,
            onCreateTag = { name, color -> viewModel.createOrGetUserTag(name, color, false) },
            onApplyChanges = { added, removed ->
                viewModel.applyBatchTagChanges(paths, added, removed)
                selectedPaths.clear()
                isSelectionMode = false
            },
            onDismiss = { showBatchTagDialog = false },
        )
    }

    if (showTrashConfirm && selectedPaths.isNotEmpty()) {
        val paths = selectedPaths.keys.toList()
        AlertDialog(
            onDismissRequest = { showTrashConfirm = false },
            title = { Text("移入回收站") },
            text = { Text("确定将选中的 ${paths.size} 项移入回收站？如果只想从当前分类移除，请点击底栏的「移出分类」按钮。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteMediaItems(paths)
                        selectedPaths.clear()
                        isSelectionMode = false
                        showTrashConfirm = false
                    },
                ) { Text("移入回收站", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showTrashConfirm = false }) { Text("取消") }
            },
        )
    }

    Scaffold(
        topBar = {
            if (isSelectionMode) {
                val allLoadedSelected = loadedItems.isNotEmpty() && selectedPaths.size == loadedItems.size
                MediaSelectionTopBar(
                    selectedCount = selectedPaths.size,
                    onClose = {
                        isSelectionMode = false
                        selectedPaths.clear()
                    },
                    isAllSelected = allLoadedSelected,
                    onToggleSelectAll = if (loadedItems.isNotEmpty()) {
                        {
                            if (allLoadedSelected) {
                                selectedPaths.clear()
                            } else {
                                loadedItems.forEach { selectedPaths[it.filePath] = true }
                            }
                        }
                    } else {
                        null
                    },
                )
            } else {
                val crumbText = if (breadcrumbPath.size > 1) {
                    breadcrumbPath.joinToString(" / ") { it.name }
                } else {
                    "共 ${currentNode?.totalMediaCount ?: pagedItems.itemCount} 项"
                }
                LocalAlbumSubScreenTopBar(
                    title = title,
                    subtitle = crumbText,
                    onBack = onBack,
                    actions = {
                        DisplayOptionsButton(
                            icon = Icons.Default.GridView,
                            hasActiveIndicator = mediaFilter != MediaFilter.ALL || gridColumns != 3 || (children.isNotEmpty() && !includeSubAlbums),
                            sections = buildList {
                                if (children.isNotEmpty()) {
                                    add(
                                        DisplayMenuSection(
                                            title = "显示范围",
                                            options = listOf(
                                                DisplayMenuOption(
                                                    label = "含子分类",
                                                    selected = includeSubAlbums,
                                                    onClick = { includeSubAlbums = true },
                                                ),
                                                DisplayMenuOption(
                                                    label = "仅本级",
                                                    selected = !includeSubAlbums,
                                                    onClick = { includeSubAlbums = false },
                                                ),
                                            ),
                                        ),
                                    )
                                }
                                add(
                                    DisplayMenuSection(
                                        title = "媒体筛选",
                                        options = MediaFilter.entries.map { f ->
                                            DisplayMenuOption(
                                                label = f.label,
                                                selected = mediaFilter == f,
                                                onClick = { mediaFilter = f },
                                            )
                                        },
                                    ),
                                )
                                add(
                                    DisplayMenuSection(
                                        title = "网格列数",
                                        options = listOf(3, 4, 5).map { col ->
                                            DisplayMenuOption(
                                                label = "${col}列",
                                                selected = gridColumns == col,
                                                onClick = { gridColumns = col },
                                            )
                                        },
                                    ),
                                )
                            },
                        )
                        Box {
                            IconButton(onClick = { showMoreMenu = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                            }
                            DropdownMenu(
                                expanded = showMoreMenu,
                                onDismissRequest = { showMoreMenu = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("新建子分类") },
                                    onClick = {
                                        showMoreMenu = false
                                        showCreateChildDialog = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("重命名分类") },
                                    onClick = {
                                        showMoreMenu = false
                                        showRenameDialog = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("移动到其他分类…") },
                                    onClick = {
                                        showMoreMenu = false
                                        showMoveParentDialog = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("删除分类", color = MaterialTheme.colorScheme.error) },
                                    onClick = {
                                        showMoreMenu = false
                                        showDeleteAlbumDialog = true
                                    },
                                )
                            }
                        }
                    },
                )
            }
        },
        bottomBar = {
            if (isSelectionMode) {
                val paths = selectedPaths.keys.toList()
                val hasSelection = paths.isNotEmpty()
                MediaSelectionBottomBar(
                    actions = listOf(
                        SelectionAction(
                            label = "移出分类",
                            icon = Icons.Default.FolderOff,
                            contentDescription = "移出当前分类",
                            enabled = hasSelection,
                            onClick = {
                                viewModel.removeMediaFromCustomAlbum(
                                    albumId = albumId,
                                    filePaths = paths,
                                    includeSubAlbums = effectiveIncludeSub,
                                )
                                selectedPaths.clear()
                                isSelectionMode = false
                            },
                        ),
                        SelectionAction(
                            label = "移至分类",
                            icon = Icons.AutoMirrored.Filled.DriveFileMove,
                            contentDescription = "移至其他分类",
                            enabled = hasSelection,
                            onClick = { showMoveMediaDialog = true },
                        ),
                        SelectionAction(
                            label = "打标",
                            icon = Icons.AutoMirrored.Filled.Label,
                            contentDescription = "批量打标",
                            enabled = hasSelection,
                            onClick = { showBatchTagDialog = true },
                        ),
                        SelectionAction(
                            label = "删除",
                            icon = Icons.Default.Delete,
                            contentDescription = "移入回收站",
                            isDestructive = true,
                            enabled = hasSelection,
                            onClick = { showTrashConfirm = true },
                        ),
                        SelectionAction(
                            label = "收藏",
                            icon = Icons.Default.Favorite,
                            contentDescription = "收藏",
                            enabled = hasSelection,
                            onClick = {
                                viewModel.batchSetFavorite(paths, true)
                                selectedPaths.clear()
                                isSelectionMode = false
                            },
                        ),
                        SelectionAction(
                            label = "分享",
                            icon = Icons.Default.Share,
                            contentDescription = "批量分享",
                            enabled = hasSelection,
                            onClick = {
                                shareMultipleMediaFiles(context, paths)
                                selectedPaths.clear()
                                isSelectionMode = false
                            },
                        ),
                    ),
                )
            }
        },
    ) { padding ->
        val queryContext = remember(albumId, effectiveIncludeSub, mediaType) {
            MediaQueryContext.CustomAlbum(
                albumId = albumId,
                includeSubAlbums = effectiveIncludeSub,
                mediaType = mediaType,
            )
        }
        val safeColumns = gridColumns.coerceIn(3, 5)

        LazyVerticalGrid(
            columns = GridCells.Fixed(safeColumns),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            // 1. 子分类网格区（若有子分类）
            if (children.isNotEmpty()) {
                item(span = { GridItemSpan(safeColumns) }) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "子分类 (${children.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { showCreateChildDialog = true }) {
                                Text("+ 新建")
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        children.chunked(2).forEach { rowPair ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                rowPair.forEach { child ->
                                    CustomSubAlbumMiniCard(
                                        node = child,
                                        onClick = { onOpenChildAlbum(child) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (rowPair.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }

            // 2. 筛选控制条（含子分类开关 + 媒体类型过滤，窄屏可横向滚动）
            item(span = { GridItemSpan(safeColumns) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (children.isNotEmpty()) {
                        FilterChip(
                            selected = includeSubAlbums,
                            onClick = { includeSubAlbums = !includeSubAlbums },
                            label = {
                                Text(
                                    if (includeSubAlbums) "含子分类 (${currentNode?.totalMediaCount ?: 0})"
                                    else "仅本级 (${currentNode?.directMediaCount ?: 0})",
                                )
                            },
                        )
                    }
                    MediaFilter.entries.forEach { f ->
                        FilterChip(
                            selected = mediaFilter == f,
                            onClick = { mediaFilter = f },
                            label = { Text(f.label) },
                        )
                    }
                }
            }

            // 3. 空态与加载引导
            if (pagedItems.itemCount == 0) {
                item(span = { GridItemSpan(safeColumns) }) {
                    if (pagedItems.loadState.refresh is LoadState.Loading) {
                        LoadingStateView(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = LocalAlbumSpacing.Large),
                        )
                    } else {
                        EmptyStateView(
                            icon = Icons.Default.FolderOpen,
                            title = "该分类下暂无媒体",
                            description = if (mediaFilter == MediaFilter.ALL) {
                                "可在「照片」时间线、本地文件夹多选或大图查看器中点击「分类」把照片和视频加入此处。"
                            } else {
                                "「${mediaFilter.label}」条件下暂无可展示的媒体，可切换为显示全部类型。"
                            },
                            actionLabel = if (mediaFilter != MediaFilter.ALL) "显示全部类型" else null,
                            onAction = if (mediaFilter != MediaFilter.ALL) {
                                { mediaFilter = MediaFilter.ALL }
                            } else {
                                null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = LocalAlbumSpacing.Standard),
                        )
                    }
                }
            } else {
                items(
                    count = pagedItems.itemCount,
                    key = pagedItems.itemKey { it.filePath },
                ) { index ->
                    val item = pagedItems[index] ?: return@items
                    val isSelected = selectedPaths[item.filePath] == true
                    MediaGridCell(
                        item = item,
                        isSelected = isSelected,
                        inSelectionMode = isSelectionMode,
                        onClick = {
                            if (isSelectionMode) {
                                if (isSelected) {
                                    selectedPaths.remove(item.filePath)
                                    if (selectedPaths.isEmpty()) isSelectionMode = false
                                } else {
                                    selectedPaths[item.filePath] = true
                                }
                            } else {
                                onMediaClick(item, queryContext)
                            }
                        },
                        onLongClick = {
                            isSelectionMode = true
                            selectedPaths[item.filePath] = true
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomSubAlbumMiniCard(
    node: CustomAlbumNode,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val coverPath = node.displayCoverPaths.firstOrNull()
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(LocalAlbumRadius.Button),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LocalAlbumSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (coverPath != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(
                                com.renyxin.localalbum.core.storage.MediaCoilModel.forPath(
                                    coverPath,
                                    com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.SIZE_GRID,
                                ),
                            )
                            .size(THUMB_REQUEST_SIZE_COVER)
                            .allowRgb565(true)
                            .crossfade(false)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = if (node.isLeaf) Icons.Default.Folder else Icons.Default.FolderOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (node.children.isNotEmpty()) "${node.children.size} 子类 · ${node.totalMediaCount} 项"
                    else "${node.totalMediaCount} 项",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
