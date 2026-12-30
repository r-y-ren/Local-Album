package com.renyxin.localalbum.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ThumbDownOffAlt
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import me.saket.telephoto.zoomable.coil.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.rememberZoomableState
import androidx.compose.ui.layout.ContentScale
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.lazy.itemsIndexed as rowItemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.ImageSearch
import androidx.compose.material.icons.filled.Landscape
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.InputChip
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem as Media3Item
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.media3.exoplayer.ExoPlayer
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.LocalAlbumApplication
import com.renyxin.localalbum.core.exif.AigcMetadataExtractor
import com.renyxin.localalbum.core.media.VideoTimelineMarker
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.exif.ExifExtractor
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.storage.ExternalShareCache
import com.renyxin.localalbum.core.storage.MediaCoilModel
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.RemoteCacheManager
import com.renyxin.localalbum.core.storage.RemoteMediaOfflineUncachedException
import com.renyxin.localalbum.core.storage.RemoteVideoCache
import com.renyxin.localalbum.core.storage.SeekableStorageDataSource
import com.renyxin.localalbum.core.storage.SmbIoPriority
import com.renyxin.localalbum.core.storage.SmbPriorityContext
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.repo.PhotoFaceInfo
import com.renyxin.localalbum.ui.components.TagColorDot
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

internal data class ViewerVisitTelemetry(
    val rawDwellMs: Long,
    val zoomed: Boolean,
    val videoWatchRatio: Float,
)

internal fun computeVisitTelemetry(
    enteredAtMs: Long,
    exitedAtMs: Long,
    maxScale: Float,
    videoPositionMs: Long,
    videoDurationMs: Long,
): ViewerVisitTelemetry {
    val dwell = (exitedAtMs - enteredAtMs).coerceAtLeast(0L)
    val zoomed = maxScale > 1.5f
    val ratio = if (videoDurationMs > 0L) {
        (videoPositionMs.toFloat() / videoDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    return ViewerVisitTelemetry(rawDwellMs = dwell, zoomed = zoomed, videoWatchRatio = ratio)
}

@OptIn(ExperimentalLayoutApi::class)
@androidx.compose.foundation.ExperimentalFoundationApi
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun MediaViewerScreen(
    mediaPaging: Flow<PagingData<MediaItem>>,
    initialPath: String,
    onBack: () -> Unit,
    onDeleteItem: (String) -> Unit = {},
    onToggleFavorite: (String) -> Unit = {},
    resolvePreview: suspend (MediaItem) -> String? = { null },
    onRecognizeOcr: (suspend (String) -> String?)? = null,
    onFindSimilar: (suspend (String) -> List<MediaItem>)? = null,
    loadFacesForPhoto: (suspend (String) -> List<PhotoFaceInfo>)? = null,
    onOpenMediaPath: ((String, List<String>) -> Unit)? = null,
    observeTagsForFile: ((String) -> Flow<List<UserTagEntity>>)? = null,
    onEditTags: ((String) -> Unit)? = null,
    onAddToCustomAlbum: ((String) -> Unit)? = null,
    onRemoveTagFromFile: ((filePath: String, tagId: Long) -> Unit)? = null,
    onPromoteAiTagToUserTag: ((filePath: String, tagName: String) -> Unit)? = null,
    onFilterByTag: ((tagId: Long) -> Unit)? = null,
    storageBackendRegistry: StorageBackendRegistry? = null,
    externalShareCache: ExternalShareCache? = null,
    remoteCacheManager: RemoteCacheManager? = null,
    remoteVideoCache: RemoteVideoCache? = null,
    onRetryVolumeConnect: ((String) -> Unit)? = null,
    onRecordVisit: ((filePath: String, rawDwellMs: Long, videoWatchRatio: Float, zoomed: Boolean) -> Unit)? = null,
    onDislikeMedia: ((String) -> Unit)? = null,
    onUndoDislikeMedia: ((String) -> Unit)? = null,
    initialSeekMs: Long? = null,
    loadVideoMarkers: (suspend (String) -> List<VideoTimelineMarker>)? = null,
    onVideoSeekTo: ((Long) -> Unit)? = null,
    volumeAliases: Map<String, String> = emptyMap(),
) {
    val appContainer = (LocalContext.current.applicationContext as? LocalAlbumApplication)?.container
    val resolvedBackendRegistry = storageBackendRegistry ?: appContainer?.storageBackendRegistry
    val resolvedShareCache = externalShareCache ?: appContainer?.externalShareCache
    val resolvedRemoteCache = remoteCacheManager ?: appContainer?.remoteCacheManager
    val resolvedVideoCache = remoteVideoCache ?: appContainer?.remoteVideoCache
    val resolvedThumbPackStore = appContainer?.thumbPackStore
    val backendOnlineVersion by (resolvedBackendRegistry?.onlineVersion?.collectAsStateWithLifecycle()
        ?: remember { mutableIntStateOf(0) })
    val packRevision by (resolvedThumbPackStore?.revision?.collectAsStateWithLifecycle()
        ?: remember { mutableIntStateOf(0) })
    val mediaItems = mediaPaging.collectAsLazyPagingItems()
    var hadMediaItems by remember(initialPath) { mutableStateOf(false) }
    LaunchedEffect(mediaItems.itemCount) {
        if (mediaItems.itemCount > 0) hadMediaItems = true
    }
    if (mediaItems.itemCount == 0) {
        val refreshSettled = mediaItems.loadState.refresh is androidx.paging.LoadState.NotLoading
        if (hadMediaItems || refreshSettled) {
            LaunchedEffect(Unit) { onBack() }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(8.dp),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = Color.White,
                )
            }
        }
        return
    }
    val snapshot = mediaItems.itemSnapshotList
    val initialIndex = snapshot.items.indexOfFirst { it.filePath == initialPath }
        .takeIf { it >= 0 }
        ?.let { snapshot.placeholdersBefore + it }
        ?: 0
    val pagerState = rememberPagerState(initialPage = initialIndex) { mediaItems.itemCount }
    var positionedOnFullSnapshot by remember(initialPath) { mutableStateOf(false) }
    LaunchedEffect(initialPath, snapshot.items, snapshot.placeholdersBefore) {
        val loadedIndex = snapshot.items.indexOfFirst { it.filePath == initialPath }
        if (loadedIndex >= 0) {
            val absolute = snapshot.placeholdersBefore + loadedIndex
            if (snapshot.items.size == 1 && snapshot.placeholdersBefore == 0) {
                if (pagerState.currentPage != 0) pagerState.scrollToPage(0)
            } else if (!positionedOnFullSnapshot) {
                pagerState.scrollToPage(absolute)
                positionedOnFullSnapshot = true
            }
        }
    }

    var showOverlay by remember { mutableStateOf(true) }
    var videoPlaybackActive by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showExifDialog by remember { mutableStateOf(false) }
    var showOcrDialog by remember { mutableStateOf(false) }
    var ocrLoading by remember { mutableStateOf(false) }
    var ocrLiveText by remember { mutableStateOf<String?>(null) }
    var showSimilarDialog by remember { mutableStateOf(false) }
    var similarTargetPath by remember { mutableStateOf<String?>(null) }
    var similarLoading by remember { mutableStateOf(false) }
    var similarItems by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var sharingPath by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current

    val favoriteOverrides = remember { mutableStateMapOf<String, Boolean>() }
    val hapticFeedback = androidx.compose.ui.platform.LocalHapticFeedback.current

    val dismissOffset = remember { Animatable(0f) }
    val coroutineScope = rememberCoroutineScope()

    val screenHeight = with(LocalDensity.current) { LocalContext.current.resources.displayMetrics.heightPixels.toFloat() }
    val dismissThreshold = screenHeight * 0.2f
    val bgAlpha = (1f - (abs(dismissOffset.value) / dismissThreshold)).coerceIn(0f, 1f)

    val pendingInitialAbsoluteIndex = if (!positionedOnFullSnapshot) {
        snapshot.items.indexOfFirst { it.filePath == initialPath }
            .takeIf { it >= 0 }
            ?.let { snapshot.placeholdersBefore + it }
    } else {
        null
    }
    val safeCurrentPage = (pendingInitialAbsoluteIndex ?: pagerState.currentPage)
        .coerceIn(0, (mediaItems.itemCount - 1).coerceAtLeast(0))
    val currentItem = mediaItems[safeCurrentPage]
    val latestCurrentPath = rememberUpdatedState(currentItem?.filePath)

    // 静默本地浏览信号采集（提升至根作用域，避免显隐 chrome 误触发 onDispose）
    val activeVisitPath = currentItem?.filePath
    var visitMaxScale by remember(activeVisitPath) { mutableStateOf(1f) }
    var visitVideoPos by remember(activeVisitPath) { mutableStateOf(0L) }
    var visitVideoDur by remember(activeVisitPath) { mutableStateOf(currentItem?.durationMs ?: 0L) }
    val visitEnteredAtMs = remember(activeVisitPath) { System.currentTimeMillis() }
    val latestOnRecordVisit = rememberUpdatedState(onRecordVisit)
    DisposableEffect(activeVisitPath) {
        onDispose {
            val path = activeVisitPath ?: return@onDispose
            val cb = latestOnRecordVisit.value ?: return@onDispose
            val t = computeVisitTelemetry(
                enteredAtMs = visitEnteredAtMs,
                exitedAtMs = System.currentTimeMillis(),
                maxScale = visitMaxScale,
                videoPositionMs = visitVideoPos,
                videoDurationMs = visitVideoDur,
            )
            cb(path, t.rawDwellMs, t.videoWatchRatio, t.zoomed)
        }
    }
    var resolvedPreviewPath by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(currentItem?.filePath, currentItem?.modifiedAt, currentItem?.fileSize, backendOnlineVersion, packRevision) {
        resolvedPreviewPath = null
        resolvedPreviewPath = currentItem?.let { item ->
            if (MediaLocator.isExternalPath(item.filePath) && resolvedRemoteCache != null) {
                resolvedRemoteCache.getCachedThumb(item.filePath, ThumbnailIdentity.SIZE_PREVIEW)?.absolutePath
                    ?: resolvedRemoteCache.getCachedThumb(item.filePath, ThumbnailIdentity.SIZE_GRID)?.absolutePath
                    ?: run {
                        val parts = MediaLocator.parseExternalPath(item.filePath)
                        val hasPack = if (parts != null && resolvedThumbPackStore != null) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val mk = item.mediaKey?.takeIf { it.isNotBlank() }
                                    ?: com.renyxin.localalbum.core.storage.PortableMediaCoilFetcher.getCachedMediaKey(item.filePath)
                                    ?: appContainer?.database?.mediaDao()?.getMediaKeyByFilePath(item.filePath)
                                mk != null && resolvedThumbPackStore.hasLocalThumb(parts.libraryId, "grid", mk)
                            }
                        } else {
                            false
                        }
                        if (hasPack) item.filePath else resolvePreview(item)
                    }
            } else {
                resolvePreview(item)
            }
        }
    }

    // Viewer adjacent prefetch: ±2 images (preview + original <= 32 MiB) & ±1 videos (header + trailing moov)
    LaunchedEffect(safeCurrentPage, mediaItems.itemCount, resolvedRemoteCache, resolvedVideoCache, resolvedBackendRegistry) {
        val registry = resolvedBackendRegistry ?: return@LaunchedEffect
        if (resolvedRemoteCache == null && resolvedVideoCache == null) return@LaunchedEffect
        kotlinx.coroutines.delay(120L)
        val offsets = listOf(1, -1, 2, -2)
        for (offset in offsets) {
            val targetIdx = safeCurrentPage + offset
            if (targetIdx !in 0 until mediaItems.itemCount) continue
            val neighbor = mediaItems.peek(targetIdx) ?: continue
            val parts = MediaLocator.parseExternalPath(neighbor.filePath) ?: continue
            if (registry.getBackend(parts.libraryId) == null) continue
            if (neighbor.type == MediaType.IMAGE && resolvedRemoteCache != null) {
                if (neighbor.fileSize in 1L..VIEWER_PREFETCH_MAX_IMAGE_BYTES) {
                    launch(kotlinx.coroutines.Dispatchers.IO + SmbPriorityContext(SmbIoPriority.PREFETCH)) {
                        runCatching {
                            resolvedRemoteCache.getOrFetchOriginal(
                                extPath = neighbor.filePath,
                                interactive = false,
                                priority = SmbIoPriority.PREFETCH,
                            )
                        }
                    }
                }
            } else if (neighbor.type == MediaType.VIDEO && kotlin.math.abs(offset) == 1 && resolvedVideoCache != null) {
                launch(kotlinx.coroutines.Dispatchers.IO + SmbPriorityContext(SmbIoPriority.PREFETCH)) {
                    runCatching {
                        resolvedVideoCache.prefetchHeader(
                            extPath = neighbor.filePath,
                            fileSize = neighbor.fileSize,
                            backendRegistry = registry,
                        )
                    }
                }
            }
        }
    }

    // Delete confirmation dialog
    if (showDeleteConfirm && currentItem != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("移入回收站") },
            text = { Text("确定要将 \"${currentItem.fileName}\" 移入回收站吗？30 天内可在回收站恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    hapticFeedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                    onDeleteItem(currentItem.filePath)
                    showDeleteConfirm = false
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("取消")
                }
            },
        )
    }

    // Live Text OCR 对话框（支持按需单图识别、划词复制与一键复制全文）
    if (showOcrDialog && currentItem != null) {
        AlertDialog(
            onDismissRequest = { showOcrDialog = false },
            title = { Text("提取文字 (Live Text)") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                ) {
                    when {
                        ocrLoading -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
                                modifier = Modifier.padding(vertical = LocalAlbumSpacing.Medium),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                Text("正在离线识别画面中的文字…", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        !ocrLiveText.isNullOrBlank() -> {
                            val text = ocrLiveText!!
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(LocalAlbumRadius.Card),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                SelectionContainer {
                                    Text(
                                        text = text,
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                                    )
                                }
                            }
                            val extractedLinks = remember(text) {
                                Regex("""https?://\S+""").findAll(text).map { it.value }.distinct().take(3).toList()
                            }
                            if (extractedLinks.isNotEmpty()) {
                                Text("识别到的链接", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                extractedLinks.forEach { url ->
                                    TextButton(onClick = { copyTextToClipboard(context, "链接", url) }) {
                                        Text(url, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        else -> {
                            Text(
                                "未在当前图片中识别到文字。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (!ocrLiveText.isNullOrBlank()) {
                    TextButton(onClick = {
                        copyTextToClipboard(context, "识别文字", ocrLiveText!!)
                    }) { Text("复制全部") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showOcrDialog = false }) { Text("关闭") }
            },
        )
    }

    // 找相似（以图/视频搜相似）对话框
    if (showSimilarDialog && currentItem != null) {
        AlertDialog(
            onDismissRequest = { showSimilarDialog = false },
            title = { Text("相似内容") },
            text = {
                Box(modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 420.dp)) {
                    when {
                        similarLoading -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(LocalAlbumSpacing.Medium))
                                Text("正在检索语义相似内容…", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        similarItems.isEmpty() -> {
                            Text(
                                "暂无相似内容或该媒体尚未建立语义向量。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.align(Alignment.Center),
                            )
                        }
                        else -> {
                            val siblingPaths = remember(similarItems) { similarItems.map { it.filePath } }
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(3),
                                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                                modifier = Modifier.fillMaxWidth().height(360.dp),
                            ) {
                                gridItems(similarItems, key = { it.filePath }) { simItem ->
                                    AsyncImage(
                                        model = ImageRequest.Builder(context)
                                            .data(
                                                MediaCoilModel.forPath(
                                                    simItem.thumbnailPath ?: simItem.filePath,
                                                    ThumbnailIdentity.SIZE_GRID,
                                                ),
                                            )
                                            .size(256)
                                            .allowRgb565(true)
                                            .crossfade(true)
                                            .build(),
                                        contentDescription = simItem.fileName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .aspectRatio(1f)
                                            .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                                            .background(MaterialTheme.colorScheme.surfaceVariant)
                                            .clickable {
                                                showSimilarDialog = false
                                                onOpenMediaPath?.invoke(simItem.filePath, siblingPaths)
                                            },
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSimilarDialog = false }) { Text("关闭") }
            },
        )
    }

    // EXIF + AI + 人物 + AIGC 信息对话框
    if (showExifDialog && currentItem != null) {
        val item = currentItem
        var exifInfo by remember(item.filePath) { mutableStateOf<ExifExtractor.ExifInfo?>(null) }
        var liveAigc by remember(item.filePath) { mutableStateOf<AigcMetadataExtractor.AigcMetadata?>(null) }
        var photoFaces by remember(item.filePath) { mutableStateOf<List<PhotoFaceInfo>>(emptyList()) }
        LaunchedEffect(item.filePath) {
            if (item.type == MediaType.IMAGE) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val localCachedPath = if (MediaLocator.isExternalPath(item.filePath)) {
                        resolvedRemoteCache?.getCachedOriginal(item.filePath, interactive = false)?.absolutePath
                    } else {
                        null
                    }
                    val exifTarget = localCachedPath ?: item.filePath
                    exifInfo = ExifExtractor.extractFromPath(exifTarget, resolvedBackendRegistry)
                    if (item.aigcPrompt.isNullOrBlank() && item.aigcModel.isNullOrBlank()) {
                        liveAigc = AigcMetadataExtractor.extractFromPath(exifTarget, resolvedBackendRegistry)
                    }
                }
            } else {
                exifInfo = null
                liveAigc = null
            }
            photoFaces = loadFacesForPhoto?.let { runCatching { it(item.filePath) }.getOrDefault(emptyList()) }
                .orEmpty()
        }
        AlertDialog(
            onDismissRequest = { showExifDialog = false },
            title = { Text("媒体信息") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                    modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                ) {
                    // ---- 基本文件信息 ----
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(LocalAlbumRadius.Card),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                        ) {
                            Text("基本信息", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                            Text("文件名: ${item.fileName}", style = MaterialTheme.typography.bodySmall)
                            Text("类型: ${if (item.type == MediaType.IMAGE) "图片" else "视频"}", style = MaterialTheme.typography.bodySmall)
                            Text("文件大小: ${item.formattedSize}", style = MaterialTheme.typography.bodySmall)
                            if (item.width > 0 && item.height > 0) {
                                Text("分辨率: ${item.width}x${item.height}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    // ---- 画面中的人物 ----
                    if (photoFaces.isNotEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(LocalAlbumRadius.Card),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                            ) {
                                Text("画面中的人物 (${photoFaces.size})", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium)) {
                                    rowItems(photoFaces, key = { it.faceId }) { face ->
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            val faceThumb = face.avatarPath?.let { avatar ->
                                                if (avatar.startsWith(".localalbum/") && MediaLocator.isExternalPath(item.filePath)) {
                                                    MediaLocator.parseExternalPath(item.filePath)?.let { parts ->
                                                        runCatching { MediaLocator.toExternalPath(parts.libraryId, avatar) }.getOrNull()
                                                    } ?: avatar
                                                } else {
                                                    avatar
                                                }
                                            } ?: item.filePath
                                            AsyncImage(
                                                model = ImageRequest.Builder(context)
                                                    .data(MediaCoilModel.forPath(faceThumb, MediaCoilModel.SIZE_FACES))
                                                    .size(128)
                                                    .build(),
                                                contentDescription = face.personName,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .size(44.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                            )
                                            Text(
                                                text = face.personName ?: face.clusterId?.let { "人物 ${it.take(4)}" } ?: "未分组",
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // ---- EXIF 相机参数 ----
                    val parsedExif = exifInfo
                    if (parsedExif != null) {
                        val cameraItems = ExifExtractor.formatExifInfo(parsedExif).filterNot { (label, _) ->
                            label in listOf("文件名", "文件大小", "分辨率")
                        }
                        if (cameraItems.isNotEmpty()) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(LocalAlbumRadius.Card),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                                ) {
                                    Text("相机参数", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                    cameraItems.forEach { (label, value) ->
                                        Text("$label: $value", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }

                    // ---- AIGC 生成参数（ComfyUI / SD WebUI / NovelAI） ----
                    val aigcModel = item.aigcModel ?: liveAigc?.compactModel
                    val aigcPrompt = item.aigcPrompt ?: liveAigc?.compactPrompt
                    if (!aigcModel.isNullOrBlank() || !aigcPrompt.isNullOrBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(LocalAlbumRadius.Card),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text("AIGC 生成参数", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                    if (!aigcPrompt.isNullOrBlank()) {
                                        TextButton(onClick = { copyTextToClipboard(context, "AIGC 提示词", aigcPrompt) }) {
                                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(LocalAlbumSpacing.XSmall))
                                            Text("复制提示词", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                                if (!aigcModel.isNullOrBlank()) {
                                    Text("模型: $aigcModel", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                }
                                if (!aigcPrompt.isNullOrBlank()) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        SelectionContainer {
                                            Text(
                                                aigcPrompt,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(LocalAlbumSpacing.Small),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // ---- 统一标签与分类（自定义标签 + 智能标签） ----
                    if (observeTagsForFile != null || onEditTags != null || onAddToCustomAlbum != null || item.aiLabels.isNotEmpty()) {
                        val fileTagsFlow = remember(item.filePath, observeTagsForFile) {
                            observeTagsForFile?.invoke(item.filePath) ?: flowOf(emptyList())
                        }
                        val fileUserTags by fileTagsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(LocalAlbumRadius.Card),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "标签与分类",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (onAddToCustomAlbum != null) {
                                        TextButton(onClick = { onAddToCustomAlbum(item.filePath) }) {
                                            Text("加入分类")
                                        }
                                    }
                                    if (onEditTags != null) {
                                        TextButton(onClick = { onEditTags(item.filePath) }) {
                                            Text("+ 标签")
                                        }
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                                ) {
                                    fileUserTags.forEach { tag ->
                                        InputChip(
                                            selected = true,
                                            onClick = {
                                                if (onFilterByTag != null) {
                                                    showExifDialog = false
                                                    onFilterByTag(tag.tagId)
                                                }
                                            },
                                            label = { Text(tag.name) },
                                            leadingIcon = { TagColorDot(colorHex = tag.colorHex) },
                                            trailingIcon = if (onRemoveTagFromFile != null) {
                                                {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(28.dp)
                                                            .clip(CircleShape)
                                                            .clickable { onRemoveTagFromFile(item.filePath, tag.tagId) },
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Icon(
                                                            Icons.Default.Close,
                                                            contentDescription = "移除标签",
                                                            modifier = Modifier.size(16.dp),
                                                        )
                                                    }
                                                }
                                            } else null,
                                        )
                                    }
                                    item.aiLabels.forEach { rawLabel ->
                                        val labelText = formatSceneType(rawLabel)
                                        AssistChip(
                                            onClick = {
                                                if (onPromoteAiTagToUserTag != null) {
                                                    onPromoteAiTagToUserTag(item.filePath, labelText)
                                                    Toast.makeText(context, "已转为自定义标签「$labelText」", Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            label = { Text(labelText) },
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.AutoAwesome,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            },
                                        )
                                    }
                                    if (fileUserTags.isEmpty() && item.aiLabels.isEmpty()) {
                                        Text(
                                            "暂无标签，点右上角「+ 标签」快速添加",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // ---- 智能分析结果 ----
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(LocalAlbumRadius.Card),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                        ) {
                            Text("智能分析", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                            if (!item.mediaDomain.isNullOrBlank()) {
                                Text(
                                    "媒体类别: ${formatMediaDomain(item.mediaDomain)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                            }
                            if (item.sceneType != null) {
                                Text(
                                    "主场景: ${formatSceneType(item.sceneType)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            } else {
                                Text("主场景: 未识别", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (item.qualityScore > 0f) {
                                val scorePercent = (item.qualityScore * 100).toInt()
                                Text(
                                    "质量评分: $scorePercent/100",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when {
                                        item.qualityScore >= 0.7f -> MaterialTheme.colorScheme.tertiary
                                        item.qualityScore >= 0.4f -> MaterialTheme.colorScheme.secondary
                                        else -> MaterialTheme.colorScheme.error
                                    },
                                )
                            }
                        }
                    }

                    // ---- OCR 文字识别（Lite 无按需识别且无缓存 OCR 时隐藏空占位） ----
                    val ocrText = item.ocrText
                    if (!ocrText.isNullOrBlank() || onRecognizeOcr != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(LocalAlbumRadius.Card),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                            ) {
                                Text("识别文字 (OCR)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                if (!ocrText.isNullOrBlank()) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        SelectionContainer {
                                            Text(
                                                ocrText,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(LocalAlbumSpacing.Small),
                                            )
                                        }
                                    }
                                } else {
                                    Text(
                                        if (item.type == MediaType.IMAGE) "未识别到文字（可在顶栏点击提取文字图标按需识别）"
                                        else "视频不支持 OCR 文字识别",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    // ---- 路径信息 ----
                    Text(
                        "路径: ${formatViewerDisplayPath(item.filePath, volumeAliases)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showExifDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = bgAlpha)),
    ) {
        LaunchedEffect(pagerState.currentPage) {
            videoPlaybackActive = false
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .clipToBounds(),
        ) { page ->
            val item = mediaItems[page] ?: return@HorizontalPager
            when (item.type) {
                MediaType.IMAGE -> {
                    val parts = MediaLocator.parseExternalPath(item.filePath)
                    val isExtOffline = remember(item.filePath, backendOnlineVersion, resolvedBackendRegistry) {
                        parts != null && resolvedBackendRegistry?.getBackend(parts.libraryId) == null
                    }
                    val hasCachedOriginal = remember(item.filePath, isExtOffline, resolvedRemoteCache) {
                        if (isExtOffline) {
                            resolvedRemoteCache?.getCachedOriginal(item.filePath, interactive = false) != null
                        } else {
                            false
                        }
                    }
                    val cachedPreviewFile = remember(item.filePath, isExtOffline, hasCachedOriginal, resolvedRemoteCache) {
                        if (isExtOffline && !hasCachedOriginal) {
                            resolvedRemoteCache?.getCachedThumb(item.filePath, ThumbnailIdentity.SIZE_PREVIEW)
                                ?: resolvedRemoteCache?.getCachedThumb(item.filePath, ThumbnailIdentity.SIZE_GRID)
                        } else {
                            null
                        }
                    }
                    var hasPackGridThumb by remember(item.filePath, packRevision) { mutableStateOf(false) }
                    LaunchedEffect(item.filePath, parts?.libraryId, packRevision, resolvedThumbPackStore) {
                        hasPackGridThumb = if (parts != null && resolvedThumbPackStore != null) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val mk = item.mediaKey?.takeIf { it.isNotBlank() }
                                    ?: com.renyxin.localalbum.core.storage.PortableMediaCoilFetcher.getCachedMediaKey(item.filePath)
                                    ?: appContainer?.database?.mediaDao()?.getMediaKeyByFilePath(item.filePath)
                                mk != null && resolvedThumbPackStore.hasLocalThumb(parts.libraryId, "grid", mk)
                            }
                        } else {
                            false
                        }
                    }
                    val offlineState = resolveOfflineViewerState(
                        isExternal = parts != null,
                        isVideo = false,
                        isVolumeOnline = !isExtOffline,
                        hasCachedOriginal = hasCachedOriginal,
                        hasCachedPreview = cachedPreviewFile != null || hasPackGridThumb,
                        cachedVideoBytes = 0L,
                    )
                    val retryAction = parts?.libraryId?.let { libId ->
                        onRetryVolumeConnect?.let { cb -> { cb(libId) } }
                    }
                    ZoomableImageContent(
                        sources = viewerImageSources(
                            originalPath = item.filePath,
                            previewPath = resolvedPreviewPath.takeIf { page == pagerState.currentPage },
                        ),
                        offlineState = offlineState,
                        offlinePreviewPath = cachedPreviewFile?.absolutePath,
                        hasPackPreviewFallback = hasPackGridThumb,
                        fileName = item.fileName,
                        onRetryConnect = retryAction,
                        onScaleChanged = { scale ->
                            if (page == pagerState.currentPage && scale > visitMaxScale) {
                                visitMaxScale = scale
                            }
                        },
                        dismissOffset = dismissOffset.value,
                        onTap = { showOverlay = !showOverlay },
                        onVerticalDrag = { delta ->
                            coroutineScope.launch {
                                dismissOffset.snapTo(dismissOffset.value + delta)
                            }
                        },
                        onVerticalDragEnd = {
                            coroutineScope.launch {
                                if (abs(dismissOffset.value) > dismissThreshold) {
                                    val direction = if (dismissOffset.value > 0) 1f else -1f
                                    dismissOffset.animateTo(
                                        direction * screenHeight,
                                        spring(),
                                    )
                                    onBack()
                                } else {
                                    dismissOffset.animateTo(0f, spring())
                                }
                            }
                        },
                        onVerticalDragCancel = {
                            coroutineScope.launch {
                                dismissOffset.animateTo(0f, spring())
                            }
                        },
                    )
                }
                MediaType.VIDEO -> {
                    val parts = MediaLocator.parseExternalPath(item.filePath)
                    val isExtOffline = remember(item.filePath, backendOnlineVersion, resolvedBackendRegistry) {
                        parts != null && resolvedBackendRegistry?.getBackend(parts.libraryId) == null
                    }
                    val cachedVideoBytes = remember(item.filePath, isExtOffline, item.fileSize, resolvedVideoCache) {
                        if (isExtOffline && resolvedVideoCache != null) {
                            resolvedVideoCache.getCachedBytes(item.filePath, item.fileSize)
                        } else {
                            0L
                        }
                    }
                    val retryAction = parts?.libraryId?.let { libId ->
                        onRetryVolumeConnect?.let { cb -> { cb(libId) } }
                    }
                    VideoContent(
                        filePath = item.filePath,
                        durationMs = item.durationMs,
                        fileSizeBytes = item.fileSize,
                        isCurrentPage = (page == pagerState.currentPage),
                        chromeVisible = showOverlay,
                        onShowChrome = { showOverlay = true },
                        onToggleChrome = { showOverlay = !showOverlay },
                        onChromeAutoHide = { showOverlay = false },
                        onPlaybackActiveChanged = { videoPlaybackActive = it },
                        storageBackendRegistry = resolvedBackendRegistry,
                        remoteVideoCache = resolvedVideoCache,
                        onVideoCacheChanged = { resolvedRemoteCache?.notifyExternalWayChanged() },
                        isVolumeOffline = isExtOffline,
                        cachedVideoBytes = cachedVideoBytes,
                        onRetryConnect = retryAction,
                        initialSeekMs = initialSeekMs?.takeIf { it >= 0L && item.filePath == initialPath },
                        loadVideoMarkers = loadVideoMarkers,
                        onSeekTo = onVideoSeekTo,
                        onProgressReported = { pos, dur ->
                            if (page == pagerState.currentPage) {
                                if (pos > visitVideoPos) visitVideoPos = pos
                                if (dur > 0L) visitVideoDur = dur
                            }
                        },
                        keepChromeOpen = sharingPath != null ||
                            showDeleteConfirm ||
                            showExifDialog ||
                            showOcrDialog ||
                            showSimilarDialog,
                    )
                }
            }
        }

        // --- Top action bar (back + AI tools + share + favorite + counter) ---
        AnimatedVisibility(
            visible = showOverlay,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .background(Color.Black.copy(alpha = 0.5f))
                    .padding(horizontal = LocalAlbumSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = Color.White,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (currentItem != null) {
                    // 按需提取文字（Live Text）按钮
                    if (currentItem.type == MediaType.IMAGE && onRecognizeOcr != null) {
                        IconButton(onClick = {
                            val cached = currentItem.ocrText?.takeIf { it.isNotBlank() }
                            val parts = MediaLocator.parseExternalPath(currentItem.filePath)
                            val isExtOffline = parts != null &&
                                resolvedBackendRegistry?.getBackend(parts.libraryId) == null
                            val hasCachedOrig = resolvedShareCache?.getCachedIfPresent(currentItem.filePath) != null
                            if (isExtOffline && cached == null && !hasCachedOrig) {
                                Toast.makeText(
                                    context,
                                    "远程存储已离线，原图尚未缓存，暂无法离线识别文字",
                                    Toast.LENGTH_SHORT,
                                ).show()
                                return@IconButton
                            }
                            showOcrDialog = true
                            if (cached != null) {
                                ocrLiveText = cached
                                ocrLoading = false
                            } else {
                                ocrLiveText = null
                                ocrLoading = true
                                val targetPath = currentItem.filePath
                                coroutineScope.launch {
                                    val recognized = runCatching { onRecognizeOcr(targetPath) }.getOrNull()
                                    if (latestCurrentPath.value == targetPath) {
                                        ocrLiveText = recognized
                                        ocrLoading = false
                                    }
                                }
                            }
                        }) {
                            Icon(
                                Icons.Default.Description,
                                contentDescription = "提取文字",
                                tint = Color.White,
                            )
                        }
                    }
                    // 找相似（以图/视频搜相似）按钮
                    if ((currentItem.type == MediaType.IMAGE || currentItem.type == MediaType.VIDEO) && onFindSimilar != null) {
                        IconButton(onClick = {
                            val targetPath = currentItem.filePath
                            similarTargetPath = targetPath
                            showSimilarDialog = true
                            similarItems = emptyList()
                            similarLoading = true
                            coroutineScope.launch {
                                val found = runCatching { onFindSimilar(targetPath) }.getOrDefault(emptyList())
                                if (showSimilarDialog && similarTargetPath == targetPath) {
                                    similarItems = found
                                    similarLoading = false
                                }
                            }
                        }) {
                            Icon(
                                Icons.Default.ImageSearch,
                                contentDescription = "找相似",
                                tint = Color.White,
                            )
                        }
                    }
                    // 少推此类（本地负反馈）
                    if (onDislikeMedia != null) {
                        IconButton(onClick = {
                            val targetPath = currentItem.filePath
                            onDislikeMedia(targetPath)
                            Toast.makeText(context, "已减少推荐此类内容", Toast.LENGTH_SHORT).show()
                        }) {
                            Icon(
                                Icons.Default.ThumbDownOffAlt,
                                contentDescription = "少推此类",
                                tint = Color.White,
                            )
                        }
                    }
                    // Share button
                    val isSharingCurrent = sharingPath != null
                    IconButton(
                        enabled = !isSharingCurrent,
                        onClick = {
                            val targetPath = currentItem.filePath
                            val targetType = currentItem.type
                            if (MediaLocator.isExternalPath(targetPath)) {
                                val parts = MediaLocator.parseExternalPath(targetPath)
                                val isExtOffline = parts != null &&
                                    resolvedBackendRegistry?.getBackend(parts.libraryId) == null
                                val cache = resolvedShareCache
                                if (cache == null) {
                                    Toast.makeText(context, "无法生成分享链接", Toast.LENGTH_SHORT).show()
                                    return@IconButton
                                }
                                if (isExtOffline && cache.getCachedIfPresent(targetPath) == null) {
                                    Toast.makeText(
                                        context,
                                        "远程存储已离线，原图尚未缓存，暂无法分享",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                    return@IconButton
                                }
                                sharingPath = targetPath
                                coroutineScope.launch {
                                    val slowNoticeJob = launch {
                                        kotlinx.coroutines.delay(350L)
                                        val msg = if (targetType == MediaType.VIDEO) "正在准备分享视频…" else "正在准备分享…"
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }
                                    try {
                                        val cachedFile = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            cache.getOrFetch(targetPath)
                                        }
                                        slowNoticeJob.cancel()
                                        val shareUri = cachedFile?.let { file ->
                                            runCatching {
                                                FileProvider.getUriForFile(
                                                    context,
                                                    "${context.packageName}.fileprovider",
                                                    file,
                                                )
                                            }.getOrNull()
                                        }
                                        if (shareUri == null) {
                                            Toast.makeText(context, "无法生成分享链接", Toast.LENGTH_SHORT).show()
                                            return@launch
                                        }
                                        launchSingleMediaShare(context, shareUri, targetPath, targetType)
                                    } finally {
                                        slowNoticeJob.cancel()
                                        if (sharingPath == targetPath) {
                                            sharingPath = null
                                        }
                                    }
                                }
                            } else {
                                val localFile = File(targetPath)
                                if (!localFile.isFile) {
                                    Toast.makeText(context, "文件不存在，无法分享", Toast.LENGTH_SHORT).show()
                                    return@IconButton
                                }
                                val shareUri = runCatching {
                                    FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        localFile,
                                    )
                                }.getOrNull()
                                if (shareUri == null) {
                                    Toast.makeText(context, "无法生成分享链接", Toast.LENGTH_SHORT).show()
                                    return@IconButton
                                }
                                launchSingleMediaShare(context, shareUri, targetPath, targetType)
                            }
                        },
                    ) {
                        if (isSharingCurrent) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = Color.White,
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                Icons.Default.Share,
                                contentDescription = "分享",
                                tint = Color.White,
                            )
                        }
                    }
                    // Favorite button
                    val isFavorite = favoriteOverrides[currentItem.filePath] ?: currentItem.isFavorite
                    IconButton(onClick = {
                        hapticFeedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                        favoriteOverrides[currentItem.filePath] = !isFavorite
                        onToggleFavorite(currentItem.filePath)
                    }) {
                        Icon(
                            imageVector = if (isFavorite) Icons.Filled.Star else Icons.Outlined.Star,
                            contentDescription = if (isFavorite) "取消收藏" else "收藏",
                            tint = if (isFavorite) MaterialTheme.colorScheme.primary else Color.White,
                        )
                    }
                }
                Text(
                    text = "${safeCurrentPage + 1} / ${mediaItems.itemCount}",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(start = LocalAlbumSpacing.XSmall, end = LocalAlbumSpacing.Small),
                )
            }
        }

        // --- Metadata bar at bottom（视频播放态让位给控制栏，避免同锚重叠） ---
        AnimatedVisibility(
            visible = showOverlay && !(currentItem?.type == MediaType.VIDEO && videoPlaybackActive),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            if (currentItem != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .background(Color.Black.copy(alpha = 0.5f))
                        .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Medium),
                ) {
                    Column {
                        Text(
                            text = currentItem.fileName,
                            color = Color.White,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = formatMediaDateTime(currentItem.capturedAt),
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = formatViewerDisplayPath(currentItem.filePath, volumeAliases),
                                color = Color.White.copy(alpha = 0.65f),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (onEditTags != null) {
                                IconButton(
                                    onClick = { onEditTags(currentItem.filePath) },
                                    modifier = Modifier.size(LocalAlbumTouchTarget.MinSize),
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Label,
                                        contentDescription = "编辑标签",
                                        tint = Color.White.copy(alpha = 0.85f),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            if (onAddToCustomAlbum != null) {
                                IconButton(
                                    onClick = { onAddToCustomAlbum(currentItem.filePath) },
                                    modifier = Modifier.size(LocalAlbumTouchTarget.MinSize),
                                ) {
                                    Icon(
                                        Icons.Default.CollectionsBookmark,
                                        contentDescription = "加入自定义分类",
                                        tint = Color.White.copy(alpha = 0.85f),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            IconButton(
                                onClick = { showExifDialog = true },
                                modifier = Modifier.size(LocalAlbumTouchTarget.MinSize),
                            ) {
                                Icon(
                                    Icons.Default.Info,
                                    contentDescription = "详细信息",
                                    tint = Color.White.copy(alpha = 0.7f),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            val currentParts = MediaLocator.parseExternalPath(currentItem.filePath)
                            val isCurrentExtOffline = currentParts != null &&
                                resolvedBackendRegistry?.getBackend(currentParts.libraryId) == null
                            IconButton(
                                onClick = {
                                    if (isCurrentExtOffline) {
                                        Toast.makeText(
                                            context,
                                            "远程存储已离线，连接后才能删除远程文件",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    } else {
                                        showDeleteConfirm = true
                                    }
                                },
                                modifier = Modifier.size(LocalAlbumTouchTarget.MinSize),
                            ) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "删除",
                                    tint = Color.White.copy(alpha = if (isCurrentExtOffline) 0.35f else 0.7f),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 手势方向锁定枚举。
 * 手势开始后根据初始方向锁定为水平或竖直，锁定后整个手势期间不再改变，
 * 避免中途抖动导致方向反复切换而误触 dismiss 或切图。
 */
private enum class DragDirection { None, Horizontal, Vertical }

/**
 * 支持完整手势的图片内容组件（对齐 Google Photos 交互）：
 * - 单击：切换信息栏显示/隐藏
 * - 双击：1x ↔ 2x 缩放切换
 * - 双指缩放：1x–5x，放大后可平移
 * - 下滑关闭（Swipe-to-dismiss）：1x 时向下拖拽关闭查看器，图片跟随手指移动
 * - 关键修复：使用方向锁定（direction lock），1x 时水平滑动不消费，
 *   让 HorizontalPager 处理左右切图；竖直滑动才触发 dismiss
 */
internal data class ViewerImageSources(
    val previewPlaceholderPath: String?,
    val originalPath: String,
)

/** 预览图只作为原图解码期间的底层占位；最终显示源始终是原图。 */
internal fun viewerImageSources(originalPath: String, previewPath: String?): ViewerImageSources =
    ViewerImageSources(
        previewPlaceholderPath = previewPath?.takeUnless { it == originalPath },
        originalPath = originalPath,
    )

internal enum class OfflineViewerState {
    ONLINE,
    OFFLINE_ORIGINAL_CACHED,
    OFFLINE_PREVIEW_ONLY,
    OFFLINE_UNCACHED,
    OFFLINE_VIDEO_CACHED,
    OFFLINE_VIDEO_UNCACHED,
}

internal fun resolveOfflineViewerState(
    isExternal: Boolean,
    isVideo: Boolean,
    isVolumeOnline: Boolean,
    hasCachedOriginal: Boolean,
    hasCachedPreview: Boolean,
    cachedVideoBytes: Long,
): OfflineViewerState {
    if (!isExternal || isVolumeOnline) return OfflineViewerState.ONLINE
    return if (isVideo) {
        if (cachedVideoBytes > 0L) OfflineViewerState.OFFLINE_VIDEO_CACHED
        else OfflineViewerState.OFFLINE_VIDEO_UNCACHED
    } else {
        when {
            hasCachedOriginal -> OfflineViewerState.OFFLINE_ORIGINAL_CACHED
            hasCachedPreview -> OfflineViewerState.OFFLINE_PREVIEW_ONLY
            else -> OfflineViewerState.OFFLINE_UNCACHED
        }
    }
}

private const val VIEWER_PREFETCH_MAX_IMAGE_BYTES = 32L * 1024L * 1024L

@Composable
private fun ZoomableImageContent(
    sources: ViewerImageSources,
    dismissOffset: Float,
    onTap: () -> Unit,
    onVerticalDrag: (Float) -> Unit,
    onVerticalDragEnd: () -> Unit,
    onVerticalDragCancel: () -> Unit,
    offlineState: OfflineViewerState = OfflineViewerState.ONLINE,
    offlinePreviewPath: String? = null,
    hasPackPreviewFallback: Boolean = false,
    fileName: String = "",
    onRetryConnect: (() -> Unit)? = null,
    onScaleChanged: (Float) -> Unit = {},
) {
    // telephoto（me.saket.telephoto:zoomable-image-coil）同时提供质心锚定捏合/定点双击缩放与
    // 基于 BitmapRegionDecoder 的分块子采样（SubSamplingImage）：超清原图、长条漫画与 16-bit PNG
    // 放大时按视口动态切块解码，避免整图全分辨率常驻显存导致 OOM 或模糊。
    val context = LocalContext.current
    val zoomableState = rememberZoomableState()
    val imageState = rememberZoomableImageState(zoomableState)
    val latestOnScaleChanged = rememberUpdatedState(onScaleChanged)
    LaunchedEffect(zoomableState.zoomFraction) {
        val fraction = zoomableState.zoomFraction ?: 0f
        latestOnScaleChanged.value(1f + fraction * 3f)
    }
    val effectiveMainPath = if (offlineState == OfflineViewerState.OFFLINE_PREVIEW_ONLY && offlinePreviewPath != null) {
        offlinePreviewPath
    } else {
        sources.originalPath
    }
    val originalRequest = remember(effectiveMainPath, offlineState, offlinePreviewPath, hasPackPreviewFallback) {
        val usePackGrid = offlineState == OfflineViewerState.OFFLINE_PREVIEW_ONLY &&
            offlinePreviewPath == null &&
            hasPackPreviewFallback &&
            MediaLocator.isExternalPath(effectiveMainPath)
        ImageRequest.Builder(context)
            .data(
                when {
                    effectiveMainPath == offlinePreviewPath && !MediaLocator.isExternalPath(effectiveMainPath) ->
                        File(effectiveMainPath)
                    usePackGrid ->
                        MediaCoilModel.forPath(effectiveMainPath, ThumbnailIdentity.SIZE_GRID)
                    else ->
                        MediaCoilModel.forPath(effectiveMainPath, MediaCoilModel.SIZE_ORIGINAL)
                },
            )
            // 查看器大图禁用 RGB_565 降色，确保色彩精度与分块子采样一致性
            .allowRgb565(false)
            .build()
    }
    val previewRequest = remember(sources.previewPlaceholderPath, sources.originalPath, hasPackPreviewFallback) {
        val placeholder = sources.previewPlaceholderPath
        when {
            placeholder != null -> ImageRequest.Builder(context)
                .data(MediaCoilModel.forPath(placeholder, ThumbnailIdentity.SIZE_PREVIEW))
                .build()
            hasPackPreviewFallback && MediaLocator.isExternalPath(sources.originalPath) ->
                ImageRequest.Builder(context)
                    .data(MediaCoilModel.forPath(sources.originalPath, ThumbnailIdentity.SIZE_GRID))
                    .build()
            else -> null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            // 仅处理"未放大时的单指手势"：方向锁定——水平透传给 HorizontalPager 切图，
            // 竖直驱动下滑关闭。放大后（zoomFraction > 0）整段让位，telephoto 独占手势。
            .pointerInput(zoomableState) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var lockedDirection = DragDirection.None
                    var verticalAccum = 0f
                    var verticalEngaged = false
                    do {
                        val event = awaitPointerEvent()
                        val pressedChanges = event.changes.filter { it.pressed }
                        val zoomed = (zoomableState.zoomFraction ?: 0f) > 0f
                        if (!zoomed && pressedChanges.size == 1) {
                            val change = pressedChanges.first()
                            val dx = change.position.x - change.previousPosition.x
                            val dy = change.position.y - change.previousPosition.y

                            // 方向尚未锁定时，根据初始位移判断并锁定，避免中途抖动误触
                            if (lockedDirection == DragDirection.None) {
                                val absDx = abs(dx)
                                val absDy = abs(dy)
                                if (absDx > 8f || absDy > 8f) {
                                    lockedDirection =
                                        if (absDx > absDy) DragDirection.Horizontal else DragDirection.Vertical
                                }
                            }

                            if (lockedDirection == DragDirection.Vertical) {
                                // 竖直滑动 → 下滑关闭（Google Photos 风格）
                                verticalAccum += dy
                                verticalEngaged = true
                                onVerticalDrag(dy)
                                change.consume()
                            }
                            // Horizontal → 不消费，透传给 Pager 切图
                        }
                    } while (pressedChanges.isNotEmpty())

                    // 手势结束：按竖直累计量决定是否 dismiss
                    if (verticalEngaged) {
                        if (abs(verticalAccum) > 10f) onVerticalDragEnd() else onVerticalDragCancel()
                    }
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    // 未放大时应用 dismiss 偏移使图片跟随手指；放大后由 telephoto 变换接管
                    val zoomed = (zoomableState.zoomFraction ?: 0f) > 0f
                    translationY = if (!zoomed) dismissOffset else 0f
                },
        ) {
            if (offlineState == OfflineViewerState.OFFLINE_UNCACHED) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(onClick = onTap),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(28.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CloudOff,
                            contentDescription = "离线未缓存",
                            tint = Color.White.copy(alpha = 0.72f),
                            modifier = Modifier.size(48.dp),
                        )
                        if (fileName.isNotBlank()) {
                            Text(
                                text = fileName,
                                color = Color.White.copy(alpha = 0.9f),
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = "远程存储已离线，该图片尚未缓存到本地",
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "连接远程存储后即可查看原图",
                            color = Color.White.copy(alpha = 0.58f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (onRetryConnect != null) {
                            Spacer(Modifier.height(4.dp))
                            TextButton(onClick = onRetryConnect) {
                                Text("重新检测连接", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            } else {
                // 已有预览缓存时先显示为底层占位；待 ZoomableAsyncImage 首帧绘制后撤除占位，避免双层绘制与黑屏
                if (previewRequest != null && !imageState.isImageDisplayed) {
                    AsyncImage(
                        model = previewRequest,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                }
                ZoomableAsyncImage(
                    model = originalRequest,
                    contentDescription = null,
                    state = imageState,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                    onClick = { onTap() },
                )
                if (offlineState == OfflineViewerState.OFFLINE_PREVIEW_ONLY) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 72.dp, start = 16.dp, end = 16.dp)
                            .background(Color.Black.copy(alpha = 0.68f), RoundedCornerShape(20.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CloudOff,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "远程存储已离线 · 当前为本地缓存预览，原图尚未缓存",
                            color = Color.White.copy(alpha = 0.9f),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2,
                        )
                        if (onRetryConnect != null) {
                            TextButton(
                                onClick = onRetryConnect,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text("重试连接", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VideoContent(
    filePath: String,
    durationMs: Long,
    isCurrentPage: Boolean = true,
    chromeVisible: Boolean,
    onShowChrome: () -> Unit,
    onToggleChrome: () -> Unit,
    onChromeAutoHide: () -> Unit,
    onPlaybackActiveChanged: (Boolean) -> Unit,
    storageBackendRegistry: StorageBackendRegistry? = null,
    remoteVideoCache: RemoteVideoCache? = null,
    onVideoCacheChanged: (() -> Unit)? = null,
    fileSizeBytes: Long = 0L,
    isVolumeOffline: Boolean = false,
    cachedVideoBytes: Long = 0L,
    onRetryConnect: (() -> Unit)? = null,
    initialSeekMs: Long? = null,
    loadVideoMarkers: (suspend (String) -> List<VideoTimelineMarker>)? = null,
    onSeekTo: ((Long) -> Unit)? = null,
    onProgressReported: (positionMs: Long, durationMs: Long) -> Unit = { _, _ -> },
    playerFactory: ((Context) -> androidx.media3.common.Player)? = null,
    keepChromeOpen: Boolean = false,
) {
    val context = LocalContext.current
    var offlineVideoMessage by remember(filePath) { mutableStateOf<String?>(null) }
    val latestOnProgressReported = rememberUpdatedState(onProgressReported)

    // ---- 三态模型（Google Photos 范式）----
    // POSTER：详情态——Coil 视频帧海报 + 播放按钮 + 时长徽标，零播放器实例；
    // PLAYING：播放态——首次点播才创建 ExoPlayer + 自绘控制栏（跟随查看器 chrome）；
    // ENDED：重播态——画面停在结尾，进度条停在末尾，居中重播按钮。
    var playbackState by remember(filePath) {
        mutableStateOf(
            if (initialSeekMs != null && initialSeekMs >= 0L) VideoPlaybackState.PLAYING else VideoPlaybackState.POSTER,
        )
    }
    var isPlaying by remember { mutableStateOf(false) }
    var currentPosition by remember(filePath) { mutableStateOf(initialSeekMs?.takeIf { it >= 0L } ?: 0L) }
    var duration by remember(filePath) { mutableStateOf(durationMs) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }
    // 标记用户是否正在拖拽进度条，避免轮询与手动拖拽冲突导致位置跳变
    var isUserSeeking by remember { mutableStateOf(false) }
    var speedMenuExpanded by remember { mutableStateOf(false) }
    var chromeInteractionToken by remember { mutableIntStateOf(0) }
    var isMarkerInteracting by remember { mutableStateOf(false) }
    var isControlBarPressed by remember { mutableStateOf(false) }
    val bumpChromeInteraction: () -> Unit = { chromeInteractionToken++ }
    var pendingInitialSeekMs by remember(filePath, initialSeekMs) {
        mutableStateOf(initialSeekMs?.takeIf { it >= 0L })
    }
    var pendingPlayerSeekMs by remember(filePath) { mutableStateOf<Long?>(null) }
    var markers by remember(filePath) { mutableStateOf<List<VideoTimelineMarker>>(emptyList()) }

    LaunchedEffect(filePath, loadVideoMarkers) {
        markers = if (loadVideoMarkers != null) {
            runCatching { loadVideoMarkers(filePath) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
    }

    // 播放态上报父级：仅当前页为 PLAYING 时为 true（避免离屏页翻回时错乱触发）
    LaunchedEffect(isCurrentPage, playbackState) {
        if (isCurrentPage) {
            onPlaybackActiveChanged(playbackState == VideoPlaybackState.PLAYING)
        }
    }

    // 播放器懒创建：海报态零解码器；进入播放态才 build（remember 键含 playbackState 的"已开始"位）
    val hasStarted = playbackState != VideoPlaybackState.POSTER
    val player = remember(filePath, hasStarted, playerFactory) {
        if (!hasStarted) {
            null
        } else if (playerFactory != null) {
            playerFactory(context)
        } else {
            runCatching {
                ExoPlayer.Builder(context).build().apply {
                    setAudioAttributes(
                        androidx.media3.common.AudioAttributes.Builder()
                            .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                            .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        /* handleAudioFocus= */ true,
                    )
                    // 拔出耳机自动暂停（Media3 官方推荐）
                    setHandleAudioBecomingNoisy(true)
                    if (MediaLocator.isExternalPath(filePath) && storageBackendRegistry != null) {
                        val mediaItem = Media3Item.Builder()
                            .setUri(SeekableStorageDataSource.toMedia3Uri(filePath))
                            .setCustomCacheKey(filePath)
                            .build()
                        val upstreamFactory = remoteVideoCache?.createCacheDataSourceFactory(storageBackendRegistry)
                            ?: SeekableStorageDataSource.Factory(storageBackendRegistry)
                        val mediaSource = androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(
                            upstreamFactory,
                        ).createMediaSource(mediaItem)
                        setMediaSource(mediaSource)
                    } else if (!MediaLocator.isExternalPath(filePath)) {
                        setMediaItem(Media3Item.fromUri(com.renyxin.localalbum.ui.localFileUri(filePath)))
                    }
                    prepare()
                    playWhenReady = true
                }
            }.getOrNull()
        }
    }

    // 仅当前可见页播放；离屏页暂停并保留进度（翻页释放由 DisposableEffect 完成）
    LaunchedEffect(isCurrentPage, hasStarted) {
        val p = player ?: return@LaunchedEffect
        if (isCurrentPage && playbackState == VideoPlaybackState.PLAYING) {
            p.playWhenReady = true
        } else if (!isCurrentPage) {
            p.playWhenReady = false
        }
    }

    if (player != null) {
        // 播放状态跟踪 + 生命周期（切后台暂停）
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        DisposableEffect(player, lifecycleOwner) {
            fun applyReadySeek() {
                duration = player.duration.takeIf { it > 0 } ?: durationMs
                val initialTarget = pendingInitialSeekMs
                if (initialTarget != null) {
                    val clamped = if (duration > 0L) {
                        initialTarget.coerceIn(0L, duration)
                    } else {
                        initialTarget.coerceAtLeast(0L)
                    }
                    pendingInitialSeekMs = null
                    pendingPlayerSeekMs = null
                    currentPosition = clamped
                    player.seekTo(clamped)
                    onSeekTo?.invoke(clamped)
                } else {
                    val manualTarget = pendingPlayerSeekMs
                    if (manualTarget != null) {
                        val clamped = if (duration > 0L) {
                            manualTarget.coerceIn(0L, duration)
                        } else {
                            manualTarget.coerceAtLeast(0L)
                        }
                        pendingPlayerSeekMs = null
                        currentPosition = clamped
                        player.seekTo(clamped)
                    }
                }
            }

            val listener = object : androidx.media3.common.Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == androidx.media3.common.Player.STATE_READY) {
                        applyReadySeek()
                    }
                    // 播放结束进入重播态：画面与进度条都停在结尾（原实现进度归零与画面不一致）
                    if (state == androidx.media3.common.Player.STATE_ENDED) {
                        playbackState = VideoPlaybackState.ENDED
                        currentPosition = duration
                        latestOnProgressReported.value(duration, duration)
                    }
                }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    var cur: Throwable? = error
                    var isOfflineError = isVolumeOffline
                    var depth = 0
                    while (cur != null && depth < 8) {
                        if (cur is RemoteMediaOfflineUncachedException) {
                            isOfflineError = true
                            break
                        }
                        cur = cur.cause
                        depth++
                    }
                    if (isOfflineError) {
                        player.pause()
                        offlineVideoMessage = if (cachedVideoBytes > 0L) {
                            "已播放完本地缓存片段 · 远程存储已离线，剩余部分未缓存"
                        } else {
                            "远程存储已离线，该视频尚未缓存到本地，连接远程存储后即可播放"
                        }
                    }
                }
            }
            player.addListener(listener)
            if (player.playbackState == androidx.media3.common.Player.STATE_READY) {
                applyReadySeek()
            }
            val lifecycleObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                    player.pause()
                }
            }
            lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
            onDispose {
                latestOnProgressReported.value(currentPosition, duration)
                lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
                player.removeListener(listener)
                player.release()
                if (MediaLocator.isExternalPath(filePath)) {
                    onVideoCacheChanged?.invoke()
                }
            }
        }

        // 进度轮询：播放中且非拖拽时 200ms 同步（松手后交还轮询，不再立即读 getPosition 避免 seek 异步竞态）
        LaunchedEffect(isPlaying) {
            while (isPlaying) {
                kotlinx.coroutines.delay(200)
                if (!isUserSeeking) {
                    val pos = player.currentPosition.coerceIn(0L, duration)
                    currentPosition = pos
                    latestOnProgressReported.value(pos, duration)
                }
            }
        }
    }

    // 自动隐藏 chrome：仅播放中的视频页启动 4s 计时；任何控制栏/标记气泡交互期间暂停计时并在结束后重置
    val holdChromeOpen = keepChromeOpen ||
        isUserSeeking ||
        isMarkerInteracting ||
        isControlBarPressed ||
        speedMenuExpanded
    LaunchedEffect(chromeVisible, isPlaying, isCurrentPage, holdChromeOpen, chromeInteractionToken) {
        if (chromeVisible && isPlaying && isCurrentPage && !holdChromeOpen) {
            kotlinx.coroutines.delay(4000)
            onChromeAutoHide()
        }
    }

    val jumpToMarker: (VideoTimelineMarker) -> Unit = { marker ->
        bumpChromeInteraction()
        val clamped = if (duration > 0L) {
            marker.timestampMs.coerceIn(0L, duration)
        } else {
            marker.timestampMs.coerceAtLeast(0L)
        }
        currentPosition = clamped
        pendingInitialSeekMs = null
        if (playbackState == VideoPlaybackState.POSTER) {
            pendingPlayerSeekMs = clamped
            playbackState = VideoPlaybackState.PLAYING
            onShowChrome()
        } else {
            pendingPlayerSeekMs = null
            player?.seekTo(clamped)
            if (playbackState == VideoPlaybackState.ENDED) {
                playbackState = VideoPlaybackState.PLAYING
            }
            player?.play()
        }
        onSeekTo?.invoke(clamped)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // ---- 海报（详情态 / 重播前的底图） ----
        if (playbackState == VideoPlaybackState.POSTER) {
            AsyncImage(
                model = MediaCoilModel.forPath(filePath, ThumbnailIdentity.SIZE_PREVIEW),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
            // 时长徽标
            if (durationMs > 0) {
                Text(
                    text = formatVideoTime(durationMs),
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            if (isVolumeOffline && cachedVideoBytes == 0L) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 72.dp)
                        .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CloudOff,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "离线 · 未缓存",
                        color = Color.White.copy(alpha = 0.9f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        // ---- 播放器 surface（播放态/结束态） ----
        if (player != null) {
            AndroidView(
                factory = { ctx ->
                    androidx.media3.ui.PlayerView(ctx).apply {
                        runCatching { this.player = player }
                        useController = false
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // ---- 手势层：单击行为按态分流 ----
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(playbackState) {
                    detectTapGestures(
                        onTap = {
                            when (playbackState) {
                                // 详情态：点击海报开始播放并显式展示 chrome
                                VideoPlaybackState.POSTER -> {
                                    if (isVolumeOffline && cachedVideoBytes == 0L) {
                                        offlineVideoMessage = "远程存储已离线，该视频尚未缓存到本地，连接远程存储后即可播放"
                                        onShowChrome()
                                    } else {
                                        offlineVideoMessage = null
                                        playbackState = VideoPlaybackState.PLAYING
                                        onShowChrome()
                                    }
                                }
                                // 播放态：切换整套 chrome（顶栏+控制栏同显同隐）
                                VideoPlaybackState.PLAYING -> onToggleChrome()
                                // 重播态：从头播放
                                VideoPlaybackState.ENDED -> {
                                    player?.seekTo(0L)
                                    currentPosition = 0L
                                    playbackState = VideoPlaybackState.PLAYING
                                    player?.play()
                                }
                            }
                        },
                    )
                },
        )

        // ---- 居中播放/重播按钮（非播放中显示） ----
        if (playbackState != VideoPlaybackState.PLAYING) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(72.dp)
                    .background(Color.Black.copy(alpha = 0.5f), androidx.compose.foundation.shape.CircleShape)
                    .clickable {
                        when (playbackState) {
                            VideoPlaybackState.POSTER -> {
                                if (isVolumeOffline && cachedVideoBytes == 0L) {
                                    offlineVideoMessage = "远程存储已离线，该视频尚未缓存到本地，连接远程存储后即可播放"
                                    onShowChrome()
                                } else {
                                    offlineVideoMessage = null
                                    playbackState = VideoPlaybackState.PLAYING
                                    onShowChrome()
                                }
                            }
                            VideoPlaybackState.ENDED -> {
                                player?.seekTo(0L)
                                currentPosition = 0L
                                playbackState = VideoPlaybackState.PLAYING
                                player?.play()
                            }
                            VideoPlaybackState.PLAYING -> Unit
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (playbackState == VideoPlaybackState.ENDED) Icons.Filled.Replay else Icons.Filled.PlayArrow,
                    contentDescription = if (playbackState == VideoPlaybackState.ENDED) "重播" else "播放",
                    tint = Color.White,
                    modifier = Modifier.size(40.dp),
                )
            }
        }

        // ---- 离线未缓存/片段结束覆盖提示 ----
        val activeOfflineMsg = offlineVideoMessage
        if (activeOfflineMsg != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CloudOff,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(32.dp),
                    )
                    Text(
                        text = activeOfflineMsg,
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (onRetryConnect != null) {
                            TextButton(onClick = onRetryConnect) {
                                Text("重新检测连接", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        TextButton(onClick = { offlineVideoMessage = null }) {
                            Text("知道了", color = Color.White.copy(alpha = 0.8f))
                        }
                    }
                }
            }
        }

        // ---- 非播放态（POSTER / ENDED）时间轴事件标记气泡（置于元数据栏上方） ----
        AnimatedVisibility(
            visible = chromeVisible && playbackState != VideoPlaybackState.PLAYING && markers.isNotEmpty(),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, bottom = 116.dp),
        ) {
            VideoTimelineMarkerRow(
                markers = markers,
                currentPositionMs = currentPosition,
                onMarkerClick = jumpToMarker,
                onInteractingChanged = { isMarkerInteracting = it },
                onInteractionPulse = bumpChromeInteraction,
            )
        }

        // ---- 自绘控制栏：可见性 = chromeVisible && 播放态（与顶栏同源同步） ----
        AnimatedVisibility(
            visible = chromeVisible && playbackState == VideoPlaybackState.PLAYING,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .background(Color.Black.copy(alpha = 0.68f))
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val anyPressed = event.changes.any { it.pressed }
                                if (anyPressed != isControlBarPressed || event.type == PointerEventType.Press) {
                                    isControlBarPressed = anyPressed
                                    bumpChromeInteraction()
                                }
                            }
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                if (markers.isNotEmpty()) {
                    VideoTimelineMarkerRow(
                        markers = markers,
                        currentPositionMs = currentPosition,
                        onMarkerClick = jumpToMarker,
                        onInteractingChanged = { isMarkerInteracting = it },
                        onInteractionPulse = bumpChromeInteraction,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                // Seek bar + color-coded scrub-bar tick markers
                Box(modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.material3.Slider(
                        value = if (duration > 0) (currentPosition.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                        onValueChange = { fraction ->
                            isUserSeeking = true
                            bumpChromeInteraction()
                            currentPosition = (fraction * duration).toLong()
                        },
                        onValueChangeFinished = {
                            player?.seekTo(currentPosition)
                            isUserSeeking = false
                            bumpChromeInteraction()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = androidx.compose.material3.SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color.White.copy(alpha = 0.38f),
                        ),
                    )
                    if (duration > 0L && markers.isNotEmpty()) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(14.dp)
                                .align(Alignment.Center),
                        ) {
                            val padPx = 10.dp.toPx()
                            val usableWidth = (size.width - padPx * 2f).coerceAtLeast(1f)
                            markers.forEach { marker ->
                                val fraction = (marker.timestampMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
                                val x = padPx + fraction * usableWidth
                                drawCircle(
                                    color = markerKindAccentColor(marker.kind),
                                    radius = 3.5.dp.toPx(),
                                    center = Offset(x, size.height / 2f),
                                )
                            }
                        }
                    }
                }
                // Time labels
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(formatVideoTime(currentPosition), color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp)
                    Text(formatVideoTime(duration), color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
                }

                Spacer(Modifier.height(2.dp))

                // Playback controls row: -10s / Play-Pause / +10s + compact speed pill dropdown
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(onClick = {
                            bumpChromeInteraction()
                            val target = (currentPosition - 10_000L).coerceAtLeast(0L)
                            currentPosition = target
                            player?.seekTo(target)
                        }) {
                            Icon(
                                imageVector = Icons.Filled.Replay10,
                                contentDescription = "快退 10 秒",
                                tint = Color.White.copy(alpha = 0.9f),
                            )
                        }
                        IconButton(onClick = {
                            bumpChromeInteraction()
                            if (isPlaying) player?.pause() else player?.play()
                        }) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (isPlaying) "暂停" else "播放",
                                tint = Color.White,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                        IconButton(onClick = {
                            bumpChromeInteraction()
                            val maxDur = duration.coerceAtLeast(0L)
                            val target = if (maxDur > 0L) (currentPosition + 10_000L).coerceAtMost(maxDur) else currentPosition + 10_000L
                            currentPosition = target
                            player?.seekTo(target)
                        }) {
                            Icon(
                                imageVector = Icons.Filled.Forward10,
                                contentDescription = "快进 10 秒",
                                tint = Color.White.copy(alpha = 0.9f),
                            )
                        }
                    }

                    // Compact speed selector pill (avoids narrow-screen crowding)
                    Box {
                        Surface(
                            onClick = {
                                bumpChromeInteraction()
                                speedMenuExpanded = true
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = Color.White.copy(alpha = if (abs(playbackSpeed - 1f) < 0.01f) 0.14f else 0.28f),
                            modifier = Modifier.defaultMinSize(minWidth = 56.dp, minHeight = 36.dp),
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = formatSpeedLabel(playbackSpeed),
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = speedMenuExpanded,
                            onDismissRequest = { speedMenuExpanded = false },
                        ) {
                            listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { speed ->
                                val selected = abs(playbackSpeed - speed) < 0.01f
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = formatSpeedLabel(speed),
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        )
                                    },
                                    trailingIcon = if (selected) {
                                        { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                    } else null,
                                    onClick = {
                                        bumpChromeInteraction()
                                        playbackSpeed = speed
                                        player?.setPlaybackSpeed(speed)
                                        speedMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 视频三态：详情海报 → 播放 → 结束（重播）。 */
private enum class VideoPlaybackState { POSTER, PLAYING, ENDED }

@Composable
private fun VideoTimelineMarkerRow(
    markers: List<VideoTimelineMarker>,
    currentPositionMs: Long,
    onMarkerClick: (VideoTimelineMarker) -> Unit,
    modifier: Modifier = Modifier,
    onInteractingChanged: (Boolean) -> Unit = {},
    onInteractionPulse: () -> Unit = {},
) {
    val activeIndex = remember(markers, currentPositionMs) {
        if (markers.isEmpty()) -1
        else {
            var best = -1
            var bestTs = Long.MIN_VALUE
            markers.forEachIndexed { idx, m ->
                if (m.timestampMs <= currentPositionMs + 500L && m.timestampMs >= bestTs) {
                    best = idx
                    bestTs = m.timestampMs
                }
            }
            best
        }
    }
    val listState = rememberLazyListState()
    var isPointerDown by remember { mutableStateOf(false) }
    val interacting = listState.isScrollInProgress || isPointerDown
    LaunchedEffect(interacting) {
        onInteractingChanged(interacting)
        if (!interacting) {
            onInteractionPulse()
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            onInteractingChanged(false)
        }
    }
    LazyRow(
        state = listState,
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val anyPressed = event.changes.any { it.pressed }
                        if (anyPressed != isPointerDown || event.type == PointerEventType.Press) {
                            isPointerDown = anyPressed
                            onInteractionPulse()
                        }
                    }
                }
            },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        rowItemsIndexed(markers, key = { idx, it -> "$idx:${it.timestampMs}:${it.kind}" }) { idx, marker ->
            val accent = markerKindAccentColor(marker.kind)
            val isActive = idx == activeIndex && currentPositionMs > 0L
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (isActive) accent.copy(alpha = 0.24f) else Color.Black.copy(alpha = 0.74f),
                border = BorderStroke(
                    width = if (isActive) 1.5.dp else 1.dp,
                    color = if (isActive) accent else accent.copy(alpha = 0.4f),
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onMarkerClick(marker) },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = markerKindIcon(marker.kind),
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "${formatVideoTime(marker.timestampMs)} · ${marker.label}",
                        color = if (isActive) Color.White else accent,
                        fontSize = 12.sp,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun markerKindAccentColor(kind: String): Color = when (kind.lowercase()) {
    "face", "person" -> Color(0xFFFFD54F)
    "asr", "speech", "audio" -> Color(0xFF81D4FA)
    "ocr", "text" -> Color(0xFFA5D6A7)
    "scene" -> Color(0xFFCE93D8)
    else -> Color(0xFFFFE082)
}

private fun markerKindIcon(kind: String) = when (kind.lowercase()) {
    "face", "person" -> Icons.Filled.Person
    "asr", "speech", "audio" -> Icons.Filled.GraphicEq
    "ocr", "text" -> Icons.Filled.TextFields
    "scene" -> Icons.Filled.Landscape
    else -> Icons.Filled.AutoAwesome
}

private fun formatSpeedLabel(speed: Float): String = when {
    abs(speed - 1f) < 0.01f -> "1x"
    abs(speed - 2f) < 0.01f -> "2x"
    else -> "${speed}x"
}

private fun formatViewerDisplayPath(
    filePath: String,
    volumeAliases: Map<String, String>,
): String {
    if (!MediaLocator.isExternalPath(filePath)) return filePath
    val parsed = MediaLocator.parseExternalPath(filePath) ?: return filePath
    val alias = volumeAliases[parsed.libraryId]?.takeIf { it.isNotBlank() } ?: "外置库"
    val rel = parsed.relativePath.trimStart('/')
    return if (rel.isEmpty()) alias else "$alias / $rel"
}

private fun formatVideoTime(ms: Long): String {
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

private fun formatMediaDateTime(instant: Instant): String {
    val formatter = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm:ss")
        .withZone(ZoneId.systemDefault())
    return formatter.format(instant)
}

private fun formatSceneType(sceneType: String): String {
    return when (sceneType.lowercase()) {
        "landscape", "nature" -> "风景"
        "beach" -> "海滩"
        "mountain" -> "山峰"
        "sunset" -> "日落"
        "night" -> "夜景"
        "city" -> "城市街景"
        "architecture" -> "建筑"
        "flower" -> "花卉"
        "forest" -> "森林"
        "snow" -> "雪景"
        "food" -> "美食"
        "drink" -> "饮品"
        "pet", "animal" -> "宠物"
        "cat" -> "猫咪"
        "dog" -> "狗狗"
        "selfie" -> "自拍"
        "portrait", "people" -> "人像"
        "group_photo" -> "合影"
        "sports" -> "运动"
        "vehicle" -> "交通工具"
        "indoor" -> "室内"
        "outdoor" -> "户外"
        "macro" -> "微距"
        "travel" -> "旅行"
        "anime" -> "二次元"
        "illustration" -> "插画"
        "cosplay" -> "Cosplay"
        "comic" -> "漫画"
        "sketch" -> "线稿素描"
        "watercolor" -> "水彩油画"
        "cyberpunk" -> "赛博朋克"
        "fantasy" -> "奇幻"
        "mecha" -> "机甲科幻"
        "traditional_outfit" -> "古风/汉服"
        "figurine" -> "手办周边"
        "wallpaper" -> "壁纸"
        "document" -> "文档"
        "screenshot" -> "截图"
        "poster" -> "海报"
        "whiteboard" -> "白板"
        else -> sceneType
    }
}

private fun formatMediaDomain(domain: String): String {
    return when (domain.lowercase()) {
        "photo" -> "实拍照片"
        "illustration" -> "二次元 / 插画"
        "comic" -> "漫画 / 分镜"
        "cosplay" -> "Cosplay"
        "render3d", "3d_cg" -> "3D渲染"
        "screenshot" -> "屏幕截图"
        "document" -> "文档 / 资料"
        else -> domain
    }
}

private fun launchSingleMediaShare(
    context: Context,
    shareUri: android.net.Uri,
    path: String,
    targetType: MediaType,
) {
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = resolveShareMimeType(path, targetType)
        putExtra(Intent.EXTRA_STREAM, shareUri)
        clipData = ClipData.newRawUri("", shareUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(shareIntent, "分享媒体").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(chooser)
    }.onFailure {
        Toast.makeText(context, "无法打开系统分享", Toast.LENGTH_SHORT).show()
    }
}

internal fun resolveShareMimeType(path: String, type: MediaType): String {
    val ext = path.substringAfterLast('/', "").substringAfterLast('.', "").lowercase()
    return when (ext) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "3gp" -> "video/3gpp"
        "avi" -> "video/x-msvideo"
        "jpg", "jpeg", "jfif" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "avif" -> "image/avif"
        else -> if (type == MediaType.IMAGE) "image/*" else "video/*"
    }
}

private fun copyTextToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
}
