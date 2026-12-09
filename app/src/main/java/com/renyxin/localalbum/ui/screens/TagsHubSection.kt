package com.renyxin.localalbum.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.core.model.SmartTagAvailability
import com.renyxin.localalbum.core.model.SmartTagKey
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.THUMB_REQUEST_SIZE_COVER
import com.renyxin.localalbum.ui.THUMB_REQUEST_SIZE_GRID
import com.renyxin.localalbum.ui.components.MediaSelectionBottomBar
import com.renyxin.localalbum.ui.components.MediaSelectionTopBar
import com.renyxin.localalbum.ui.components.SelectionAction
import com.renyxin.localalbum.ui.components.TagColorDot
import com.renyxin.localalbum.ui.components.parseTagColorOrNull
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import java.io.File

internal enum class TagHubSortMode(val label: String) {
    PINNED_FIRST("置顶优先"),
    COUNT_DESC("按照片数"),
    NAME_ASC("按名称"),
}

/**
 * 相册 Tab 下的完整「标签」整理中心：
 * - 自定义标签卡片网格 / 紧凑列表切换、名称搜索（> 6 个标签时自动显示）、多种排序；
 * - 每个标签带真实最新封面缩略图、颜色圆点、媒体数、置顶角标与 `⋮` 操作菜单；
 * - 支持长按进入批量管理模式删除多个标签（仅删标签关联，绝不删磁盘原文件）；
 * - 底部动态展示当前图库有命中的只读智能标签（Lite 版或未扫描库自动隐藏）。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun TagsHubSection(
    userTags: List<UserTagDao.TagWithCount>,
    smartTagAvailability: SmartTagAvailability,
    isListView: Boolean,
    sortMode: TagHubSortMode,
    onOpenTag: (UserTagDao.TagWithCount) -> Unit,
    onOpenSmartTag: (SmartTagKey) -> Unit,
    onCreateTag: () -> Unit,
    onEditTag: (UserTagDao.TagWithCount) -> Unit,
    onTogglePin: (Long, Boolean) -> Unit,
    onDeleteTag: (UserTagDao.TagWithCount) -> Unit,
    onBatchDeleteTags: (List<Long>) -> Unit,
    onSelectionModeChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var filterQuery by rememberSaveable { mutableStateOf("") }
    var selectedTagIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }

    // 若外部删除了某些已勾选标签，同步清理无效勾选
    LaunchedEffect(userTags) {
        if (selectedTagIds.isNotEmpty()) {
            val valid = userTags.mapTo(HashSet()) { it.tagId }
            val pruned = selectedTagIds.filterTo(LinkedHashSet()) { it in valid }
            if (pruned.size != selectedTagIds.size) {
                selectedTagIds = pruned
            }
        }
    }

    val isSelectionMode = selectedTagIds.isNotEmpty()
    LaunchedEffect(isSelectionMode) {
        onSelectionModeChanged(isSelectionMode)
    }
    DisposableEffect(Unit) {
        onDispose { onSelectionModeChanged(false) }
    }
    BackHandler(enabled = isSelectionMode) {
        selectedTagIds = emptySet()
    }

    val sortedFilteredTags = remember(userTags, filterQuery, sortMode) {
        val q = filterQuery.trim().lowercase()
        val filtered = if (q.isEmpty()) {
            userTags
        } else {
            userTags.filter { it.name.lowercase().contains(q) }
        }
        val comparator = when (sortMode) {
            TagHubSortMode.PINNED_FIRST -> compareByDescending<UserTagDao.TagWithCount> { it.pinned }
                .thenByDescending { it.mediaCount }
                .thenBy { it.name.lowercase() }
            TagHubSortMode.COUNT_DESC -> compareByDescending<UserTagDao.TagWithCount> { it.mediaCount }
                .thenByDescending { it.pinned }
                .thenBy { it.name.lowercase() }
            TagHubSortMode.NAME_ASC -> compareBy<UserTagDao.TagWithCount> { it.name.lowercase() }
                .thenByDescending { it.mediaCount }
        }
        filtered.sortedWith(comparator)
    }

    val availableSmartTags = remember(smartTagAvailability) {
        smartTagAvailability.availableSearchTags()
    }

    if (showBatchDeleteConfirm && selectedTagIds.isNotEmpty()) {
        val count = selectedTagIds.size
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text("删除 $count 个标签？") },
            text = {
                Text("将删除选中的 $count 个标签及其媒体关联。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onBatchDeleteTags(selectedTagIds.toList())
                        selectedTagIds = emptySet()
                        showBatchDeleteConfirm = false
                    },
                ) {
                    Text("删除标签", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false }) { Text("取消") }
            },
        )
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (isSelectionMode) {
            val allVisibleSelected = sortedFilteredTags.isNotEmpty() &&
                sortedFilteredTags.all { it.tagId in selectedTagIds }
            MediaSelectionTopBar(
                selectedCount = selectedTagIds.size,
                titleText = "已选 ${selectedTagIds.size} 个标签",
                onClose = { selectedTagIds = emptySet() },
                isAllSelected = allVisibleSelected,
                windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
                onToggleSelectAll = if (sortedFilteredTags.isNotEmpty()) {
                    {
                        selectedTagIds = if (allVisibleSelected) {
                            emptySet()
                        } else {
                            sortedFilteredTags.mapTo(LinkedHashSet()) { it.tagId }
                        }
                    }
                } else {
                    null
                },
            )
        }

        if (userTags.size > 6 && !isSelectionMode) {
            OutlinedTextField(
                value = filterQuery,
                onValueChange = { filterQuery = it },
                placeholder = { Text("搜索标签名称…") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                trailingIcon = if (filterQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { filterQuery = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "清除", modifier = Modifier.size(18.dp))
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = LocalAlbumSpacing.Medium, vertical = LocalAlbumSpacing.XSmall),
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (userTags.isEmpty() && availableSmartTags.isEmpty()) {
                EmptyStateView(
                    icon = Icons.AutoMirrored.Filled.Label,
                    title = "还没有自定义标签",
                    description = "创建标签后可跨文件夹整理照片，并支持按标签快速筛选。",
                    actionLabel = "新建第一个标签",
                    onAction = onCreateTag,
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (isListView) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = LocalAlbumSpacing.Medium,
                        top = LocalAlbumSpacing.Small,
                        end = LocalAlbumSpacing.Medium,
                        bottom = if (isSelectionMode) {
                            LocalAlbumSpacing.Standard
                        } else {
                            LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large
                        },
                    ),
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                ) {
                    if (userTags.isEmpty()) {
                        item(key = "empty-custom-banner") {
                            EmptyCustomTagsInlineBanner(onCreateTag = onCreateTag)
                        }
                    } else if (sortedFilteredTags.isEmpty()) {
                        item(key = "no-tag-match") {
                            Text(
                                text = "未找到包含「$filterQuery」的标签",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(
                                    vertical = LocalAlbumSpacing.Large,
                                    horizontal = LocalAlbumSpacing.Small,
                                ),
                            )
                        }
                    } else {
                        items(sortedFilteredTags, key = { "tag-row-${it.tagId}" }) { tag ->
                            val selected = tag.tagId in selectedTagIds
                            TagCompactListRow(
                                tag = tag,
                                isSelectionMode = isSelectionMode,
                                isSelected = selected,
                                onClick = {
                                    if (isSelectionMode) {
                                        selectedTagIds = if (selected) selectedTagIds - tag.tagId else selectedTagIds + tag.tagId
                                    } else {
                                        onOpenTag(tag)
                                    }
                                },
                                onLongClick = {
                                    selectedTagIds = if (selected) selectedTagIds - tag.tagId else selectedTagIds + tag.tagId
                                },
                                onEdit = { onEditTag(tag) },
                                onTogglePin = { onTogglePin(tag.tagId, !tag.pinned) },
                                onDelete = { onDeleteTag(tag) },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                    if (availableSmartTags.isNotEmpty() && !isSelectionMode) {
                        item(key = "smart-tags-section") {
                            SmartTagsHubBlock(
                                smartTags = availableSmartTags,
                                availability = smartTagAvailability,
                                onOpenSmartTag = onOpenSmartTag,
                            )
                        }
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = LocalAlbumSpacing.Medium,
                        top = LocalAlbumSpacing.Small,
                        end = LocalAlbumSpacing.Medium,
                        bottom = if (isSelectionMode) {
                            LocalAlbumSpacing.Standard
                        } else {
                            LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large
                        },
                    ),
                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
                ) {
                    if (userTags.isEmpty()) {
                        item(span = { GridItemSpan(2) }, key = "empty-custom-banner") {
                            EmptyCustomTagsInlineBanner(onCreateTag = onCreateTag)
                        }
                    } else if (sortedFilteredTags.isEmpty()) {
                        item(span = { GridItemSpan(2) }, key = "no-tag-match") {
                            Text(
                                text = "未找到包含「$filterQuery」的标签",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(
                                    vertical = LocalAlbumSpacing.Large,
                                    horizontal = LocalAlbumSpacing.Small,
                                ),
                            )
                        }
                    } else {
                        items(sortedFilteredTags, key = { "tag-card-${it.tagId}" }) { tag ->
                            val selected = tag.tagId in selectedTagIds
                            TagHubGridCard(
                                tag = tag,
                                isSelectionMode = isSelectionMode,
                                isSelected = selected,
                                onClick = {
                                    if (isSelectionMode) {
                                        selectedTagIds = if (selected) selectedTagIds - tag.tagId else selectedTagIds + tag.tagId
                                    } else {
                                        onOpenTag(tag)
                                    }
                                },
                                onLongClick = {
                                    selectedTagIds = if (selected) selectedTagIds - tag.tagId else selectedTagIds + tag.tagId
                                },
                                onEdit = { onEditTag(tag) },
                                onTogglePin = { onTogglePin(tag.tagId, !tag.pinned) },
                                onDelete = { onDeleteTag(tag) },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                    if (availableSmartTags.isNotEmpty() && !isSelectionMode) {
                        item(span = { GridItemSpan(2) }, key = "smart-tags-section") {
                            SmartTagsHubBlock(
                                smartTags = availableSmartTags,
                                availability = smartTagAvailability,
                                onOpenSmartTag = onOpenSmartTag,
                            )
                        }
                    }
                }
            }
        }

        if (isSelectionMode) {
            MediaSelectionBottomBar(
                actions = listOf(
                    SelectionAction(
                        label = "删除标签",
                        icon = Icons.Default.Delete,
                        contentDescription = "删除所选标签",
                        isDestructive = true,
                        onClick = { showBatchDeleteConfirm = true },
                    ),
                ),
            )
        }
    }
}

@Composable
private fun EmptyCustomTagsInlineBanner(onCreateTag: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Label,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "还没有自定义标签",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "创建标签整理照片，方便随时筛选查找",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onCreateTag) {
                Text("新建")
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TagHubGridCard(
    tag: UserTagDao.TagWithCount,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var menuExpanded by remember { mutableStateOf(false) }
    val tagColor = parseTagColorOrNull(tag.colorHex) ?: MaterialTheme.colorScheme.primary

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(LocalAlbumRadius.Card))
            .then(
                if (isSelected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(LocalAlbumRadius.Card))
                else Modifier,
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1.45f)
                    .background(tagColor.copy(alpha = 0.14f)),
            ) {
                val cover = tag.latestCoverPath
                if (!cover.isNullOrBlank()) {
                    val req = remember(cover) {
                        ImageRequest.Builder(context)
                            .data(
                                com.renyxin.localalbum.core.storage.MediaCoilModel.forPath(
                                    cover,
                                    com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.SIZE_GRID,
                                ),
                            )
                            .size(THUMB_REQUEST_SIZE_GRID)
                            .allowRgb565(true)
                            .crossfade(true)
                            .build()
                    }
                    AsyncImage(
                        model = req,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Label,
                        contentDescription = null,
                        tint = tagColor.copy(alpha = 0.85f),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(38.dp),
                    )
                }

                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)),
                    )
                }

                if (tag.pinned && !isSelectionMode) {
                    Surface(
                        shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Default.PushPin,
                                contentDescription = "已置顶",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                }

                if (isSelectionMode) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(24.dp)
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
                            modifier = Modifier.size(18.dp),
                        )
                    }
                } else {
                    Box(modifier = Modifier.align(Alignment.TopEnd)) {
                        Surface(
                            shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.84f),
                            modifier = Modifier.padding(LocalAlbumSpacing.XSmall),
                        ) {
                            IconButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = "标签操作",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        TagItemActionMenu(
                            expanded = menuExpanded,
                            pinned = tag.pinned,
                            onDismiss = { menuExpanded = false },
                            onOpen = onClick,
                            onEdit = onEdit,
                            onTogglePin = onTogglePin,
                            onDelete = onDelete,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TagColorDot(colorHex = tag.colorHex)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = tag.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${tag.mediaCount} 项",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TagCompactListRow(
    tag: UserTagDao.TagWithCount,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var menuExpanded by remember { mutableStateOf(false) }
    val tagColor = parseTagColorOrNull(tag.colorHex) ?: MaterialTheme.colorScheme.primary

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(LocalAlbumRadius.Card))
            .then(
                if (isSelected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(LocalAlbumRadius.Card))
                else Modifier,
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = LocalAlbumSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                    .background(tagColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                val cover = tag.latestCoverPath
                if (!cover.isNullOrBlank()) {
                    val req = remember(cover) {
                        ImageRequest.Builder(context)
                            .data(
                                com.renyxin.localalbum.core.storage.MediaCoilModel.forPath(
                                    cover,
                                    com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.SIZE_GRID,
                                ),
                            )
                            .size(THUMB_REQUEST_SIZE_COVER)
                            .allowRgb565(true)
                            .build()
                    }
                    AsyncImage(
                        model = req,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Label,
                        contentDescription = null,
                        tint = tagColor,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TagColorDot(colorHex = tag.colorHex)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = tag.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${tag.mediaCount} 项" + if (tag.pinned) " · 已置顶首页" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isSelectionMode) {
                Icon(
                    imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = if (isSelected) "已选择" else "未选择",
                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    modifier = Modifier
                        .padding(end = 6.dp)
                        .size(22.dp),
                )
            } else {
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "标签操作")
                    }
                    TagItemActionMenu(
                        expanded = menuExpanded,
                        pinned = tag.pinned,
                        onDismiss = { menuExpanded = false },
                        onOpen = onClick,
                        onEdit = onEdit,
                        onTogglePin = onTogglePin,
                        onDelete = onDelete,
                    )
                }
            }
        }
    }
}

@Composable
private fun TagItemActionMenu(
    expanded: Boolean,
    pinned: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("查看照片") },
            onClick = {
                onDismiss()
                onOpen()
            },
        )
        DropdownMenuItem(
            text = { Text("编辑标签") },
            onClick = {
                onDismiss()
                onEdit()
            },
        )
        DropdownMenuItem(
            text = { Text(if (pinned) "取消首页置顶" else "置顶到首页") },
            onClick = {
                onDismiss()
                onTogglePin()
            },
        )
        DropdownMenuItem(
            text = { Text("删除标签", color = MaterialTheme.colorScheme.error) },
            onClick = {
                onDismiss()
                onDelete()
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmartTagsHubBlock(
    smartTags: List<SmartTagKey>,
    availability: SmartTagAvailability,
    onOpenSmartTag: (SmartTagKey) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 16.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "智能识别标签",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "自动生成 · 只读",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(LocalAlbumSpacing.XSmall))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
        ) {
            smartTags.forEach { key ->
                val count = availability.countOf(key)
                Surface(
                    onClick = { onOpenSmartTag(key) },
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = LocalAlbumSpacing.Medium, vertical = LocalAlbumSpacing.Small),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = key.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "$count",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f),
                        )
                    }
                }
            }
        }
    }
}
