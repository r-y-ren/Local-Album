package com.renyxin.localalbum.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionSpaceInfo
import com.renyxin.localalbum.ui.LocalAlbumSubScreenTopBar
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget
import com.renyxin.localalbum.ui.vm.PluginViewModel

// ──────────────────────────────────────────────────────────────────────────────
// PluginManagerScreen — AI 模型管理与本地导入中心（full 版专用）
// ──────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginManagerScreen(
    viewModel: PluginViewModel,
    onNavigateToFaceSwap: () -> Unit,
    onBack: () -> Unit,
    onNavigateToAnalysisMaintenance: () -> Unit = {},
) {
    val managedSlots by viewModel.managedSlots.collectAsState()
    val textCompanions by viewModel.textCompanions.collectAsState()
    val pendingRebuildStages by viewModel.pendingRebuildStages.collectAsState()
    val rebuildBannerPulse by viewModel.rebuildBannerPulse.collectAsState()
    val faceSwapState by viewModel.faceSwapExtensionState.collectAsState()
    val importState by viewModel.importState.collectAsState()
    val totalImportedBytes by viewModel.totalImportedBytes.collectAsState()
    val busyOperation by viewModel.busyOperation.collectAsState()
    val message by viewModel.message.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    var pendingDeleteTarget by remember {
        mutableStateOf<PluginViewModel.ManagedProviderUiState?>(null)
    }
    var pendingDeleteCompanion by remember {
        mutableStateOf<TextCompanionSpaceInfo?>(null)
    }

    // 每项展开覆盖态：未手动覆盖时，仅当存在已导入/可切换选项（>1 项）才自动展开；
    // 未导入外部包时保持紧凑单行列表，不展示多余空壳或内部兜底选项。
    var expandedOverrides by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var previousImportedCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var companionExpandedOverride by remember { mutableStateOf<Boolean?>(null) }
    var previousCompanionCount by remember { mutableStateOf(0) }

    var wasPendingEmpty by remember { mutableStateOf(pendingRebuildStages.isEmpty()) }
    var previousStages by remember { mutableStateOf(pendingRebuildStages) }
    var lastHandledPulse by remember { mutableStateOf(rebuildBannerPulse) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importModelPackage(uri)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.refreshTextCompanions()
    }

    LaunchedEffect(textCompanions.size) {
        if (textCompanions.size > previousCompanionCount) {
            companionExpandedOverride = true
        } else if (textCompanions.isEmpty() && previousCompanionCount > 0) {
            companionExpandedOverride = null
        }
        previousCompanionCount = textCompanions.size
    }

    LaunchedEffect(managedSlots) {
        val updatedOverrides = expandedOverrides.toMutableMap()
        managedSlots.forEach { slot ->
            val prevCount = previousImportedCounts[slot.slotId] ?: 0
            if (slot.importedCount > prevCount) {
                updatedOverrides[slot.slotId] = true
            } else if (!slot.hasSelectableOptions && prevCount > 0) {
                updatedOverrides.remove(slot.slotId)
            }
        }
        expandedOverrides = updatedOverrides
        previousImportedCounts = managedSlots.associate { it.slotId to it.importedCount }
    }

    LaunchedEffect(message) {
        val current = message ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(current, duration = SnackbarDuration.Short)
        viewModel.clearMessage()
    }

    LaunchedEffect(pendingRebuildStages, rebuildBannerPulse) {
        val hasStages = pendingRebuildStages.isNotEmpty()
        val newlyTriggered = hasStages && (
            wasPendingEmpty ||
                (pendingRebuildStages - previousStages).isNotEmpty() ||
                rebuildBannerPulse != lastHandledPulse
            )
        if (newlyTriggered) {
            listState.animateScrollToItem(0)
        }
        wasPendingEmpty = !hasStages
        previousStages = pendingRebuildStages
        lastHandledPulse = rebuildBannerPulse
    }

    pendingDeleteTarget?.let { target ->
        val sizeText = target.storageBytes?.let { PluginViewModel.formatStorageBytes(it) } ?: "未知大小"
        AlertDialog(
            onDismissRequest = { pendingDeleteTarget = null },
            title = { Text("删除已导入模型？") },
            text = {
                Text(
                    if (target.isActive) {
                        "确认删除「${target.displayName}」（$sizeText）？该模型当前正在使用，删除后将自动回退至默认内置模型，并清理模型文件与缓存。"
                    } else {
                        "确认删除「${target.displayName}」（$sizeText）？将清理模型文件与编译缓存并释放存储空间。"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busyOperation,
                    onClick = {
                        pendingDeleteTarget = null
                        viewModel.deleteImportedModel(target.slotId, target.providerId)
                    },
                ) {
                    Text("确认删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteTarget = null }) {
                    Text("取消")
                }
            },
        )
    }

    pendingDeleteCompanion?.let { target ->
        val sizeText = target.storageBytes.takeIf { it > 0L }
            ?.let { PluginViewModel.formatStorageBytes(it) } ?: "未知大小"
        AlertDialog(
            onDismissRequest = { pendingDeleteCompanion = null },
            title = { Text("删除文本伴侣？") },
            text = {
                Text("确认删除文本伴侣「${target.displayName}」（$sizeText）？删除后手机将无法把文字查询编码至空间「${target.spaceId}」，需重新由电脑伴侣下发或手动导入。")
            },
            confirmButton = {
                TextButton(
                    enabled = !busyOperation,
                    onClick = {
                        pendingDeleteCompanion = null
                        viewModel.deleteTextCompanion(target.spaceId)
                    },
                ) {
                    Text("确认删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteCompanion = null }) {
                    Text("取消")
                }
            },
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            LocalAlbumSubScreenTopBar(
                title = "AI 插件管理",
                subtitle = "管理本地 AI 模型与扩展能力",
                onBack = onBack,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            AnimatedVisibility(visible = busyOperation) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("plugin_busy_indicator"),
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    start = LocalAlbumSpacing.Standard,
                    end = LocalAlbumSpacing.Standard,
                    top = LocalAlbumSpacing.Medium,
                    bottom = 116.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
            ) {
                if (pendingRebuildStages.isNotEmpty()) {
                    item(key = "pending_rebuild_banner") {
                        PendingRebuildBanner(
                            pendingStages = pendingRebuildStages,
                            onNavigateToAnalysisMaintenance = onNavigateToAnalysisMaintenance,
                            onDismiss = viewModel::dismissPendingRebuildStages,
                        )
                    }
                }

                item(key = "saf_import_card") {
                    SafModelImportCard(
                        importState = importState,
                        totalImportedBytes = totalImportedBytes,
                        busyOperation = busyOperation,
                        onPickZip = {
                            importLauncher.launch(
                                arrayOf(
                                    "application/zip",
                                    "application/x-zip-compressed",
                                    "application/octet-stream",
                                    "*/*",
                                ),
                            )
                        },
                        onDismissImportState = viewModel::clearImportState,
                    )
                }

                if (managedSlots.isNotEmpty()) {
                    item(key = "slots_header") {
                        SectionHeader(
                            title = "AI 模型列表",
                            subtitle = "默认使用随包内置模型；导入 .zip 模型包后对应项将显示可切换选项",
                        )
                    }

                    items(managedSlots, key = { "slot_${it.slotId}" }) { slot ->
                        val isExpanded = expandedOverrides[slot.slotId] ?: slot.hasSelectableOptions
                        ManagedSlotListItem(
                            slot = slot,
                            isExpanded = isExpanded,
                            busyOperation = busyOperation,
                            onToggleExpand = {
                                viewModel.selectSlot(slot.slotId)
                                expandedOverrides = expandedOverrides + (slot.slotId to !isExpanded)
                            },
                            onSwitchProvider = { providerId ->
                                viewModel.switchProvider(slot.slotId, providerId)
                            },
                            onFallbackToDefault = {
                                viewModel.fallbackToDefault(slot.slotId)
                            },
                            onRequestDelete = { provider ->
                                pendingDeleteTarget = provider
                            },
                        )
                    }

                    item(key = "slot_text_companion") {
                        val isCompanionExpanded = companionExpandedOverride ?: textCompanions.isNotEmpty()
                        TextCompanionListItem(
                            companions = textCompanions,
                            isExpanded = isCompanionExpanded,
                            busyOperation = busyOperation,
                            onToggleExpand = {
                                companionExpandedOverride = !isCompanionExpanded
                            },
                            onRequestDelete = { companion ->
                                pendingDeleteCompanion = companion
                            },
                        )
                    }
                }

                item(key = "face_swap_extension") {
                    FaceSwapExtensionCard(
                        state = faceSwapState,
                        onEnterFaceSwap = onNavigateToFaceSwap,
                    )
                }
            }
        }
    }
}

// ──────────────────────────────────────────────────────────────────────────────
// 子组件
// ──────────────────────────────────────────────────────────────────────────────

private fun slotMaterialIcon(slotId: String): ImageVector = when (slotId) {
    ModelImportSpec.SLOT_SEMANTIC -> Icons.Filled.Search
    ModelImportSpec.SLOT_SCENE -> Icons.Filled.Image
    ModelImportSpec.SLOT_FACE -> Icons.Filled.Face
    ModelImportSpec.SLOT_OCR -> Icons.Filled.Description
    else -> Icons.Outlined.Info
}

@Composable
private fun SectionHeader(title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PendingRebuildBanner(
    pendingStages: Set<String>,
    onNavigateToAnalysisMaintenance: () -> Unit,
    onDismiss: () -> Unit,
) {
    val orderedStageIds = CANONICAL_REBUILD_STAGE_ORDER.filter { it in pendingStages } +
        pendingStages.filter { it !in CANONICAL_REBUILD_STAGE_ORDER }.sorted()
    val stageLabelsText = orderedStageIds.joinToString("、") { stageId ->
        PluginViewModel.stageDisplayName(stageId)
    }

    SectionCard(
        modifier = Modifier.testTag("pending_rebuild_banner"),
        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Outlined.Refresh,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(LocalAlbumSpacing.Small))
            Text(
                text = "模型已变更，建议手动重建受影响阶段",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
        Text(
            text = "受影响阶段：$stageLabelsText。系统不会自动重跑，请按需手动触发对应阶段的分析重建。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onNavigateToAnalysisMaintenance,
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                modifier = Modifier.heightIn(min = LocalAlbumTouchTarget.MinSize),
            ) {
                Text("前往按阶段重建")
            }
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = LocalAlbumTouchTarget.MinSize),
            ) {
                Text("暂不提示")
            }
        }
    }
}

@Composable
private fun SafModelImportCard(
    importState: PluginViewModel.ModelImportUiState,
    totalImportedBytes: Long,
    busyOperation: Boolean,
    onPickZip: () -> Unit,
    onDismissImportState: () -> Unit,
) {
    val isImporting = importState is PluginViewModel.ModelImportUiState.Importing

    SectionCard(
        modifier = Modifier.testTag("saf_import_card"),
        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "本地模型包导入",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (totalImportedBytes > 0L) {
                StatusPill(
                    text = "已占用 ${PluginViewModel.formatStorageBytes(totalImportedBytes)}",
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }

        Text(
            text = "导入标准 .zip 模型包（支持语义检索、文本伴侣、场景识别、人脸与文字识别），导入前自动执行安全与兼容性校验；仅支持本地离线导入，不支持应用内远程下载。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = onPickZip,
            enabled = !busyOperation && !isImporting,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = LocalAlbumTouchTarget.MinSize)
                .testTag("saf_import_button"),
            shape = RoundedCornerShape(LocalAlbumRadius.Button),
        ) {
            if (isImporting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(modifier = Modifier.width(LocalAlbumSpacing.Small))
                Text("正在导入...")
            } else {
                Icon(
                    imageVector = Icons.Filled.CloudUpload,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(LocalAlbumSpacing.Small))
                Text("本地导入模型包 (.zip)")
            }
        }

        when (importState) {
            is PluginViewModel.ModelImportUiState.Idle -> Unit
            is PluginViewModel.ModelImportUiState.Importing -> Unit
            is PluginViewModel.ModelImportUiState.Success -> {
                val rec = importState.record
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(LocalAlbumRadius.Button))
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f))
                        .padding(
                            start = LocalAlbumSpacing.Medium,
                            top = LocalAlbumSpacing.XSmall,
                            bottom = LocalAlbumSpacing.XSmall,
                            end = LocalAlbumSpacing.XSmall,
                        )
                        .testTag("saf_import_success"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "导入成功：${rec.displayName}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${PluginViewModel.slotDisplayTitle(rec.slotId)} · v${rec.modelVersion} · ${PluginViewModel.formatStorageBytes(rec.totalBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = onDismissImportState,
                        modifier = Modifier.size(LocalAlbumTouchTarget.MinSize),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "关闭导入提示",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            is PluginViewModel.ModelImportUiState.CompanionSuccess -> {
                val info = importState.info
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(LocalAlbumRadius.Button))
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f))
                        .padding(
                            start = LocalAlbumSpacing.Medium,
                            top = LocalAlbumSpacing.XSmall,
                            bottom = LocalAlbumSpacing.XSmall,
                            end = LocalAlbumSpacing.XSmall,
                        )
                        .testTag("saf_import_success"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "导入成功：${info.displayName}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "文本伴侣 · ${info.embeddingDim} 维 · ${PluginViewModel.formatStorageBytes(info.storageBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = onDismissImportState,
                        modifier = Modifier.size(LocalAlbumTouchTarget.MinSize),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "关闭导入提示",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            is PluginViewModel.ModelImportUiState.Error -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(LocalAlbumRadius.Button))
                        .background(MaterialTheme.colorScheme.errorContainer)
                        .padding(
                            start = LocalAlbumSpacing.Medium,
                            top = LocalAlbumSpacing.XSmall,
                            bottom = LocalAlbumSpacing.XSmall,
                            end = LocalAlbumSpacing.XSmall,
                        )
                        .testTag("saf_import_error"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "导入失败：${importState.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = onDismissImportState,
                        modifier = Modifier.size(LocalAlbumTouchTarget.MinSize),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "关闭错误提示",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ManagedSlotListItem(
    slot: PluginViewModel.ManagedSlotUiState,
    isExpanded: Boolean,
    busyOperation: Boolean,
    onToggleExpand: () -> Unit,
    onSwitchProvider: (String) -> Unit,
    onFallbackToDefault: () -> Unit,
    onRequestDelete: (PluginViewModel.ManagedProviderUiState) -> Unit,
) {
    val isImportedActive = !slot.isDefault

    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("slot_card_${slot.slotId}"),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = if (isImportedActive) {
            BorderStroke(1.25.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // 紧凑主列表行（点击展开/收起）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .heightIn(min = 64.dp)
                    .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Medium),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(LocalAlbumRadius.Button))
                        .background(
                            if (isImportedActive) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = slotMaterialIcon(slot.slotId),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = slot.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "当前启用：${slot.activeDisplayName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isImportedActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (slot.hasSelectableOptions) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                    ) {
                        StatusPill(
                            text = if (isImportedActive) "已导入" else "${slot.providers.size} 个可选",
                            containerColor = if (isImportedActive) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            contentColor = if (isImportedActive) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                        )
                        Icon(
                            imageVector = if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = if (isExpanded) "收起选项" else "展开选项",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                } else {
                    StatusPill(
                        text = "默认内置",
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 展开区：未导入时仅显示轻量引导；导入后显示可切换选项列表
            AnimatedVisibility(visible = isExpanded) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    )

                    if (!slot.hasSelectableOptions) {
                        Text(
                            text = "当前仅使用默认内置模型。点击上方「本地导入模型包 (.zip)」导入对应模型包后，可在此列表中切换或删除。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(
                                horizontal = LocalAlbumSpacing.Standard,
                                vertical = LocalAlbumSpacing.Medium,
                            ),
                        )
                    } else {
                        if (slot.canFallbackToDefault) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = LocalAlbumSpacing.Standard,
                                        end = LocalAlbumSpacing.Small,
                                        top = LocalAlbumSpacing.XSmall,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "可选模型（${slot.providers.size}）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(
                                    onClick = onFallbackToDefault,
                                    enabled = !busyOperation,
                                    modifier = Modifier
                                        .heightIn(min = LocalAlbumTouchTarget.MinSize)
                                        .testTag("fallback_${slot.slotId}"),
                                ) {
                                    Text("恢复默认", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = LocalAlbumSpacing.Standard,
                                    end = LocalAlbumSpacing.Medium,
                                    top = if (slot.canFallbackToDefault) LocalAlbumSpacing.XSmall else LocalAlbumSpacing.Small,
                                    bottom = LocalAlbumSpacing.Small,
                                ),
                        ) {
                            slot.providers.forEachIndexed { index, provider ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                    )
                                }
                                ManagedModelOptionRow(
                                    provider = provider,
                                    busyOperation = busyOperation,
                                    onActivate = { onSwitchProvider(provider.providerId) },
                                    onDelete = { onRequestDelete(provider) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ManagedModelOptionRow(
    provider: PluginViewModel.ManagedProviderUiState,
    busyOperation: Boolean,
    onActivate: () -> Unit,
    onDelete: () -> Unit,
) {
    val sourceLabel = remember(
        provider.isImported,
        provider.isDefault,
        provider.modelVersion,
        provider.storageBytes,
        provider.description,
    ) {
        buildString {
            when {
                provider.isImported -> {
                    val versionLabel = provider.modelVersion?.let { "v$it" } ?: "v1"
                    val sizeLabel = provider.storageBytes?.let { PluginViewModel.formatStorageBytes(it) } ?: "0 B"
                    append("已导入 · $versionLabel · $sizeLabel")
                    provider.description?.takeIf { it.isNotBlank() }?.let {
                        append(" · $it")
                    }
                }
                provider.isDefault -> append("默认内置")
                else -> append("备用模型")
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(vertical = LocalAlbumSpacing.Small)
            .testTag("provider_row_${provider.slotId}_${provider.providerId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
    ) {
        Icon(
            imageVector = if (provider.isActive) {
                Icons.Filled.CheckCircle
            } else {
                Icons.Outlined.RadioButtonUnchecked
            },
            contentDescription = null,
            tint = if (provider.isActive) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(20.dp),
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = provider.displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (provider.isActive) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = sourceLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
        ) {
            if (provider.isActive) {
                StatusPill(
                    text = "当前启用",
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            } else {
                FilledTonalButton(
                    onClick = onActivate,
                    enabled = !busyOperation,
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                    modifier = Modifier
                        .heightIn(min = LocalAlbumTouchTarget.MinSize)
                        .testTag("switch_${provider.slotId}_${provider.providerId}"),
                    contentPadding = PaddingValues(
                        horizontal = LocalAlbumSpacing.Medium,
                        vertical = LocalAlbumSpacing.Small,
                    ),
                ) {
                    Text(
                        text = "启用",
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            if (provider.isImported) {
                IconButton(
                    onClick = onDelete,
                    enabled = !busyOperation,
                    modifier = Modifier
                        .size(LocalAlbumTouchTarget.MinSize)
                        .testTag("delete_${provider.slotId}_${provider.providerId}"),
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TextCompanionListItem(
    companions: List<TextCompanionSpaceInfo>,
    isExpanded: Boolean,
    busyOperation: Boolean,
    onToggleExpand: () -> Unit,
    onRequestDelete: (TextCompanionSpaceInfo) -> Unit,
) {
    val hasInstalled = companions.isNotEmpty()
    val subtitleText = if (hasInstalled) {
        if (companions.size == 1) {
            "已安装：${companions.first().displayName}"
        } else {
            "已安装 ${companions.size} 个伴侣空间"
        }
    } else {
        "未安装（配合电脑端语义模型搜图）"
    }

    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("slot_card_text_companion"),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = if (hasInstalled) {
            BorderStroke(1.25.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f))
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .heightIn(min = 64.dp)
                    .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Medium),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(LocalAlbumRadius.Button))
                        .background(
                            if (hasInstalled) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "文本伴侣",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hasInstalled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                ) {
                    StatusPill(
                        text = if (hasInstalled) "${companions.size} 个已安装" else "未安装",
                        containerColor = if (hasInstalled) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        contentColor = if (hasInstalled) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Icon(
                        imageVector = if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = if (isExpanded) "收起选项" else "展开选项",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            AnimatedVisibility(visible = isExpanded) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    )

                    if (!hasInstalled) {
                        Text(
                            text = "文本伴侣用于将文字查询编码到电脑端语义模型对应的向量空间（例如 XLM-R）。可通过电脑伴侣局域网下发，或点击上方「本地导入模型包 (.zip)」导入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(
                                horizontal = LocalAlbumSpacing.Standard,
                                vertical = LocalAlbumSpacing.Medium,
                            ),
                        )
                    } else {
                        Text(
                            text = "已安装伴侣空间（${companions.size}）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(
                                start = LocalAlbumSpacing.Standard,
                                end = LocalAlbumSpacing.Standard,
                                top = LocalAlbumSpacing.Small,
                            ),
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = LocalAlbumSpacing.Standard,
                                    end = LocalAlbumSpacing.Medium,
                                    top = LocalAlbumSpacing.XSmall,
                                    bottom = LocalAlbumSpacing.Small,
                                ),
                        ) {
                            companions.forEachIndexed { index, info ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                    )
                                }
                                TextCompanionOptionRow(
                                    info = info,
                                    busyOperation = busyOperation,
                                    onDelete = { onRequestDelete(info) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TextCompanionOptionRow(
    info: TextCompanionSpaceInfo,
    busyOperation: Boolean,
    onDelete: () -> Unit,
) {
    val sizeText = PluginViewModel.formatStorageBytes(info.storageBytes)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(vertical = LocalAlbumSpacing.Small)
            .testTag("companion_row_${info.spaceId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
    ) {
        Icon(
            imageVector = Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = info.displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "v${info.modelVersion} · ${info.embeddingDim} 维 · ${info.tokenizerType} · $sizeText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "空间：${info.spaceId}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StatusPill(
            text = "已就绪",
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        IconButton(
            onClick = onDelete,
            enabled = !busyOperation,
            modifier = Modifier
                .size(LocalAlbumTouchTarget.MinSize)
                .testTag("delete_companion_${info.spaceId}"),
        ) {
            Icon(
                imageVector = Icons.Filled.DeleteOutline,
                contentDescription = "删除文本伴侣",
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FaceSwapExtensionCard(
    state: PluginViewModel.FaceSwapExtensionUiState,
    onEnterFaceSwap: () -> Unit,
) {
    SectionCard(verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(LocalAlbumRadius.Button))
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Face,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "换脸功能",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    StatusPill(
                        text = state.statusText,
                        containerColor = if (state.isReady) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        contentColor = if (state.isReady) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                Text(
                    text = state.detailText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(
                onClick = onEnterFaceSwap,
                enabled = state.isReady,
                shape = RoundedCornerShape(LocalAlbumRadius.Button),
                modifier = Modifier
                    .heightIn(min = LocalAlbumTouchTarget.MinSize)
                    .testTag("enter_face_swap_button"),
                contentPadding = PaddingValues(
                    horizontal = LocalAlbumSpacing.Medium,
                    vertical = LocalAlbumSpacing.Small,
                ),
            ) {
                Text(
                    text = "进入换脸",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.width(2.dp))
                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    icon: ImageVector? = null,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(LocalAlbumRadius.Button))
            .background(containerColor)
            .padding(horizontal = LocalAlbumSpacing.Small, vertical = LocalAlbumSpacing.XSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.XSmall),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val CANONICAL_REBUILD_STAGE_ORDER = listOf(
    AnalysisStage.STAGE_SEMANTIC,
    AnalysisStage.STAGE_SCENE,
    AnalysisStage.STAGE_FACE,
    AnalysisStage.STAGE_OCR,
    AnalysisStage.STAGE_QUALITY,
)
