package com.renyxin.localalbum.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as lazyListItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import com.renyxin.localalbum.core.storage.MediaCoilModel
import com.renyxin.localalbum.core.storage.MediaLocator
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.pipeline.StageFileProgress
import com.renyxin.localalbum.data.repo.FaceCluster
import com.renyxin.localalbum.data.repo.FaceMergeSuggestion
import com.renyxin.localalbum.data.repo.FaceStats
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.LoadingStateView
import com.renyxin.localalbum.ui.LocalAlbumSubScreenTopBar
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.components.AnalysisProgressGrid
import com.renyxin.localalbum.ui.components.MediaGridCell
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import kotlinx.coroutines.flow.Flow

/**
 * 人脸相册界面（Phase 3.3 / Phase 4 完善）。
 *
 * 功能：
 * - 按 [FaceCluster] 分组展示检测到的人物，展示真实人脸裁剪头像
 * - 支持为人物命名（同步 FTS，可直接按姓名搜索）、合并相似人物、隐藏/恢复路人
 * - 点击进入该人物的照片列表（支持多人合照归属所有出镜人物），长按照片可从该人物移除
 * - 刷新按钮触发轻量人物原型维护而非全库重扫
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun FacesScreen(
    faceClusters: List<FaceCluster>,
    faceStats: FaceStats,
    pagedMediaForCluster: (String) -> Flow<PagingData<MediaItem>>,
    isLoading: Boolean,
    onBack: () -> Unit,
    onMediaClick: (MediaItem, String) -> Unit,
    onSetName: (String, String?) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    onAddIdentityTag: (String, String) -> Unit = { _, _ -> },
    onRemoveIdentityTag: (String, String) -> Unit = { _, _ -> },
    hiddenFaceClusters: List<FaceCluster> = emptyList(),
    onSetHidden: (String, Boolean) -> Unit = { _, _ -> },
    onMergeClusters: (String, String) -> Unit = { _, _ -> },
    onRemovePhotoFromCluster: (String, String) -> Unit = { _, _ -> },
    loadMergeSuggestions: suspend () -> List<FaceMergeSuggestion> = { emptyList() },
    stageFileProgress: StageFileProgress = StageFileProgress.EMPTY,
    isPipelineRunning: Boolean = false,
    showAnalysisProgressUi: Boolean = true,
) {
    var namingClusterId by remember { mutableStateOf<String?>(null) }
    var selectedClusterId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var menuClusterId by remember { mutableStateOf<String?>(null) }
    var mergingSourceClusterId by remember { mutableStateOf<String?>(null) }
    var showHiddenDialog by remember { mutableStateOf(false) }
    var removeConfirmPair by remember { mutableStateOf<Pair<String, MediaItem>?>(null) }
    var mergeSuggestions by remember { mutableStateOf<List<FaceMergeSuggestion>>(emptyList()) }
    var lastAutoClusterTotal by remember { mutableStateOf(0) }

    LaunchedEffect(faceStats.totalFaces, faceStats.clusteredFaces) {
        if (faceStats.totalFaces > 0 &&
            faceStats.clusteredFaces < faceStats.totalFaces &&
            lastAutoClusterTotal < faceStats.totalFaces
        ) {
            lastAutoClusterTotal = faceStats.totalFaces
            onRefresh()
        }
    }

    LaunchedEffect(mergingSourceClusterId) {
        if (mergingSourceClusterId != null) {
            mergeSuggestions = runCatching { loadMergeSuggestions() }.getOrDefault(emptyList())
        }
    }

    // 详情视图返回：优先返回聚类列表，而非退出页面
    BackHandler(enabled = selectedClusterId != null) {
        selectedClusterId = null
    }

    val selectedCluster = selectedClusterId?.let { id ->
        faceClusters.find { it.clusterId == id }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            LocalAlbumSubScreenTopBar(
                title = if (selectedClusterId != null) {
                    selectedCluster?.personName ?: "人物 ${selectedClusterId?.take(6)}"
                } else {
                    "人物"
                },
                onBack = {
                    if (selectedClusterId != null) {
                        selectedClusterId = null
                    } else {
                        onBack()
                    }
                },
                actions = {
                    val activeId = selectedClusterId
                    if (activeId != null) {
                        IconButton(onClick = { namingClusterId = activeId }) {
                            Icon(Icons.Default.Edit, contentDescription = "命名人物")
                        }
                        if (faceClusters.size > 1) {
                            IconButton(onClick = { mergingSourceClusterId = activeId }) {
                                Icon(Icons.Default.Group, contentDescription = "合并到其他人物")
                            }
                        }
                        IconButton(onClick = {
                            onSetHidden(activeId, true)
                            selectedClusterId = null
                        }) {
                            Icon(Icons.Default.VisibilityOff, contentDescription = "隐藏此人物")
                        }
                    } else {
                        if (hiddenFaceClusters.isNotEmpty()) {
                            IconButton(onClick = { showHiddenDialog = true }) {
                                Icon(Icons.Default.VisibilityOff, contentDescription = "已隐藏的人物")
                            }
                        }
                        IconButton(onClick = onRefresh) {
                            Icon(Icons.Default.Refresh, contentDescription = "整理人物聚类")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            // 聚类详情视图：按 selectedClusterId 创建并收集独立分页流。
            if (selectedClusterId != null) {
                val clusterId = selectedClusterId!!
                val clusterPaging = remember(clusterId) { pagedMediaForCluster(clusterId) }
                Column(modifier = Modifier.fillMaxSize()) {
                    FaceClusterDetailHeader(
                        clusterId = clusterId,
                        cluster = selectedCluster,
                        onEditIdentity = { namingClusterId = clusterId },
                    )
                    FaceClusterDetailContent(
                        clusterId = clusterId,
                        clusterPhotos = clusterPaging,
                        onMediaClick = onMediaClick,
                        onMediaLongClick = { item -> removeConfirmPair = clusterId to item },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            } else if (shouldShowAnalysisProgressGrid(
                showAnalysisProgressUi = showAnalysisProgressUi,
                isPipelineRunning = isPipelineRunning,
                hasFileProgress = stageFileProgress.files.isNotEmpty(),
            )) {
                Column(modifier = Modifier.fillMaxSize()) {
                    AnalysisProgressGrid(
                        stageProgress = stageFileProgress,
                        modifier = Modifier.weight(0.42f),
                    )
                    if (faceClusters.isNotEmpty()) {
                        FaceClusterGrid(
                            faceClusters = faceClusters,
                            faceStats = faceStats,
                            onClusterClick = { cluster -> selectedClusterId = cluster.clusterId },
                            onClusterLongClick = { cluster -> menuClusterId = cluster.clusterId },
                            onEditIdentity = { cluster -> namingClusterId = cluster.clusterId },
                            modifier = Modifier.weight(0.58f),
                        )
                    }
                }
            } else if (isLoading && faceClusters.isEmpty()) {
                LoadingStateView(
                    message = "正在加载人脸聚类…",
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (faceClusters.isEmpty()) {
                EmptyFacesState(
                    faceStats = faceStats,
                    onTriggerClustering = onRefresh,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                FaceClusterGrid(
                    faceClusters = faceClusters,
                    faceStats = faceStats,
                    onClusterClick = { cluster -> selectedClusterId = cluster.clusterId },
                    onClusterLongClick = { cluster -> menuClusterId = cluster.clusterId },
                    onEditIdentity = { cluster -> namingClusterId = cluster.clusterId },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    // 长按人物卡片快捷菜单
    menuClusterId?.let { cid ->
        val cluster = faceClusters.find { it.clusterId == cid }
        val title = cluster?.personName ?: "人物 ${cid.take(6)}"
        AlertDialog(
            onDismissRequest = { menuClusterId = null },
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            menuClusterId = null
                            namingClusterId = cid
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("为人物命名 / 修改名称") }
                    if (faceClusters.size > 1) {
                        TextButton(
                            onClick = {
                                menuClusterId = null
                                mergingSourceClusterId = cid
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("合并到其他人物") }
                    }
                    TextButton(
                        onClick = {
                            menuClusterId = null
                            onSetHidden(cid, true)
                            if (selectedClusterId == cid) selectedClusterId = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("隐藏此人物（可随时恢复）", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = { menuClusterId = null }) { Text("关闭") }
            },
        )
    }

    // 人物命名与多身份标签编辑对话框
    namingClusterId?.let { clusterId ->
        val cluster = faceClusters.find { it.clusterId == clusterId }
        FaceIdentityEditorDialog(
            clusterId = clusterId,
            initialName = cluster?.personName.orEmpty(),
            identityTags = cluster?.identityTags.orEmpty(),
            onDismiss = { namingClusterId = null },
            onConfirmNameAndPendingTag = { finalName, pendingTag ->
                onSetName(clusterId, finalName)
                if (!pendingTag.isNullOrBlank()) {
                    onAddIdentityTag(clusterId, pendingTag)
                }
                namingClusterId = null
            },
            onAddTag = { tag -> onAddIdentityTag(clusterId, tag) },
            onRemoveTag = { tag -> onRemoveIdentityTag(clusterId, tag) },
        )
    }

    // 合并人物选择器（优先置顶算法建议的高相似人物）
    mergingSourceClusterId?.let { sourceId ->
        val sourceCluster = faceClusters.find { it.clusterId == sourceId }
        val suggestedScoreByTarget = buildMap<String, Float> {
            mergeSuggestions.forEach { s ->
                if (s.sourceClusterId == sourceId) put(s.targetClusterId, s.similarity)
                else if (s.targetClusterId == sourceId) put(s.sourceClusterId, s.similarity)
            }
        }
        val candidates = faceClusters
            .filter { it.clusterId != sourceId }
            .sortedWith(
                compareByDescending<FaceCluster> { suggestedScoreByTarget[it.clusterId] ?: -1f }
                    .thenByDescending { it.faceCount },
            )
        AlertDialog(
            onDismissRequest = { mergingSourceClusterId = null },
            title = { Text("将「${sourceCluster?.personName ?: "人物 ${sourceId.take(6)}"}」合并到…") },
            text = {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    lazyListItems(candidates, key = { it.clusterId }) { target ->
                        val sim = suggestedScoreByTarget[target.clusterId]
                        Surface(
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            color = if (sim != null) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onMergeClusters(sourceId, target.clusterId)
                                    mergingSourceClusterId = null
                                    if (selectedClusterId == sourceId) selectedClusterId = target.clusterId
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val thumb = resolveClusterFaceThumb(
                                    representativeThumb = target.representativeThumb,
                                    fallbackPath = target.filePaths.firstOrNull(),
                                )
                                if (thumb != null) {
                                    AsyncImage(
                                        model = ImageRequest.Builder(LocalContext.current)
                                            .data(MediaCoilModel.forPath(thumb, MediaCoilModel.SIZE_FACES))
                                            .size(128)
                                            .build(),
                                        contentDescription = null,
                                        modifier = Modifier.size(40.dp).clip(CircleShape),
                                        contentScale = ContentScale.Crop,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        target.personName ?: "人物 ${target.clusterId.take(6)}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        buildString {
                                            append("${target.faceCount} 张照片")
                                            if (sim != null) append(" · 推荐合并 (${(sim * 100).toInt()}%)")
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (sim != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { mergingSourceClusterId = null }) { Text("取消") }
            },
        )
    }

    // 已隐藏人物恢复列表
    if (showHiddenDialog) {
        AlertDialog(
            onDismissRequest = { showHiddenDialog = false },
            title = { Text("已隐藏的人物 (${hiddenFaceClusters.size})") },
            text = {
                if (hiddenFaceClusters.isEmpty()) {
                    Text("当前没有隐藏的人物", style = MaterialTheme.typography.bodyMedium)
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        lazyListItems(hiddenFaceClusters, key = { it.clusterId }) { cluster ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val thumb = resolveClusterFaceThumb(
                                    representativeThumb = cluster.representativeThumb,
                                    fallbackPath = cluster.filePaths.firstOrNull(),
                                )
                                if (thumb != null) {
                                    AsyncImage(
                                        model = ImageRequest.Builder(LocalContext.current)
                                            .data(MediaCoilModel.forPath(thumb, MediaCoilModel.SIZE_FACES))
                                            .size(128)
                                            .build(),
                                        contentDescription = null,
                                        modifier = Modifier.size(36.dp).clip(CircleShape),
                                        contentScale = ContentScale.Crop,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        cluster.personName ?: "人物 ${cluster.clusterId.take(6)}",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Text(
                                        "${cluster.faceCount} 张照片",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                }
                                IconButton(onClick = { onSetHidden(cluster.clusterId, false) }) {
                                    Icon(Icons.Default.Visibility, contentDescription = "恢复显示")
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHiddenDialog = false }) { Text("关闭") }
            },
        )
    }

    // 从人物移除单张误聚照片确认框
    removeConfirmPair?.let { (cid, item) ->
        AlertDialog(
            onDismissRequest = { removeConfirmPair = null },
            title = { Text("从该人物移除照片") },
            text = { Text("仅将「${item.fileName}」从此人物分组中移出，不会删除原照片。") },
            confirmButton = {
                TextButton(onClick = {
                    onRemovePhotoFromCluster(cid, item.filePath)
                    removeConfirmPair = null
                }) { Text("移出", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { removeConfirmPair = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun FaceClusterGrid(
    faceClusters: List<FaceCluster>,
    faceStats: FaceStats,
    onClusterClick: (FaceCluster) -> Unit,
    onClusterLongClick: (FaceCluster) -> Unit = {},
    onEditIdentity: (FaceCluster) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        SectionCard(
            modifier = Modifier.padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small),
            contentPadding = PaddingValues(LocalAlbumSpacing.Medium),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                StatItem(label = "人物", value = "${faceStats.clusterCount}")
                StatItem(label = "人脸", value = "${faceStats.totalFaces}")
                StatItem(label = "已聚类", value = "${faceStats.clusteredFaces}")
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 110.dp),
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small),
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            items(faceClusters, key = { it.clusterId }) { cluster ->
                FaceClusterCard(
                    cluster = cluster,
                    onClick = { onClusterClick(cluster) },
                    onLongClick = { onClusterLongClick(cluster) },
                    onEditIdentity = { onEditIdentity(cluster) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FaceClusterDetailHeader(
    clusterId: String,
    cluster: FaceCluster?,
    onEditIdentity: () -> Unit,
) {
    val tags = cluster?.identityTags.orEmpty()
    val nameText = cluster?.personName?.let { "名称：$it" } ?: "未命名人物（点击命名）"
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = nameText,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onEditIdentity)
                        .padding(vertical = 4.dp),
                )
                TextButton(onClick = onEditIdentity) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("编辑标签")
                }
            }
            if (tags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tags.forEach { tag ->
                        IdentityTagPill(
                            text = tag,
                            onClick = onEditIdentity,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FaceIdentityEditorDialog(
    clusterId: String,
    initialName: String,
    identityTags: List<String>,
    onDismiss: () -> Unit,
    onConfirmNameAndPendingTag: (finalName: String?, pendingTag: String?) -> Unit,
    onAddTag: (String) -> Unit,
    onRemoveTag: (String) -> Unit,
) {
    var nameInput by remember(clusterId) { mutableStateOf(initialName) }
    var tagInput by remember(clusterId) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Default.Person,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text("为人物命名") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "设置名称与身份标签 / 别名，均可直接搜索。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("人物名称") },
                    placeholder = { Text("输入名称（留空取消命名）") },
                    singleLine = true,
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "身份标签 / 别名（点 × 移除）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (identityTags.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        identityTags.forEach { tag ->
                            InputChip(
                                selected = true,
                                onClick = {},
                                label = { Text(tag, maxLines = 1, softWrap = false) },
                                trailingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(24.dp)
                                            .clip(CircleShape)
                                            .clickable { onRemoveTag(tag) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "移除标签 $tag",
                                            modifier = Modifier.size(15.dp),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                val suggestedTags = remember(identityTags) {
                    val existing = identityTags.mapTo(HashSet()) { it.trim() }
                    listOf("家人", "朋友", "同事", "同学").filterNot { it in existing }
                }
                if (suggestedTags.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        suggestedTags.forEach { preset ->
                            AssistChip(
                                onClick = { onAddTag(preset) },
                                label = { Text("+ $preset", maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = tagInput,
                        onValueChange = { tagInput = it },
                        label = { Text("添加身份标签") },
                        placeholder = { Text("如：家人、同事") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                val trimmed = tagInput.trim()
                                if (trimmed.isNotEmpty()) {
                                    onAddTag(trimmed)
                                    tagInput = ""
                                }
                            },
                        ),
                        shape = RoundedCornerShape(LocalAlbumRadius.Button),
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        enabled = tagInput.isNotBlank(),
                        onClick = {
                            val trimmed = tagInput.trim()
                            if (trimmed.isNotEmpty()) {
                                onAddTag(trimmed)
                                tagInput = ""
                            }
                        },
                    ) {
                        Text("添加")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val finalName = nameInput.trim().ifBlank { null }
                val pendingTag = tagInput.trim().ifBlank { null }
                onConfirmNameAndPendingTag(finalName, pendingTag)
            }) {
                Text("确定", color = MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 聚类详情视图：以 3 列网格展示该人物的所有照片。
 * 点击照片进入大图浏览，长按照片可从该人物移除。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FaceClusterDetailContent(
    clusterId: String,
    clusterPhotos: Flow<PagingData<MediaItem>>,
    onMediaClick: (MediaItem, String) -> Unit,
    onMediaLongClick: (MediaItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val pagedItems = clusterPhotos.collectAsLazyPagingItems()
    if (pagedItems.itemCount == 0 && pagedItems.loadState.refresh is androidx.paging.LoadState.Loading) {
        LoadingStateView(
            message = "正在加载照片…",
            modifier = modifier,
        )
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(LocalAlbumSpacing.XSmall),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(
            count = pagedItems.itemCount,
            key = pagedItems.itemKey { it.filePath },
        ) { index ->
            val item = pagedItems[index] ?: return@items
            MediaGridCell(
                item = item,
                onClick = { onMediaClick(item, clusterId) },
                onLongClick = { onMediaLongClick(item) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun FaceClusterCard(
    cluster: FaceCluster,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    onEditIdentity: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val displayName = cluster.personName ?: "人物 ${cluster.clusterId.take(6)}"

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(LocalAlbumRadius.Card))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // 人脸代表图（圆形）：不叠加内层 clickable，确保长按头像也可触发外层卡片快捷菜单
            Box(
                modifier = Modifier
                    .size(88.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            ) {
                val thumbPath = resolveClusterFaceThumb(
                    representativeThumb = cluster.representativeThumb,
                    fallbackPath = cluster.filePaths.firstOrNull(),
                )
                if (thumbPath != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(MediaCoilModel.forPath(thumbPath, MediaCoilModel.SIZE_FACES))
                            .crossfade(true)
                            .size(256)
                            .build(),
                        contentDescription = displayName,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Icon(
                        Icons.Default.Face,
                        contentDescription = displayName,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(44.dp),
                    )
                }
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                    .clickable(onClick = onEditIdentity)
                    .heightIn(min = 32.dp)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    imageVector = Icons.Default.Edit,
                    contentDescription = "编辑人物名称与标签",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                    modifier = Modifier.size(12.dp),
                )
            }
            if (cluster.identityTags.isNotEmpty()) {
                val visibleTags = cluster.identityTags.take(4)
                val overflowCount = cluster.identityTags.size - visibleTags.size
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    visibleTags.forEach { tag ->
                        IdentityTagPill(
                            text = tag,
                            onClick = onEditIdentity,
                        )
                    }
                    if (overflowCount > 0) {
                        IdentityTagPill(
                            text = "+$overflowCount",
                            onClick = onEditIdentity,
                        )
                    }
                }
            }
            Text(
                text = "${cluster.faceCount} 张照片",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

@Composable
private fun IdentityTagPill(
    text: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun StatItem(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline,
        )
    }
}

@Composable
private fun EmptyFacesState(
    faceStats: FaceStats,
    onTriggerClustering: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (faceStats.totalFaces > 0) {
        EmptyStateView(
            icon = Icons.Default.Face,
            title = "正在整理人物聚类",
            description = "已检测到 ${faceStats.totalFaces} 张人脸（含外置媒体），正在后台为您分组整理，稍候将自动显示。",
            buttonText = "立即整理人物",
            onButtonClick = onTriggerClustering,
            modifier = modifier,
        )
    } else {
        EmptyStateView(
            icon = Icons.Default.Face,
            title = "暂未检测到人脸",
            description = "扫描完成后，系统会自动检测照片中的人脸并在此分组展示。",
            modifier = modifier,
        )
    }
}

private fun resolveClusterFaceThumb(
    representativeThumb: String?,
    fallbackPath: String?,
): String? {
    val thumb = representativeThumb?.takeIf { it.isNotBlank() }
    if (thumb == null) return fallbackPath?.takeIf { it.isNotBlank() }
    if (thumb.startsWith(".localalbum/") && fallbackPath != null && MediaLocator.isExternalPath(fallbackPath)) {
        val parts = MediaLocator.parseExternalPath(fallbackPath)
        if (parts != null) {
            return runCatching { MediaLocator.toExternalPath(parts.libraryId, thumb) }.getOrDefault(thumb)
        }
    }
    return thumb
}
