package com.renyxin.localalbum.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.core.portable.PortableLeaseStatus
import com.renyxin.localalbum.core.portable.PortableSyncProgress
import com.renyxin.localalbum.data.repo.AlbumSyncState
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun AlbumSyncStatusBanner(
    state: AlbumSyncState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    activeLeases: List<PortableLeaseStatus> = emptyList(),
    activeSyncs: List<PortableSyncProgress> = emptyList(),
) {
    // "相册已更新"每个应用会话只展示一次（首次进入相册页）；软件内来回切换 Tab
    // 不再重复弹出。其余状态（检查中/更新中/失败）始终如实展示。
    var upToDateShownThisSession by rememberSaveable { mutableStateOf(false) }
    var successVisible by remember { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (state is AlbumSyncState.UpToDate && !upToDateShownThisSession) {
            upToDateShownThisSession = true
            successVisible = true
            delay(3_000L)
            successVisible = false
        }
    }
    val visible = when (state) {
        is AlbumSyncState.UpToDate -> successVisible
        AlbumSyncState.FirstBuild -> false
        else -> true
    }
    Column(modifier = modifier.fillMaxWidth()) {
        activeSyncs.forEach { sync ->
            PortableSyncStatusCard(
                progress = sync,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag("portable_sync_banner_${sync.libraryId}"),
            )
        }
        activeLeases.forEach { lease ->
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag("portable_lease_banner_${lease.libraryId}"),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = portableLeaseStatusText(lease),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            if (lease.currentStage.isNotBlank()) {
                                Text(
                                    text = "${lease.alias} · ${lease.currentStage}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f),
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f),
                        ) {
                            Text(
                                text = "当前仍可流畅浏览",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (lease.totalCount > 0) {
                        val fraction = (lease.processedCount.toFloat() / lease.totalCount.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else if (lease.progress > 0f) {
                        LinearProgressIndicator(
                            progress = { lease.progress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            val failed = state is AlbumSyncState.Failed || state is AlbumSyncState.Paused
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    // 成功提示可点击立即关闭，不必等 3 秒自动消失
                    .clickable(enabled = state is AlbumSyncState.UpToDate) { successVisible = false },
                shape = RoundedCornerShape(14.dp),
                color = if (failed) MaterialTheme.colorScheme.errorContainer
                else MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Start,
                ) {
                    when (state) {
                        is AlbumSyncState.UpToDate -> Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        is AlbumSyncState.Failed, is AlbumSyncState.Paused -> Icon(
                            Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                        )
                        else -> CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = albumSyncStatusText(state),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (failed) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    if (failed || state is AlbumSyncState.Paused) {
                        TextButton(onClick = onRetry) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("重试")
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PortableSyncStatusCard(
    progress: PortableSyncProgress,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (progress.mediaReady) {
                            "「${progress.alias}」已可浏览"
                        } else {
                            "正在同步「${progress.alias}」"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = progress.stageLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                    )
                }
                val detail = formatSyncProgressDetail(progress)
                if (detail.isNotEmpty()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            if (progress.totalBytes > 0L || progress.totalShards > 0) {
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

internal fun formatSyncProgressDetail(progress: PortableSyncProgress): String {
    val base = when {
        progress.totalBytes > 0L -> {
            val doneMb = progress.completedBytes / (1024.0 * 1024.0)
            val totalMb = progress.totalBytes / (1024.0 * 1024.0)
            val pct = (progress.fraction * 100f).toInt().coerceIn(0, 100)
            if (totalMb >= 1.0) {
                String.format(Locale.US, "%.1f / %.1f MB · %d%%", doneMb, totalMb, pct)
            } else {
                val doneKb = progress.completedBytes / 1024.0
                val totalKb = progress.totalBytes / 1024.0
                String.format(Locale.US, "%.0f / %.0f KB · %d%%", doneKb, totalKb, pct)
            }
        }
        progress.totalShards > 0 -> {
            val pct = (progress.fraction * 100f).toInt().coerceIn(0, 100)
            "${progress.completedShards}/${progress.totalShards} · $pct%"
        }
        else -> ""
    }
    val speed = when {
        progress.bytesPerSec >= 1024L * 1024L ->
            String.format(Locale.US, "%.1f MB/s", progress.bytesPerSec / (1024.0 * 1024.0))
        progress.bytesPerSec >= 1024L ->
            String.format(Locale.US, "%.0f KB/s", progress.bytesPerSec / 1024.0)
        else -> ""
    }
    return when {
        base.isNotEmpty() && speed.isNotEmpty() -> "$base · $speed"
        speed.isNotEmpty() -> speed
        else -> base
    }
}

internal fun portableLeaseStatusText(lease: PortableLeaseStatus): String =
    if (lease.totalCount > 0) {
        "${lease.ownerName} 正在重建索引 (${lease.processedCount}/${lease.totalCount})"
    } else {
        "${lease.ownerName} 正在重建索引…"
    }

internal fun albumSyncStatusText(state: AlbumSyncState): String = when (state) {
    AlbumSyncState.Restoring -> "正在载入上次相册…"
    AlbumSyncState.FirstBuild -> "正在首次建立相册…"
    is AlbumSyncState.Checking -> "正在检查新照片…"
    is AlbumSyncState.Updating -> if (state.total > 0) {
        "正在更新相册 · ${state.processed}/${state.total}"
    } else {
        "正在更新相册…"
    }
    is AlbumSyncState.UpToDate -> "相册已更新"
    is AlbumSyncState.Paused -> if (state.hasCachedAlbums) {
        "更新已暂停，当前显示上次结果"
    } else {
        "首次更新已暂停"
    }
    is AlbumSyncState.Failed -> if (state.hasCachedAlbums) {
        "更新失败，当前显示上次结果"
    } else {
        "相册更新失败：${state.message}"
    }
}
