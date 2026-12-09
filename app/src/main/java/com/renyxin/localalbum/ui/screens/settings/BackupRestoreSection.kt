package com.renyxin.localalbum.ui.screens.settings

/**
 * 设置页：备份与恢复（统一 2 个主入口：导出备份 + 自动识别格式的导入/恢复）。
 *
 * - 导出弹窗内切换：跨设备便携归档（推荐，可选范围与原图，无损合并）或整库快照（旧版覆盖恢复）。
 * - 导入时自动探测 ZIP 内 `.localalbum/` 便携索引或整库/历史 JSON 备份并路由到对应流程。
 * - 冷归档迁移弹窗 [ColdArchiveMigrationDialog] 已归位至「外置存储与共享卷」卡片及「照片」多选底栏。
 */
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.renyxin.localalbum.core.model.CustomAlbumNode
import com.renyxin.localalbum.core.portable.ColdArchiveMigrator
import com.renyxin.localalbum.data.backup.PortableArchiveExporter
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.ui.BACKUP_TIMESTAMP_PATTERN
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.components.DirectoryPickerDialog
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.vm.AlbumViewModel

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun BackupRestoreSection(
    albumViewModel: AlbumViewModel,
    scanRoots: List<String> = emptyList(),
) {
    val backupState by albumViewModel.backupState.collectAsStateWithLifecycle()
    val pendingImport by albumViewModel.pendingImport.collectAsStateWithLifecycle()
    val libraryVolumes by albumViewModel.libraryVolumes.collectAsStateWithLifecycle()
    val customAlbumTree by albumViewModel.customAlbumTree.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var portableExportScope by remember {
        mutableStateOf<PortableArchiveExporter.ExportScope>(PortableArchiveExporter.ExportScope.All)
    }
    var portableIncludeOriginals by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }

    val exportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) albumViewModel.exportDatabaseToUri(context, uri)
    }
    val portableExportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            albumViewModel.exportPortableArchiveToUri(
                context = context,
                uri = uri,
                scope = portableExportScope,
                includeOriginals = portableIncludeOriginals,
            )
        }
    }
    val unifiedImportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            albumViewModel.importOrMergeBackupFromUri(context = context, uri = uri)
        }
    }

    if (showExportDialog) {
        val flattenedAlbums = remember(customAlbumTree) { flattenCustomAlbumNodes(customAlbumTree) }
        var exportFormat by remember { mutableStateOf("PORTABLE") }
        var scopeMode by remember { mutableStateOf("ALL") }
        var selectedDirs by remember { mutableStateOf(emptySet<String>()) }
        var manualDirInput by remember { mutableStateOf("") }
        var showDirPicker by remember { mutableStateOf(false) }
        var selectedAlbumIds by remember { mutableStateOf(emptySet<Long>()) }
        var selectedVolumeId by remember {
            mutableStateOf(libraryVolumes.firstOrNull()?.libraryId.orEmpty())
        }

        if (showDirPicker) {
            DirectoryPickerDialog(
                onDismissRequest = { showDirPicker = false },
                onDirectorySelected = { path ->
                    selectedDirs = selectedDirs + path
                    showDirPicker = false
                },
            )
        }

        val effectiveDirs = remember(selectedDirs, manualDirInput) {
            selectedDirs + manualDirInput.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
        val canConfirmExport = if (exportFormat == "FULL_DB") {
            true
        } else {
            when (scopeMode) {
                "DIR" -> effectiveDirs.isNotEmpty()
                "ALBUM" -> selectedAlbumIds.isNotEmpty()
                "VOL" -> selectedVolumeId.isNotBlank()
                else -> true
            }
        }

        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text("导出备份") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 440.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                ) {
                    val formatOptions = listOf(
                        "PORTABLE" to "便携归档（推荐）",
                        "FULL_DB" to "整库快照",
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        formatOptions.forEachIndexed { idx, (key, label) ->
                            SegmentedButton(
                                selected = exportFormat == key,
                                onClick = { exportFormat = key },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = idx,
                                    count = formatOptions.size,
                                ),
                                icon = {},
                                label = {
                                    Text(
                                        text = label,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                    if (exportFormat == "FULL_DB") {
                        Text(
                            text = "将整个本机数据库打包为 ZIP（不含原图，不可选范围）。导入时将清空并覆盖目标设备当前数据，适合换机或重装整库还原。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = "导出收藏、标签、自定义相册与 AI 索引，导入时按 UUID 无损合并，不覆盖已有整理数据。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "选择导出范围",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                        ) {
                            listOf("ALL" to "全部", "DIR" to "目录", "ALBUM" to "相册", "VOL" to "外置卷").forEach { (k, label) ->
                                FilterChip(
                                    selected = scopeMode == k,
                                    onClick = { scopeMode = k },
                                    label = { Text(label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        when (scopeMode) {
                        "DIR" -> {
                            val knownDirs = (scanRoots + selectedDirs).distinct()
                            if (knownDirs.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                                ) {
                                    knownDirs.forEach { dir ->
                                        val isPicked = dir in selectedDirs
                                        val shortName = dir.trimEnd('/').substringAfterLast('/').ifBlank { dir }
                                        FilterChip(
                                            selected = isPicked,
                                            onClick = {
                                                selectedDirs = if (isPicked) selectedDirs - dir else selectedDirs + dir
                                            },
                                            label = {
                                                Text(
                                                    text = shortName,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = manualDirInput,
                                onValueChange = { manualDirInput = it },
                                label = { Text("其他目录（可选，逗号分隔）") },
                                singleLine = true,
                                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                                trailingIcon = {
                                    IconButton(onClick = { showDirPicker = true }) {
                                        Icon(Icons.Default.FolderOpen, contentDescription = "浏览添加目录")
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        "ALBUM" -> {
                            if (flattenedAlbums.isEmpty()) {
                                Text(
                                    text = "当前还没有自定义分类相册。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                                ) {
                                    flattenedAlbums.forEach { (id, label) ->
                                        val isPicked = id in selectedAlbumIds
                                        FilterChip(
                                            selected = isPicked,
                                            onClick = {
                                                selectedAlbumIds = if (isPicked) selectedAlbumIds - id else selectedAlbumIds + id
                                            },
                                            label = {
                                                Text(
                                                    text = label,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        "VOL" -> {
                            if (libraryVolumes.isEmpty()) {
                                Text(
                                    text = "尚未登记外置卷，请先在「外置存储与共享卷」挂载。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                                ) {
                                    libraryVolumes.forEach { vol ->
                                        FilterChip(
                                            selected = selectedVolumeId == vol.libraryId,
                                            onClick = { selectedVolumeId = vol.libraryId },
                                            label = {
                                                Text(
                                                    text = if (vol.isOnline) "${vol.alias}（在线）" else vol.alias,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = portableIncludeOriginals,
                                onCheckedChange = { portableIncludeOriginals = it },
                            )
                            Text(
                                "同时打包媒体原文件（originals/）",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = canConfirmExport,
                    onClick = {
                        val timestamp = java.text.SimpleDateFormat(
                            BACKUP_TIMESTAMP_PATTERN,
                            java.util.Locale.getDefault(),
                        ).format(java.util.Date())
                        showExportDialog = false
                        if (exportFormat == "FULL_DB") {
                            exportLauncher.launch("localalbum_backup_$timestamp.zip")
                        } else {
                            portableExportScope = when (scopeMode) {
                                "DIR" -> PortableArchiveExporter.ExportScope.Directories(effectiveDirs)
                                "ALBUM" -> PortableArchiveExporter.ExportScope.CustomAlbums(selectedAlbumIds)
                                "VOL" -> PortableArchiveExporter.ExportScope.Volume(selectedVolumeId.trim())
                                else -> PortableArchiveExporter.ExportScope.All
                            }
                            portableExportLauncher.launch("localalbum_portable_$timestamp.zip")
                        }
                    },
                ) { Text("选择导出位置") }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) { Text("取消") }
            },
        )
    }

    val busy = backupState is AlbumViewModel.BackupState.InProgress

    SectionCard(
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
    ) {
        Text(
            text = "备份与恢复",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "导出时可选跨设备便携归档（推荐，无损合并）或整库快照；导入时自动识别便携包、整库 ZIP 及历史 JSON 备份。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
        ) {
            FilledTonalButton(
                onClick = { showExportDialog = true },
                enabled = !busy,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
            ) {
                Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("导出备份", maxLines = 1, softWrap = false)
            }
            OutlinedButton(
                onClick = {
                    unifiedImportLauncher.launch(
                        arrayOf("application/zip", "application/json", "application/octet-stream", "*/*"),
                    )
                },
                enabled = !busy,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
            ) {
                Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("导入 / 恢复", maxLines = 1, softWrap = false)
            }
        }

        // Status display
        when (val s = backupState) {
            is AlbumViewModel.BackupState.InProgress -> {
                Surface(
                    shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(LocalAlbumSpacing.Small))
                        Text(
                            text = s.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            is AlbumViewModel.BackupState.Success -> {
                Surface(
                    shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = s.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
            is AlbumViewModel.BackupState.Error -> {
                Surface(
                    shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = s.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
            else -> {}
        }
    }

    pendingImport?.let { (message, tempPath) ->
        AlertDialog(
            onDismissRequest = { albumViewModel.cancelImport() },
            title = { Text("确认导入") },
            text = { Text(message) },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (tempPath != null) albumViewModel.confirmImport(tempPath)
                    },
                ) { Text("确认导入") }
            },
            dismissButton = {
                TextButton(
                    onClick = { albumViewModel.cancelImport() },
                ) { Text("取消") }
            },
        )
    }
}

/**
 * 可复用的「手机 → 外置卷冷归档迁移」对话框：
 * - 从「照片」多选发起时传入 [initialLocalPaths]，免去手输路径；
 * - 从「设置」发起时允许手动输入或粘贴文件路径。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColdArchiveMigrationDialog(
    onlineVolumes: List<LibraryVolumeEntity>,
    initialLocalPaths: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (
        localPaths: List<String>,
        targetLibraryId: String,
        targetSubdir: String,
        cleanupPolicy: ColdArchiveMigrator.LocalCleanupPolicy,
    ) -> Unit,
) {
    var selectedLibId by remember(onlineVolumes) {
        mutableStateOf(onlineVolumes.firstOrNull()?.libraryId.orEmpty())
    }
    var targetSubdir by remember { mutableStateOf("PhoneArchive") }
    var localPathsInput by remember(initialLocalPaths) {
        mutableStateOf(initialLocalPaths.joinToString("\n"))
    }
    var cleanupPolicy by remember { mutableStateOf(ColdArchiveMigrator.LocalCleanupPolicy.MOVE_TO_TRASH) }
    val preselectedMode = initialLocalPaths.isNotEmpty()
    val resolvedPaths = remember(preselectedMode, initialLocalPaths, localPathsInput) {
        if (preselectedMode) {
            initialLocalPaths
        } else {
            localPathsInput.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手机→外置卷冷归档迁移") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            ) {
                if (onlineVolumes.isEmpty()) {
                    Text(
                        "暂无在线外置卷，请先连接并挂载可写的外置盘或 NAS。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        text = "目标外置卷",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                    ) {
                        onlineVolumes.forEach { vol ->
                            FilterChip(
                                selected = selectedLibId == vol.libraryId,
                                onClick = { selectedLibId = vol.libraryId },
                                label = {
                                    Text(
                                        text = vol.alias,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = targetSubdir,
                        onValueChange = { targetSubdir = it },
                        label = { Text("目标子目录") },
                        singleLine = true,
                        shape = RoundedCornerShape(LocalAlbumRadius.Button),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (preselectedMode) {
                        Surface(
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "已选择 ${initialLocalPaths.size} 项本机媒体，将校验复制并同步保留标签与识别索引。",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(LocalAlbumSpacing.Medium),
                            )
                        }
                    } else {
                        OutlinedTextField(
                            value = localPathsInput,
                            onValueChange = { localPathsInput = it },
                            label = { Text("本机文件路径（每行一个）") },
                            placeholder = { Text("建议在「照片」长按多选后直接迁移") },
                            minLines = 2,
                            maxLines = 4,
                            shape = RoundedCornerShape(LocalAlbumRadius.Button),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(
                        text = "校验复制完成后处理方式",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                    ) {
                        FilterChip(
                            selected = cleanupPolicy == ColdArchiveMigrator.LocalCleanupPolicy.MOVE_TO_TRASH,
                            onClick = { cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.MOVE_TO_TRASH },
                            label = { Text("移入回收站", maxLines = 1, softWrap = false) },
                        )
                        FilterChip(
                            selected = cleanupPolicy == ColdArchiveMigrator.LocalCleanupPolicy.DELETE,
                            onClick = { cleanupPolicy = ColdArchiveMigrator.LocalCleanupPolicy.DELETE },
                            label = { Text("删除本地副本", maxLines = 1, softWrap = false) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = onlineVolumes.isNotEmpty() && selectedLibId.isNotBlank() && resolvedPaths.isNotEmpty(),
                onClick = {
                    onConfirm(resolvedPaths, selectedLibId, targetSubdir.trim(), cleanupPolicy)
                },
            ) { Text("开始迁移") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private fun flattenCustomAlbumNodes(
    nodes: List<CustomAlbumNode>,
    prefix: String = "",
): List<Pair<Long, String>> {
    val result = mutableListOf<Pair<Long, String>>()
    for (node in nodes) {
        val label = if (prefix.isEmpty()) node.name else "$prefix / ${node.name}"
        result += node.albumId to label
        if (node.children.isNotEmpty()) {
            result += flattenCustomAlbumNodes(node.children, label)
        }
    }
    return result
}
