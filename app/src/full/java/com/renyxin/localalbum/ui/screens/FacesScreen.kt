package com.renyxin.localalbum.ui.screens

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.pipeline.StageFileProgress
import com.renyxin.localalbum.data.repo.FaceCluster
import com.renyxin.localalbum.data.repo.FaceMergeSuggestion
import com.renyxin.localalbum.data.repo.FaceStats
import com.renyxin.localalbum.ui.components.AnalysisProgressGrid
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
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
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
    var selectedClusterId by remember { mutableStateOf<String?>(null) }
    var menuClusterId by remember { mutableStateOf<String?>(null) }
    var mergingSourceClusterId by remember { mutableStateOf<String?>(null) }
    var showHiddenDialog by remember { mutableStateOf(false) }
    var removeConfirmPair by remember { mutableStateOf<Pair<String, MediaItem>?>(null) }
    var mergeSuggestions by remember { mutableStateOf<List<FaceMergeSuggestion>>(emptyList()) }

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
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        if (selectedClusterId != null) {
                            selectedCluster?.personName ?: "人物 ${selectedClusterId?.take(6)}"
                        } else {
                            "人物"
                        },
                        fontWeight = FontWeight.Bold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (selectedClusterId != null) {
                            selectedClusterId = null
                        } else {
                            onBack()
                        }
                    }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                        )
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
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            // 聚类详情视图：按 selectedClusterId 创建并收集独立分页流。
            if (selectedClusterId != null) {
                val clusterId = selectedClusterId!!
                val clusterPaging = remember(clusterId) { pagedMediaForCluster(clusterId) }
                FaceClusterDetailContent(
                    clusterId = clusterId,
                    clusterPhotos = clusterPaging,
                    onMediaClick = onMediaClick,
                    onMediaLongClick = { item -> removeConfirmPair = clusterId to item },
                    modifier = Modifier.fillMaxSize(),
                )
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
                            modifier = Modifier.weight(0.58f),
                        )
                    }
                }
            } else if (isLoading && faceClusters.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(16.dp))
                        Text("正在加载人脸聚类…", style = MaterialTheme.typography.bodyLarge)
                    }
                }
            } else if (faceClusters.isEmpty()) {
                EmptyFacesState(modifier = Modifier.fillMaxSize())
            } else {
                FaceClusterGrid(
                    faceClusters = faceClusters,
                    faceStats = faceStats,
                    onClusterClick = { cluster -> selectedClusterId = cluster.clusterId },
                    onClusterLongClick = { cluster -> menuClusterId = cluster.clusterId },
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

    // 命名对话框
    namingClusterId?.let { clusterId ->
        val cluster = faceClusters.find { it.clusterId == clusterId }
        var nameInput by remember(clusterId) {
            mutableStateOf(cluster?.personName ?: "")
        }
        AlertDialog(
            onDismissRequest = { namingClusterId = null },
            icon = {
                Icon(
                    Icons.Default.Person,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            title = { Text("为人物命名") },
            text = {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("人物名称") },
                    placeholder = { Text("输入名称（留空取消命名，命名后可直接搜索）") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val finalName = nameInput.trim().ifBlank { null }
                    onSetName(clusterId, finalName)
                    namingClusterId = null
                }) {
                    Text("确定", color = MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { namingClusterId = null }) { Text("取消") }
            },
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
                            shape = RoundedCornerShape(12.dp),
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
                                val thumb = target.representativeThumb ?: target.filePaths.firstOrNull()
                                if (thumb != null) {
                                    AsyncImage(
                                        model = ImageRequest.Builder(LocalContext.current)
                                            .data(android.net.Uri.parse("file://$thumb"))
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
                                val thumb = cluster.representativeThumb ?: cluster.filePaths.firstOrNull()
                                if (thumb != null) {
                                    AsyncImage(
                                        model = ImageRequest.Builder(LocalContext.current)
                                            .data(android.net.Uri.parse("file://$thumb"))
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
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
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
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(faceClusters, key = { it.clusterId }) { cluster ->
                FaceClusterCard(
                    cluster = cluster,
                    onClick = { onClusterClick(cluster) },
                    onLongClick = { onClusterLongClick(cluster) },
                )
            }
        }
    }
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
    val context = LocalContext.current
    val pagedItems = clusterPhotos.collectAsLazyPagingItems()
    if (pagedItems.itemCount == 0 && pagedItems.loadState.refresh is androidx.paging.LoadState.Loading) {
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Spacer(Modifier.height(16.dp))
                Text("正在加载照片…", style = MaterialTheme.typography.bodyLarge)
            }
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(
            count = pagedItems.itemCount,
            key = pagedItems.itemKey { it.filePath },
        ) { index ->
            val item = pagedItems[index] ?: return@items
            Box(
                modifier = Modifier
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(4.dp))
                    .combinedClickable(
                        onClick = { onMediaClick(item, clusterId) },
                        onLongClick = { onMediaLongClick(item) },
                    ),
            ) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(android.net.Uri.parse("file://${item.thumbnailPath ?: item.filePath}"))
                        .crossfade(true)
                        .size(256)
                        .build(),
                    contentDescription = item.fileName,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FaceClusterCard(
    cluster: FaceCluster,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val displayName = cluster.personName ?: "人物 ${cluster.clusterId.take(6)}"

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = RoundedCornerShape(16.dp),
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
            // 人脸代表图（圆形）
            Box(
                modifier = Modifier
                    .size(88.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .clickable(onClick = onClick),
            ) {
                val thumbPath = cluster.representativeThumb
                if (thumbPath != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(android.net.Uri.parse("file://$thumbPath"))
                            .crossfade(true)
                            .size(256)
                            .build(),
                        contentDescription = displayName,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape),
                        contentScale = ContentScale.Crop,
                    )
                } else if (cluster.filePaths.isNotEmpty()) {
                    // 回退到照片本身
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(android.net.Uri.parse("file://${cluster.filePaths.first()}"))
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
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(44.dp),
                    )
                }
            }

            Text(
                text = displayName,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${cluster.faceCount} 张照片",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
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
private fun EmptyFacesState(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(32.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(80.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Default.Face,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(40.dp),
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                text = "暂未检测到人脸",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "扫描完成后，系统会自动检测照片中的人脸并在此分组展示。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
}
