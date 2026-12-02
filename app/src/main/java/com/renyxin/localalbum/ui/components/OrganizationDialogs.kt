package com.renyxin.localalbum.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.core.model.BatchSelectionState
import com.renyxin.localalbum.core.model.CustomAlbumNode
import com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget
import kotlinx.coroutines.launch

/** 预设标签色板（兼顾浅色与深色主题辨识度）。 */
val PRESET_TAG_COLORS: List<String> = listOf(
    "#42A5F5",
    "#EF5350",
    "#66BB6A",
    "#FFA726",
    "#AB47BC",
    "#26A69A",
    "#EC407A",
    "#78909C",
)

fun parseTagColorOrNull(hex: String?): Color? {
    val clean = hex?.trim()?.removePrefix("#") ?: return null
    val rgb = clean.toLongOrNull(16) ?: return null
    return when (clean.length) {
        6 -> Color((0xFF000000L or rgb).toInt())
        8 -> Color(rgb.toInt())
        else -> null
    }
}

@Composable
fun TagColorDot(
    colorHex: String?,
    modifier: Modifier = Modifier,
    fallback: Color = MaterialTheme.colorScheme.primary,
) {
    val tint = parseTagColorOrNull(colorHex) ?: fallback
    Box(
        modifier = modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(tint),
    )
}

/**
 * 单张 / 批量三态标签选择弹窗。
 *
 * - 支持全选（ON）、部分选中（INDETERMINATE）、未选（OFF）三态；
 * - 顶部输入即搜即建，回车或点击“新建并勾选”直接创建并打上，零跳转打断。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagPickerDialog(
    targetFilePaths: List<String>,
    allTags: List<UserTagDao.TagWithCount>,
    loadInitialStates: suspend (List<String>) -> Map<Long, BatchSelectionState>,
    onCreateTag: suspend (name: String, colorHex: String?) -> UserTagEntity?,
    onApplyChanges: (addedTagIds: Set<Long>, removedTagIds: Set<Long>) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var selectedColorHex by remember { mutableStateOf(PRESET_TAG_COLORS.first()) }
    var loaded by remember { mutableStateOf(false) }
    val initialStates = remember { mutableStateMapOf<Long, BatchSelectionState>() }
    val currentStates = remember { mutableStateMapOf<Long, BatchSelectionState>() }

    LaunchedEffect(targetFilePaths) {
        initialStates.clear()
        currentStates.clear()
        val map = loadInitialStates(targetFilePaths)
        initialStates.putAll(map)
        currentStates.putAll(map)
        loaded = true
    }

    val normalizedQuery = UserTagEntity.normalizeName(query)
    val filteredTags = remember(allTags, normalizedQuery) {
        if (normalizedQuery.isEmpty()) allTags
        else allTags.filter { UserTagEntity.normalizeName(it.name).contains(normalizedQuery) }
    }
    val hasExactMatch = remember(allTags, normalizedQuery) {
        normalizedQuery.isNotEmpty() && allTags.any { UserTagEntity.normalizeName(it.name) == normalizedQuery }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (targetFilePaths.size <= 1) "编辑标签"
                else "为 ${targetFilePaths.size} 项批量打标",
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索或输入新标签名…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (normalizedQuery.isNotEmpty() && !hasExactMatch) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PRESET_TAG_COLORS.forEach { hex ->
                            val selected = selectedColorHex == hex
                            val color = parseTagColorOrNull(hex) ?: MaterialTheme.colorScheme.primary
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(color)
                                    .then(
                                        if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                        else Modifier,
                                    )
                                    .clickable { selectedColorHex = hex },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        onClick = {
                            val nameToCreate = UserTagEntity.displayName(query)
                            if (nameToCreate.isNotEmpty()) {
                                scope.launch {
                                    val created = onCreateTag(nameToCreate, selectedColorHex)
                                    if (created != null) {
                                        currentStates[created.tagId] = BatchSelectionState.ON
                                        query = ""
                                    }
                                }
                            }
                        },
                        shape = RoundedCornerShape(LocalAlbumRadius.Button),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "新建标签「${UserTagEntity.displayName(query)}」并勾选",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (filteredTags.isEmpty()) {
                    Text(
                        text = if (allTags.isEmpty()) "还没有自定义标签，直接在上方输入名称即可创建"
                        else "未找到匹配标签，可点击上方直接新建",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                        items(filteredTags, key = { it.tagId }) { tag ->
                            val state = currentStates[tag.tagId] ?: BatchSelectionState.OFF
                            val toggleState = when (state) {
                                BatchSelectionState.ON -> ToggleableState.On
                                BatchSelectionState.INDETERMINATE -> ToggleableState.Indeterminate
                                BatchSelectionState.OFF -> ToggleableState.Off
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                                    .clickable(enabled = loaded) {
                                        currentStates[tag.tagId] = when (state) {
                                            BatchSelectionState.ON -> BatchSelectionState.OFF
                                            BatchSelectionState.OFF, BatchSelectionState.INDETERMINATE -> BatchSelectionState.ON
                                        }
                                    }
                                    .padding(vertical = 4.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TriStateCheckbox(
                                    state = toggleState,
                                    onClick = if (loaded) {
                                        {
                                            currentStates[tag.tagId] = when (state) {
                                                BatchSelectionState.ON -> BatchSelectionState.OFF
                                                BatchSelectionState.OFF, BatchSelectionState.INDETERMINATE -> BatchSelectionState.ON
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                )
                                TagColorDot(colorHex = tag.colorHex)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = tag.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${tag.mediaCount}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = loaded,
                onClick = {
                    val added = linkedSetOf<Long>()
                    val removed = linkedSetOf<Long>()
                    val allIds = (initialStates.keys + currentStates.keys).toSet()
                    allIds.forEach { tagId ->
                        val before = initialStates[tagId] ?: BatchSelectionState.OFF
                        val after = currentStates[tagId] ?: BatchSelectionState.OFF
                        if (after == BatchSelectionState.ON && before != BatchSelectionState.ON) {
                            added += tagId
                        } else if (after == BatchSelectionState.OFF && before != BatchSelectionState.OFF) {
                            removed += tagId
                        }
                    }
                    onApplyChanges(added, removed)
                    onDismiss()
                },
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 可复用的新建 / 编辑标签弹窗：支持名称输入、同名冲突行内报错、8 色色板选择与「置顶到首页」开关。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagCreateEditDialog(
    title: String,
    confirmText: String,
    initialName: String = "",
    initialColorHex: String? = null,
    initialPinned: Boolean = false,
    onSubmit: suspend (name: String, colorHex: String?, pinned: Boolean) -> Boolean,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(initialName) { mutableStateOf(initialName) }
    var colorHex by remember(initialColorHex) {
        mutableStateOf(initialColorHex?.takeIf { it.isNotBlank() } ?: PRESET_TAG_COLORS.first())
    }
    var pinned by remember(initialPinned) { mutableStateOf(initialPinned) }
    var errorText by remember(initialName) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        errorText = null
                    },
                    label = { Text("标签名称") },
                    placeholder = { Text("如 精选、旅行、壁纸") },
                    isError = errorText != null,
                    supportingText = errorText?.let { err -> { Text(err) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                ) {
                    PRESET_TAG_COLORS.chunked(4).forEach { rowColors ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            rowColors.forEach { hex ->
                                val selected = colorHex == hex
                                val color = parseTagColorOrNull(hex) ?: MaterialTheme.colorScheme.primary
                                Box(
                                    modifier = Modifier
                                        .size(LocalAlbumTouchTarget.MinSize)
                                        .clip(CircleShape)
                                        .clickable(enabled = !saving) { colorHex = hex }
                                        .semantics {
                                            contentDescription = "标签颜色 $hex"
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(28.dp)
                                            .clip(CircleShape)
                                            .background(color)
                                            .then(
                                                if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                                else Modifier,
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (selected) {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(15.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "置顶到首页快捷条",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "在照片页顶部优先展示该标签",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = pinned,
                        enabled = !saving,
                        onCheckedChange = { pinned = it },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && UserTagEntity.displayName(name).isNotEmpty(),
                onClick = {
                    saving = true
                    scope.launch {
                        val ok = try {
                            onSubmit(name, colorHex, pinned)
                        } finally {
                            saving = false
                        }
                        if (ok) {
                            onDismiss()
                        } else {
                            errorText = "已存在同名标签"
                        }
                    }
                },
            ) { Text(confirmText) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 自定义标签管理弹窗：新建、置顶到首页快捷条、重命名/改色、删除（不删原文件）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagManagerDialog(
    tags: List<UserTagDao.TagWithCount>,
    onCreateTag: suspend (name: String, colorHex: String?, pinned: Boolean) -> UserTagEntity?,
    onUpdateTag: suspend (tagId: Long, newName: String, colorHex: String?, pinned: Boolean) -> Boolean,
    onTogglePin: (tagId: Long, pinned: Boolean) -> Unit,
    onDeleteTag: (tagId: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var newTagName by remember { mutableStateOf("") }
    var newColorHex by remember { mutableStateOf(PRESET_TAG_COLORS.first()) }
    var editingTag by remember { mutableStateOf<UserTagDao.TagWithCount?>(null) }
    var deletingTag by remember { mutableStateOf<UserTagDao.TagWithCount?>(null) }

    editingTag?.let { target ->
        TagCreateEditDialog(
            title = "编辑标签",
            confirmText = "保存",
            initialName = target.name,
            initialColorHex = target.colorHex,
            initialPinned = target.pinned,
            onSubmit = { editName, editColor, editPinned ->
                onUpdateTag(target.tagId, editName, editColor, editPinned)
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
                        onDeleteTag(target.tagId)
                        deletingTag = null
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingTag = null }) { Text("取消") }
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("管理自定义标签") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = newTagName,
                        onValueChange = { newTagName = it },
                        placeholder = { Text("新建标签名（如 精选、壁纸）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    IconButton(
                        enabled = UserTagEntity.displayName(newTagName).isNotEmpty(),
                        onClick = {
                            val name = newTagName
                            scope.launch {
                                if (onCreateTag(name, newColorHex, false) != null) {
                                    newTagName = ""
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "创建标签")
                    }
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PRESET_TAG_COLORS.forEach { hex ->
                        val selected = newColorHex == hex
                        val color = parseTagColorOrNull(hex) ?: MaterialTheme.colorScheme.primary
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(color)
                                .then(
                                    if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                    else Modifier,
                                )
                                .clickable { newColorHex = hex },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                HorizontalDivider()
                if (tags.isEmpty()) {
                    Text(
                        text = "暂无自定义标签。创建后可在查看器、时间线或相册多选中快速打标，并直接在首页/搜索页筛选。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                        items(tags, key = { it.tagId }) { tag ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TagColorDot(colorHex = tag.colorHex)
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = tag.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (tag.pinned) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${tag.mediaCount} 项" + if (tag.pinned) " · 已置顶首页" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                }
                                IconButton(onClick = { onTogglePin(tag.tagId, !tag.pinned) }) {
                                    Icon(
                                        imageVector = if (tag.pinned) Icons.Default.PushPin else Icons.Outlined.PushPin,
                                        contentDescription = if (tag.pinned) "取消置顶" else "置顶到首页",
                                        tint = if (tag.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                IconButton(onClick = { editingTag = tag }) {
                                    Icon(Icons.Default.Edit, contentDescription = "编辑", modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { deletingTag = tag }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "删除",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

/**
 * 新建 / 重命名自定义分类弹窗。
 */
@Composable
fun CustomAlbumNameDialog(
    title: String,
    initialName: String = "",
    confirmText: String = "确定",
    subtitle: String? = null,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small)) {
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("分类名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.trim().isNotEmpty(),
                onClick = {
                    onConfirm(name.trim())
                    onDismiss()
                },
            ) { Text(confirmText) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 多选/单张加入自定义多级分类弹窗（三态勾选 + 就地新建分类，纯索引零磁盘复制）。
 */
@Composable
fun AddToCustomAlbumDialog(
    targetFilePaths: List<String>,
    customAlbumTree: List<CustomAlbumNode>,
    loadInitialStates: suspend (List<String>) -> Map<Long, BatchSelectionState>,
    onCreateAlbum: (name: String, parentId: Long?, onCreated: (Long?) -> Unit) -> Unit,
    onApplyChanges: (addedAlbumIds: Set<Long>, removedAlbumIds: Set<Long>) -> Unit,
    onDismiss: () -> Unit,
) {
    val flatNodes = remember(customAlbumTree) { CustomAlbumTreeBuilder.flattenPreOrder(customAlbumTree) }
    var loaded by remember { mutableStateOf(false) }
    val initialStates = remember { mutableStateMapOf<Long, BatchSelectionState>() }
    val currentStates = remember { mutableStateMapOf<Long, BatchSelectionState>() }
    var showCreateRoot by remember { mutableStateOf(false) }

    LaunchedEffect(targetFilePaths) {
        initialStates.clear()
        currentStates.clear()
        val map = loadInitialStates(targetFilePaths)
        initialStates.putAll(map)
        currentStates.putAll(map)
        loaded = true
    }

    if (showCreateRoot) {
        CustomAlbumNameDialog(
            title = "新建自定义分类",
            subtitle = "可勾选多个分类同时归类。",
            confirmText = "创建并勾选",
            onConfirm = { newName ->
                onCreateAlbum(newName, null) { createdId ->
                    if (createdId != null) {
                        currentStates[createdId] = BatchSelectionState.ON
                    }
                }
            },
            onDismiss = { showCreateRoot = false },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (targetFilePaths.size <= 1) "加入自定义分类"
                else "将 ${targetFilePaths.size} 项加入分类",
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Surface(
                    onClick = { showCreateRoot = true },
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Default.CreateNewFolder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "新建顶层分类",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (flatNodes.isEmpty()) {
                    Text(
                        text = "暂无自定义分类，点上方即可创建。同一张照片可同时归属多个多级分类。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                        items(flatNodes, key = { it.albumId }) { node ->
                            val state = currentStates[node.albumId] ?: BatchSelectionState.OFF
                            val toggleState = when (state) {
                                BatchSelectionState.ON -> ToggleableState.On
                                BatchSelectionState.INDETERMINATE -> ToggleableState.Indeterminate
                                BatchSelectionState.OFF -> ToggleableState.Off
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                                    .clickable(enabled = loaded) {
                                        currentStates[node.albumId] = when (state) {
                                            BatchSelectionState.ON -> BatchSelectionState.OFF
                                            BatchSelectionState.OFF, BatchSelectionState.INDETERMINATE -> BatchSelectionState.ON
                                        }
                                    }
                                    .padding(start = (node.depth * 14).dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TriStateCheckbox(
                                    state = toggleState,
                                    onClick = if (loaded) {
                                        {
                                            currentStates[node.albumId] = when (state) {
                                                BatchSelectionState.ON -> BatchSelectionState.OFF
                                                BatchSelectionState.OFF, BatchSelectionState.INDETERMINATE -> BatchSelectionState.ON
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                )
                                Icon(
                                    imageVector = if (node.isLeaf) Icons.Default.Folder else Icons.Default.FolderOpen,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = node.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${node.totalMediaCount}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = loaded,
                onClick = {
                    val added = linkedSetOf<Long>()
                    val removed = linkedSetOf<Long>()
                    val allIds = (initialStates.keys + currentStates.keys).toSet()
                    allIds.forEach { albumId ->
                        val before = initialStates[albumId] ?: BatchSelectionState.OFF
                        val after = currentStates[albumId] ?: BatchSelectionState.OFF
                        if (after == BatchSelectionState.ON && before != BatchSelectionState.ON) {
                            added += albumId
                        } else if (after == BatchSelectionState.OFF && before != BatchSelectionState.OFF) {
                            removed += albumId
                        }
                    }
                    onApplyChanges(added, removed)
                    onDismiss()
                },
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 单目标分类选择弹窗：用于“移动父分类（支持选顶层）”或“将选中照片虚拟移至其他分类”。
 */
@Composable
fun PickTargetCustomAlbumDialog(
    title: String,
    customAlbumTree: List<CustomAlbumNode>,
    excludedAlbumIds: Set<Long> = emptySet(),
    allowRootOption: Boolean = false,
    onSelect: (targetAlbumId: Long?) -> Unit,
    onDismiss: () -> Unit,
) {
    val flatNodes = remember(customAlbumTree, excludedAlbumIds) {
        CustomAlbumTreeBuilder.flattenPreOrder(customAlbumTree)
            .filter { it.albumId !in excludedAlbumIds }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                if (allowRootOption) {
                    item(key = "root-option") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = LocalAlbumTouchTarget.MinSize)
                                .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                                .clickable {
                                    onSelect(null)
                                    onDismiss()
                                }
                                .padding(horizontal = LocalAlbumSpacing.Small, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.FolderOpen, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(10.dp))
                            Text("顶层（根分类）", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (flatNodes.isEmpty() && !allowRootOption) {
                    item(key = "empty-target") {
                        Text(
                            text = "没有可选的目标分类。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.padding(vertical = LocalAlbumSpacing.Medium),
                        )
                    }
                } else {
                    items(flatNodes, key = { it.albumId }) { node ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = LocalAlbumTouchTarget.MinSize)
                                .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                                .clickable {
                                    onSelect(node.albumId)
                                    onDismiss()
                                }
                                .padding(start = (8 + node.depth * 14).dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (node.isLeaf) Icons.Default.Folder else Icons.Default.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = node.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
