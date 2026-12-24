package com.renyxin.localalbum.ui.screens.settings

/**
 * 设置页 Section 1：扫描根目录（自 LocalAlbumApp.kt SettingsTab 纯 cut-paste 提取，行为不变）。
 *
 * 内容：常用预设目录 FlowRow、图形化目录选择入口与已配置根目录列表。
 */
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.storage.RemoteCacheBudgetPolicy
import com.renyxin.localalbum.core.storage.RemoteCacheRatios
import com.renyxin.localalbum.core.storage.RemoteCacheWay
import java.util.Locale
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesSnapshot
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.components.DirectoryPickerDialog
import com.renyxin.localalbum.ui.components.formatSyncProgressDetail
import com.renyxin.localalbum.ui.presetDirectories
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScanRootsSection(
    scanRoots: List<String>,
    viewModel: SettingsViewModel,
    onOpenPicker: () -> Unit,
    externalPrefs: ExternalVolumePreferencesSnapshot = ExternalVolumePreferencesSnapshot(),
) {
    SectionCard(
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
    ) {
        Text(
            text = "扫描文件夹根目录",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "应用仅对在此配置的文件夹及子目录进行扫描与索引。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Presets
        Text(
            text = "常用存储预设（点击快速添加）:",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
        ) {
            presetDirectories.forEach { (label, path) ->
                val isAdded = scanRoots.contains(path)
                AssistChip(
                    onClick = {
                        if (isAdded) viewModel.removeScanRoot(path)
                        else viewModel.addScanRoot(path)
                    },
                    label = { Text(label) },
                    leadingIcon = {
                        Icon(
                            imageVector = if (isAdded) Icons.Default.FolderSpecial else Icons.Default.Add,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = if (isAdded) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surface,
                    ),
                )
            }
        }

        Spacer(Modifier.height(LocalAlbumSpacing.XSmall))

        // Button to open graphical directory picker
        Button(
            onClick = onOpenPicker,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(LocalAlbumRadius.Button),
        ) {
            Icon(
                imageVector = Icons.Default.FolderOpen,
                contentDescription = null,
            )
            Spacer(Modifier.width(LocalAlbumSpacing.Small))
            Text("图形化浏览并添加目录")
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        // Current configured roots list
        Text(
            text = "已添加的扫描根 (${scanRoots.size}):",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )

        if (scanRoots.isEmpty()) {
            Text(
                text = "尚未添加任何目录，请从预设点击添加或通过\"图形化浏览\"选择目录。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else {
            scanRoots.forEach { rootPath ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                        .padding(vertical = LocalAlbumSpacing.XSmall),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(LocalAlbumSpacing.Small))
                    Text(
                        text = rootPath,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(onClick = { viewModel.removeScanRoot(rootPath) }) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "删除目录",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        EditionUiContribution.ScanRootsPcOnlyAiToggle(
            externalPrefs = externalPrefs,
            settingsViewModel = viewModel,
        )
    }
}

@Composable
internal fun ExternalVolumesSection(
    volumes: List<LibraryVolumeEntity>,
    externalPrefs: ExternalVolumePreferencesSnapshot,
    settingsViewModel: SettingsViewModel,
    albumViewModel: AlbumViewModel,
) {
    var pendingRemovalVolume by remember { mutableStateOf<LibraryVolumeEntity?>(null) }
    var showProbeDialog by remember { mutableStateOf(false) }
    var showColdArchiveDialog by remember { mutableStateOf(false) }
    val activeLeases by albumViewModel.activePortableLeases.collectAsStateWithLifecycle()
    val activeSyncs by albumViewModel.activePortableSyncs.collectAsStateWithLifecycle()
    val probeState by albumViewModel.probeUiState.collectAsStateWithLifecycle()
    val backupState by albumViewModel.backupState.collectAsStateWithLifecycle()
    val fallbackRunning by albumViewModel.mobileFallbackRunning.collectAsStateWithLifecycle()
    val fallbackMessage by albumViewModel.mobileFallbackStatusMessage.collectAsStateWithLifecycle()

    if (showColdArchiveDialog) {
        ColdArchiveMigrationDialog(
            onlineVolumes = volumes.filter { it.isOnline },
            initialLocalPaths = emptyList(),
            onDismiss = { showColdArchiveDialog = false },
            onConfirm = { paths, targetLibraryId, targetSubdir, cleanupPolicy ->
                showColdArchiveDialog = false
                albumViewModel.coldArchiveLocalPathsToVolume(
                    localPaths = paths,
                    targetLibraryId = targetLibraryId,
                    targetSubdir = targetSubdir,
                    cleanupPolicy = cleanupPolicy,
                )
            },
        )
    }

    if (showProbeDialog) {
        PortableLibraryProbeDialog(
            probeState = probeState,
            onProbe = albumViewModel::probePortableCandidate,
            onClaim = { candidate, backend, metadata, initMissing, alias ->
                albumViewModel.claimOrMergePortableCandidate(
                    candidate = candidate,
                    backend = backend,
                    metadata = metadata,
                    initializeIfMissing = initMissing,
                    aliasOverride = alias,
                )
            },
            onDismiss = {
                albumViewModel.clearProbeState()
                showProbeDialog = false
            },
        )
    }

    pendingRemovalVolume?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingRemovalVolume = null },
            title = { Text("彻底移除该库") },
            text = {
                Text(
                    "确认从本机移除外置库“${target.alias}”？" +
                        "此操作将清除本机关联索引、缓存缩略图及已保存的访问凭据，不会删除外置盘或 NAS 上的原文件。",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        albumViewModel.removeVolumeCompletely(target.libraryId)
                        pendingRemovalVolume = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("彻底移除该库")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemovalVolume = null }) {
                    Text("取消")
                }
            },
        )
    }

    SectionCard(
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
    ) {
        val onlineCount = volumes.count { it.isOnline }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "外置存储与共享卷",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            if (volumes.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (onlineCount > 0) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                ) {
                    Text(
                        text = "$onlineCount/${volumes.size} 在线",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (onlineCount > 0) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                }
            }
        }
        Text(
            text = "支持 USB 移动硬盘与路由器 SMB 共享卷。断连时自动隐藏离线媒体并保留索引，重连即秒级恢复。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = { showProbeDialog = true },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("open_portable_probe_wizard"),
            shape = RoundedCornerShape(LocalAlbumRadius.Button),
        ) {
            Icon(Icons.Default.Add, contentDescription = null)
            Spacer(Modifier.width(LocalAlbumSpacing.Small))
            Text("探测并挂载外置库 / NAS")
        }

        if (volumes.isNotEmpty()) {
            OutlinedButton(
                onClick = { showColdArchiveDialog = true },
                enabled = backupState !is AlbumViewModel.BackupState.InProgress && onlineCount > 0,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.DriveFileMove,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(LocalAlbumSpacing.Small))
                Text("迁移本机照片到外置卷（冷归档）", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                text = "也可在「照片」页长按多选本地照片后点底栏「归档」直接搬运腾出空间。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        fallbackMessage?.let { msg ->
            Surface(
                shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        Text(
            text = "已登记外置卷 (${volumes.size})",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (volumes.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "尚未登记外置盘或 NAS 共享卷，点击上方按钮自动探测 .localalbum/ 索引。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                )
            }
        } else {
            volumes.forEach { volume ->
                val lease = activeLeases.firstOrNull { it.libraryId == volume.libraryId }
                val syncProgress = activeSyncs.firstOrNull { it.libraryId == volume.libraryId }
                val writable = albumViewModel.isVolumeChannelWritable(volume.libraryId)
                val channels = buildList {
                    if (!volume.localRootPath.isNullOrBlank()) add("本地")
                    if (!volume.safTreeUri.isNullOrBlank()) add("USB")
                    if (!volume.smbHost.isNullOrBlank()) add("SMB")
                }.ifEmpty { listOf(volume.transportKind) }.joinToString(" + ")

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(LocalAlbumRadius.Card),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(LocalAlbumSpacing.Medium),
                        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                                    .background(
                                        if (volume.isOnline) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHighest
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Storage,
                                    contentDescription = null,
                                    tint = if (volume.isOnline) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Spacer(Modifier.width(LocalAlbumSpacing.Medium))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = volume.alias,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (volume.isOnline) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outline
                                                },
                                            ),
                                    )
                                    Text(
                                        text = when {
                                            syncProgress != null && !syncProgress.mediaReady -> "$channels · 正在同步索引"
                                            syncProgress != null && syncProgress.mediaReady -> "$channels · 在线 · 补齐 AI 索引中"
                                            else -> "$channels · ${if (volume.isOnline) "在线" else "离线"}" +
                                                if (volume.lastSnapshotVersion.isNullOrBlank()) " · 待电脑识别" else ""
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (volume.isOnline || syncProgress != null) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (syncProgress != null) {
                                    val detail = formatSyncProgressDetail(syncProgress)
                                    Text(
                                        text = if (detail.isNotEmpty()) {
                                            "${syncProgress.stageLabel} ($detail)"
                                        } else {
                                            syncProgress.stageLabel
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (lease != null) {
                                    Text(
                                        text = "${lease.ownerName} 索引中 (${lease.processedCount}/${lease.totalCount}) · 当前仍可浏览",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                            }
                            IconButton(
                                enabled = syncProgress == null,
                                onClick = { albumViewModel.triggerVolumeSyncNow(volume.libraryId) },
                            ) {
                                if (syncProgress != null) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = "立即同步",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            IconButton(
                                onClick = { pendingRemovalVolume = volume },
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = "彻底移除该库",
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }

                        if (syncProgress != null) {
                            if (syncProgress.totalBytes > 0L || syncProgress.totalShards > 0) {
                                LinearProgressIndicator(
                                    progress = { syncProgress.fraction },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }

                        EditionUiContribution.PortableMobileFallbackAction(
                            volume = volume,
                            activeLease = lease,
                            isRunning = fallbackRunning,
                            isWritable = writable,
                            onRunFallback = albumViewModel::runPortableMobileFallback,
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "此卷断连时清空本地缓存并隐藏条目",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = volume.clearThumbsOnDisconnect,
                                onCheckedChange = { enabled ->
                                    albumViewModel.setVolumeClearThumbsOnDisconnect(
                                        libraryId = volume.libraryId,
                                        enabled = enabled,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        Text(
            text = "默认挂载与缓存策略",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "连接 Wi-Fi 时自动挂载 SMB",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Switch(
                checked = externalPrefs.autoMountSmbOnWifi,
                onCheckedChange = settingsViewModel::setAutoMountSmbOnWifi,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "插入 USB 时自动挂载",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Switch(
                checked = externalPrefs.autoMountUsbOnAttach,
                onCheckedChange = settingsViewModel::setAutoMountUsbOnAttach,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "新卷默认断连清空缩略图缓存",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "断开后自动清理本机缓存的预览缩略图",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = externalPrefs.clearThumbsOnDisconnectDefault,
                onCheckedChange = settingsViewModel::setClearThumbsOnDisconnectDefault,
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        RemoteCacheSettingsCard(
            externalPrefs = externalPrefs,
            settingsViewModel = settingsViewModel,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteCacheSettingsCard(
    externalPrefs: ExternalVolumePreferencesSnapshot,
    settingsViewModel: SettingsViewModel,
) {
    val usage by settingsViewModel.remoteCacheUsage.collectAsStateWithLifecycle()
    val prewarmState by settingsViewModel.remoteCachePrewarmState.collectAsStateWithLifecycle()
    val budget = usage.budget
    val gib = 1024.0 * 1024.0 * 1024.0

    var totalCapInput by remember(externalPrefs.remoteCacheMaxBytes) {
        mutableStateOf(formatGibInput(externalPrefs.remoteCacheMaxBytes))
    }
    var thumbCapInput by remember(externalPrefs.remoteCacheThumbCapBytes) {
        mutableStateOf(formatGibInput(externalPrefs.remoteCacheThumbCapBytes))
    }
    var inputError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        settingsViewModel.refreshRemoteCacheUsage()
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(LocalAlbumSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
        ) {
            Text(
                text = "远程缓存与离线预览",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "已用 ${formatCacheBytes(usage.totalUsedBytes)} / 有效上限 ${formatCacheBytes(budget.effectiveTotalBytes)}" +
                    "（设定 ${formatCacheBytes(budget.userMaxBytes)}）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 三路堆叠占用进度条（缩略图 / 原图 / 视频块）
            val barTotal = budget.effectiveTotalBytes.coerceAtLeast(usage.totalUsedBytes).coerceAtLeast(1L).toFloat()
            val thumbFrac = (usage.way1ThumbBytes.toFloat() / barTotal).coerceIn(0f, 1f)
            val origFrac = (usage.way2OriginalBytes.toFloat() / barTotal).coerceIn(0f, 1f)
            val videoFrac = (usage.way3VideoBytes.toFloat() / barTotal).coerceIn(0f, 1f)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            ) {
                if (thumbFrac > 0f) {
                    Box(
                        modifier = Modifier
                            .weight(thumbFrac)
                            .height(10.dp)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
                if (origFrac > 0f) {
                    Box(
                        modifier = Modifier
                            .weight(origFrac)
                            .height(10.dp)
                            .background(MaterialTheme.colorScheme.secondary),
                    )
                }
                if (videoFrac > 0f) {
                    Box(
                        modifier = Modifier
                            .weight(videoFrac)
                            .height(10.dp)
                            .background(MaterialTheme.colorScheme.tertiary),
                    )
                }
                val emptyFrac = (1f - thumbFrac - origFrac - videoFrac).coerceAtLeast(0f)
                if (emptyFrac > 0f) {
                    Box(modifier = Modifier.weight(emptyFrac).height(10.dp))
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("缩略图 ${formatCacheBytes(usage.way1ThumbBytes)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                Text("原图 ${formatCacheBytes(usage.way2OriginalBytes)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                Text("视频块 ${formatCacheBytes(usage.way3VideoBytes)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
            }

            if (budget.isDiskClamped) {
                Text(
                    text = "受设备可用空间安全水位保护（需保留至少 ${formatCacheBytes(budget.reserveFreeBytes)} 空余空间），实际有效上限已自动下调。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // 直接输入总上限 (GB) 与缩略图上限 (GB) —— 两栏等宽，避免标签截断
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = totalCapInput,
                    onValueChange = {
                        totalCapInput = it
                        inputError = null
                    },
                    label = { Text("总缓存上限 (GB)", maxLines = 1) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = thumbCapInput,
                    onValueChange = {
                        thumbCapInput = it
                        inputError = null
                    },
                    label = { Text("缩略图上限 (GB)", maxLines = 1) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
            }
            if (inputError != null) {
                Text(
                    text = inputError!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            ) {
                Text(
                    text = if (usage.availableStorageBytes > 0L) {
                        "设备可用空间 ${formatCacheBytes(usage.availableStorageBytes)} · 安全预留 ${formatCacheBytes(budget.reserveFreeBytes)}"
                    } else {
                        "调小后若超出新上限，将自动清空原图与视频缓存"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    onClick = {
                        val totalGb = totalCapInput.trim().toDoubleOrNull()
                        val thumbGb = thumbCapInput.trim().toDoubleOrNull()
                        when {
                            totalGb == null || totalGb < 1.0 -> inputError = "总上限需 >= 1 GB"
                            thumbGb == null || thumbGb < 0.25 -> inputError = "缩略图上限需 >= 0.25 GB"
                            else -> {
                                inputError = null
                                settingsViewModel.setRemoteCacheMaxBytes(
                                    (totalGb * gib).toLong().coerceAtLeast(RemoteCacheBudgetPolicy.MIN_MAX_BYTES),
                                )
                                settingsViewModel.setRemoteCacheThumbCapBytes(
                                    (thumbGb * gib).toLong().coerceAtLeast(RemoteCacheBudgetPolicy.MIN_THUMB_CAP_BYTES),
                                )
                            }
                        }
                    },
                ) {
                    Text("应用上限", maxLines = 1)
                }
            }

            // 三路联动分配比例滑块（总和恒为 100%，松手时提交以避免拖动期间频繁写盘与重触发预热）
            var draftRatios by remember(externalPrefs.remoteCacheRatios) {
                mutableStateOf(externalPrefs.remoteCacheRatios)
            }
            val previewBudget = remember(
                draftRatios,
                externalPrefs.remoteCacheMaxBytes,
                externalPrefs.remoteCacheThumbCapBytes,
                usage.totalUsedBytes,
                usage.totalStorageBytes,
                usage.availableStorageBytes,
            ) {
                RemoteCacheBudgetPolicy.compute(
                    userMaxBytes = externalPrefs.remoteCacheMaxBytes,
                    userThumbCapBytes = externalPrefs.remoteCacheThumbCapBytes,
                    ratios = draftRatios,
                    currentCacheUsedBytes = usage.totalUsedBytes,
                    totalStorageBytes = usage.totalStorageBytes,
                    availableStorageBytes = usage.availableStorageBytes,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "三路分配比例（总和 100%）",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "默认 15% / 40% / 45%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    onClick = {
                        draftRatios = RemoteCacheRatios.DEFAULT
                        settingsViewModel.setRemoteCacheRatios(RemoteCacheRatios.DEFAULT)
                    },
                ) {
                    Text("恢复默认", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }

            RatioSliderRow(
                label = "缩略图",
                percent = draftRatios.thumbPercent,
                ceilingBytes = previewBudget.way1ThumbBytes,
                valueRange = RemoteCacheRatios.THUMB_MIN.toFloat()..RemoteCacheRatios.THUMB_MAX.toFloat(),
                onValueChange = { next ->
                    draftRatios = draftRatios.adjust(RemoteCacheWay.THUMBS, next)
                },
                onValueChangeFinished = {
                    if (draftRatios != externalPrefs.remoteCacheRatios) {
                        settingsViewModel.setRemoteCacheRatios(draftRatios)
                    }
                },
            )
            RatioSliderRow(
                label = "原图",
                percent = draftRatios.originalPercent,
                ceilingBytes = previewBudget.way2OriginalBytes,
                valueRange = RemoteCacheRatios.ORIGINAL_MIN.toFloat()..RemoteCacheRatios.ORIGINAL_MAX.toFloat(),
                onValueChange = { next ->
                    draftRatios = draftRatios.adjust(RemoteCacheWay.ORIGINALS, next)
                },
                onValueChangeFinished = {
                    if (draftRatios != externalPrefs.remoteCacheRatios) {
                        settingsViewModel.setRemoteCacheRatios(draftRatios)
                    }
                },
            )
            RatioSliderRow(
                label = "视频块",
                percent = draftRatios.videoPercent,
                ceilingBytes = previewBudget.way3VideoBytes,
                valueRange = RemoteCacheRatios.VIDEO_MIN.toFloat()..RemoteCacheRatios.VIDEO_MAX.toFloat(),
                onValueChange = { next ->
                    draftRatios = draftRatios.adjust(RemoteCacheWay.VIDEO, next)
                },
                onValueChangeFinished = {
                    if (draftRatios != externalPrefs.remoteCacheRatios) {
                        settingsViewModel.setRemoteCacheRatios(draftRatios)
                    }
                },
            )

            if (previewBudget.isThumbCapReached) {
                Text(
                    text = "缩略图已达上限（${formatCacheBytes(previewBudget.userThumbCapBytes)}），多余配额已自动分配给原图与视频块。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "离线时允许浏览已缓存远程媒体",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "断连后保留已索引列表，点击未缓存项时给出提示",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = externalPrefs.allowOfflineCachedBrowse,
                    onCheckedChange = settingsViewModel::setAllowOfflineCachedBrowse,
                )
            }

            Text(
                text = "调小缓存上限时若当前已用超出新容量，将自动清空原图与视频缓存以释放空间；否则直接缩小上限。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (prewarmState.isPrewarming) {
                val progressText = when {
                    prewarmState.packTotal > 0 -> {
                        val rateText = formatPrewarmByteRate(prewarmState.bytesPerSec)
                        val suffix = if (rateText.isNotEmpty()) " · $rateText" else ""
                        "正在高速同步缩略图包：${prewarmState.packCompleted}/${prewarmState.packTotal} 包（已就绪 ${prewarmState.warmedCount} 项$suffix）"
                    }
                    prewarmState.scannedCount > 0 ->
                        "正在后台预热远程缓存：${prewarmState.phaseLabel}（已扫描 ${prewarmState.scannedCount} / 新增 ${prewarmState.warmedCount} 项）"
                    else ->
                        "正在后台预热远程缓存：${prewarmState.phaseLabel}（已预热 ${prewarmState.warmedCount} 项）"
                }
                Text(
                    text = progressText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

private fun formatPrewarmByteRate(bytesPerSec: Long): String = when {
    bytesPerSec >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
    bytesPerSec >= 1024L -> "${bytesPerSec / 1024L} KB/s"
    else -> ""
}

@Composable
private fun RatioSliderRow(
    label: String,
    percent: Int,
    ceilingBytes: Long,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Int) -> Unit,
    onValueChangeFinished: () -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = "$label · $percent%", style = MaterialTheme.typography.bodySmall)
            Text(
                text = "配额 ${formatCacheBytes(ceilingBytes)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = percent.toFloat().coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = { onValueChange(it.toInt()) },
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
        )
    }
}

private fun formatGibInput(bytes: Long): String {
    val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
    return if (gb == gb.toLong().toDouble()) gb.toLong().toString()
    else String.format(Locale.US, "%.2f", gb).trimEnd('0').trimEnd('.')
}

private fun formatCacheBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    val mib = safe.toDouble() / (1024.0 * 1024.0)
    val gib = mib / 1024.0
    return when {
        gib >= 1.0 -> String.format(Locale.US, "%.1f GB", gib)
        mib >= 1.0 -> String.format(Locale.US, "%.0f MB", mib)
        else -> "${safe / 1024L} KB"
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PortableLibraryProbeDialog(
    probeState: AlbumViewModel.ProbeUiState,
    onProbe: (PortableLibraryProbe.ProbeCandidate) -> Unit,
    onClaim: (
        PortableLibraryProbe.ProbeCandidate,
        com.renyxin.localalbum.core.storage.StorageBackend,
        PortableLibraryProbe.LibraryMetadata?,
        Boolean,
        String?,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf("SMB") }
    var localPath by remember { mutableStateOf("") }
    var safTreeUri by remember { mutableStateOf("") }
    var smbHost by remember { mutableStateOf("") }
    var smbPort by remember { mutableStateOf("445") }
    var smbShare by remember { mutableStateOf("") }
    var smbSubdir by remember { mutableStateOf("") }
    var smbUser by remember { mutableStateOf("") }
    var smbPassword by remember { mutableStateOf("") }
    var aliasOverride by remember { mutableStateOf("") }
    var showLocalDirPicker by remember { mutableStateOf(false) }

    val safTreePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            safTreeUri = uri.toString()
        }
    }

    if (showLocalDirPicker) {
        DirectoryPickerDialog(
            onDismissRequest = { showLocalDirPicker = false },
            onDirectorySelected = { selected ->
                localPath = selected
                showLocalDirPicker = false
            },
        )
    }

    fun dispatchProbe() {
        val cand = when (mode) {
            "LOCAL" -> PortableLibraryProbe.ProbeCandidate.Local(
                rootPath = localPath.trim(),
                alias = aliasOverride.ifBlank { null },
            )
            "SAF" -> PortableLibraryProbe.ProbeCandidate.Saf(
                treeUri = safTreeUri.trim(),
                displayName = aliasOverride.ifBlank { null },
            )
            else -> PortableLibraryProbe.ProbeCandidate.Smb(
                host = smbHost.trim(),
                port = smbPort.toIntOrNull() ?: 445,
                share = smbShare.trim(),
                subdir = smbSubdir.trim(),
                username = smbUser.trim().ifBlank { null },
                password = smbPassword.ifBlank { null },
                alias = aliasOverride.ifBlank { null },
            )
        }
        onProbe(cand)
    }

    val modeOptions = remember {
        listOf("SMB" to "SMB", "SAF" to "USB", "LOCAL" to "本地")
    }
    val existingResult = (probeState as? AlbumViewModel.ProbeUiState.Result)
        ?.takeIf { it.probeResult is PortableLibraryProbe.ProbeResult.ExistingLibrary && it.backend != null }
    val existingLibrary = existingResult?.probeResult as? PortableLibraryProbe.ProbeResult.ExistingLibrary
    val isClaimed = probeState is AlbumViewModel.ProbeUiState.Claimed
    val isClaiming = probeState is AlbumViewModel.ProbeUiState.Claiming
    val isProbing = probeState is AlbumViewModel.ProbeUiState.Probing

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("智能路径探测") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            ) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    modeOptions.forEachIndexed { index, (key, label) ->
                        SegmentedButton(
                            selected = mode == key,
                            onClick = { mode = key },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = modeOptions.size),
                            label = {
                                Text(
                                    text = label,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            },
                        )
                    }
                }
                when (mode) {
                    "LOCAL" -> {
                        OutlinedTextField(
                            value = localPath,
                            onValueChange = { localPath = it },
                            label = { Text("本地目录路径") },
                            placeholder = { Text("/storage/emulated/0/...") },
                            singleLine = true,
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            trailingIcon = {
                                IconButton(onClick = { showLocalDirPicker = true }) {
                                    Icon(
                                        imageVector = Icons.Default.FolderOpen,
                                        contentDescription = "浏览本地目录",
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "提示：Android 11+ 读取外置或公共目录的 .localalbum/ 建议优先使用「USB」选择器。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    "SAF" -> {
                        OutlinedButton(
                            onClick = { safTreePicker.launch(null) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                        ) {
                            Icon(
                                imageVector = Icons.Default.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(LocalAlbumSpacing.Small))
                            Text(
                                text = if (safTreeUri.isBlank()) {
                                    "选择 USB / 外置文件夹"
                                } else {
                                    "已选：${formatSafTreeDisplayLabel(safTreeUri)}"
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (safTreeUri.isNotBlank()) {
                            Text(
                                text = "已获取系统目录访问授权，点击下方「开始探测」检测便携库索引。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    else -> {
                        OutlinedTextField(
                            value = smbHost,
                            onValueChange = { smbHost = it },
                            label = { Text("SMB 主机 / IP") },
                            placeholder = { Text("192.168.8.1") },
                            singleLine = true,
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small)) {
                            OutlinedTextField(
                                value = smbPort,
                                onValueChange = { smbPort = it },
                                label = { Text("端口") },
                                singleLine = true,
                                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                                modifier = Modifier.weight(0.34f),
                            )
                            OutlinedTextField(
                                value = smbShare,
                                onValueChange = { smbShare = it },
                                label = { Text("共享名") },
                                singleLine = true,
                                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                                modifier = Modifier.weight(0.66f),
                            )
                        }
                        OutlinedTextField(
                            value = smbSubdir,
                            onValueChange = { smbSubdir = it },
                            label = { Text("子目录（可选）") },
                            singleLine = true,
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small)) {
                            OutlinedTextField(
                                value = smbUser,
                                onValueChange = { smbUser = it },
                                label = { Text("用户名") },
                                singleLine = true,
                                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = smbPassword,
                                onValueChange = { smbPassword = it },
                                label = { Text("密码") },
                                singleLine = true,
                                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = aliasOverride,
                    onValueChange = { aliasOverride = it },
                    label = { Text("显示别名（可选）") },
                    singleLine = true,
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                    modifier = Modifier.fillMaxWidth(),
                )

                when (probeState) {
                    AlbumViewModel.ProbeUiState.Idle -> Unit
                    AlbumViewModel.ProbeUiState.Probing -> {
                        Surface(
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(LocalAlbumSpacing.Small))
                                Text("正在探测目录结构（2秒超时保护）…", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    is AlbumViewModel.ProbeUiState.Claiming -> {
                        Surface(
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(LocalAlbumSpacing.Small))
                                Text("正在挂载「${probeState.alias}」…", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    is AlbumViewModel.ProbeUiState.Error -> {
                        ProbeStatusCard(
                            isError = true,
                            message = probeState.message,
                        )
                    }
                    is AlbumViewModel.ProbeUiState.Claimed -> {
                        Surface(
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "已挂载「${probeState.volume.alias}」，正在后台同步索引，片刻后即可在照片与相册中浏览。",
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                    is AlbumViewModel.ProbeUiState.Result -> {
                        when (val res = probeState.probeResult) {
                            is PortableLibraryProbe.ProbeResult.NestedRootRejected -> {
                                ProbeStatusCard(isError = true, message = res.reason)
                            }
                            is PortableLibraryProbe.ProbeResult.Timeout -> {
                                ProbeStatusCard(
                                    isError = true,
                                    message = "探测超时 (${res.timeoutMs}ms)，请检查网络、共享服务或 USB 连接。",
                                )
                            }
                            is PortableLibraryProbe.ProbeResult.Unreachable -> {
                                val needsPermission = res.message.contains("无权限")
                                ProbeStatusCard(
                                    isError = true,
                                    message = "目录不可达：${res.message}",
                                ) {
                                    if (needsPermission) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                                        ) {
                                            TextButton(onClick = { mode = "SAF" }) {
                                                Text("改用 USB (SAF)")
                                            }
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                                TextButton(
                                                    onClick = {
                                                        val intent = Intent(
                                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                            Uri.parse("package:${context.packageName}"),
                                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                        runCatching { context.startActivity(intent) }
                                                    },
                                                ) {
                                                    Text("去授所有文件权限")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            is PortableLibraryProbe.ProbeResult.UnindexedDirectory -> {
                                Surface(
                                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                                        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                    ) {
                                        Text(
                                            "未检测到 .localalbum/library.json（${res.statusLabel}）。" +
                                                if (res.writable) "可初始化新便携库，或先登记路径等待电脑扫描。" else "当前目录只读。",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                        ) {
                                            if (res.writable && probeState.backend != null) {
                                                Button(
                                                    onClick = {
                                                        onClaim(
                                                            probeState.candidate,
                                                            probeState.backend,
                                                            null,
                                                            true,
                                                            aliasOverride.ifBlank { null },
                                                        )
                                                    },
                                                ) { Text("初始化便携库", maxLines = 1, softWrap = false) }
                                            }
                                            if (probeState.backend != null) {
                                                OutlinedButton(
                                                    onClick = {
                                                        onClaim(
                                                            probeState.candidate,
                                                            probeState.backend,
                                                            null,
                                                            false,
                                                            aliasOverride.ifBlank { null },
                                                        )
                                                    },
                                                ) { Text("仅登记路径", maxLines = 1, softWrap = false) }
                                            }
                                        }
                                    }
                                }
                            }
                            is PortableLibraryProbe.ProbeResult.ExistingLibrary -> {
                                val mergeHint = if (res.existingVolume != null) " · 将自动合并为双通道" else ""
                                Surface(
                                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            "已发现便携库「${res.metadata.alias}」$mergeHint",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                        res.manifestSummary?.let { ms ->
                                            Text(
                                                "共 ${ms.mediaCount} 项媒体 · 快照 ${ms.snapshotVersion}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                                            )
                                        }
                                        Text(
                                            "库 ID：${res.metadata.libraryId}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                                        )
                                        if (res.hasActiveLease && res.lease != null) {
                                            Text(
                                                "${res.lease.ownerName} 正在索引 (${res.lease.processedCount}/${res.lease.totalCount}) · 当前仍可流畅浏览",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.tertiary,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                isClaimed -> {
                    Button(onClick = onDismiss) { Text("完成") }
                }
                existingResult != null && existingLibrary != null -> {
                    Button(
                        enabled = !isClaiming,
                        onClick = {
                            onClaim(
                                existingResult.candidate,
                                existingResult.backend!!,
                                existingLibrary.metadata,
                                false,
                                aliasOverride.ifBlank { null },
                            )
                        },
                    ) {
                        Text(if (existingLibrary.existingVolume != null) "合并并挂载通道" else "一键挂载便携库")
                    }
                }
                else -> {
                    Button(
                        enabled = !isProbing && !isClaiming,
                        onClick = ::dispatchProbe,
                    ) {
                        Text(
                            when {
                                isClaiming -> "挂载中…"
                                isProbing -> "探测中…"
                                else -> "开始探测"
                            },
                        )
                    }
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (existingResult != null) {
                    TextButton(enabled = !isProbing && !isClaiming, onClick = ::dispatchProbe) {
                        Text("重新探测")
                    }
                }
                if (!isClaimed) {
                    TextButton(onClick = onDismiss) {
                        Text("关闭")
                    }
                }
            }
        },
    )
}

@Composable
private fun ProbeStatusCard(
    isError: Boolean,
    message: String,
    actions: (@Composable () -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(LocalAlbumRadius.Button),
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(LocalAlbumSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            ) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = message,
                    color = if (isError) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            actions?.invoke()
        }
    }
}

private fun formatSafTreeDisplayLabel(rawUri: String): String {
    val parsed = runCatching { Uri.parse(rawUri.trim()) }.getOrNull() ?: return rawUri
    val encodedPath = parsed.encodedPath.orEmpty()
    val marker = "/tree/"
    val idx = encodedPath.indexOf(marker)
    val docId = if (idx >= 0) Uri.decode(encodedPath.substring(idx + marker.length)) else rawUri
    val colonIdx = docId.indexOf(':')
    if (colonIdx < 0) return docId.ifBlank { rawUri }
    val volume = docId.substring(0, colonIdx)
    val rel = docId.substring(colonIdx + 1).trimStart('/')
    val volumeLabel = if (volume.equals("primary", ignoreCase = true)) "内部存储" else "外置卷($volume)"
    return if (rel.isEmpty()) volumeLabel else "$volumeLabel/$rel"
}
