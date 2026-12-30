package com.renyxin.localalbum.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.renyxin.localalbum.ui.LocalAlbumSubScreenTopBar
import com.renyxin.localalbum.ui.components.DirectoryPickerDialog
import com.renyxin.localalbum.ui.isCoreScanActive
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel

@Composable
internal fun LocalLibrarySettingsScreen(
    viewModel: SettingsViewModel,
    albumViewModel: AlbumViewModel,
    onNavigateToFailedTasks: () -> Unit,
    onNavigateToAnalysisMaintenance: () -> Unit,
    onBack: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val externalVolumePrefs by viewModel.externalVolumePreferences.collectAsStateWithLifecycle()
    val scanState by albumViewModel.scanState.collectAsStateWithLifecycle()
    val pipelineState by albumViewModel.libraryPipelineState.collectAsStateWithLifecycle()
    val indexAvailability by albumViewModel.indexAvailability.collectAsStateWithLifecycle()
    val coreScanState by albumViewModel.coreScanState.collectAsStateWithLifecycle()
    val enhancementState by albumViewModel.enhancementState.collectAsStateWithLifecycle()
    val coreScanActive = pipelineState.hasStartedOrRequestedScan ||
        isCoreScanActive(scanState, coreScanState)

    // 预热三类失败计数 StateFlow（WhileSubscribed），避免扫描操作卡首次滚入时首帧仍为 0 导致闪跳或漏检
    albumViewModel.failedThumbnailCount.collectAsStateWithLifecycle()
    albumViewModel.failedAnalysisTaskCount.collectAsStateWithLifecycle()
    albumViewModel.failedEnhancementOutboxCount.collectAsStateWithLifecycle()

    var showPicker by remember { mutableStateOf(false) }

    if (showPicker) {
        DirectoryPickerDialog(
            onDismissRequest = { showPicker = false },
            onDirectorySelected = { selectedPath ->
                viewModel.addScanRoot(selectedPath)
                showPicker = false
            },
        )
    }

    Scaffold(
        topBar = {
            LocalAlbumSubScreenTopBar(
                title = "本地目录与扫描",
                onBack = onBack,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                start = LocalAlbumSpacing.Standard,
                top = LocalAlbumSpacing.Standard,
                end = LocalAlbumSpacing.Standard,
                bottom = LocalAlbumSpacing.Large,
            ),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            item(key = "section-scan-roots") {
                ScanRootsSection(
                    scanRoots = state.scanRoots,
                    viewModel = viewModel,
                    onOpenPicker = { showPicker = true },
                    externalPrefs = externalVolumePrefs,
                )
            }
            item(key = "section-scan-control") {
                ScanControlSection(
                    coreScanActive = coreScanActive,
                    hasScanRoots = state.scanRoots.isNotEmpty(),
                    scanState = scanState,
                    indexAvailability = indexAvailability,
                    coreScanState = coreScanState,
                    enhancementState = enhancementState,
                    albumViewModel = albumViewModel,
                    onNavigateToFailedTasks = onNavigateToFailedTasks,
                    onNavigateToAnalysisMaintenance = onNavigateToAnalysisMaintenance,
                )
            }
            item(key = "section-ignore-rules") {
                IgnoreRulesSection(
                    ignoreDirNames = state.ignoreDirNames,
                    viewModel = viewModel,
                )
            }
            item(key = "section-nomedia") {
                NomediaToggleSection(
                    showNomediaDirectories = state.showNomediaDirectories,
                    viewModel = viewModel,
                )
            }
        }
    }
}

@Composable
internal fun ExternalStorageSettingsScreen(
    viewModel: SettingsViewModel,
    albumViewModel: AlbumViewModel,
    onBack: () -> Unit,
) {
    val libraryVolumes by albumViewModel.libraryVolumes.collectAsStateWithLifecycle()
    val externalVolumePrefs by viewModel.externalVolumePreferences.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            LocalAlbumSubScreenTopBar(
                title = "外置存储与共享卷",
                onBack = onBack,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                start = LocalAlbumSpacing.Standard,
                top = LocalAlbumSpacing.Standard,
                end = LocalAlbumSpacing.Standard,
                bottom = LocalAlbumSpacing.Large,
            ),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            item(key = "section-external-volumes") {
                ExternalVolumesSection(
                    volumes = libraryVolumes,
                    externalPrefs = externalVolumePrefs,
                    settingsViewModel = viewModel,
                    albumViewModel = albumViewModel,
                )
            }
        }
    }
}

@Composable
internal fun RemoteCacheSettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
) {
    val externalVolumePrefs by viewModel.externalVolumePreferences.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            LocalAlbumSubScreenTopBar(
                title = "远程缓存与离线预览",
                onBack = onBack,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                start = LocalAlbumSpacing.Standard,
                top = LocalAlbumSpacing.Standard,
                end = LocalAlbumSpacing.Standard,
                bottom = LocalAlbumSpacing.Large,
            ),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            item(key = "section-remote-cache") {
                RemoteCacheSettingsSection(
                    externalPrefs = externalVolumePrefs,
                    settingsViewModel = viewModel,
                )
            }
        }
    }
}

@Composable
internal fun BackupRestoreSettingsScreen(
    viewModel: SettingsViewModel,
    albumViewModel: AlbumViewModel,
    onBack: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            LocalAlbumSubScreenTopBar(
                title = "数据迁移与备份",
                onBack = onBack,
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(
                start = LocalAlbumSpacing.Standard,
                top = LocalAlbumSpacing.Standard,
                end = LocalAlbumSpacing.Standard,
                bottom = LocalAlbumSpacing.Large,
            ),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            item(key = "section-backup") {
                BackupRestoreSection(
                    albumViewModel = albumViewModel,
                    scanRoots = state.scanRoots,
                )
            }
        }
    }
}
