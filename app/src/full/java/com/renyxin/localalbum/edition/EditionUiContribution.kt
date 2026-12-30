package com.renyxin.localalbum.edition

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.renyxin.localalbum.core.media.VideoTimelineMarker
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.ui.LocalAlbumSubScreenTopBar
import com.renyxin.localalbum.ui.screens.QuickAccessCard
import com.renyxin.localalbum.ui.screens.settings.MoreFeatureListItem
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.screens.AiAnalysisPreferencesScreen
import com.renyxin.localalbum.ui.screens.FacesScreen
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel
/** Full-only navigation and UI implementation for people albums and AI analysis preferences. */
object EditionUiContribution {
    fun acceptsDestination(destinationId: String): Boolean = destinationId in destinationIds

    @Composable
    fun renderDestination(
        destinationId: String,
        albumViewModel: AlbumViewModel,
        settingsViewModel: SettingsViewModel,
        @Suppress("UNUSED_PARAMETER") scanState: ScanState,
        showAnalysisProgressUi: Boolean,
        onBack: () -> Unit,
        onMediaClick: (MediaItem, MediaQueryContext) -> Unit,
    ): Boolean = when (destinationId) {
        PEOPLE_DESTINATION -> {
            val faceClusters by albumViewModel.faceClusters.collectAsStateWithLifecycle()
            val hiddenFaceClusters by albumViewModel.hiddenFaceClusters.collectAsStateWithLifecycle()
            val faceStats by albumViewModel.faceStats.collectAsStateWithLifecycle()
            val faceProgress by albumViewModel.faceFileProgress.collectAsStateWithLifecycle()
            val isPipelineRunning by albumViewModel.isPipelineRunning.collectAsStateWithLifecycle()

            FacesScreen(
                faceClusters = faceClusters,
                hiddenFaceClusters = hiddenFaceClusters,
                faceStats = faceStats,
                pagedMediaForCluster = albumViewModel::pagedMediaForFaceCluster,
                isLoading = false,
                onBack = onBack,
                onMediaClick = { item, clusterId ->
                    onMediaClick(item, MediaQueryContext.Face(clusterId))
                },
                onSetName = albumViewModel::setPersonName,
                onAddIdentityTag = albumViewModel::addPersonIdentityTag,
                onRemoveIdentityTag = albumViewModel::removePersonIdentityTag,
                onSetHidden = albumViewModel::setFaceClusterHidden,
                onMergeClusters = albumViewModel::mergeFaceClusters,
                onRemovePhotoFromCluster = albumViewModel::removePhotoFromFaceCluster,
                loadMergeSuggestions = albumViewModel::loadFaceMergeSuggestions,
                onRefresh = albumViewModel::maintainFaceClusters,
                stageFileProgress = faceProgress,
                isPipelineRunning = isPipelineRunning,
                showAnalysisProgressUi = showAnalysisProgressUi,
            )
            true
        }

        ANALYSIS_PREFERENCES_DESTINATION -> {
            val settingsState by settingsViewModel.state.collectAsStateWithLifecycle()
            AiAnalysisPreferencesScreen(
                savedPreferences = settingsState.aiAnalysisPreferences,
                onSave = settingsViewModel::setAiAnalysisPreferences,
                onBack = onBack,
            )
            true
        }

        LAN_COMPANION_DESTINATION -> {
            val externalPrefs by settingsViewModel.externalVolumePreferences.collectAsStateWithLifecycle()
            Scaffold(
                topBar = {
                    LocalAlbumSubScreenTopBar(
                        title = "电脑伴侣（局域网 AI 升级）",
                        onBack = onBack,
                    )
                },
            ) { padding ->
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentPadding = PaddingValues(LocalAlbumSpacing.Standard),
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
                ) {
                    item(key = "section-lan-companion") {
                        ExternalVolumesCompanionSection(
                            externalPrefs = externalPrefs,
                            settingsViewModel = settingsViewModel,
                        )
                    }
                }
            }
            true
        }

        else -> false
    }

    const val hasPrimaryQuickAccessEntry: Boolean = true

    @Composable
    fun primaryQuickAccessEntry(
        onNavigate: (String) -> Unit,
        isDragging: Boolean = false,
        onClickEnabled: Boolean = true,
    ) {
        QuickAccessCard(
            icon = Icons.Filled.Face,
            title = "人物",
            subtitle = "按人脸分组",
            onClick = { if (onClickEnabled) onNavigate(PEOPLE_DESTINATION) },
            isDragging = isDragging,
        )
    }

    @Composable
    fun settingsFeatureEntries(onNavigate: (String) -> Unit) {
        MoreFeatureListItem(
            title = "AI 识别与结果偏好",
            description = "调整人物归并、OCR、语义搜索和精选推荐",
            imageVector = Icons.Default.Tune,
            iconTint = MaterialTheme.colorScheme.primary,
            onClick = { onNavigate(ANALYSIS_PREFERENCES_DESTINATION) },
        )
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
    }

    @Composable
    fun storageCompanionEntry(onNavigate: (String) -> Unit) {
        val context = LocalContext.current
        val savedServerUrl = remember(context) {
            com.renyxin.localalbum.data.worker.LanUpgradeWorker.loadSavedServerUrl(context).orEmpty()
        }
        val workInfosFlow = remember(context) {
            runCatching {
                androidx.work.WorkManager.getInstance(context.applicationContext)
                    .getWorkInfosForUniqueWorkFlow(
                        com.renyxin.localalbum.data.worker.LanUpgradeWorker.UNIQUE_WORK_NAME,
                    )
            }.getOrElse { kotlinx.coroutines.flow.flowOf(emptyList()) }
        }
        val workInfos by workInfosFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        val latestWorkInfo = remember(workInfos) {
            workInfos.firstOrNull {
                it.state == androidx.work.WorkInfo.State.RUNNING ||
                    it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                    it.state == androidx.work.WorkInfo.State.BLOCKED
            } ?: workInfos.lastOrNull()
        }
        val subtitle = remember(latestWorkInfo, savedServerUrl) {
            when (latestWorkInfo?.state) {
                androidx.work.WorkInfo.State.RUNNING -> {
                    val pct = latestWorkInfo.progress.getInt(
                        com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_PROGRESS_PERCENT,
                        0,
                    ).coerceIn(0, 100)
                    val total = latestWorkInfo.progress.getInt(
                        com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_TOTAL_ITEMS,
                        0,
                    )
                    if (total > 0 || pct > 0) "正在升级 $pct%" else "正在通过局域网升级本机索引…"
                }
                androidx.work.WorkInfo.State.ENQUEUED,
                androidx.work.WorkInfo.State.BLOCKED,
                -> "已加入队列，等待 Wi-Fi…"
                androidx.work.WorkInfo.State.CANCELLED -> "已暂停 · 可随时断点续扫"
                androidx.work.WorkInfo.State.SUCCEEDED -> "已完成升级 · 点击查看或再次运行"
                androidx.work.WorkInfo.State.FAILED -> "上次升级失败 · 点击排查或重试"
                null -> if (savedServerUrl.isNotBlank()) {
                    "已配置电脑伴侣 · 局域网离线升级"
                } else {
                    "未配置 · 借助电脑端模型离线升级本机索引"
                }
            }
        }
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        MoreFeatureListItem(
            title = "电脑伴侣（局域网 AI 升级）",
            description = subtitle,
            imageVector = Icons.Default.Computer,
            iconTint = MaterialTheme.colorScheme.primary,
            onClick = { onNavigate(LAN_COMPANION_DESTINATION) },
        )
    }

    suspend fun loadVideoMarkers(
        albumViewModel: AlbumViewModel,
        filePath: String,
    ): List<VideoTimelineMarker> {
        val raw = albumViewModel.getFeatureStoreDataJson(
            filePath = filePath,
            pluginId = VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS,
        ) ?: return emptyList()
        return VideoTimelineMarker.parseFromJson(raw)
    }

    fun supportsPortableMobileFallback(): Boolean = true

    @Composable
    fun PortableMobileFallbackAction(
        volume: com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity,
        activeLease: com.renyxin.localalbum.core.portable.PortableLeaseStatus?,
        isRunning: Boolean,
        isWritable: Boolean,
        onRunFallback: (String) -> Unit,
    ) {
        val leaseBlocksFallback = activeLease != null
        OutlinedButton(
            onClick = { onRunFallback(volume.libraryId) },
            enabled = volume.isOnline && isWritable && !leaseBlocksFallback && !isRunning,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(com.renyxin.localalbum.ui.theme.LocalAlbumRadius.Button),
        ) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(com.renyxin.localalbum.ui.theme.LocalAlbumSpacing.Small))
            Text(
                when {
                    isRunning -> "兜底识别中…"
                    leaseBlocksFallback -> "电脑索引中（已禁用本机兜底）"
                    !isWritable -> "只读挂载（不可兜底写入）"
                    else -> "使用本机兜底识别"
                },
                maxLines = 1,
            )
        }
    }

    @Composable
    fun ExternalVolumesCompanionSection(
        externalPrefs: com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesSnapshot,
        settingsViewModel: SettingsViewModel,
    ) {
        val context = LocalContext.current
        var serverUrl by remember {
            mutableStateOf(
                com.renyxin.localalbum.data.worker.LanUpgradeWorker.loadSavedServerUrl(context).orEmpty(),
            )
        }
        var statusMessage by remember { mutableStateOf<String?>(null) }
        val workInfosFlow = remember(context) {
            runCatching {
                androidx.work.WorkManager.getInstance(context.applicationContext)
                    .getWorkInfosForUniqueWorkFlow(
                        com.renyxin.localalbum.data.worker.LanUpgradeWorker.UNIQUE_WORK_NAME,
                    )
            }.getOrElse { kotlinx.coroutines.flow.flowOf(emptyList()) }
        }
        val workInfos by workInfosFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        val latestWorkInfo = remember(workInfos) {
            workInfos.firstOrNull {
                it.state == androidx.work.WorkInfo.State.RUNNING ||
                    it.state == androidx.work.WorkInfo.State.ENQUEUED ||
                    it.state == androidx.work.WorkInfo.State.BLOCKED
            } ?: workInfos.lastOrNull()
        }
        val liveStatusText: Pair<String, Boolean>? = remember(latestWorkInfo, statusMessage) {
            val info = latestWorkInfo
            when (info?.state) {
                androidx.work.WorkInfo.State.RUNNING -> {
                    val progressMsg = info.progress.getString(
                        com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_STATUS_MESSAGE,
                    )
                    (progressMsg ?: "正在通过局域网升级本机索引…") to false
                }
                androidx.work.WorkInfo.State.ENQUEUED -> {
                    val retryHint = if (info.runAttemptCount > 0) "（第 ${info.runAttemptCount} 次重试等待中）" else ""
                    ("已加入队列，等待未计费 Wi-Fi 连接…$retryHint") to false
                }
                androidx.work.WorkInfo.State.BLOCKED -> ("排队等待上一批次完成…") to false
                androidx.work.WorkInfo.State.SUCCEEDED -> {
                    val outMsg = info.outputData.getString(
                        com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_STATUS_MESSAGE,
                    )
                    (outMsg ?: statusMessage ?: "局域网 AI 升级已完成") to false
                }
                androidx.work.WorkInfo.State.FAILED -> {
                    val errMsg = info.outputData.getString(
                        com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_STATUS_MESSAGE,
                    )
                    (errMsg ?: "局域网 AI 升级失败，请检查电脑伴侣地址与 Wi-Fi") to true
                }
                androidx.work.WorkInfo.State.CANCELLED -> ("已暂停升级（已保存已完成断点，可随时点击继续）") to false
                null -> statusMessage?.let { it to false }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(com.renyxin.localalbum.ui.theme.LocalAlbumRadius.Card),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(com.renyxin.localalbum.ui.theme.LocalAlbumSpacing.Medium),
                verticalArrangement = Arrangement.spacedBy(
                    com.renyxin.localalbum.ui.theme.LocalAlbumSpacing.Small,
                ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(
                        com.renyxin.localalbum.ui.theme.LocalAlbumSpacing.Small,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Default.Computer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "局域网电脑全量 AI 升级",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = "仅限本地局域网离线通信：借助电脑端本地 ONNX 模型升级本机照片与视频索引，照片不上传公网。每完成一项即时落盘，可随时暂停并在下次点击时自动断点续扫。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { next ->
                        serverUrl = next
                        if (next.isNotBlank()) {
                            com.renyxin.localalbum.data.worker.LanUpgradeWorker.saveServerUrl(context, next)
                        }
                    },
                    label = { Text("电脑伴侣服务地址") },
                    placeholder = { Text("http://192.168.8.100:8765 或 127.0.0.1:8765") },
                    singleLine = true,
                    shape = RoundedCornerShape(com.renyxin.localalbum.ui.theme.LocalAlbumRadius.Button),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("lan_server_url_input"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "家庭 Wi-Fi 且充电时自动升级",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = externalPrefs.autoLanUpgradeOnWifiCharging,
                        onCheckedChange = { enabled ->
                            settingsViewModel.setAutoLanUpgradeOnWifiCharging(enabled)
                            val trimmed = serverUrl.trim()
                            if (enabled && trimmed.isNotEmpty()) {
                                com.renyxin.localalbum.data.worker.LanUpgradeWorker.enqueue(
                                    context = context,
                                    serverBaseUrl = trimmed,
                                    existingWorkPolicy = androidx.work.ExistingWorkPolicy.KEEP,
                                    requiresCharging = true,
                                    runVlm = false,
                                )
                            }
                        },
                        modifier = Modifier.testTag("auto_lan_upgrade_switch"),
                    )
                }
                val isRunning = latestWorkInfo?.state == androidx.work.WorkInfo.State.RUNNING
                val isPending = latestWorkInfo?.state == androidx.work.WorkInfo.State.RUNNING ||
                    latestWorkInfo?.state == androidx.work.WorkInfo.State.ENQUEUED ||
                    latestWorkInfo?.state == androidx.work.WorkInfo.State.BLOCKED
                val progressData = if (isRunning) latestWorkInfo?.progress else latestWorkInfo?.outputData
                val progressPercent = progressData?.getInt(
                    com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_PROGRESS_PERCENT,
                    0,
                ) ?: 0
                val completedItems = progressData?.getInt(
                    com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_COMPLETED_ITEMS,
                    0,
                ) ?: 0
                val totalItems = progressData?.getInt(
                    com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_TOTAL_ITEMS,
                    0,
                ) ?: 0

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(
                        com.renyxin.localalbum.ui.theme.LocalAlbumSpacing.Small,
                    ),
                ) {
                    FilledTonalButton(
                        onClick = {
                            val trimmed = serverUrl.trim()
                            if (trimmed.isNotEmpty()) {
                                com.renyxin.localalbum.data.worker.LanUpgradeWorker.enqueue(
                                    context = context,
                                    serverBaseUrl = trimmed,
                                    existingWorkPolicy = androidx.work.ExistingWorkPolicy.REPLACE,
                                    requiresCharging = false,
                                    runVlm = false,
                                )
                                statusMessage = "已加入 LAN 全量升级队列"
                            }
                        },
                        enabled = serverUrl.isNotBlank() && !isRunning,
                        shape = RoundedCornerShape(com.renyxin.localalbum.ui.theme.LocalAlbumRadius.Button),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("trigger_lan_upgrade_button"),
                    ) {
                        Text(
                            when {
                                isRunning -> "正在升级…"
                                latestWorkInfo?.state == androidx.work.WorkInfo.State.CANCELLED -> "继续 LAN 升级"
                                else -> "LAN 全量升级"
                            },
                        )
                    }
                    if (isPending) {
                        OutlinedButton(
                            onClick = {
                                com.renyxin.localalbum.data.worker.LanUpgradeWorker.cancel(context)
                                statusMessage = "正在暂停升级（已保存断点）…"
                            },
                            shape = RoundedCornerShape(com.renyxin.localalbum.ui.theme.LocalAlbumRadius.Button),
                            modifier = Modifier.testTag("cancel_lan_upgrade_button"),
                        ) {
                            Text("暂停")
                        }
                    }
                }
                if (isRunning || (latestWorkInfo?.state == androidx.work.WorkInfo.State.SUCCEEDED && totalItems > 0)) {
                    val effectivePct = if (latestWorkInfo?.state == androidx.work.WorkInfo.State.SUCCEEDED) {
                        100
                    } else {
                        progressPercent.coerceIn(0, 100)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (totalItems > 0) "已处理 $completedItems / $totalItems 项" else "正在准备任务…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "$effectivePct%",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (isRunning && effectivePct == 0 && totalItems == 0) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .testTag("lan_upgrade_progress_bar"),
                        )
                    } else {
                        LinearProgressIndicator(
                            progress = { (effectivePct / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .testTag("lan_upgrade_progress_bar"),
                        )
                    }
                }
                liveStatusText?.let { (msg, isError) ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
            }
        }
    }

    @Composable
    fun LanUpgradeGlobalProgressOverlay(
        visible: Boolean,
        modifier: Modifier = Modifier,
    ) {
        if (!visible) return
        val context = LocalContext.current
        val workInfosFlow = remember(context) {
            runCatching {
                androidx.work.WorkManager.getInstance(context.applicationContext)
                    .getWorkInfosForUniqueWorkFlow(
                        com.renyxin.localalbum.data.worker.LanUpgradeWorker.UNIQUE_WORK_NAME,
                    )
            }.getOrElse { kotlinx.coroutines.flow.flowOf(emptyList()) }
        }
        val workInfos by workInfosFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        val runningInfo = remember(workInfos) {
            workInfos.firstOrNull { it.state == androidx.work.WorkInfo.State.RUNNING }
        } ?: return

        val progressData = runningInfo.progress
        val pct = progressData.getInt(
            com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_PROGRESS_PERCENT,
            0,
        ).coerceIn(0, 100)
        val completed = progressData.getInt(
            com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_COMPLETED_ITEMS,
            0,
        )
        val total = progressData.getInt(
            com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_TOTAL_ITEMS,
            0,
        )
        val statusMsg = progressData.getString(
            com.renyxin.localalbum.data.worker.LanUpgradeWorker.KEY_STATUS_MESSAGE,
        ) ?: "正在由电脑伴侣进行 AI 识别…"

        Card(
            modifier = modifier
                .fillMaxWidth()
                .padding(com.renyxin.localalbum.ui.theme.LocalAlbumSpacing.Medium)
                .testTag("lan_upgrade_global_overlay"),
            shape = RoundedCornerShape(com.renyxin.localalbum.ui.theme.LocalAlbumRadius.FloatingBar),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f),
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 10.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Computer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = statusMsg,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (total > 0) {
                            Text(
                                text = "电脑远程 AI 升级 · 已完成 $completed / $total 项 ($pct%)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                    TextButton(
                        onClick = { com.renyxin.localalbum.data.worker.LanUpgradeWorker.cancel(context) },
                    ) {
                        Text("暂停")
                    }
                }
                if (pct == 0 && total == 0) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp)),
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { pct / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp)),
                    )
                }
            }
        }
    }

    @Composable
    fun ScanRootsPcOnlyAiToggle(
        externalPrefs: com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesSnapshot,
        settingsViewModel: SettingsViewModel,
    ) {
        val context = LocalContext.current.applicationContext
        val scope = rememberCoroutineScope()
        androidx.compose.runtime.LaunchedEffect(externalPrefs.pcOnlyAiMode) {
            com.renyxin.localalbum.data.worker.AnalysisResumePrefs.setPcOnlyAiMode(
                context,
                externalPrefs.pcOnlyAiMode,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(
                com.renyxin.localalbum.ui.theme.LocalAlbumSpacing.Small,
            ),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "仅由电脑执行 AI 识别",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "扫描本机目录时仅轻量入库与建缩略图，AI 交由电脑伴侣完成（Wi-Fi 或 USB）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = externalPrefs.pcOnlyAiMode,
                onCheckedChange = { enabled ->
                    com.renyxin.localalbum.data.worker.AnalysisResumePrefs.setPcOnlyAiMode(
                        context,
                        enabled,
                    )
                    settingsViewModel.setPcOnlyAiMode(enabled)
                    if (enabled) {
                        runCatching {
                            com.renyxin.localalbum.data.worker.EnhancementHandoffWorker.cancel(context)
                            com.renyxin.localalbum.data.worker.AnalysisWorker
                                .cancelForCorePreemption(context)
                            com.renyxin.localalbum.data.worker.ScanServiceController
                                .clearEnhancementProgress(context)
                            val container = (context as? com.renyxin.localalbum.LocalAlbumApplication)?.container
                            container?.pluginAnalysisPipeline?.progressManager?.reset()
                            if (container != null) {
                                scope.launch {
                                    container.libraryPipelineCoordinator.onPcOnlyAiModeEnabled()
                                }
                            }
                        }
                    }
                },
                modifier = Modifier.testTag("pc_only_ai_mode_switch"),
            )
        }
    }

    private const val PEOPLE_DESTINATION = "people-albums"
    private const val ANALYSIS_PREFERENCES_DESTINATION = "analysis-preferences"
    private const val LAN_COMPANION_DESTINATION = "lan-companion"
    private val destinationIds = setOf(
        PEOPLE_DESTINATION,
        ANALYSIS_PREFERENCES_DESTINATION,
        LAN_COMPANION_DESTINATION,
    )
}
