package com.renyxin.localalbum.ui.screens.settings

/**
 * 设置 Tab 主体（自 LocalAlbumApp.kt 纯 cut-paste 提取并 Section 化，行为不变）。
 *
 * 职责：收集状态、宿主目录选择对话框（DirectoryPickerDialog），
 * 并按顺序编排 7 个 Section Composable（更多功能/扫描根目录/忽略规则/
 * 显示开关/排序/扫描操作/备份恢复）。各 Section 实现见同目录其余文件。
 */
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.renyxin.localalbum.edition.EditionFeatures
import com.renyxin.localalbum.ui.components.DirectoryPickerDialog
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
    onNavigateToFailedTasks: () -> Unit = {},
    onNavigateToAnalysisMaintenance: () -> Unit = {},
    onNavigateToPluginManager: () -> Unit = {},
    onNavigateToFaceSwap: () -> Unit = {},
    onNavigateToAnalysisPerformance: () -> Unit = {},
    onNavigateToEditionDestination: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scanState by albumViewModel.scanState.collectAsStateWithLifecycle()
    val pipelineState by albumViewModel.libraryPipelineState.collectAsStateWithLifecycle()
    val indexAvailability by albumViewModel.indexAvailability.collectAsStateWithLifecycle()
    val coreScanState by albumViewModel.coreScanState.collectAsStateWithLifecycle()
    val enhancementState by albumViewModel.enhancementState.collectAsStateWithLifecycle()
    val coreScanActive = pipelineState.hasStartedOrRequestedScan ||
        isCoreScanActive(scanState, coreScanState)
    val trashedCount by albumViewModel.trashedCount.collectAsStateWithLifecycle()
    // 预热三类失败计数 StateFlow（WhileSubscribed），避免下方扫描操作卡首次滚入时首帧仍为 0 导致闪跳或漏检
    albumViewModel.failedThumbnailCount.collectAsStateWithLifecycle()
    albumViewModel.failedAnalysisTaskCount.collectAsStateWithLifecycle()
    albumViewModel.failedEnhancementOutboxCount.collectAsStateWithLifecycle()
    val libraryVolumes by albumViewModel.libraryVolumes.collectAsStateWithLifecycle()
    val externalVolumePrefs by viewModel.externalVolumePreferences.collectAsStateWithLifecycle()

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

        // Group 2: 存储与图库（优先外置存储/NAS，紧邻本地目录与扫描控制）
        item(key = "header-storage") {
            SettingsGroupHeader("存储与图库")
        }
        item(key = "section-external-volumes") {
            ExternalVolumesSection(
                volumes = libraryVolumes,
                externalPrefs = externalVolumePrefs,
                settingsViewModel = viewModel,
                albumViewModel = albumViewModel,
            )
        }
        if (editionFeatures.showPeopleAlbums) {
            item(key = "section-lan-companion") {
                com.renyxin.localalbum.edition.EditionUiContribution.ExternalVolumesCompanionSection(
                    externalPrefs = externalVolumePrefs,
                    settingsViewModel = viewModel,
                )
            }
        }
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

        // Group 3: 数据迁移与备份
        item(key = "header-backup") {
            SettingsGroupHeader("数据迁移与备份")
        }
        item(key = "section-backup") {
            BackupRestoreSection(
                albumViewModel = albumViewModel,
                scanRoots = state.scanRoots,
            )
        }

        // Group 4: 外观与扫描偏好
        item(key = "header-preferences") {
            SettingsGroupHeader("外观与扫描偏好")
        }
        item(key = "section-theme") {
            ThemeSection(
                persistedThemeMode = state.themeMode,
                viewModel = viewModel,
            )
        }
        item(key = "section-ignore-rules") {
            IgnoreRulesSection(
                ignoreDirNames = state.ignoreDirNames,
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
        item(key = "section-nomedia") {
            NomediaToggleSection(
                showNomediaDirectories = state.showNomediaDirectories,
                viewModel = viewModel,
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
