package com.renyxin.localalbum.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.automirrored.filled.LabelOff
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.model.SmartTagKey
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.ui.components.DisplayMenuOption
import com.renyxin.localalbum.ui.components.DisplayMenuSection
import com.renyxin.localalbum.ui.components.DisplayOptionsButton
import com.renyxin.localalbum.ui.components.MediaSelectionBottomBar
import com.renyxin.localalbum.ui.components.MediaSelectionTopBar
import com.renyxin.localalbum.ui.components.SelectionAction
import com.renyxin.localalbum.ui.components.TagColorDot
import com.renyxin.localalbum.ui.components.TagCreateEditDialog
import com.renyxin.localalbum.ui.shareMultipleMediaFiles
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * 独立全功能标签详情页（支持用户自定义标签与只读智能标签）：
 * - 完整返回导航（顶栏返回 + BackHandler 优先退出多选）；
 * - 统一「显示方式」菜单（媒体类型筛选 + 网格列数）；
 * - 自定义标签支持编辑（改名/改色/置顶）、置顶切换与删除（删除后自动安全返回）；
 * - 长按多选底部操作栏支持移出当前标签、批量打标、加入分类、移入回收站、收藏、分享。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun TagDetailScreen(
    tagId: Long?,
    smartTagKey: SmartTagKey?,
    fallbackName: String,
    viewModel: AlbumViewModel,
    onBack: () -> Unit,
    onMediaClick: (MediaItem, MediaQueryContext) -> Unit,
    onBatchTag: (List<String>) -> Unit,
    onBatchAddToAlbum: (List<String>) -> Unit,
) {
    val context = LocalContext.current
    val userTags by viewModel.userTags.collectAsStateWithLifecycle()
    val smartTagAvailability by viewModel.smartTagAvailability.collectAsStateWithLifecycle()

    val isCustomTag = tagId != null
    val currentTag = remember(userTags, tagId) {
        tagId?.let { id -> userTags.firstOrNull { it.tagId == id } }
    }

    // 一次性返回保护：防止删除标签后 AnimatedContent 退场期间 LaunchedEffect 再次触发二次 pop
    var hasNavigatedBack by remember(tagId, smartTagKey) { mutableStateOf(false) }
    fun exitOnce() {
        if (!hasNavigatedBack) {
            hasNavigatedBack = true
            onBack()
        }
    }

    // 外部或页内删除当前自定义标签后自动安全退回上一页，避免停留在无效空页
    var sawTag by remember(tagId) { mutableStateOf(false) }
    LaunchedEffect(currentTag, isCustomTag) {
        if (!isCustomTag) return@LaunchedEffect
        if (currentTag != null) {
            sawTag = true
        } else if (sawTag) {
            exitOnce()
        }
    }

    val stateKey = remember(tagId, smartTagKey) {
        tagId?.let { "utag:$it" } ?: "stag:${smartTagKey?.name.orEmpty()}"
    }
    var mediaFilter by rememberSaveable(stateKey) { mutableStateOf(MediaFilter.ALL) }
    var gridColumnsPref by rememberSaveable(stateKey) { mutableIntStateOf(0) }

    val mediaType = when (mediaFilter) {
        MediaFilter.ALL -> null
        MediaFilter.IMAGES_ONLY -> MediaType.IMAGE
        MediaFilter.VIDEOS_ONLY -> MediaType.VIDEO
    }
    val searchQuery = remember(tagId, smartTagKey, mediaType) {
        MediaSearchQuery(
            text = "",
            mediaType = mediaType,
            mediaDomain = smartTagKey?.mediaDomain,
            onlyAigc = smartTagKey?.onlyAigc == true,
            tagIds = tagId?.let(::listOf).orEmpty(),
            tagMatchAll = true,
        )
    }
    val pagedItems = remember(searchQuery) { viewModel.pagedSearch(searchQuery) }.collectAsLazyPagingItems()
    val loadedItems = pagedItems.itemSnapshotList.items
    val viewerContext = remember(searchQuery) { MediaQueryContext.Search(searchQuery) }

    var monthBuckets by remember(stateKey) { mutableStateOf<List<MediaDao.MonthBucket>>(emptyList()) }
    LaunchedEffect(searchQuery, pagedItems.itemCount) {
        monthBuckets = viewModel.getTimelineMonthBuckets(
            mediaType = searchQuery.mediaType,
            mediaDomain = searchQuery.mediaDomain,
            onlyAigc = searchQuery.onlyAigc,
            tagIds = searchQuery.tagIds,
            tagMatchAll = searchQuery.tagMatchAll,
        )
    }

    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val defaultColumns = remember(screenWidthDp) {
        when {
            screenWidthDp < 360 -> 3
            screenWidthDp < 600 -> 4
            screenWidthDp < 840 -> 5
            else -> 6
        }
    }
    val columns = (gridColumnsPref.takeIf { it in 3..6 } ?: defaultColumns).coerceIn(3, 6)

    var selectedPaths by remember(stateKey) { mutableStateOf<Set<String>>(emptySet()) }
    val isSelectionMode = selectedPaths.isNotEmpty()
    var showMoreMenu by remember { mutableStateOf(false) }
    var showEditTagDialog by remember { mutableStateOf(false) }
    var showDeleteTagDialog by remember { mutableStateOf(false) }
    var pendingTrashPaths by remember { mutableStateOf<List<String>?>(null) }

    BackHandler(enabled = isSelectionMode) {
        selectedPaths = emptySet()
    }

    val displayTitle = when {
        currentTag != null -> currentTag.name
        smartTagKey != null -> smartTagKey.label
        fallbackName.isNotBlank() -> fallbackName
        else -> "标签"
    }
    val subtitleText = remember(
        mediaFilter,
        currentTag,
        smartTagKey,
        smartTagAvailability,
        pagedItems.itemCount,
        pagedItems.loadState.append,
    ) {
        val baseCount = if (mediaFilter == MediaFilter.ALL) {
            val exact = currentTag?.mediaCount ?: smartTagKey?.let(smartTagAvailability::countOf) ?: pagedItems.itemCount
            "$exact 项"
        } else {
            val loaded = pagedItems.itemCount
            if (pagedItems.loadState.append.endOfPaginationReached) "$loaded 项" else "${loaded}+ 项"
        }
        val suffix = buildList {
            if (mediaFilter != MediaFilter.ALL) add(mediaFilter.label)
            if (currentTag?.pinned == true) add("已置顶首页")
            if (!isCustomTag) add("智能标签")
        }
        if (suffix.isEmpty()) baseCount else "$baseCount · ${suffix.joinToString(" · ")}"
    }

    if (showEditTagDialog && currentTag != null) {
        TagCreateEditDialog(
            title = "编辑标签",
            confirmText = "保存",
            initialName = currentTag.name,
            initialColorHex = currentTag.colorHex,
            initialPinned = currentTag.pinned,
            onSubmit = { newName, newColor, newPinned ->
                viewModel.updateUserTagAndAwait(currentTag.tagId, newName, newColor, newPinned)
            },
            onDismiss = { showEditTagDialog = false },
        )
    }

    if (showDeleteTagDialog && currentTag != null) {
        AlertDialog(
            onDismissRequest = { showDeleteTagDialog = false },
            title = { Text("删除标签「${currentTag.name}」？") },
            text = {
                Text("仅移除该标签与 ${currentTag.mediaCount} 项媒体的关联，不会删除手机中的原始照片或视频。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteUserTag(currentTag.tagId)
                        showDeleteTagDialog = false
                        exitOnce()
                    },
                ) {
                    Text("删除标签", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteTagDialog = false }) { Text("取消") }
            },
        )
    }

    pendingTrashPaths?.let { pathsToTrash ->
        AlertDialog(
            onDismissRequest = { pendingTrashPaths = null },
            title = { Text("移入回收站") },
            text = {
                Text(
                    if (isCustomTag) {
                        "确定要将选中的 ${pathsToTrash.size} 项移入回收站吗？30 天内可在回收站恢复。如只想移除标签关联，请使用「移出标签」。"
                    } else {
                        "确定要将选中的 ${pathsToTrash.size} 项移入回收站吗？30 天内可在回收站恢复。"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteMediaItems(pathsToTrash)
                        selectedPaths = emptySet()
                        pendingTrashPaths = null
                    },
                ) {
                    Text("移入回收站", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingTrashPaths = null }) { Text("取消") }
            },
        )
    }

    val gridState = rememberLazyGridState()
    LaunchedEffect(gridState, pagedItems) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.map { it.index } }
            .distinctUntilChanged()
            .collect { visibleIndices ->
                val valid = visibleIndices.filter { it in 0 until pagedItems.itemCount }
                val visible = valid.mapNotNull { pagedItems.peek(it) }
                val after = (valid.maxOrNull() ?: -1) + 1
                val prefetch = (after until minOf(after + 20, pagedItems.itemCount))
                    .mapNotNull { pagedItems.peek(it) }
                if (visible.isNotEmpty() || prefetch.isNotEmpty()) {
                    viewModel.requestGridThumbnails(visible, prefetch)
                }
            }
    }

    Scaffold(
        topBar = {
            if (isSelectionMode) {
                val allLoadedSelected = loadedItems.isNotEmpty() && loadedItems.all { it.filePath in selectedPaths }
                MediaSelectionTopBar(
                    selectedCount = selectedPaths.size,
                    onClose = { selectedPaths = emptySet() },
                    isAllSelected = allLoadedSelected,
                    onToggleSelectAll = if (loadedItems.isNotEmpty()) {
                        {
                            selectedPaths = if (allLoadedSelected) {
                                emptySet()
                            } else {
                                loadedItems.mapTo(LinkedHashSet()) { it.filePath }
                            }
                        }
                    } else {
                        null
                    },
                )
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isCustomTag) {
                                    TagColorDot(colorHex = currentTag?.colorHex)
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.AutoAwesome,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = displayTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = subtitleText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { exitOnce() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    },
                    actions = {
                        DisplayOptionsButton(
                            icon = Icons.Default.GridView,
                            hasActiveIndicator = mediaFilter != MediaFilter.ALL || gridColumnsPref in 3..6,
                            sections = listOf(
                                DisplayMenuSection(
                                    title = "媒体筛选",
                                    options = MediaFilter.entries.map { filter ->
                                        DisplayMenuOption(
                                            label = filter.label,
                                            selected = mediaFilter == filter,
                                            onClick = { mediaFilter = filter },
                                        )
                                    },
                                ),
                                DisplayMenuSection(
                                    title = "网格列数",
                                    options = listOf(
                                        DisplayMenuOption("自动", gridColumnsPref == 0) { gridColumnsPref = 0 },
                                        DisplayMenuOption("3列", gridColumnsPref == 3) { gridColumnsPref = 3 },
                                        DisplayMenuOption("4列", gridColumnsPref == 4) { gridColumnsPref = 4 },
                                        DisplayMenuOption("5列", gridColumnsPref == 5) { gridColumnsPref = 5 },
                                        DisplayMenuOption("6列", gridColumnsPref == 6) { gridColumnsPref = 6 },
                                    ),
                                ),
                            ),
                        )
                        if (isCustomTag && currentTag != null) {
                            Box {
                                IconButton(onClick = { showMoreMenu = true }) {
                                    Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                                }
                                DropdownMenu(
                                    expanded = showMoreMenu,
                                    onDismissRequest = { showMoreMenu = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("编辑标签") },
                                        onClick = {
                                            showMoreMenu = false
                                            showEditTagDialog = true
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (currentTag.pinned) "取消首页置顶" else "置顶到首页") },
                                        onClick = {
                                            showMoreMenu = false
                                            viewModel.setUserTagPinned(currentTag.tagId, !currentTag.pinned)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("删除标签", color = MaterialTheme.colorScheme.error) },
                                        onClick = {
                                            showMoreMenu = false
                                            showDeleteTagDialog = true
                                        },
                                    )
                                }
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
            }
        },
        bottomBar = {
            if (isSelectionMode) {
                val paths = selectedPaths.toList()
                val actions = if (tagId != null) {
                    listOf(
                        SelectionAction(
                            label = "移出标签",
                            icon = Icons.AutoMirrored.Filled.LabelOff,
                            contentDescription = "移出标签",
                            onClick = {
                                viewModel.applyBatchTagChanges(
                                    filePaths = paths,
                                    addedTagIds = emptySet(),
                                    removedTagIds = setOf(tagId),
                                )
                                selectedPaths = emptySet()
                            },
                        ),
                        SelectionAction(
                            label = "打标",
                            icon = Icons.AutoMirrored.Filled.Label,
                            contentDescription = "批量打标",
                            onClick = {
                                onBatchTag(paths)
                                selectedPaths = emptySet()
                            },
                        ),
                        SelectionAction(
                            label = "分类",
                            icon = Icons.Default.CollectionsBookmark,
                            contentDescription = "加入自定义分类",
                            onClick = {
                                onBatchAddToAlbum(paths)
                                selectedPaths = emptySet()
                            },
                        ),
                        SelectionAction(
                            label = "删除",
                            icon = Icons.Default.Delete,
                            contentDescription = "批量移入回收站",
                            isDestructive = true,
                            onClick = { pendingTrashPaths = paths },
                        ),
                        SelectionAction(
                            label = "收藏",
                            icon = Icons.Default.Favorite,
                            contentDescription = "批量收藏",
                            onClick = {
                                viewModel.batchSetFavorite(paths, true)
                                selectedPaths = emptySet()
                            },
                        ),
                        SelectionAction(
                            label = "分享",
                            icon = Icons.Default.Share,
                            contentDescription = "批量分享",
                            onClick = {
                                shareMultipleMediaFiles(context, paths)
                                selectedPaths = emptySet()
                            },
                        ),
                    )
                } else {
                    listOf(
                        SelectionAction(
                            label = "打标",
                            icon = Icons.AutoMirrored.Filled.Label,
                            contentDescription = "批量打标",
                            onClick = {
                                onBatchTag(paths)
                                selectedPaths = emptySet()
                            },
                        ),
                        SelectionAction(
                            label = "分类",
                            icon = Icons.Default.CollectionsBookmark,
                            contentDescription = "加入自定义分类",
                            onClick = {
                                onBatchAddToAlbum(paths)
                                selectedPaths = emptySet()
                            },
                        ),
                        SelectionAction(
                            label = "收藏",
                            icon = Icons.Default.Favorite,
                            contentDescription = "批量收藏",
                            onClick = {
                                viewModel.batchSetFavorite(paths, true)
                                selectedPaths = emptySet()
                            },
                        ),
                        SelectionAction(
                            label = "分享",
                            icon = Icons.Default.Share,
                            contentDescription = "批量分享",
                            onClick = {
                                shareMultipleMediaFiles(context, paths)
                                selectedPaths = emptySet()
                            },
                        ),
                        SelectionAction(
                            label = "删除",
                            icon = Icons.Default.Delete,
                            contentDescription = "批量移入回收站",
                            isDestructive = true,
                            onClick = { pendingTrashPaths = paths },
                        ),
                    )
                }
                MediaSelectionBottomBar(actions = actions)
            }
        },
    ) { padding ->
        val refreshState = pagedItems.loadState.refresh
        if (pagedItems.itemCount == 0 && refreshState is LoadState.Loading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        if (pagedItems.itemCount == 0) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = if (isCustomTag) Icons.AutoMirrored.Filled.Label else Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(48.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = if (mediaFilter == MediaFilter.ALL) "该标签下暂无媒体" else "「${mediaFilter.label}」条件下暂无媒体",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (isCustomTag) {
                            "可在照片时间线、相册多选或大图查看器中为照片添加「$displayTitle」标签。"
                        } else {
                            "该智能标签由离线分析自动识别生成。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        textAlign = TextAlign.Center,
                    )
                    if (mediaFilter != MediaFilter.ALL) {
                        Spacer(Modifier.height(12.dp))
                        TextButton(onClick = { mediaFilter = MediaFilter.ALL }) {
                            Text("显示全部类型")
                        }
                    }
                }
            }
            return@Scaffold
        }

        val coroutineScope = rememberCoroutineScope()
        val bucketRanges = remember(monthBuckets) {
            var acc = 0
            monthBuckets.map { bucket ->
                val start = acc
                acc += bucket.cnt
                Triple(bucket.yearMonth, start, acc)
            }
        }
        val totalBucketCount = remember(bucketRanges) { bucketRanges.lastOrNull()?.third ?: 0 }
        var isDraggingFastScroll by remember { mutableStateOf(false) }
        var dragFraction by remember { mutableFloatStateOf(0f) }
        var trackHeightPx by remember { mutableIntStateOf(1) }

        val activeScrollFraction by remember(pagedItems.itemCount) {
            derivedStateOf {
                if (isDraggingFastScroll) {
                    dragFraction
                } else {
                    val count = (pagedItems.itemCount - 1).coerceAtLeast(1)
                    val first = gridState.firstVisibleItemIndex.coerceIn(0, count)
                    (first.toFloat() / count.toFloat()).coerceIn(0f, 1f)
                }
            }
        }
        val floatingDateLabel by remember(bucketRanges, totalBucketCount, pagedItems.itemCount) {
            derivedStateOf {
                if (isDraggingFastScroll) {
                    val loadedCount = pagedItems.itemCount
                    val useFullBuckets = totalBucketCount > 0 && bucketRanges.isNotEmpty() && loadedCount >= totalBucketCount
                    if (useFullBuckets) {
                        val targetIndex = (dragFraction * (totalBucketCount - 1)).roundToInt().coerceIn(0, totalBucketCount - 1)
                        val matched = bucketRanges.firstOrNull { targetIndex in it.second until it.third } ?: bucketRanges.last()
                        formatTagYearMonth(matched.first)
                    } else {
                        val targetIndex = (dragFraction * (loadedCount - 1).coerceAtLeast(0))
                            .roundToInt()
                            .coerceIn(0, (loadedCount - 1).coerceAtLeast(0))
                        val item = if (targetIndex < loadedCount) pagedItems.peek(targetIndex) else null
                        item?.capturedAt?.atZone(ZoneId.systemDefault())?.let { "${it.year}年${it.monthValue}月" }
                    }
                } else {
                    val idx = gridState.firstVisibleItemIndex.coerceAtLeast(0)
                    val item = if (idx < pagedItems.itemCount) pagedItems.peek(idx) else null
                    item?.capturedAt?.atZone(ZoneId.systemDefault())?.let { "${it.year}年${it.monthValue}月" }
                }
            }
        }
        val showFastScrollOverlay = isDraggingFastScroll || gridState.isScrollInProgress

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(columns),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(
                    count = pagedItems.itemCount,
                    key = pagedItems.itemKey { it.filePath },
                ) { index ->
                    val item = pagedItems[index] ?: return@items
                    val isSelected = item.filePath in selectedPaths
                    TagDetailMediaCell(
                        item = item,
                        isSelectionMode = isSelectionMode,
                        isSelected = isSelected,
                        onClick = {
                            if (isSelectionMode) {
                                selectedPaths = if (isSelected) selectedPaths - item.filePath else selectedPaths + item.filePath
                            } else {
                                onMediaClick(item, viewerContext)
                            }
                        },
                        onLongClick = {
                            selectedPaths = if (isSelected) selectedPaths - item.filePath else selectedPaths + item.filePath
                        },
                        modifier = Modifier.animateItem(),
                    )
                }
                if (pagedItems.loadState.append is LoadState.Loading) {
                    item(span = { GridItemSpan(columns) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        }
                    }
                }
            }

            // 右侧年月快滚条与悬浮日期胶囊（条目超过 40 张时启用）
            if (pagedItems.itemCount > 40) {
                val thumbHeightPx = with(LocalDensity.current) { 44.dp.toPx() }
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .width(36.dp)
                        .padding(vertical = 24.dp)
                        .onSizeChanged { trackHeightPx = it.height.coerceAtLeast(1) }
                        .pointerInput(totalBucketCount, pagedItems.itemCount) {
                            detectVerticalDragGestures(
                                onDragStart = { offset ->
                                    isDraggingFastScroll = true
                                    dragFraction = (offset.y / trackHeightPx.toFloat()).coerceIn(0f, 1f)
                                    val targetCount = if (totalBucketCount > 0 && pagedItems.itemCount >= totalBucketCount) {
                                        totalBucketCount
                                    } else {
                                        pagedItems.itemCount
                                    }
                                    val target = (dragFraction * (targetCount - 1)).roundToInt()
                                        .coerceIn(0, (pagedItems.itemCount - 1).coerceAtLeast(0))
                                    coroutineScope.launch { gridState.scrollToItem(target) }
                                },
                                onVerticalDrag = { change, _ ->
                                    change.consume()
                                    dragFraction = (change.position.y / trackHeightPx.toFloat()).coerceIn(0f, 1f)
                                    val targetCount = if (totalBucketCount > 0 && pagedItems.itemCount >= totalBucketCount) {
                                        totalBucketCount
                                    } else {
                                        pagedItems.itemCount
                                    }
                                    val target = (dragFraction * (targetCount - 1)).roundToInt()
                                        .coerceIn(0, (pagedItems.itemCount - 1).coerceAtLeast(0))
                                    coroutineScope.launch { gridState.scrollToItem(target) }
                                },
                                onDragEnd = { isDraggingFastScroll = false },
                                onDragCancel = { isDraggingFastScroll = false },
                            )
                        },
                ) {
                    val maxOffsetY = (trackHeightPx - thumbHeightPx).coerceAtLeast(0f)
                    val thumbOffsetY = (activeScrollFraction * maxOffsetY).roundToInt()
                    AnimatedVisibility(
                        visible = showFastScrollOverlay,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset { IntOffset(x = 0, y = thumbOffsetY) },
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .width(6.dp)
                                .height(44.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)),
                        )
                    }
                }

                val label = floatingDateLabel
                AnimatedVisibility(
                    visible = showFastScrollOverlay && !label.isNullOrBlank(),
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(end = 44.dp, top = 24.dp),
                ) {
                    val maxOffsetY = (trackHeightPx - thumbHeightPx).coerceAtLeast(0f)
                    val bubbleOffsetY = (activeScrollFraction * maxOffsetY).roundToInt()
                    Surface(
                        color = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                        shape = RoundedCornerShape(18.dp),
                        shadowElevation = 4.dp,
                        modifier = Modifier.offset { IntOffset(x = 0, y = bubbleOffsetY) },
                    ) {
                        Text(
                            text = label.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun formatTagYearMonth(yearMonth: String): String {
    val parts = yearMonth.split("-")
    if (parts.size != 2) return yearMonth
    val month = parts[1].toIntOrNull() ?: return yearMonth
    return "${parts[0]}年${month}月"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TagDetailMediaCell(
    item: MediaItem,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val thumbPath = item.thumbnailPath ?: item.filePath
    val imageRequest = remember(thumbPath) {
        ImageRequest.Builder(context)
            .data(File(thumbPath))
            .size(256, 256)
            .allowRgb565(true)
            .memoryCacheKey("grid:$thumbPath")
            .build()
    }

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(2.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        AsyncImage(
            model = imageRequest,
            contentDescription = item.fileName,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        if (isSelected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
            )
        }
        if (isSelectionMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(22.dp)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.35f),
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = if (isSelected) "已选择" else "未选择",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        if (item.isVideo) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = "视频",
                        tint = Color.White,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = formatTagVideoDuration(item.durationMs),
                        color = Color.White,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
}

private fun formatTagVideoDuration(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%d:%02d".format(minutes, seconds)
}
