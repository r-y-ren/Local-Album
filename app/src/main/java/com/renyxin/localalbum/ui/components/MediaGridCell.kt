package com.renyxin.localalbum.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.renyxin.localalbum.LocalAlbumApplication
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.storage.MediaCoilModel
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.RemoteMediaOfflineUncachedException
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.ui.THUMB_REQUEST_SIZE_GRID
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import java.util.Locale

object MediaGridCellTestTags {
    const val VIDEO_BADGE = "media_grid_video_badge"
    const val TEXT_BADGE = "media_grid_text_badge"
    const val SELECTION_BADGE = "media_grid_selection_badge"
    const val FAVORITE_BADGE = "media_grid_favorite_badge"
}

/**
 * 统一媒体网格缩略图单元：
 * - 使用 [File] 路径与 RGB_565 缩略图请求（兼容 `#`/`?`/`%` 等特殊字符文件名）；
 * - 保留 [AsyncImage] 独立 `contentDescription`，不在外层合并语义树；
 * - 底部采用 `BoxWithConstraints` 协调 `BottomStart` 视频角标与 `BottomEnd` 文本徽章，窄单元保留视频角标最小宽度并省略超长徽章；
 * - 右上角在多选态显示 `24.dp` 选择圆环，非多选态显示收藏角标。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaGridCell(
    path: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    fallbackPath: String? = null,
    isVideo: Boolean = false,
    durationMs: Long? = null,
    isFavorite: Boolean = false,
    isSelected: Boolean = false,
    inSelectionMode: Boolean = false,
    badgeText: String? = null,
    badgeColor: Color? = null,
    cornerRadius: Dp = LocalAlbumRadius.Thumbnail,
    thumbnailSizePx: Int = THUMB_REQUEST_SIZE_GRID,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    canonicalKey: String = path,
    mediaKey: String? = null,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val cellShape = RoundedCornerShape(cornerRadius)
    val effectiveFallback = fallbackPath?.takeIf { it.isNotBlank() && it != path }
    var loadStage by remember(path, effectiveFallback) { mutableIntStateOf(0) }
    var isOfflineUncached by remember(path, effectiveFallback) { mutableStateOf(false) }
    var retryCount by remember(path, effectiveFallback, loadStage) { mutableIntStateOf(0) }
    var isRetrying by remember(path, effectiveFallback, loadStage) { mutableStateOf(false) }
    var hasLoadError by remember(path, effectiveFallback) { mutableStateOf(false) }
    var reloadNonce by remember(path, effectiveFallback) { mutableIntStateOf(0) }
    val isExternalPath = MediaLocator.isExternalPath(path)
    val appContainer = if (isExternalPath) {
        (context.applicationContext as? LocalAlbumApplication)?.container
    } else {
        null
    }
    val packRevision by (appContainer?.thumbPackStore?.revision?.collectAsState()
        ?: remember { mutableIntStateOf(0) })
    val onlineVersion by (appContainer?.storageBackendRegistry?.onlineVersion?.collectAsState()
        ?: remember { mutableIntStateOf(0) })
    LaunchedEffect(packRevision, onlineVersion) {
        if (isExternalPath && (loadStage == 2 || hasLoadError)) {
            loadStage = 0
            isOfflineUncached = false
            retryCount = 0
            isRetrying = false
            hasLoadError = false
            reloadNonce += 1
        }
    }
    LaunchedEffect(isRetrying, retryCount, loadStage) {
        if (isRetrying && retryCount < 2) {
            delay(600L * (retryCount + 1))
            retryCount += 1
            isRetrying = false
        }
    }
    val activePath = when (loadStage) {
        0 -> path
        1 -> effectiveFallback ?: path
        else -> null
    }
    val cacheKey = if (thumbnailSizePx == THUMB_REQUEST_SIZE_GRID) {
        "grid:$canonicalKey"
    } else {
        "grid:$thumbnailSizePx:$canonicalKey"
    }
    val imageRequest = remember(activePath, thumbnailSizePx, retryCount, reloadNonce, mediaKey, context) {
        activePath?.let { target ->
            ImageRequest.Builder(context)
                .data(MediaCoilModel.forPath(target, ThumbnailIdentity.SIZE_GRID, mediaKey = mediaKey))
                .size(thumbnailSizePx, thumbnailSizePx)
                .allowRgb565(true)
                .crossfade(false)
                .memoryCacheKey(cacheKey)
                .apply {
                    if (retryCount > 0) setParameter("retry", retryCount)
                    if (reloadNonce > 0) setParameter("reload", reloadNonce)
                }
                .build()
        }
    }
    val effectiveLongClick = onLongClick?.let { callback ->
        {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            callback()
        }
    }

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(cellShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = effectiveLongClick,
            ),
    ) {
        if (imageRequest != null) {
            AsyncImage(
                model = imageRequest,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onState = { state ->
                    when (state) {
                        is coil.compose.AsyncImagePainter.State.Success -> {
                            hasLoadError = false
                        }
                        is coil.compose.AsyncImagePainter.State.Error -> {
                            hasLoadError = true
                            if (isOfflineUncachedError(state.result.throwable)) {
                                isOfflineUncached = true
                                isRetrying = false
                                loadStage = 2
                            } else if (retryCount < 2) {
                                isRetrying = true
                            } else {
                                isRetrying = false
                                loadStage = if (loadStage == 0 && effectiveFallback != null) 1 else 2
                            }
                        }
                        else -> Unit
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (isOfflineUncached) Icons.Outlined.CloudOff else Icons.Outlined.BrokenImage,
                    contentDescription = if (isOfflineUncached) "离线未缓存" else contentDescription,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        if (inSelectionMode && isSelected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))
                    .border(2.dp, MaterialTheme.colorScheme.primary, cellShape),
            )
        }

        if (inSelectionMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(LocalAlbumSpacing.XSmall)
                    .size(24.dp)
                    .testTag(MediaGridCellTestTags.SELECTION_BADGE)
                    .background(
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            Color.Black.copy(alpha = 0.35f)
                        },
                        shape = CircleShape,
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
        } else if (isFavorite) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(LocalAlbumSpacing.XSmall)
                    .size(20.dp)
                    .testTag(MediaGridCellTestTags.FAVORITE_BADGE)
                    .background(Color.Black.copy(alpha = 0.4f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = "已收藏",
                    tint = Color.White,
                    modifier = Modifier.size(12.dp),
                )
            }
        }

        if (isVideo || !badgeText.isNullOrBlank()) {
            BoxWithConstraints(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(LocalAlbumSpacing.XSmall),
            ) {
                val gap = LocalAlbumSpacing.XSmall
                val availableWidth = maxWidth
                val resolvedBadgeText = badgeText?.takeIf { it.isNotBlank() }
                val minVideoBadgeWidth = 20.dp
                val maxTextBadgeWidth = (availableWidth - gap - minVideoBadgeWidth).coerceAtLeast(16.dp)

                when {
                    isVideo && resolvedBadgeText != null -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(gap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier.weight(1f),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                MediaGridVideoBadge(durationMs = durationMs)
                            }
                            MediaGridTextBadge(
                                text = resolvedBadgeText,
                                badgeColor = badgeColor,
                                modifier = Modifier.widthIn(max = maxTextBadgeWidth),
                            )
                        }
                    }
                    isVideo -> {
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            MediaGridVideoBadge(durationMs = durationMs)
                        }
                    }
                    resolvedBadgeText != null -> {
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.CenterEnd,
                        ) {
                            MediaGridTextBadge(
                                text = resolvedBadgeText,
                                badgeColor = badgeColor,
                                modifier = Modifier.widthIn(max = availableWidth),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 基于 [MediaItem] 的便捷重载。
 */
@Composable
fun MediaGridCell(
    item: MediaItem,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
    inSelectionMode: Boolean = false,
    badgeText: String? = null,
    badgeColor: Color? = null,
    cornerRadius: Dp = LocalAlbumRadius.Thumbnail,
    thumbnailSizePx: Int = THUMB_REQUEST_SIZE_GRID,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val isExternal = MediaLocator.isExternalPath(item.filePath)
    MediaGridCell(
        path = if (isExternal) item.filePath else (item.thumbnailPath ?: item.filePath),
        fallbackPath = if (isExternal) null else item.thumbnailPath?.takeIf { it != item.filePath }?.let { item.filePath },
        canonicalKey = item.filePath,
        mediaKey = item.mediaKey,
        contentDescription = item.fileName,
        modifier = modifier,
        isVideo = item.isVideo,
        durationMs = item.durationMs,
        isFavorite = item.isFavorite,
        isSelected = isSelected,
        inSelectionMode = inSelectionMode,
        badgeText = badgeText,
        badgeColor = badgeColor,
        cornerRadius = cornerRadius,
        thumbnailSizePx = thumbnailSizePx,
        onClick = onClick,
        onLongClick = onLongClick,
    )
}

@Composable
private fun MediaGridVideoBadge(durationMs: Long?) {
    Row(
        modifier = Modifier
            .testTag(MediaGridCellTestTags.VIDEO_BADGE)
            .clip(RoundedCornerShape(LocalAlbumRadius.Thumbnail))
            .background(Color.Black.copy(alpha = 0.6f))
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.PlayArrow,
            contentDescription = "视频",
            tint = Color.White,
            modifier = Modifier.size(12.dp),
        )
        if (durationMs != null && durationMs >= 1000L) {
            Spacer(Modifier.width(2.dp))
            Text(
                text = formatMediaDuration(durationMs),
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MediaGridTextBadge(
    text: String,
    badgeColor: Color?,
    modifier: Modifier = Modifier,
) {
    val resolvedBadgeColor = badgeColor ?: Color.Black.copy(alpha = 0.65f)
    Box(
        modifier = modifier
            .testTag(MediaGridCellTestTags.TEXT_BADGE)
            .clip(RoundedCornerShape(LocalAlbumRadius.Thumbnail))
            .background(resolvedBadgeColor)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun isOfflineUncachedError(error: Throwable?): Boolean {
    var cur = error
    var depth = 0
    while (cur != null && depth < 8) {
        if (cur is RemoteMediaOfflineUncachedException) return true
        cur = cur.cause
        depth++
    }
    return false
}

internal fun formatMediaDuration(ms: Long): String {
    if (ms <= 0L) return "0:00"
    val totalSeconds = ms / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
