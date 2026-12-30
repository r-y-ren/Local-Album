package com.renyxin.localalbum.ui

/**
 * UI 层共享常量与工具（自 LocalAlbumApp.kt 纯 cut-paste 提取，行为不变）。
 *
 * 内容：主 Tab 索引、存储预设路径、缩略图请求尺寸等顶层常量，
 * 以及时间格式化、MediaEntity → MediaItem 转换等纯函数；
 * 另含各 Tab 共用的空状态组件 [EmptyStateView]。
 */
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

/** 主 Tab 索引：与导航宿主的 navDestinations 顺序一一对应（0=照片，1=搜索，2=相册，3=设置）。 */
internal object MainTabIndex {
    const val PHOTOS = 0
    const val SEARCH = 1
    const val ALBUMS = 2
    const val SETTINGS = 3
}

/** 相册 Tab 三段整理维度（本地文件夹 / 自定义分类 / 标签）。 */
internal enum class AlbumSourceTab(val label: String) {
    FOLDERS("文件夹"),
    CUSTOM("分类"),
    TAGS("标签"),
}

/** 主外部存储根目录（默认主存储设备的约定路径；预设目录仅在该设备布局上成立）。 */
internal const val PRIMARY_EXTERNAL_STORAGE_ROOT = "/storage/emulated/0"

// 常用系统预设路径
internal val presetDirectories = listOf(
    "DCIM" to "$PRIMARY_EXTERNAL_STORAGE_ROOT/DCIM",
    "Pictures" to "$PRIMARY_EXTERNAL_STORAGE_ROOT/Pictures",
    "Download" to "$PRIMARY_EXTERNAL_STORAGE_ROOT/Download",
    "Movies" to "$PRIMARY_EXTERNAL_STORAGE_ROOT/Movies",
)

/** 手势引导浮层自动关闭延迟（毫秒）。 */
internal const val GESTURE_GUIDE_AUTO_DISMISS_MS = 4_000L

/** 备份导出文件名的时间戳格式（SimpleDateFormat pattern）。 */
internal const val BACKUP_TIMESTAMP_PATTERN = "yyyyMMdd_HHmmss"

/** 视频网格缩略图角标的播放图标字符（与 MediaViewerScreen 的同类角标对应）。 */
internal const val VIDEO_BADGE_PLAY_TEXT = "▶"

/** Coil 缩略图请求像素尺寸：网格/全幅大图。 */
internal const val THUMB_REQUEST_SIZE_GRID = 256

/** Coil 缩略图请求像素尺寸：推荐卡片 2×2 网格半格。 */
internal const val THUMB_REQUEST_SIZE_CARD = 256

/** Coil 缩略图请求像素尺寸：相册封面小格。 */
internal const val THUMB_REQUEST_SIZE_COVER = 192

/** 子页面统一顶栏：标准左对齐 M3 TopAppBar，支持可选副标题与操作区。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalAlbumSubScreenTopBar(
    title: String,
    onBack: () -> Unit,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    navigationContentDescription: String = "返回",
    windowInsets: WindowInsets = TopAppBarDefaults.windowInsets,
    colors: TopAppBarColors = TopAppBarDefaults.topAppBarColors(
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
        actionIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ),
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        modifier = modifier,
        windowInsets = windowInsets,
        colors = colors,
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = navigationContentDescription,
                )
            }
        },
        title = {
            Column {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        actions = actions,
    )
}

/** 统一区块卡片容器：使用 Section 圆角与 Standard 内边距。 */
@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape: Shape = RoundedCornerShape(LocalAlbumRadius.Section),
    contentPadding: PaddingValues = PaddingValues(LocalAlbumSpacing.Standard),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(contentPadding),
            verticalArrangement = verticalArrangement,
            content = content,
        )
    }
}

/** 空状态组件（扫描目录未配置/无媒体等场景的占位视图）。 */
@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    description: String,
    buttonText: String? = null,
    onButtonClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    actionLabel: String? = buttonText,
    onAction: (() -> Unit)? = onButtonClick,
) {
    val resolvedLabel = actionLabel ?: buttonText
    val resolvedAction = onAction ?: onButtonClick

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(LocalAlbumSpacing.Large),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(56.dp),
            )
            Spacer(Modifier.height(LocalAlbumSpacing.Standard))
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(LocalAlbumSpacing.Small))
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (!resolvedLabel.isNullOrBlank() && resolvedAction != null) {
                Spacer(Modifier.height(LocalAlbumSpacing.Large))
                Button(
                    onClick = resolvedAction,
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                    modifier = Modifier.heightIn(min = LocalAlbumTouchTarget.MinSize),
                ) {
                    Text(resolvedLabel)
                }
            }
        }
    }
}

/** 居中加载状态视图：旋转进度指示器与可选提示文案。 */
@Composable
fun LoadingStateView(
    message: String? = null,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Standard),
            modifier = Modifier.padding(LocalAlbumSpacing.Large),
        ) {
            CircularProgressIndicator()
            if (!message.isNullOrBlank()) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** 将 [Instant] 格式化为中文日期（yyyy年M月d日），用于推荐卡片时间跨度展示。 */
internal fun formatInstant(instant: Instant): String {
    val formatter = DateTimeFormatter.ofPattern("yyyy年M月d日")
        .withZone(ZoneId.systemDefault())
    return formatter.format(instant)
}

/**
 * 将本地绝对路径安全编码为 `file://` [android.net.Uri]（通过 [java.io.File] 正确转义 `#`、`?`、`%` 等保留字符），
 * 避免原始 `Uri.parse("file://$path")` 在特殊字符文件名上截断 fragment/query。
 */
internal fun localFileUri(path: String): android.net.Uri =
    android.net.Uri.fromFile(java.io.File(path))

/** 多选媒体系统分享（支持单张与多张，跳过缺失文件并安全捕获 Activity 启动异常；支持 `ext://` 外置媒体通过 [ExternalShareCache] 缓存后分享）。 */
internal fun shareMultipleMediaFiles(
    context: android.content.Context,
    paths: List<String>,
    externalShareCache: com.renyxin.localalbum.core.storage.ExternalShareCache? =
        (context.applicationContext as? com.renyxin.localalbum.LocalAlbumApplication)?.container?.externalShareCache,
) {
    val distinct = paths.distinct()
    if (distinct.isEmpty()) return
    val hasExternal = distinct.any { com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(it) }
    if (!hasExternal) {
        val uris = ArrayList(
            distinct.mapNotNull { path ->
                val file = java.io.File(path)
                if (!file.exists()) return@mapNotNull null
                runCatching {
                    androidx.core.content.FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        file,
                    )
                }.getOrNull()
            },
        )
        launchShareIntent(context, uris)
        return
    }
    kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    ).launch {
        val uris = ArrayList<android.net.Uri>()
        for (path in distinct) {
            val file = if (com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(path)) {
                externalShareCache?.getOrFetch(path)
            } else {
                java.io.File(path).takeIf { it.exists() }
            } ?: continue
            val uri = runCatching {
                androidx.core.content.FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file,
                )
            }.getOrNull()
            if (uri != null) uris += uri
        }
        if (uris.isNotEmpty()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                launchShareIntent(context, uris)
            }
        }
    }
}

private fun launchShareIntent(context: android.content.Context, uris: ArrayList<android.net.Uri>) {
    if (uris.isEmpty()) return
    val intent = if (uris.size == 1) {
        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "*/*"
            putExtra(android.content.Intent.EXTRA_STREAM, uris.first())
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else {
        android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    runCatching {
        context.startActivity(android.content.Intent.createChooser(intent, "分享 ${uris.size} 项媒体"))
    }
}


