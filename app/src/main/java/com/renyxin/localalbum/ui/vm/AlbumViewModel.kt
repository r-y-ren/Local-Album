package com.renyxin.localalbum.ui.vm

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.renyxin.localalbum.core.model.Album
import com.renyxin.localalbum.core.model.DirectoryMediaQuery
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.ProgressManager
import com.renyxin.localalbum.core.pipeline.StageFileProgress
import com.renyxin.localalbum.core.plugin.TaskProgress
import com.renyxin.localalbum.core.recommendation.Recommendation
import com.renyxin.localalbum.core.thumbnail.ThumbnailSpec
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.AlbumStats
import com.renyxin.localalbum.data.repo.ThumbnailRequest
import com.renyxin.localalbum.data.repo.EnhancementOutboxRetryResult
import com.renyxin.localalbum.data.repo.FailedTaskRetryResult
import com.renyxin.localalbum.data.repo.FaceCluster
import com.renyxin.localalbum.data.repo.FaceStats
import com.renyxin.localalbum.data.repo.DuplicateGroup
import com.renyxin.localalbum.data.db.entity.MaintenanceRunEntity
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.data.repo.AlbumRepository.TrashOperationResult
import com.renyxin.localalbum.data.repo.SemanticSearchResult
import com.renyxin.localalbum.data.repo.SemanticSearchState
import com.renyxin.localalbum.data.repo.SemanticStats
import com.renyxin.localalbum.data.worker.AnalysisResumePrefs
import com.renyxin.localalbum.data.worker.AnalysisWorker
import com.renyxin.localalbum.data.worker.CoreScanPausePrefs
import com.renyxin.localalbum.data.worker.ScanServiceController
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(kotlinx.coroutines.FlowPreview::class)
class AlbumViewModel(
    private val repository: AlbumRepository,
    private val application: Application,
    private val progressManager: ProgressManager? = null,
) : ViewModel() {

    val albumTree: StateFlow<List<Album>> = repository.albumTree
    val leafAlbums: StateFlow<List<Album>> = repository.leafAlbums
    val recommendations: StateFlow<List<Recommendation>> = repository.recommendations
    val discoveryState: StateFlow<com.renyxin.localalbum.core.recommendation.DiscoveryState> = repository.discoveryState
    val scanState: StateFlow<ScanState> = repository.scanState
    val scanLifecycle = repository.scanLifecycle
    val indexAvailability = repository.indexAvailability
    val coreScanState = repository.coreScanState
    val enhancementState = repository.enhancementState
    val libraryPipelineState = repository.libraryPipelineState
    val albumSyncState = repository.albumSyncState
    val failedThumbnailCount: StateFlow<Int> = repository.failedThumbnailCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)
    val failedAnalysisTaskCount: StateFlow<Int> = repository.failedAnalysisTaskCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)
    val failedEnhancementOutboxCount: StateFlow<Int> =
        repository.failedEnhancementOutboxCount
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)
    val userTaskRetryAllowed: StateFlow<Boolean> = repository.userTaskRetryAllowed
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val favoriteCount: StateFlow<Int> = repository.favoriteCount
    val trashedCount: StateFlow<Int> = repository.trashedCount
    val stats: StateFlow<AlbumStats> = repository.stats
    val libraryVolumes: StateFlow<List<com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity>> =
        repository.libraryVolumes
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hasOnlineExternalMedia: StateFlow<Boolean> = repository.hasOnlineExternalMedia
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val activePortableLeases: StateFlow<List<com.renyxin.localalbum.core.portable.PortableLeaseStatus>> =
        repository.activePortableLeases

    val activePortableSyncs: StateFlow<List<com.renyxin.localalbum.core.portable.PortableSyncProgress>> =
        repository.activePortableSyncs

    private val _dualBackedUpPaths = MutableStateFlow<Set<String>>(emptySet())
    val dualBackedUpPaths: StateFlow<Set<String>> = _dualBackedUpPaths.asStateFlow()
    private var gridThumbnailsJob: Job? = null
    private var dualBackedUpJob: Job? = null
    private var lastDualBackedUpWindow: List<String> = emptyList()

    sealed interface ProbeUiState {
        data object Idle : ProbeUiState
        data object Probing : ProbeUiState
        data class Claiming(val alias: String) : ProbeUiState
        data class Result(
            val candidate: com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate,
            val probeResult: com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeResult,
            val backend: com.renyxin.localalbum.core.storage.StorageBackend?,
        ) : ProbeUiState
        data class Claimed(val volume: com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity) : ProbeUiState
        data class Error(val message: String) : ProbeUiState
    }

    private val _probeUiState = MutableStateFlow<ProbeUiState>(ProbeUiState.Idle)
    val probeUiState: StateFlow<ProbeUiState> = _probeUiState.asStateFlow()

    private val _mobileFallbackRunning = MutableStateFlow(false)
    val mobileFallbackRunning: StateFlow<Boolean> = _mobileFallbackRunning.asStateFlow()

    private val _mobileFallbackStatusMessage = MutableStateFlow<String?>(null)
    val mobileFallbackStatusMessage: StateFlow<String?> = _mobileFallbackStatusMessage.asStateFlow()

    /** Paging 3 分页媒体流，供时间线使用。 */
    val pagedMedia: Flow<PagingData<MediaItem>> = repository.pagedMedia.cachedIn(viewModelScope)

    /** 收藏页独立 Paging 流，避免从全量媒体集合过滤。 */
    val pagedFavorites: Flow<PagingData<MediaItem>> = repository.pagedFavorites.cachedIn(viewModelScope)

    /** 回收站分页流。 */
    val pagedTrash: Flow<PagingData<MediaItem>> = repository.pagedTrash.cachedIn(viewModelScope)

    private val faceClusterFlows =
        android.util.LruCache<String, Flow<PagingData<MediaItem>>>(8)

    fun pagedMediaForFaceCluster(clusterId: String): Flow<PagingData<MediaItem>> =
        faceClusterFlows.get(clusterId)
            ?: repository.pagedMediaForFaceCluster(clusterId)
                .cachedIn(viewModelScope)
                .also { flow -> faceClusterFlows.put(clusterId, flow) }

    /** 搜索 Paging 流按查询缓存：查看器返回后缓存重放保持结果与滚动位置。 */
    private val searchFlows =
        android.util.LruCache<com.renyxin.localalbum.data.repo.MediaSearchQuery, Flow<PagingData<MediaItem>>>(8)

    fun pagedSearch(query: com.renyxin.localalbum.data.repo.MediaSearchQuery): Flow<PagingData<MediaItem>> =
        searchFlows.get(query)
            ?: repository.pagedSearch(query)
                .cachedIn(viewModelScope)
                .also { flow -> searchFlows.put(query, flow) }

    fun viewerMedia(context: MediaQueryContext, initialPath: String): Flow<PagingData<MediaItem>> =
        repository.viewerMedia(context, initialPath).cachedIn(viewModelScope)

    suspend fun getMediaByPath(path: String): MediaItem? = repository.getMediaByPath(path)

    fun requestGridThumbnails(visible: List<MediaItem>, prefetch: List<MediaItem> = emptyList()) {
        val windowItems = visible + prefetch
        val windowPaths = windowItems.map { it.filePath }.distinct()
        gridThumbnailsJob?.cancel()
        gridThumbnailsJob = viewModelScope.launch {
            repository.requestThumbnails(
                buildList {
                    visible.forEach { item ->
                        add(
                            ThumbnailRequest(
                                item,
                                ThumbnailSpec.SIZE_GRID,
                                ThumbnailSpec.PRIORITY_VISIBLE,
                            ),
                        )
                    }
                    prefetch.forEach { item ->
                        add(
                            ThumbnailRequest(
                                item,
                                ThumbnailSpec.SIZE_GRID,
                                ThumbnailSpec.PRIORITY_PREFETCH,
                            ),
                        )
                    }
                },
            )
            val missingExternalKeys = windowItems
                .filter {
                    it.mediaKey.isNullOrBlank() &&
                        com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(it.filePath)
                }
                .map { it.filePath }
            if (missingExternalKeys.isNotEmpty()) {
                repository.prewarmExternalMediaKeys(missingExternalKeys)
            }
        }
        if (windowPaths.isEmpty() || windowPaths == lastDualBackedUpWindow) {
            return
        }
        dualBackedUpJob?.cancel()
        dualBackedUpJob = viewModelScope.launch {
            kotlinx.coroutines.delay(150L)
            val matched = repository.findDualBackedUpPaths(windowPaths)
            lastDualBackedUpWindow = windowPaths
            _dualBackedUpPaths.value = matched
        }
    }

    suspend fun resolvePreviewThumbnail(item: MediaItem): String? =
        repository.requestThumbnail(item, ThumbnailSpec.SIZE_PREVIEW, ThumbnailSpec.PRIORITY_VISIBLE)

    val smartTagAvailability: StateFlow<com.renyxin.localalbum.core.model.SmartTagAvailability> =
        repository.smartTagAvailability
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                com.renyxin.localalbum.core.model.SmartTagAvailability(),
            )

    val customAlbumTree: StateFlow<List<com.renyxin.localalbum.core.model.CustomAlbumNode>> =
        repository.customAlbumTree
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val userTags: StateFlow<List<com.renyxin.localalbum.data.db.dao.UserTagDao.TagWithCount>> =
        repository.userTags
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private data class CustomAlbumMediaKey(
        val albumId: Long,
        val includeSubAlbums: Boolean,
        val mediaType: com.renyxin.localalbum.core.model.MediaType?,
    )

    private val customAlbumFlows =
        android.util.LruCache<CustomAlbumMediaKey, Flow<PagingData<MediaItem>>>(8)

    fun pagedCustomAlbumMedia(
        albumId: Long,
        includeSubAlbums: Boolean = true,
        mediaType: com.renyxin.localalbum.core.model.MediaType? = null,
    ): Flow<PagingData<MediaItem>> {
        val key = CustomAlbumMediaKey(albumId, includeSubAlbums, mediaType)
        return customAlbumFlows.get(key)
            ?: repository.pagedCustomAlbumMedia(albumId, includeSubAlbums, mediaType)
                .cachedIn(viewModelScope)
                .also { customAlbumFlows.put(key, it) }
    }

    fun observeTagsForFile(filePath: String): Flow<List<com.renyxin.localalbum.data.db.entity.UserTagEntity>> =
        repository.observeTagsForFile(filePath)

    suspend fun getSearchModels(): List<String> = repository.getSearchModels()

    suspend fun getSearchAigcModels(): List<String> = repository.getSearchAigcModels()

    suspend fun getTimelineMonthBuckets(
        mediaType: com.renyxin.localalbum.core.model.MediaType? = null,
        mediaDomain: String? = null,
        onlyAigc: Boolean = false,
        excludeScreenshotsAndDocs: Boolean = false,
        tagIds: List<Long> = emptyList(),
        tagMatchAll: Boolean = true,
        sourceScope: com.renyxin.localalbum.data.repo.MediaSourceScope =
            com.renyxin.localalbum.data.repo.MediaSourceScope.ALL,
    ): List<com.renyxin.localalbum.data.db.dao.MediaDao.MonthBucket> =
        repository.getTimelineMonthBuckets(
            mediaType = mediaType,
            mediaDomain = mediaDomain,
            onlyAigc = onlyAigc,
            excludeScreenshotsAndDocs = excludeScreenshotsAndDocs,
            tagIds = tagIds,
            tagMatchAll = tagMatchAll,
            sourceScope = sourceScope,
        )

    // ---- 任务进度追踪 (Phase 5.4) ----


    /** 活跃的扫描任务 Job，用于取消操作 */
    private var scanJob: Job? = null

    sealed interface FailedTaskRetryState {
        data object Idle : FailedTaskRetryState
        data object Running : FailedTaskRetryState
        data class Completed(val result: FailedTaskRetryResult) : FailedTaskRetryState
        data class Failed(val message: String) : FailedTaskRetryState
    }

    sealed interface EnhancementOutboxRetryState {
        data object Idle : EnhancementOutboxRetryState
        data object Running : EnhancementOutboxRetryState
        data class Completed(val result: EnhancementOutboxRetryResult) : EnhancementOutboxRetryState
        data class Failed(val message: String) : EnhancementOutboxRetryState
    }

    private val _thumbnailRetryState =
        MutableStateFlow<FailedTaskRetryState>(FailedTaskRetryState.Idle)
    val thumbnailRetryState: StateFlow<FailedTaskRetryState> = _thumbnailRetryState.asStateFlow()

    private val _analysisRetryState =
        MutableStateFlow<FailedTaskRetryState>(FailedTaskRetryState.Idle)
    val analysisRetryState: StateFlow<FailedTaskRetryState> = _analysisRetryState.asStateFlow()

    private val _enhancementOutboxRetryState =
        MutableStateFlow<EnhancementOutboxRetryState>(EnhancementOutboxRetryState.Idle)
    val enhancementOutboxRetryState: StateFlow<EnhancementOutboxRetryState> =
        _enhancementOutboxRetryState.asStateFlow()

    // ---- Per-File 进度 (Phase 6.1) ----

    /**
     * 管道是否正在运行（用于判断是否显示 per-file 进度）。
     * 响应式 StateFlow：管道完成/出错后自动变为 false，触发 UI 重组以隐藏进度网格。
     */
    val isPipelineRunning: StateFlow<Boolean> = progressManager?.progress
        ?.map { it.totalFiles > 0 && !it.isCompleted && !it.hasError }
        ?.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
        ?: MutableStateFlow(false).asStateFlow()

    /** 人脸检测阶段的 per-file 进度（修复：使用与 FaceStage 一致的 stageId 常量） */
    val faceFileProgress: StateFlow<StageFileProgress> = progressManager?.progress
        ?.debounce(80L)
        ?.map { it.perStageFiles[AnalysisStage.STAGE_FACE] ?: StageFileProgress.EMPTY }
        ?.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), StageFileProgress.EMPTY)
        ?: MutableStateFlow(StageFileProgress.EMPTY).asStateFlow()


    /** 响应式用户暂停状态：点击「停止本次分析/暂停扫描」后立即为 true，无需重进页面。 */
    val isPipelinePaused: StateFlow<Boolean> = combine(
        AnalysisResumePrefs.observeUserPaused(application),
        CoreScanPausePrefs.observeRequested(application),
    ) { analysisPaused, corePaused ->
        analysisPaused || corePaused
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        AnalysisResumePrefs.isUserPaused(application) || CoreScanPausePrefs.isRequested(application),
    )

    /**
     * 取消当前正在执行的扫描任务。
     *
     * 同步落盘暂停标记、清空通知与进度浮层并立即取消所有后台 Worker，
     * 避免异步协程排队期间界面仍停留「AI 识别进行中」或状态栏通知延迟消失。
     */
    fun cancelTask() {
        scanJob?.cancel()
        scanJob = null
        _corePauseRequested.value = true
        AnalysisResumePrefs.setUserPaused(application, true)
        AnalysisResumePrefs.setPending(application, false)
        CoreScanPausePrefs.setRequested(application, true)
        ScanServiceController.clearEnhancementProgress(application)
        progressManager?.reset()
        com.renyxin.localalbum.data.worker.ScanWorker.cancelByUser(application)
        com.renyxin.localalbum.data.worker.LibraryPipelineWorker.resetPoisonedChain(application)
        AnalysisWorker.cancel(application)
        com.renyxin.localalbum.data.worker.ThumbnailWorker.cancelBackground(application)
        com.renyxin.localalbum.data.worker.EnhancementHandoffWorker.cancel(application)
        com.renyxin.localalbum.data.worker.RecommendationRefreshWorker.cancel(application)
        // Persist the user pause in Room as well so a process restart cannot interpret this
        // action as core preemption and silently resume it.
        viewModelScope.launch {
            repository.pausePipelineByUser()
            // 清理在途单文件回调可能尾随写回的进度与通知
            progressManager?.reset()
            ScanServiceController.clearEnhancementProgress(application)
        }
    }

    /** 用户恢复被暂停的流水线（核心扫描 + 后台分析）。 */
    fun resumePipeline() {
        _corePauseRequested.value = false
        CoreScanPausePrefs.setRequested(application, false)
        AnalysisResumePrefs.setUserPaused(application, false)
        viewModelScope.launch { repository.resumePipelineByUser() }
    }

    private val _corePauseRequested = MutableStateFlow(
        AnalysisResumePrefs.isUserPaused(application) || CoreScanPausePrefs.isRequested(application),
    )
    val corePauseRequested: StateFlow<Boolean> = combine(
        _corePauseRequested,
        isPipelinePaused,
    ) { localRequested, persistedPaused ->
        localRequested || persistedPaused
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        AnalysisResumePrefs.isUserPaused(application) || CoreScanPausePrefs.isRequested(application),
    )

    /** 进入设置页时刷新持久暂停标记（无活动运行行时"继续扫描"按钮的唯一依据）。 */
    fun refreshCorePauseRequested() {
        viewModelScope.launch {
            _corePauseRequested.value =
                repository.isCorePauseRequested() || repository.isAnalysisUserPaused()
        }
    }

    /**
     * 取消指定的任务（按 taskId）。
     *
     * @param taskId 要取消的任务 ID（当前管道模型下，取消任一任务等同于取消整个扫描 Job）
     */

    fun rescan() {
        android.util.Log.i("AlbumViewModel", "rescan: 用户触发扫描检查")
        _corePauseRequested.value = false
        CoreScanPausePrefs.setRequested(application, false)
        AnalysisResumePrefs.setUserPaused(application, false)
        // 首次点击会持久授权初始遍历；已有 baseline 后仍只唤醒持久 journal。
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            repository.rescan()
        }
    }

    /**
     * 用户确认后的唯一完整根目录遍历入口。
     * 请求只写入持久控制面；若缩略图或 AI 正在运行，将在当前阶段完整收敛后启动。
     */
    fun requestFullRebuild() {
        android.util.Log.i("AlbumViewModel", "requestFullRebuild: 用户确认完整重建")
        _corePauseRequested.value = false
        CoreScanPausePrefs.setRequested(application, false)
        AnalysisResumePrefs.setUserPaused(application, false)
        viewModelScope.launch {
            repository.requestFullRebuild()
        }
    }

    fun retryFailedThumbnails() {
        viewModelScope.launch {
            _thumbnailRetryState.value = FailedTaskRetryState.Running
            _thumbnailRetryState.value = runCatching {
                repository.retryFailedThumbnails()
            }.fold(
                onSuccess = { result ->
                    if (result.admitted) {
                        FailedTaskRetryState.Completed(result)
                    } else {
                        FailedTaskRetryState.Failed(RETRY_NOT_ADMITTED_MESSAGE)
                    }
                },
                onFailure = { FailedTaskRetryState.Failed(it.message ?: "重试失败") },
            )
        }
    }

    fun retryFailedAnalysis() {
        viewModelScope.launch {
            _analysisRetryState.value = FailedTaskRetryState.Running
            _analysisRetryState.value = runCatching {
                repository.retryFailedAnalysis()
            }.fold(
                onSuccess = { result ->
                    if (result.admitted) {
                        FailedTaskRetryState.Completed(result)
                    } else {
                        FailedTaskRetryState.Failed(RETRY_NOT_ADMITTED_MESSAGE)
                    }
                },
                onFailure = { FailedTaskRetryState.Failed(it.message ?: "重试失败") },
            )
        }
    }

    /** Retries failed handoff rows by converting them into user-owned queues. */
    fun retryFailedEnhancementOutbox() {
        viewModelScope.launch {
            _enhancementOutboxRetryState.value = EnhancementOutboxRetryState.Running
            _enhancementOutboxRetryState.value = runCatching {
                repository.retryFailedEnhancementOutbox()
            }.fold(
                onSuccess = { result ->
                    if (result.admitted) {
                        EnhancementOutboxRetryState.Completed(result)
                    } else {
                        EnhancementOutboxRetryState.Failed(RETRY_NOT_ADMITTED_MESSAGE)
                    }
                },
                onFailure = { EnhancementOutboxRetryState.Failed(it.message ?: "重试失败") },
            )
        }
    }

    /**
     * 强制对全部已有媒体重新执行 AI 分析管道。
     * 用于从旧版本升级后已有数据但无分析结果的场景。
     */
    fun forceReanalyzeAll() {
        // 修复：同样赋值给 scanJob，支持取消并避免与 rescan 并发
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            // 此调用只原子创建持久任务；人物结果由 Room Flow 随 Face Stage 提交自动刷新。
            repository.forceReanalyzeAll()
        }
    }

    fun restoreFromDbIfNeeded() {
        viewModelScope.launch { repository.restoreFromDbIfNeeded() }
    }

    fun findAlbumById(id: String): Album? = repository.findAlbumById(id)

    /**
     * 目录详情 Paging 流按查询缓存：从查看器返回时 collectAsLazyPagingItems 重新收集的是
     * 同一 cachedIn 流，缓存重放让 itemCount 不归零，SaveableStateProvider 恢复的
     * LazyGridState 才不会被空数据早退销毁（时间线 pagedMedia 单例流即此模式）。
     */
    private val directoryMediaFlows =
        android.util.LruCache<DirectoryMediaQuery, Flow<PagingData<MediaItem>>>(DIRECTORY_FLOW_CACHE_SIZE)

    fun pagedMediaForDirectory(query: DirectoryMediaQuery): Flow<PagingData<MediaItem>> =
        directoryMediaFlows.get(query)
            ?: repository.pagedMediaForDirectory(query)
                .cachedIn(viewModelScope)
                .also { flow -> directoryMediaFlows.put(query, flow) }

    fun deleteMediaItems(paths: List<String>) {
        viewModelScope.launch { repository.deleteMediaItems(paths) }
    }

    suspend fun getAllTrashedPaths(): List<String> = repository.getAllTrashedPaths()

    sealed interface TrashOperationState {
        data object Idle : TrashOperationState
        data class Running(val operation: String) : TrashOperationState
        data class Completed(val message: String) : TrashOperationState
        data class Failed(val message: String) : TrashOperationState
    }

    private val _trashOperationState = MutableStateFlow<TrashOperationState>(TrashOperationState.Idle)
    val trashOperationState: StateFlow<TrashOperationState> = _trashOperationState.asStateFlow()

    fun permanentlyDelete(paths: List<String>) {
        if (_trashOperationState.value is TrashOperationState.Running) return
        viewModelScope.launch {
            _trashOperationState.value = TrashOperationState.Running("正在永久删除")
            _trashOperationState.value = runCatching { repository.permanentlyDelete(paths) }
                .fold(::deletionResultState) { error ->
                    TrashOperationState.Failed(error.message ?: "永久删除失败")
                }
        }
    }

    fun restoreFromTrash(paths: List<String>) {
        if (_trashOperationState.value is TrashOperationState.Running) return
        viewModelScope.launch {
            _trashOperationState.value = TrashOperationState.Running("正在恢复")
            _trashOperationState.value = runCatching {
                repository.restoreFromTrash(paths)
                TrashOperationState.Completed("已恢复 ${paths.distinct().size} 项")
            }.getOrElse { error -> TrashOperationState.Failed(error.message ?: "恢复失败") }
        }
    }

    fun clearTrash() {
        if (_trashOperationState.value is TrashOperationState.Running) return
        viewModelScope.launch {
            _trashOperationState.value = TrashOperationState.Running("正在清空回收站")
            _trashOperationState.value = runCatching { repository.clearTrash() }
                .fold(::deletionResultState) { error ->
                    TrashOperationState.Failed(error.message ?: "清空回收站失败")
                }
        }
    }

    fun consumeTrashOperationResult() {
        if (_trashOperationState.value !is TrashOperationState.Running) {
            _trashOperationState.value = TrashOperationState.Idle
        }
    }

    // ---- 失败任务裁决 ----

    sealed interface FailedTaskOperationState {
        data object Idle : FailedTaskOperationState
        data class Running(val operation: String) : FailedTaskOperationState
        data class Completed(val message: String) : FailedTaskOperationState
        data class Failed(val message: String) : FailedTaskOperationState
    }

    private val _failedTaskOperationState =
        MutableStateFlow<FailedTaskOperationState>(FailedTaskOperationState.Idle)
    val failedTaskOperationState: StateFlow<FailedTaskOperationState> =
        _failedTaskOperationState.asStateFlow()

    /** 失败任务清单（大概率是损坏文件），仅未被裁决过的文件可见。 */
    val failedTaskItems: StateFlow<List<com.renyxin.localalbum.core.model.FailedTaskItem>> =
        repository.failedTaskItems
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 忽略：标记损坏并终止任务，文件保留在图库中不再参与增强。 */
    fun ignoreFailedTaskFiles(paths: List<String>) {
        if (_failedTaskOperationState.value is FailedTaskOperationState.Running) return
        viewModelScope.launch {
            _failedTaskOperationState.value = FailedTaskOperationState.Running("正在忽略")
            _failedTaskOperationState.value = runCatching {
                repository.ignoreFailedTaskFiles(paths)
                FailedTaskOperationState.Completed("已忽略 ${paths.distinct().size} 个文件的失败任务")
            }.getOrElse { error ->
                FailedTaskOperationState.Failed(error.message ?: "忽略失败")
            }
        }
    }

    /** 删除：移入回收站（可恢复）并终止任务。 */
    fun deleteFailedTaskFiles(paths: List<String>) {
        if (_failedTaskOperationState.value is FailedTaskOperationState.Running) return
        viewModelScope.launch {
            _failedTaskOperationState.value = FailedTaskOperationState.Running("正在移入回收站")
            _failedTaskOperationState.value = runCatching {
                repository.deleteFailedTaskFiles(paths)
                FailedTaskOperationState.Completed("已将 ${paths.distinct().size} 个文件移入回收站")
            }.getOrElse { error ->
                FailedTaskOperationState.Failed(error.message ?: "移入回收站失败")
            }
        }
    }

    fun consumeFailedTaskOperationResult() {
        if (_failedTaskOperationState.value !is FailedTaskOperationState.Running) {
            _failedTaskOperationState.value = FailedTaskOperationState.Idle
        }
    }

    private fun deletionResultState(result: TrashOperationResult): TrashOperationState = when {
        result.requested == 0 -> TrashOperationState.Completed("没有需要删除的项目")
        result.failed == 0 -> TrashOperationState.Completed("已永久删除 ${result.completed} 项")
        result.completed == 0 -> TrashOperationState.Failed(
            // Android 13+ 无"文件管理权限"可授予（MANAGE_EXTERNAL_STORAGE 已随 targetSdk 失效），
            // 如实指出可行出路而不是指向不存在的开关。
            "未能删除 ${result.failed} 项：文件不在系统媒体库或被系统拒绝，请用系统文件管理器删除",
        )
        else -> TrashOperationState.Completed(
            "已删除 ${result.completed} 项，${result.failed} 项无法直接删除，保留在回收站",
        )
    }

    // ---- 语义搜索 (Phase 4.1) ----

    /** 语义搜索结果（含相似度评分） */
    val semanticSearchResults: StateFlow<List<SemanticSearchResult>> = repository.semanticSearchResults

    /** 语义搜索状态（区分无匹配与模型/索引问题） */
    val semanticSearchState: StateFlow<SemanticSearchState> = repository.semanticSearchState

    /** 最近一次已完成的语义查询词（供查看器返回与建议词点击去重防闪白） */
    val lastSemanticQuery: StateFlow<String> = repository.lastSemanticQuery

    /** 是否处于语义搜索模式 */
    private val _isSemanticMode = MutableStateFlow(false)
    val isSemanticMode: StateFlow<Boolean> = _isSemanticMode.asStateFlow()

    /** 是否仅按视觉语义检索（跳过 FTS4 关键词融合，减少目录名/宽泛标签干扰） */
    private val _semanticVisualOnly = MutableStateFlow(false)
    val semanticVisualOnly: StateFlow<Boolean> = _semanticVisualOnly.asStateFlow()

    /** 当前进行中的语义搜索任务；新查询或清理时立即取消旧任务防止慢结果覆盖新查询 */
    private var semanticSearchJob: Job? = null

    /** 切换语义搜索模式 */
    fun setSemanticMode(enabled: Boolean) {
        _isSemanticMode.value = enabled
        if (!enabled) {
            clearSemanticSearch()
        }
    }

    /** 切换智能混合 / 纯视觉检索策略，若有活跃查询立即重搜 */
    fun setSemanticVisualOnly(visualOnly: Boolean) {
        if (_semanticVisualOnly.value == visualOnly) return
        _semanticVisualOnly.value = visualOnly
        val activeQuery = lastSemanticQuery.value.trim()
        if (_isSemanticMode.value && activeQuery.isNotBlank()) {
            semanticSearch(activeQuery)
        }
    }

    /** 执行语义搜索（自然语言查询） */
    fun semanticSearch(query: String) {
        semanticSearchJob?.cancel()
        val visualOnly = _semanticVisualOnly.value
        semanticSearchJob = viewModelScope.launch { repository.semanticSearch(query, visualOnly = visualOnly) }
    }

    fun clearSemanticSearch() {
        semanticSearchJob?.cancel()
        semanticSearchJob = null
        repository.clearSemanticSearch()
    }

    /** 加载语义搜索索引统计 */

    fun toggleFavorite(path: String) {
        viewModelScope.launch { repository.toggleFavorite(path) }
    }

    fun batchSetFavorite(paths: List<String>, favorite: Boolean) {
        viewModelScope.launch { repository.batchSetFavorite(paths, favorite) }
    }

    fun updateAlbumCover(albumId: String, coverPath: String) {
        viewModelScope.launch { repository.updateAlbumCover(albumId, coverPath) }
    }

    /** 排序模式变更后重建相册树 */
    fun rebuildAlbumTree() {
        viewModelScope.launch { repository.loadFromDb() }
    }

    // ---- 重复照片管理 ----

    /** 只观察 active generation 的有限持久结果窗口。 */
    val duplicateGroups: StateFlow<List<DuplicateGroup>> = repository.observeDuplicateGroups(limit = 50)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val duplicateMaintenanceRun: StateFlow<MaintenanceRunEntity?> = repository.duplicateMaintenanceRun
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val isDuplicateLoading: StateFlow<Boolean> = duplicateMaintenanceRun
        .map { it?.status == MaintenanceRunEntity.STATUS_RUNNING || it?.status == MaintenanceRunEntity.STATUS_FINALIZING }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** 调度唯一离线维护任务；调用立即返回。 */
    fun loadDuplicateGroups() = repository.startDuplicateMaintenance()

    /** 加载某个重复组内的完整媒体项 */

    /** "保留一项删除其余" */
    fun keepOneDeleteRest(groupId: String, keepPath: String? = null) {
        viewModelScope.launch { repository.keepOneDeleteRest(groupId, keepPath) }
    }

    // ---- 相似照片与连拍优选 (Phase 3) ----

    private val _similarPhotoGroups = MutableStateFlow<List<com.renyxin.localalbum.core.analysis.SimilarPhotoGrouper.SimilarGroup>>(emptyList())
    val similarPhotoGroups: StateFlow<List<com.renyxin.localalbum.core.analysis.SimilarPhotoGrouper.SimilarGroup>> =
        _similarPhotoGroups.asStateFlow()

    private val _isSimilarLoading = MutableStateFlow(false)
    val isSimilarLoading: StateFlow<Boolean> = _isSimilarLoading.asStateFlow()

    fun loadSimilarPhotoGroups() {
        if (_isSimilarLoading.value) return
        viewModelScope.launch {
            _isSimilarLoading.value = true
            try {
                _similarPhotoGroups.value = repository.loadSimilarPhotoGroups()
            } finally {
                _isSimilarLoading.value = false
            }
        }
    }

    fun keepBestDeleteSimilar(
        group: com.renyxin.localalbum.core.analysis.SimilarPhotoGrouper.SimilarGroup,
        keepPath: String,
    ) {
        val toDelete = group.filePaths.filter { it != keepPath }
        if (toDelete.isEmpty()) return
        viewModelScope.launch {
            repository.deleteMediaItems(toDelete)
            _similarPhotoGroups.value = _similarPhotoGroups.value.filterNot { it.groupId == group.groupId }
        }
    }

    // ---- 查看器按需 AI 工具 (Phase 3 & 5) ----

    suspend fun findSimilarMedia(filePath: String, topK: Int = 30): List<MediaItem> =
        repository.findSimilarMedia(filePath, topK)

    suspend fun recognizeOcrOnDemand(filePath: String): String? =
        repository.recognizeOcrOnDemand(filePath)

    suspend fun getFacesForPhoto(filePath: String): List<com.renyxin.localalbum.data.repo.PhotoFaceInfo> =
        repository.getFacesForPhoto(filePath)

    // ---- 人脸聚类管理 (Phase 3.3 / Phase 4) ----

    /** Room invalidation drives every Face Stage batch directly into the people screen. */
    val faceClusters: StateFlow<List<FaceCluster>> = repository.faceClusters
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hiddenFaceClusters: StateFlow<List<FaceCluster>> = repository.hiddenFaceClusters
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val faceStats: StateFlow<FaceStats> = repository.faceStats
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FaceStats())

    /** 为聚类命名（人物名称）；双写事务提交后 Room Flow 自动更新卡片，并同步 FTS。 */
    fun setPersonName(clusterId: String, name: String?) {
        viewModelScope.launch { repository.setPersonName(clusterId, name) }
    }

    /** 为人物聚类添加多身份标签/别名（同步 FTS 与便携库 delta）。 */
    fun addPersonIdentityTag(clusterId: String, tagName: String) {
        viewModelScope.launch { repository.addPersonIdentityTag(clusterId, tagName) }
    }

    /** 移除人物聚类的身份标签/别名（写入 tombstone 并同步 FTS 与便携库 delta）。 */
    fun removePersonIdentityTag(clusterId: String, tagName: String) {
        viewModelScope.launch { repository.removePersonIdentityTag(clusterId, tagName) }
    }

    /** 读取指定文件在 `feature_store` 中某插件的 JSON 载荷。 */
    suspend fun getFeatureStoreDataJson(filePath: String, pluginId: String): String? =
        repository.getFeatureStoreDataJson(filePath, pluginId)

    /** 隐藏/恢复显示人物聚类。 */
    fun setFaceClusterHidden(clusterId: String, hidden: Boolean) {
        viewModelScope.launch { repository.setFaceClusterHidden(clusterId, hidden) }
    }

    /** 合并两个人物聚类（source 合并进 target）。 */
    fun mergeFaceClusters(sourceClusterId: String, targetClusterId: String) {
        viewModelScope.launch { repository.mergeFaceClusters(sourceClusterId, targetClusterId) }
    }

    /** 将指定照片从当前人物移除（修正误聚）。 */
    fun removePhotoFromFaceCluster(clusterId: String, filePath: String) {
        viewModelScope.launch { repository.removePhotoFromFaceCluster(clusterId, filePath) }
    }

    /** 读取相似人物合并建议（有界原型计算）。 */
    suspend fun loadFaceMergeSuggestions(): List<com.renyxin.localalbum.data.repo.FaceMergeSuggestion> =
        repository.getFaceMergeSuggestions()

    /** 仅启动显式人物原型维护，不触发图片全量重分析。 */
    fun maintainFaceClusters() = repository.startFaceClusterMaintenance()

    // ---- 按阶段重建（分析维护页） ----

    data class AnalysisStageTarget(
        val stageId: String,
        val displayName: String,
        val modelVersion: Int,
    )

    sealed interface StageRerunState {
        data object Idle : StageRerunState
        data class Running(val stageId: String) : StageRerunState
        data class Completed(val stageId: String, val queued: Int) : StageRerunState
        data class Failed(val stageId: String, val message: String) : StageRerunState
    }

    private val _stageRerunState = MutableStateFlow<StageRerunState>(StageRerunState.Idle)
    val stageRerunState: StateFlow<StageRerunState> = _stageRerunState.asStateFlow()

    private val _analysisStageTargets =
        MutableStateFlow<List<AnalysisStageTarget>>(emptyList())
    val analysisStageTargets: StateFlow<List<AnalysisStageTarget>> =
        _analysisStageTargets.asStateFlow()

    fun loadAnalysisStageTargets() {
        viewModelScope.launch {
            runCatching { repository.analysisStageRerunTargets() }
                .onSuccess { targets ->
                    _analysisStageTargets.value = targets.map {
                        AnalysisStageTarget(it.stageId, it.displayName, it.modelVersion)
                    }
                }
        }
    }

    /** 仅重跑单个分析阶段（用户优先级任务，不动其他阶段与检查点）。 */
    fun rerunAnalysisStage(stageId: String) {
        if (_stageRerunState.value is StageRerunState.Running) return
        viewModelScope.launch {
            _stageRerunState.value = StageRerunState.Running(stageId)
            _stageRerunState.value = runCatching {
                StageRerunState.Completed(stageId, repository.rerunAnalysisStage(stageId))
            }.getOrElse { error ->
                StageRerunState.Failed(stageId, error.message ?: "重跑任务创建失败")
            }
        }
    }

    fun consumeStageRerunResult() {
        if (_stageRerunState.value !is StageRerunState.Running) {
            _stageRerunState.value = StageRerunState.Idle
        }
    }

    /** 导出/导入操作状态 */
    sealed interface BackupState {
        data object Idle : BackupState
        data class InProgress(val message: String) : BackupState
        data class Success(val message: String) : BackupState
        data class Error(val message: String) : BackupState
    }

    private val _backupState = MutableStateFlow<BackupState>(BackupState.Idle)
    val backupState: StateFlow<BackupState> = _backupState.asStateFlow()

    /**
     * 导出数据库为 JSON 文件（Phase 4.2）。
     *
     * @param outputFile 目标文件路径
     */

    /**
     * 导入数据库 JSON 文件（Phase 4.2）。
     * 覆盖式恢复，导入后自动重建相册树。
     *
     * @param inputFile 导出的 JSON 文件
     */

    /** 校验导入文件格式（不执行实际导入） */

    /** 重置备份状态为空闲 */

    // ---- SAF 自定义路径导入/导出（Phase 改进） ----

    /** 待确认导入的临时文件信息（确认文案 -> 临时文件绝对路径），null 表示无待确认导入。 */
    private val _pendingImport = MutableStateFlow<Pair<String, String?>?>(null)
    val pendingImport: StateFlow<Pair<String, String?>?> = _pendingImport.asStateFlow()

    /**
     * 导出数据库到用户通过 SAF 选择的目标 Uri。
     * 直接向目标 OutputStream 流式写出 ZIP，不在 `cacheDir` 落盘整份 `.zip` 副本。
     */
    fun exportDatabaseToUri(context: android.content.Context, uri: android.net.Uri) {
        viewModelScope.launch {
            _backupState.value = BackupState.InProgress("正在流式导出数据库…")
            try {
                val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        repository.exportDatabaseToStream(
                            outputStream = out,
                            scratchParentDir = context.cacheDir,
                        )
                    }
                }
                if (result == null) {
                    _backupState.value = BackupState.Error("无法写入目标位置")
                    return@launch
                }
                if (!result.success) {
                    _backupState.value = BackupState.Error(result.errorMessage ?: "导出失败")
                    return@launch
                }
                _backupState.value = BackupState.Success(
                    "导出成功：${result.mediaCount} 条媒体, ${result.faceCount} 张人脸, " +
                        "${result.embeddingCount} 条嵌入 (${result.fileSizeBytes / 1024}KB)",
                )
            } catch (e: Exception) {
                _backupState.value = BackupState.Error("导出失败: ${e.message}")
            }
        }
    }

    fun exportPortableArchiveToUri(
        context: android.content.Context,
        uri: android.net.Uri,
        scope: com.renyxin.localalbum.data.backup.PortableArchiveExporter.ExportScope =
            com.renyxin.localalbum.data.backup.PortableArchiveExporter.ExportScope.All,
        includeOriginals: Boolean = false,
    ) {
        viewModelScope.launch {
            _backupState.value = BackupState.InProgress("正在流式导出便携分片归档…")
            try {
                val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        repository.exportPortableArchiveStreaming(
                            outputStream = out,
                            scope = scope,
                            includeOriginals = includeOriginals,
                        )
                    }
                }
                if (result == null) {
                    _backupState.value = BackupState.Error("无法写入目标位置")
                } else if (!result.success) {
                    _backupState.value = BackupState.Error(result.errorMessage ?: "导出便携归档失败")
                } else {
                    _backupState.value = BackupState.Success(
                        "便携归档导出成功：${result.mediaCount} 条媒体, ${result.embeddingCount} 条嵌入, " +
                            "${result.shardCount} 个分片 (${result.totalBytesWritten / 1024}KB)",
                    )
                }
            } catch (e: Exception) {
                _backupState.value = BackupState.Error("便携归档导出失败: ${e.message}")
            }
        }
    }

    fun mergePortableArchiveFromUri(
        context: android.content.Context,
        uri: android.net.Uri,
        rootMapping: Map<String, String> = emptyMap(),
    ) {
        viewModelScope.launch {
            _backupState.value = BackupState.InProgress("正在合并便携归档…")
            try {
                val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { inp ->
                        repository.mergePortableArchiveFromStream(
                            inputStream = inp,
                            rootMapping = rootMapping,
                        )
                    }
                }
                if (result == null) {
                    _backupState.value = BackupState.Error("无法读取所选归档")
                } else if (!result.success) {
                    _backupState.value = BackupState.Error(result.errorMessage ?: "合并便携归档失败")
                } else {
                    _backupState.value = BackupState.Success(
                        "非破坏合并成功：${result.mergedMediaCount} 条媒体, " +
                            "${result.mergedEmbeddingCount} 条嵌入, ${result.mergedAlbumCount} 个相册",
                    )
                }
            } catch (e: Exception) {
                _backupState.value = BackupState.Error("合并失败: ${e.message}")
            }
        }
    }

    fun coldArchiveLocalPathsToVolume(
        localPaths: List<String>,
        targetLibraryId: String,
        targetSubdir: String,
        cleanupPolicy: com.renyxin.localalbum.core.portable.ColdArchiveMigrator.LocalCleanupPolicy,
    ) {
        viewModelScope.launch {
            _backupState.value = BackupState.InProgress("正在执行手机→外置卷冷归档迁移…")
            val result = repository.coldArchiveToVolume(
                localPaths = localPaths,
                targetLibraryId = targetLibraryId,
                targetSubdir = targetSubdir,
                cleanupPolicy = cleanupPolicy,
            )
            _backupState.value = if (result.deniedReadOnly) {
                BackupState.Error(result.errorMessage ?: "目标外置卷只读，无法冷归档")
            } else if (!result.success && result.migratedCount == 0) {
                BackupState.Error(result.errorMessage ?: "冷归档迁移失败")
            } else {
                BackupState.Success(
                    "冷归档完成：已迁移 ${result.migratedCount} 项" +
                        if (result.failedPaths.isNotEmpty()) "，失败 ${result.failedPaths.size} 项" else "",
                )
            }
        }
    }

    /**
     * 统一「导入 / 恢复」入口：按 ZIP 首个关键条目自动判别格式。
     * - 含 `.localalbum/` 便携索引 → 走流式无损合并（[mergePortableArchiveFromUri]），不覆盖已有数据；
     * - 否则（整库 ZIP 备份或历史 JSON 备份）→ 走校验 + 覆盖恢复确认（[prepareImportFromUri]）。
     */
    fun importOrMergeBackupFromUri(context: android.content.Context, uri: android.net.Uri) {
        viewModelScope.launch {
            _backupState.value = BackupState.InProgress("正在识别备份格式…")
            val isPortable = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { detectPortableArchiveUri(context, uri) }.getOrDefault(false)
            }
            if (isPortable) {
                mergePortableArchiveFromUri(context = context, uri = uri)
            } else {
                prepareImportFromUri(context = context, uri = uri)
            }
        }
    }

    private fun detectPortableArchiveUri(context: android.content.Context, uri: android.net.Uri): Boolean {
        val raw = context.contentResolver.openInputStream(uri) ?: return false
        java.io.BufferedInputStream(raw).use { bis ->
            bis.mark(4)
            val b0 = bis.read()
            val b1 = bis.read()
            if (b0 != 0x50 || b1 != 0x4B) return false
            bis.reset()
            java.util.zip.ZipInputStream(bis).use { zis ->
                var inspected = 0
                while (inspected < 32) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name.trimStart('/')
                    if (name.startsWith(".localalbum/")) return true
                    if (name == "manifest.json" || name == "backup_manifest.json") return false
                    inspected++
                }
            }
        }
        return false
    }

    /**
     * 从用户通过 SAF 选择的 Uri 读取导入文件，校验后置为待确认状态（不立即导入）。
     */
    fun prepareImportFromUri(context: android.content.Context, uri: android.net.Uri) {
        viewModelScope.launch {
            _backupState.value = BackupState.InProgress("正在读取文件…")
            // 固定 .zip 后缀不影响内容探测；导入器以 ZIP 文件头而非扩展名判别格式。
            val temp = java.io.File(context.cacheDir, "localalbum_import_tmp.zip")
            try {
                val opened = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { inp ->
                        temp.outputStream().use { inp.copyTo(it) }
                        true
                    } ?: false
                }
                if (!opened) {
                    _backupState.value = BackupState.Error("无法读取所选文件")
                    return@launch
                }
                val (counts, error) = repository.validateImportFile(temp)
                if (error != null) {
                    _backupState.value = BackupState.Error("文件格式错误: $error")
                    temp.delete()
                    return@launch
                }
                val mc = counts?.optInt("media", 0) ?: 0
                val fc = counts?.optInt("faces", 0) ?: 0
                val ec = counts?.optInt("embeddings", 0) ?: 0
                _backupState.value = BackupState.Idle
                _pendingImport.value =
                    "即将导入：$mc 条媒体, $fc 张人脸, $ec 条嵌入。当前数据将被覆盖！" to temp.absolutePath
            } catch (e: Exception) {
                _backupState.value = BackupState.Error("读取失败: ${e.message}")
                temp.delete()
            }
        }
    }

    /** 确认执行待确认的导入。 */
    fun confirmImport(tempPath: String) {
        viewModelScope.launch {
            _pendingImport.value = null
            _backupState.value = BackupState.InProgress("正在导入数据库…")
            val temp = java.io.File(tempPath)
            val result = repository.importDatabase(temp)
            temp.delete()
            _backupState.value = if (result.success) {
                BackupState.Success(
                    "导入成功：${result.mediaCount} 条媒体, ${result.faceCount} 张人脸, " +
                        "${result.embeddingCount} 条嵌入",
                )
            } else {
                BackupState.Error(result.errorMessage ?: "导入失败")
            }
        }
    }

    private companion object {
        const val RETRY_NOT_ADMITTED_MESSAGE = "当前流水线阶段尚未结束，请稍后重试"
        const val DIRECTORY_FLOW_CACHE_SIZE = 16
    }

    /** 取消待确认的导入，清理临时文件。 */
    fun cancelImport() {
        _pendingImport.value?.second?.let { java.io.File(it).delete() }
        _pendingImport.value = null
    }

    // ---- 推荐刷新 ----

    /**
     * 刷新精选推荐列表。
     * 从全量推荐池中取下一批未展示的推荐，保证每次刷新内容不同。
     * 当所有推荐都展示完毕后自动重新打乱循环。
     */
    fun refreshRecommendations() {
        viewModelScope.launch { repository.refreshRecommendations() }
    }

    fun refreshDiscovery(incrementEpoch: Boolean = true) {
        viewModelScope.launch { repository.refreshDiscovery(incrementEpoch = incrementEpoch) }
    }

    fun loadMoreDiscovery() {
        viewModelScope.launch { repository.loadMoreDiscovery() }
    }

    fun setRecommendationQuadrant(x: Float, y: Float) {
        viewModelScope.launch { repository.setRecommendationQuadrant(x, y) }
    }

    fun setRecommendationHideUtilityMedia(hide: Boolean) {
        viewModelScope.launch { repository.setRecommendationHideUtilityMedia(hide) }
    }

    fun setRecommendationMediaFilter(filter: com.renyxin.localalbum.core.recommendation.DiscoveryMediaFilter) {
        viewModelScope.launch { repository.setRecommendationMediaFilter(filter) }
    }

    fun recordViewerVisit(
        filePath: String,
        rawDwellMs: Long,
        videoWatchRatio: Float = 0f,
        zoomed: Boolean = false,
    ) {
        viewModelScope.launch {
            repository.recordViewerVisit(filePath, rawDwellMs, videoWatchRatio, zoomed)
        }
    }

    fun recordDiscoveryExposure(filePath: String) {
        repository.recordDiscoveryExposure(filePath)
    }

    fun flushDiscoveryExposures() {
        viewModelScope.launch { repository.flushDiscoveryExposures() }
    }

    fun dislikeMedia(filePath: String) {
        viewModelScope.launch { repository.dislikeMedia(filePath) }
    }

    fun undoDislikeMedia(filePath: String) {
        viewModelScope.launch { repository.undoDislikeMedia(filePath) }
    }

    fun clearRecommendationHistory() {
        viewModelScope.launch { repository.clearRecommendationHistory() }
    }

    // ---- 自定义多级虚拟相册 CRUD & 批量归类 ----

    fun createCustomAlbum(name: String, parentId: Long? = null, onCreated: (Long?) -> Unit = {}) {
        viewModelScope.launch {
            val id = repository.createCustomAlbum(name, parentId)
            onCreated(id)
        }
    }

    fun renameCustomAlbum(albumId: Long, newName: String) {
        viewModelScope.launch { repository.renameCustomAlbum(albumId, newName) }
    }

    fun moveCustomAlbum(albumId: Long, newParentId: Long?, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val ok = repository.moveCustomAlbum(albumId, newParentId)
            onResult(ok)
        }
    }

    fun deleteCustomAlbum(albumId: Long) {
        viewModelScope.launch { repository.deleteCustomAlbum(albumId) }
    }

    fun addMediaToCustomAlbum(albumId: Long, filePaths: List<String>) {
        viewModelScope.launch { repository.addMediaToCustomAlbum(albumId, filePaths) }
    }

    fun removeMediaFromCustomAlbum(
        albumId: Long,
        filePaths: List<String>,
        includeSubAlbums: Boolean = false,
    ) {
        viewModelScope.launch { repository.removeMediaFromCustomAlbum(albumId, filePaths, includeSubAlbums) }
    }

    fun moveMediaBetweenCustomAlbums(
        fromAlbumId: Long,
        toAlbumId: Long,
        filePaths: List<String>,
        includeSubAlbums: Boolean = false,
    ) {
        viewModelScope.launch {
            repository.moveMediaBetweenCustomAlbums(fromAlbumId, toAlbumId, filePaths, includeSubAlbums)
        }
    }

    suspend fun getBatchCustomAlbumStates(
        filePaths: List<String>,
    ): Map<Long, com.renyxin.localalbum.core.model.BatchSelectionState> =
        repository.getBatchCustomAlbumStates(filePaths)

    fun applyBatchCustomAlbumChanges(
        filePaths: List<String>,
        addedAlbumIds: Set<Long>,
        removedAlbumIds: Set<Long>,
    ) {
        viewModelScope.launch {
            repository.applyBatchCustomAlbumChanges(filePaths, addedAlbumIds, removedAlbumIds)
        }
    }

    // ---- 用户自定义标签 CRUD & 批量打标 ----

    suspend fun createOrGetUserTag(
        rawName: String,
        colorHex: String? = null,
        pinned: Boolean = false,
    ): com.renyxin.localalbum.data.db.entity.UserTagEntity? =
        repository.createOrGetUserTag(rawName, colorHex, pinned)

    fun updateUserTag(
        tagId: Long,
        newName: String,
        colorHex: String?,
        pinned: Boolean,
        onResult: (Boolean) -> Unit = {},
    ) {
        viewModelScope.launch {
            val ok = repository.updateUserTag(tagId, newName, colorHex, pinned)
            onResult(ok)
        }
    }

    suspend fun updateUserTagAndAwait(
        tagId: Long,
        newName: String,
        colorHex: String?,
        pinned: Boolean,
    ): Boolean = repository.updateUserTag(tagId, newName, colorHex, pinned)

    fun setUserTagPinned(tagId: Long, pinned: Boolean) {
        viewModelScope.launch { repository.setUserTagPinned(tagId, pinned) }
    }

    fun deleteUserTag(tagId: Long) {
        viewModelScope.launch { repository.deleteUserTag(tagId) }
    }

    fun deleteUserTags(tagIds: List<Long>) {
        if (tagIds.isEmpty()) return
        viewModelScope.launch { repository.deleteUserTags(tagIds) }
    }

    suspend fun getBatchTagStates(
        filePaths: List<String>,
    ): Map<Long, com.renyxin.localalbum.core.model.BatchSelectionState> =
        repository.getBatchTagStates(filePaths)

    fun applyBatchTagChanges(
        filePaths: List<String>,
        addedTagIds: Set<Long>,
        removedTagIds: Set<Long>,
    ) {
        viewModelScope.launch {
            repository.applyBatchTagChanges(filePaths, addedTagIds, removedTagIds)
        }
    }

    fun setVolumeClearThumbsOnDisconnect(libraryId: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.setVolumeClearThumbsOnDisconnect(libraryId, enabled)
        }
    }

    fun disconnectVolume(libraryId: String, clearExternalThumbs: Boolean) {
        viewModelScope.launch {
            repository.disconnectVolume(libraryId, clearExternalThumbs)
        }
    }

    fun removeVolumeCompletely(libraryId: String) {
        viewModelScope.launch {
            repository.removeVolumeCompletely(libraryId)
        }
    }

    fun clearExternalThumbCache(libraryId: String? = null) {
        viewModelScope.launch {
            repository.clearExternalThumbCache(libraryId)
        }
    }

    fun isVolumeChannelWritable(libraryId: String): Boolean =
        repository.isVolumeChannelWritable(libraryId)

    fun probePortableCandidate(
        candidate: com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate,
    ) {
        viewModelScope.launch {
            _probeUiState.value = ProbeUiState.Probing
            try {
                val (result, backend) = repository.probePortableCandidate(candidate)
                _probeUiState.value = ProbeUiState.Result(candidate, result, backend)
            } catch (t: Throwable) {
                _probeUiState.value = ProbeUiState.Error(t.message ?: "探测失败")
            }
        }
    }

    fun claimOrMergePortableCandidate(
        candidate: com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate,
        backend: com.renyxin.localalbum.core.storage.StorageBackend,
        metadata: com.renyxin.localalbum.core.portable.PortableLibraryProbe.LibraryMetadata? = null,
        initializeIfMissing: Boolean = false,
        aliasOverride: String? = null,
    ) {
        viewModelScope.launch {
            val pendingAlias = aliasOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: metadata?.alias?.takeIf { it.isNotBlank() }
                ?: "外置库"
            _probeUiState.value = ProbeUiState.Claiming(pendingAlias)
            try {
                val volume = repository.claimOrMergePortableCandidate(
                    candidate = candidate,
                    backend = backend,
                    metadata = metadata,
                    initializeIfMissing = initializeIfMissing,
                    aliasOverride = aliasOverride,
                    syncInBackground = true,
                )
                _probeUiState.value = ProbeUiState.Claimed(volume)
            } catch (t: Throwable) {
                _probeUiState.value = ProbeUiState.Error(t.message ?: "挂载失败")
            }
        }
    }

    fun clearProbeState() {
        _probeUiState.value = ProbeUiState.Idle
    }

    fun triggerVolumeSyncNow(libraryId: String) {
        viewModelScope.launch {
            repository.triggerVolumeSyncNow(libraryId)
        }
    }

    fun runPortableMobileFallback(libraryId: String) {
        if (_mobileFallbackRunning.value) return
        viewModelScope.launch {
            _mobileFallbackRunning.value = true
            _mobileFallbackStatusMessage.value = null
            try {
                val outcome = repository.runPortableMobileFallback(libraryId)
                _mobileFallbackStatusMessage.value = when {
                    outcome.skippedActiveLease -> outcome.errorMessage ?: "电脑端正在索引，已禁用本机兜底识别"
                    outcome.deniedReadOnly -> outcome.errorMessage ?: "当前挂载为只读，无法写入兜底分析"
                    !outcome.success -> outcome.errorMessage ?: "本机兜底识别失败"
                    else -> "本机兜底识别完成：已处理 ${outcome.processedCount} 项"
                }
            } finally {
                _mobileFallbackRunning.value = false
            }
        }
    }
}
