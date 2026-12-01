package com.renyxin.localalbum.ui.screen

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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.paging.LoadState
import androidx.paging.compose.itemKey
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.ui.components.MediaSelectionBottomBar
import com.renyxin.localalbum.ui.components.MediaSelectionTopBar
import com.renyxin.localalbum.ui.components.SelectionAction
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * 分页时间线（Paging 3）。
 *
 * 旧版全量列表时间线（TimelineScreen/AdaptiveMediaGrid/YearSlider 等）与 core/timeline
 * 的 TimelineGrouper 已于 2026-10 治理删除——时间线唯一数据源是 Paging，禁止维护全库 List 镜像。
 *
 * Phase 9 升级：
 * - 右侧年月快速定位滑块 + 悬浮年月胶囊气泡（仅消费 SQL 轻量聚合 [monthBuckets]，全过程有界）；
 * - 可调网格列数（[columnsOverride] 支持 3/4/5/6 列）；
 * - 长按多选与底部批量操作栏（收藏 / 分享 / 移入回收站）。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun PagedTimelineScreen(
    pagedItems: androidx.paging.compose.LazyPagingItems<MediaItem>,
    onItemClick: (MediaItem) -> Unit = {},
    onThumbnailWindowChanged: (visible: List<MediaItem>, prefetch: List<MediaItem>) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    columnsOverride: Int? = null,
    monthBuckets: List<MediaDao.MonthBucket> = emptyList(),
    enableMultiSelect: Boolean = false,
    showSelectAll: Boolean = false,
    selectionTopBarUseStatusInsets: Boolean = false,
    batchFavoriteTarget: Boolean = true,
    onSelectionModeChanged: (Boolean) -> Unit = {},
    onBatchSetFavorite: ((List<String>, Boolean) -> Unit)? = null,
    onBatchTag: ((List<String>) -> Unit)? = null,
    onBatchAddToAlbum: ((List<String>) -> Unit)? = null,
    onBatchTrash: ((List<String>) -> Unit)? = null,
    onBatchShare: ((List<String>) -> Unit)? = null,
    headerContent: (@androidx.compose.runtime.Composable androidx.compose.foundation.lazy.grid.LazyGridItemScope.() -> Unit)? = null,
) {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val defaultColumns = remember(screenWidthDp) {
        when {
            screenWidthDp < 360 -> 3
            screenWidthDp < 600 -> 4
            screenWidthDp < 840 -> 5
            else -> 6
        }
    }
    val columns = (columnsOverride ?: defaultColumns).coerceIn(3, 6)

    val gridState = rememberLazyGridState()
    val coroutineScope = rememberCoroutineScope()
    val headerOffset = if (headerContent == null) 0 else 1

    // 多选状态（仅保存已勾选的 filePath 集合，不镜像实体）
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingTrashPaths by remember { mutableStateOf<List<String>?>(null) }
    val isSelectionMode = enableMultiSelect && selectedPaths.isNotEmpty()

    LaunchedEffect(isSelectionMode) {
        onSelectionModeChanged(isSelectionMode)
    }
    DisposableEffect(Unit) {
        onDispose { onSelectionModeChanged(false) }
    }

    androidx.activity.compose.BackHandler(enabled = isSelectionMode) {
        selectedPaths = emptySet()
    }

    pendingTrashPaths?.let { pathsToTrash ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingTrashPaths = null },
            title = { Text("移入回收站") },
            text = { Text("确定要将选中的 ${pathsToTrash.size} 项移入回收站吗？30 天内可在回收站恢复。") },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        onBatchTrash?.invoke(pathsToTrash)
                        selectedPaths = emptySet()
                        pendingTrashPaths = null
                    },
                ) {
                    Text("移入回收站", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingTrashPaths = null }) {
                    Text("取消")
                }
            },
        )
    }

    LaunchedEffect(gridState, pagedItems, headerOffset) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.map { it.index } }
            .distinctUntilChanged()
            .collect { gridIndices ->
                val mediaIndices = gridIndices.map { it - headerOffset }
                    .filter { it in 0 until pagedItems.itemCount }
                val visible = mediaIndices.mapNotNull { pagedItems.peek(it) }
                val after = (mediaIndices.maxOrNull() ?: -1) + 1
                val prefetch = (after until minOf(after + 20, pagedItems.itemCount))
                    .mapNotNull { pagedItems.peek(it) }
                onThumbnailWindowChanged(visible, prefetch)
            }
    }

    // 右侧快滚条：将按月计数折算为累积偏移区间，并与已加载窗口保持气泡/定位严格一致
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

    val activeScrollFraction by remember(pagedItems.itemCount, headerOffset) {
        derivedStateOf {
            if (isDraggingFastScroll) {
                dragFraction
            } else {
                val count = (pagedItems.itemCount - 1).coerceAtLeast(1)
                val firstMedia = (gridState.firstVisibleItemIndex - headerOffset).coerceIn(0, count)
                (firstMedia.toFloat() / count.toFloat()).coerceIn(0f, 1f)
            }
        }
    }

    val floatingDateLabel by remember(bucketRanges, totalBucketCount, pagedItems.itemCount, headerOffset) {
        derivedStateOf {
            if (isDraggingFastScroll) {
                val loadedCount = pagedItems.itemCount
                val useFullBuckets = totalBucketCount > 0 && bucketRanges.isNotEmpty() && loadedCount >= totalBucketCount
                if (useFullBuckets) {
                    val targetIndex = (dragFraction * (totalBucketCount - 1)).roundToInt().coerceIn(0, totalBucketCount - 1)
                    val matched = bucketRanges.firstOrNull { targetIndex in it.second until it.third }
                        ?: bucketRanges.last()
                    formatYearMonthLabel(matched.first)
                } else {
                    val targetIndex = (dragFraction * (loadedCount - 1).coerceAtLeast(0))
                        .roundToInt()
                        .coerceIn(0, (loadedCount - 1).coerceAtLeast(0))
                    val item = if (targetIndex < loadedCount) pagedItems.peek(targetIndex) else null
                    item?.capturedAt?.atZone(ZoneId.systemDefault())?.let { dt ->
                        "${dt.year}年${dt.monthValue}月"
                    }
                }
            } else {
                val idx = (gridState.firstVisibleItemIndex - headerOffset).coerceAtLeast(0)
                val item = if (idx < pagedItems.itemCount) pagedItems.peek(idx) else null
                item?.capturedAt?.atZone(ZoneId.systemDefault())?.let { dt ->
                    "${dt.year}年${dt.monthValue}月"
                }
            }
        }
    }

    val showFastScrollOverlay = isDraggingFastScroll || gridState.isScrollInProgress

    val refreshLoadState = pagedItems.loadState.refresh
    val appendLoadState = pagedItems.loadState.append

    Column(modifier = modifier.fillMaxSize()) {
        if (isSelectionMode && pagedItems.itemCount > 0) {
            val loadedItems = pagedItems.itemSnapshotList.items
            val allLoadedSelected = loadedItems.isNotEmpty() && loadedItems.all { it.filePath in selectedPaths }
            MediaSelectionTopBar(
                selectedCount = selectedPaths.size,
                onClose = { selectedPaths = emptySet() },
                isAllSelected = allLoadedSelected,
                windowInsets = if (selectionTopBarUseStatusInsets) {
                    androidx.compose.material3.TopAppBarDefaults.windowInsets
                } else {
                    androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0)
                },
                onToggleSelectAll = if (showSelectAll && loadedItems.isNotEmpty()) {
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
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
        // 已加载项目始终优先于 refresh 状态，避免后台 refresh 暂时遮掉现有快照。
        if (pagedItems.itemCount > 0) {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(columns),
                contentPadding = PaddingValues(
                    start = 2.dp,
                    end = 2.dp,
                    top = 2.dp,
                    bottom = 2.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                // 可选的头部内容（占满整行），用于注入快捷入口卡片、域筛选芯片等
                if (headerContent != null) {
                    item(
                        span = { androidx.compose.foundation.lazy.grid.GridItemSpan(columns) },
                        content = headerContent,
                    )
                }

                // 使用 paging-compose 的 items 扩展（LazyGridScope）
                items(
                    count = pagedItems.itemCount,
                    key = pagedItems.itemKey { it.filePath },
                ) { index ->
                    val mediaItem = pagedItems[index]
                    mediaItem?.let { item ->
                        val isSelected = item.filePath in selectedPaths
                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(2.dp))
                                .combinedClickable(
                                    onClick = {
                                        if (isSelectionMode) {
                                            selectedPaths = if (isSelected) {
                                                selectedPaths - item.filePath
                                            } else {
                                                selectedPaths + item.filePath
                                            }
                                        } else {
                                            onItemClick(item)
                                        }
                                    },
                                    onLongClick = if (enableMultiSelect) {
                                        {
                                            selectedPaths = if (isSelected) {
                                                selectedPaths - item.filePath
                                            } else {
                                                selectedPaths + item.filePath
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                )
                                .animateItem(),
                        ) {
                            PagedThumbnailCell(
                                item = item,
                                isSelectionMode = isSelectionMode,
                                isSelected = isSelected,
                            )
                        }
                    }
                }

                // 底部加载更多指示器
                if (appendLoadState is LoadState.Loading) {
                    item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(columns) }) {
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

            // 右侧年月快滚轨道与悬浮日期胶囊（条目超过 40 张时启用）
            if (pagedItems.itemCount > 40) {
                val thumbHeightPx = with(LocalDensity.current) { 44.dp.toPx() }
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .width(36.dp)
                        .padding(vertical = 24.dp)
                        .onSizeChanged { trackHeightPx = it.height.coerceAtLeast(1) }
                        .pointerInput(totalBucketCount, pagedItems.itemCount, headerOffset) {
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
                                    coroutineScope.launch { gridState.scrollToItem(headerOffset + target) }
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
                                    coroutineScope.launch { gridState.scrollToItem(headerOffset + target) }
                                },
                                onDragEnd = { isDraggingFastScroll = false },
                                onDragCancel = { isDraggingFastScroll = false },
                            )
                        },
                ) {
                    val maxOffsetY = (trackHeightPx - thumbHeightPx).coerceAtLeast(0f)
                    val thumbOffsetY = (activeScrollFraction * maxOffsetY).roundToInt()

                    androidx.compose.animation.AnimatedVisibility(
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

                // 悬浮年月气泡
                val label = floatingDateLabel
                androidx.compose.animation.AnimatedVisibility(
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
        } else if (refreshLoadState is LoadState.Loading) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text("正在加载时间线…", style = MaterialTheme.typography.bodyLarge)
                }
            }
        } else if (refreshLoadState is LoadState.Error) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "加载失败: ${refreshLoadState.error.message}",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text("暂无媒体文件", style = MaterialTheme.typography.bodyLarge)
            }
        }
        }
        if (isSelectionMode && pagedItems.itemCount > 0) {
            val paths = selectedPaths.toList()
            val actions = buildList {
                if (onBatchTag != null) {
                    add(
                        SelectionAction(
                            label = "打标",
                            icon = Icons.AutoMirrored.Filled.Label,
                            contentDescription = "批量打标",
                            onClick = {
                                onBatchTag(paths)
                                selectedPaths = emptySet()
                            },
                        ),
                    )
                }
                if (onBatchAddToAlbum != null) {
                    add(
                        SelectionAction(
                            label = "分类",
                            icon = Icons.Default.CollectionsBookmark,
                            contentDescription = "加入自定义分类",
                            onClick = {
                                onBatchAddToAlbum(paths)
                                selectedPaths = emptySet()
                            },
                        ),
                    )
                }
                if (onBatchSetFavorite != null) {
                    add(
                        SelectionAction(
                            label = if (batchFavoriteTarget) "收藏" else "取消收藏",
                            icon = if (batchFavoriteTarget) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = if (batchFavoriteTarget) "批量收藏" else "批量取消收藏",
                            onClick = {
                                onBatchSetFavorite(paths, batchFavoriteTarget)
                                selectedPaths = emptySet()
                            },
                        ),
                    )
                }
                if (onBatchShare != null) {
                    add(
                        SelectionAction(
                            label = "分享",
                            icon = Icons.Default.Share,
                            contentDescription = "批量分享",
                            onClick = {
                                onBatchShare(paths)
                                selectedPaths = emptySet()
                            },
                        ),
                    )
                }
                if (onBatchTrash != null) {
                    add(
                        SelectionAction(
                            label = "删除",
                            icon = Icons.Default.Delete,
                            contentDescription = "批量移入回收站",
                            isDestructive = true,
                            onClick = { pendingTrashPaths = paths },
                        ),
                    )
                }
            }
            MediaSelectionBottomBar(actions = actions)
        }
    }
}

/**
 * 分页缩略图单元格（基于 [MediaItem]）：remember 缓存 RGB_565 ImageRequest，移除滚动期 crossfade 抖动。
 */
@Composable
private fun PagedThumbnailCell(
    item: MediaItem,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val thumbPath = item.thumbnailPath ?: item.filePath
    val imageRequest = remember(thumbPath) {
        ImageRequest.Builder(context)
            .data(java.io.File(thumbPath))
            .size(256, 256)
            .allowRgb565(true)
            .memoryCacheKey("grid:$thumbPath")
            .build()
    }

    Box(modifier = modifier.fillMaxSize()) {
        AsyncImage(
            model = imageRequest,
            contentDescription = item.fileName,
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentScale = ContentScale.Crop,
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

        // 视频标记
        if (item.isVideo) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp)
                    .background(
                        Color.Black.copy(alpha = 0.6f),
                        RoundedCornerShape(4.dp),
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = "视频",
                        tint = Color.White,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                    Text(
                        text = formatDuration(item.durationMs),
                        color = Color.White,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
}

private fun formatYearMonthLabel(yearMonth: String): String {
    val parts = yearMonth.split("-")
    if (parts.size != 2) return yearMonth
    val month = parts[1].toIntOrNull() ?: return yearMonth
    return "${parts[0]}年${month}月"
}

/**
 * 格式化时长 (ms → mm:ss 或 h:mm:ss)。
 */
private fun formatDuration(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}
