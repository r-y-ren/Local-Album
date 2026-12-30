package com.renyxin.localalbum.ui.screens.settings

/**
 * 设置 Tab 主体（精简主页 + 子页面导航入口）。
 *
 * 职责：保留高频入口「更多功能」、轻操作「外观与显示」，
 * 并将「本地目录与扫描」「外置存储与共享卷」「远程缓存与离线预览」「电脑伴侣（Full）」「数据迁移与备份」
 * 聚合为带实时状态摘要的入口卡片，点击进入对应独立子页面。
 */
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cached
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.renyxin.localalbum.data.db.entity.CoreScanState
import com.renyxin.localalbum.edition.EditionFeatures
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.isCoreScanActive
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsTab(
    viewModel: SettingsViewModel,
    albumViewModel: AlbumViewModel,
    editionFeatures: EditionFeatures,
    onNavigateToTrash: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onNavigateToFailedTasks: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onNavigateToAnalysisMaintenance: () -> Unit = {},
    onNavigateToPluginManager: () -> Unit = {},
    onNavigateToFaceSwap: () -> Unit = {},
    onNavigateToAnalysisPerformance: () -> Unit = {},
    onNavigateToLocalLibrary: () -> Unit = {},
    onNavigateToExternalStorage: () -> Unit = {},
    onNavigateToRemoteCache: () -> Unit = {},
    onNavigateToBackupRestore: () -> Unit = {},
    onNavigateToEditionDestination: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scanState by albumViewModel.scanState.collectAsStateWithLifecycle()
    val pipelineState by albumViewModel.libraryPipelineState.collectAsStateWithLifecycle()
    val coreScanState by albumViewModel.coreScanState.collectAsStateWithLifecycle()
    val corePauseRequested by albumViewModel.corePauseRequested.collectAsStateWithLifecycle()
    val coreScanActive = pipelineState.hasStartedOrRequestedScan ||
        isCoreScanActive(scanState, coreScanState)
    val trashedCount by albumViewModel.trashedCount.collectAsStateWithLifecycle()
    val failedThumbnailCount by albumViewModel.failedThumbnailCount.collectAsStateWithLifecycle()
    val failedAnalysisTaskCount by albumViewModel.failedAnalysisTaskCount.collectAsStateWithLifecycle()
    val failedEnhancementOutboxCount by albumViewModel.failedEnhancementOutboxCount.collectAsStateWithLifecycle()
    val totalFailedCount = failedThumbnailCount + failedAnalysisTaskCount + failedEnhancementOutboxCount
    val libraryVolumes by albumViewModel.libraryVolumes.collectAsStateWithLifecycle()
    val activePortableSyncs by albumViewModel.activePortableSyncs.collectAsStateWithLifecycle()
    val externalVolumePrefs by viewModel.externalVolumePreferences.collectAsStateWithLifecycle()
    val remoteCacheUsage by viewModel.remoteCacheUsage.collectAsStateWithLifecycle()
    val remoteCachePrewarmState by viewModel.remoteCachePrewarmState.collectAsStateWithLifecycle()
    val backupState by albumViewModel.backupState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.refreshRemoteCacheUsage()
        albumViewModel.refreshCorePauseRequested()
    }

    val localLibrarySummary = buildString {
        if (state.scanRoots.isEmpty()) {
            append("尚未添加目录")
        } else {
            append("已选 ${state.scanRoots.size} 个目录")
        }
        when {
            coreScanActive -> append(" · 扫描中")
            coreScanState == CoreScanState.PAUSED || corePauseRequested -> append(" · 已暂停")
            totalFailedCount > 0 -> append(" · $totalFailedCount 项失败")
        }
        if (editionFeatures.showPeopleAlbums && externalVolumePrefs.pcOnlyAiMode) {
            append(" · 仅电脑 AI")
        }
    }

    val externalStorageSummary = when {
        activePortableSyncs.isNotEmpty() -> {
            val active = activePortableSyncs.first()
            "正在同步索引 · ${active.stageLabel}"
        }
        libraryVolumes.isEmpty() -> "尚未挂载 · USB / SMB 共享卷"
        else -> {
            val onlineCount = libraryVolumes.count { it.isOnline }
            "$onlineCount/${libraryVolumes.size} 在线 · USB / SMB 共享卷"
        }
    }

    val remoteCacheSummary = when {
        remoteCachePrewarmState.isPrewarming -> when {
            remoteCachePrewarmState.packTotal > 0 ->
                "正在预热缩略图包 ${remoteCachePrewarmState.packCompleted}/${remoteCachePrewarmState.packTotal}"
            else ->
                "正在预热远程缓存（已就绪 ${remoteCachePrewarmState.warmedCount} 项）"
        }
        else ->
            "已用 ${formatCacheBytes(remoteCacheUsage.totalUsedBytes)} / 上限 ${formatCacheBytes(remoteCacheUsage.budget.effectiveTotalBytes)}"
    }

    val backupSummary = when (val s = backupState) {
        is AlbumViewModel.BackupState.InProgress -> s.message
        is AlbumViewModel.BackupState.Success -> s.message
        is AlbumViewModel.BackupState.Error -> s.message
        AlbumViewModel.BackupState.Idle -> "便携归档导出与自动识别导入"
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = LocalAlbumSpacing.Standard,
            top = LocalAlbumSpacing.Standard,
            end = LocalAlbumSpacing.Standard,
            bottom = LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large,
        ),
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
    ) {
        // Group 1: 快捷入口（AI/性能/回收站）
        item(key = "section-more") {
            MoreFeaturesSection(
                editionFeatures = editionFeatures,
                trashedCount = trashedCount,
                onNavigateToTrash = onNavigateToTrash,
                onNavigateToPluginManager = onNavigateToPluginManager,
                onNavigateToFaceSwap = onNavigateToFaceSwap,
                onNavigateToAnalysisPerformance = onNavigateToAnalysisPerformance,
                onNavigateToEditionDestination = onNavigateToEditionDestination,
            )
        }

        // Group 2: 图库与存储（子页面聚合入口 + 实时状态副标题）
        item(key = "section-storage-hub") {
            SectionCard {
                Text(
                    text = "图库与存储",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(LocalAlbumSpacing.Small))
                MoreFeatureListItem(
                    title = "本地目录与扫描",
                    description = localLibrarySummary,
                    imageVector = Icons.Default.FolderOpen,
                    iconTint = MaterialTheme.colorScheme.primary,
                    onClick = onNavigateToLocalLibrary,
                )
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
                MoreFeatureListItem(
                    title = "外置存储与共享卷",
                    description = externalStorageSummary,
                    imageVector = Icons.Outlined.Storage,
                    iconTint = MaterialTheme.colorScheme.primary,
                    onClick = onNavigateToExternalStorage,
                )
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
                MoreFeatureListItem(
                    title = "远程缓存与离线预览",
                    description = remoteCacheSummary,
                    imageVector = Icons.Default.Cached,
                    iconTint = MaterialTheme.colorScheme.primary,
                    onClick = onNavigateToRemoteCache,
                )
                EditionUiContribution.storageCompanionEntry(
                    onNavigate = onNavigateToEditionDestination,
                )
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
                MoreFeatureListItem(
                    title = "数据迁移与备份",
                    description = backupSummary,
                    imageVector = Icons.Default.CloudUpload,
                    iconTint = MaterialTheme.colorScheme.primary,
                    onClick = onNavigateToBackupRestore,
                )
            }
        }

        // Group 3: 外观与显示（轻操作，保留在主页一键切换）
        item(key = "header-appearance") {
            SettingsGroupHeader("外观与显示")
        }
        item(key = "section-theme") {
            ThemeSection(
                persistedThemeMode = state.themeMode,
                viewModel = viewModel,
            )
        }
        item(key = "section-progress-ui") {
            ProgressUiToggleSection(
                showAnalysisProgressUi = state.showAnalysisProgressUi,
                viewModel = viewModel,
                showPeopleAlbums = editionFeatures.showPeopleAlbums,
            )
        }
    }
}

@Composable
private fun SettingsGroupHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 6.dp, top = LocalAlbumSpacing.Small, bottom = 2.dp),
    )
}
