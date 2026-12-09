package com.renyxin.localalbum.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.core.analysis.SimilarPhotoGrouper
import com.renyxin.localalbum.data.repo.DuplicateGroup
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.LoadingStateView
import com.renyxin.localalbum.ui.LocalAlbumSubScreenTopBar
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget
import kotlinx.coroutines.launch

/**
 * 重复与相似照片管理界面。
 *
 * 功能：
 * - 按 [DuplicateGroup] 分组展示完全重复的照片/视频（SHA-256 一致）
 * - Full 版可选展示「相似与连拍」分组（复用 CLIP 语义向量 + 质量分推荐最佳保留项）
 * - 每组高亮推荐保留项，支持「保留最佳删除其余」一键清理（移入回收站）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DuplicatePhotosScreen(
    duplicateGroups: List<DuplicateGroup>,
    isLoading: Boolean,
    scannedCount: Long,
    lastError: String?,
    onBack: () -> Unit,
    onKeepOneDeleteRest: (String, String?) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    showSimilarTab: Boolean = false,
    similarGroups: List<SimilarPhotoGrouper.SimilarGroup> = emptyList(),
    isSimilarLoading: Boolean = false,
    onLoadSimilar: () -> Unit = {},
    onKeepBestDeleteSimilar: (SimilarPhotoGrouper.SimilarGroup, String) -> Unit = { _, _ -> },
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableIntStateOf(0) } // 0=完全重复, 1=相似与连拍
    var confirmGroupId by remember { mutableStateOf<String?>(null) }
    var confirmSimilarGroup by remember { mutableStateOf<SimilarPhotoGrouper.SimilarGroup?>(null) }

    LaunchedEffect(activeTab, showSimilarTab) {
        if (showSimilarTab && activeTab == 1 && similarGroups.isEmpty() && !isSimilarLoading) {
            onLoadSimilar()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            LocalAlbumSubScreenTopBar(
                title = if (showSimilarTab) "重复与相似照片" else "重复照片",
                onBack = onBack,
                actions = {
                    IconButton(onClick = {
                        if (showSimilarTab && activeTab == 1) onLoadSimilar() else onRefresh()
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (showSimilarTab) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small),
                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                ) {
                    FilterChip(
                        selected = activeTab == 0,
                        onClick = { activeTab = 0 },
                        label = { Text("完全重复 (${duplicateGroups.size})") },
                    )
                    FilterChip(
                        selected = activeTab == 1,
                        onClick = { activeTab = 1 },
                        label = { Text("相似与连拍 (${similarGroups.size})") },
                    )
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (showSimilarTab && activeTab == 1) {
                    when {
                        isSimilarLoading && similarGroups.isEmpty() -> {
                            LoadingStateView(
                                message = "正在基于语义向量聚合连拍与相似照片…",
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        similarGroups.isEmpty() -> {
                            EmptySimilarState(modifier = Modifier.fillMaxSize(), onRefresh = onLoadSimilar)
                        }
                        else -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Medium),
                                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Standard),
                            ) {
                                items(similarGroups, key = { it.groupId }) { group ->
                                    SimilarGroupCard(
                                        group = group,
                                        onKeepBest = { confirmSimilarGroup = group },
                                    )
                                }
                            }
                        }
                    }
                } else if (isLoading && duplicateGroups.isEmpty()) {
                    LoadingStateView(
                        message = "正在后台检测重复项…\n已扫描 $scannedCount 项，可离开此页面",
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (duplicateGroups.isEmpty()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (lastError != null) {
                            Text(
                                text = "上次检测未完成，可重新开始",
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(LocalAlbumSpacing.Standard),
                            )
                        }
                        EmptyDuplicateState(modifier = Modifier.weight(1f), onRefresh = onRefresh)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Medium),
                        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Standard),
                    ) {
                        items(duplicateGroups, key = { it.groupId }) { group ->
                            DuplicateGroupCard(
                                group = group,
                                onKeepOne = { confirmGroupId = group.groupId },
                            )
                        }
                    }
                }
            }
        }
    }

    // "保留一项删除其余"确认对话框（完全重复）
    confirmGroupId?.let { gid ->
        val group = duplicateGroups.find { it.groupId == gid }
        val keepPath = group?.recommendedKeepPath
        val removeCount = (group?.filePaths?.size ?: 0) - 1
        val wastedBytes = group?.let { g ->
            g.filePaths.filter { it != keepPath }.sumOf { g.fileSizes[it] ?: 0L }
        } ?: 0L
        AlertDialog(
            onDismissRequest = { confirmGroupId = null },
            icon = {
                Icon(Icons.Default.CleaningServices, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            },
            title = { Text("删除重复项") },
            text = {
                Text(
                    "将保留 1 项（推荐项），其余 $removeCount 项移入回收站。" +
                        "可释放约 ${formatFileSize(wastedBytes)} 存储空间。是否继续？"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onKeepOneDeleteRest(gid, keepPath)
                    scope.launch { snackbarHostState.showSnackbar("已保留 1 项，$removeCount 项移入回收站") }
                    confirmGroupId = null
                }) { Text("删除重复项", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmGroupId = null }) { Text("取消") } },
        )
    }

    // "保留最佳删除其余"确认对话框（相似与连拍）
    confirmSimilarGroup?.let { group ->
        val keepPath = group.recommendedKeepPath
        val removeCount = (group.filePaths.size - 1).coerceAtLeast(0)
        val wastedBytes = group.filePaths.filter { it != keepPath }.sumOf { group.fileSizes[it] ?: 0L }
        AlertDialog(
            onDismissRequest = { confirmSimilarGroup = null },
            icon = {
                Icon(Icons.Default.CleaningServices, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            },
            title = { Text("清理相似照片") },
            text = {
                Text(
                    "将按画面质量与分辨率保留 1 张最佳照片，其余 $removeCount 张移入回收站（可恢复），" +
                        "约可释放 ${formatFileSize(wastedBytes)}。是否继续？"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onKeepBestDeleteSimilar(group, keepPath)
                    scope.launch { snackbarHostState.showSnackbar("已保留最佳照片，$removeCount 项移入回收站") }
                    confirmSimilarGroup = null
                }) { Text("保留最佳并清理", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmSimilarGroup = null }) { Text("取消") } },
        )
    }
}

/**
 * 重复组卡片，展示组内完全重复的文件。
 */
@Composable
private fun DuplicateGroupCard(
    group: DuplicateGroup,
    onKeepOne: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current

    SectionCard(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
    ) {
        // 组标题行
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Surface(
                    shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Spacer(Modifier.width(LocalAlbumSpacing.Medium))
                Column {
                    Text(
                        text = "完全重复 · ${group.filePaths.size} 项",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    val wasted = group.filePaths.drop(1).sumOf { group.fileSizes[it] ?: 0L }
                    Text(
                        text = "可释放 ${formatFileSize(wasted)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            OutlinedButton(
                onClick = onKeepOne,
                enabled = group.filePaths.size > 1,
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                modifier = Modifier.heightIn(min = LocalAlbumTouchTarget.MinSize),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Icon(Icons.Default.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(LocalAlbumSpacing.XSmall))
                Text("清理重复")
            }
        }

        // 横向滚动展示组内文件
        LazyRow(horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small)) {
            items(group.filePaths, key = { it }) { path ->
                val isKeep = path == group.recommendedKeepPath
                DuplicatePhotoThumb(
                    path = path,
                    isRecommendedKeep = isKeep,
                    fileSize = group.fileSizes[path] ?: 0L,
                    context = context,
                )
            }
        }
    }
}

@Composable
private fun DuplicatePhotoThumb(
    path: String,
    isRecommendedKeep: Boolean,
    fileSize: Long,
    context: android.content.Context,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(96.dp)
            .clip(RoundedCornerShape(LocalAlbumRadius.Button))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(
                    com.renyxin.localalbum.core.storage.MediaCoilModel.forPath(
                        path,
                        com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.SIZE_GRID,
                    ),
                )
                .allowRgb565(true)
                .crossfade(true)
                .size(256)
                .build(),
            contentDescription = null,
            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(LocalAlbumRadius.Button)),
            contentScale = ContentScale.Crop,
        )

        // "保留"角标
        AnimatedVisibility(
            visible = isRecommendedKeep,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            Surface(
                shape = RoundedCornerShape(bottomEnd = LocalAlbumRadius.Compact),
                color = MaterialTheme.colorScheme.tertiary,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = "推荐保留",
                        tint = MaterialTheme.colorScheme.onTertiary,
                        modifier = Modifier.size(12.dp),
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        "保留",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiary,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        // 文件大小角标
        Surface(
            modifier = Modifier.align(Alignment.BottomEnd).padding(LocalAlbumSpacing.XSmall),
            shape = RoundedCornerShape(LocalAlbumRadius.Compact),
            color = Color.Black.copy(alpha = 0.55f),
        ) {
            Text(
                text = formatFileSize(fileSize),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun EmptyDuplicateState(modifier: Modifier = Modifier, onRefresh: () -> Unit = {}) {
    EmptyStateView(
        icon = Icons.Default.CleaningServices,
        title = "暂无重复照片",
        description = "扫描完成后，系统会自动检测完全重复的照片和视频。",
        actionLabel = "立即扫描",
        onAction = onRefresh,
        modifier = modifier,
    )
}

@Composable
private fun SimilarGroupCard(
    group: SimilarPhotoGrouper.SimilarGroup,
    onKeepBest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val simPercent = (group.averageSimilarity * 100).toInt().coerceIn(0, 100)
    val wasted = group.recommendedDeletePaths.sumOf { group.fileSizes[it] ?: 0L }

    SectionCard(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (group.isBurst) {
                        "连拍精选 · ${group.filePaths.size} 张"
                    } else {
                        "高度相似 · ${group.filePaths.size} 张"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "相似度约 $simPercent% · 清理可释放 ${formatFileSize(wasted)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = onKeepBest,
                enabled = group.filePaths.size > 1,
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                modifier = Modifier.heightIn(min = LocalAlbumTouchTarget.MinSize),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Icon(Icons.Default.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(LocalAlbumSpacing.XSmall))
                Text("保留最佳")
            }
        }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small)) {
            items(group.filePaths, key = { it }) { path ->
                val isKeep = path == group.recommendedKeepPath
                DuplicatePhotoThumb(
                    path = path,
                    isRecommendedKeep = isKeep,
                    fileSize = group.fileSizes[path] ?: 0L,
                    context = context,
                )
            }
        }
    }
}

@Composable
private fun EmptySimilarState(modifier: Modifier = Modifier, onRefresh: () -> Unit = {}) {
    EmptyStateView(
        icon = Icons.Default.CleaningServices,
        title = "暂未发现相似或连拍组",
        description = "完成语义分析后，可自动识别连拍与高度相似照片，并按清晰度推荐最佳保留项。",
        actionLabel = "重新检测",
        onAction = onRefresh,
        modifier = modifier,
    )
}

/**
 * 格式化文件大小为人类可读字符串。
 */
private fun formatFileSize(bytes: Long): String {
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024 * 1024 * 1024 -> "${"%.1f".format(bytes.toDouble() / (1024 * 1024))} MB"
        else -> "${"%.2f".format(bytes.toDouble() / (1024 * 1024 * 1024))} GB"
    }
}
