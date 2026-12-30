package com.renyxin.localalbum.data.repo

import com.renyxin.localalbum.core.analysis.DuplicateAnalyzer

import kotlinx.coroutines.cancel

import android.util.Log
import com.renyxin.localalbum.core.album.AlbumBuilder
import com.renyxin.localalbum.core.index.HybridIndexer
import com.renyxin.localalbum.core.model.Album
import com.renyxin.localalbum.core.model.DirectoryNode
import com.renyxin.localalbum.core.model.DirectoryMediaAnchor
import com.renyxin.localalbum.core.model.FailedTaskKind
import com.renyxin.localalbum.core.model.toItem
import com.renyxin.localalbum.core.model.DirectoryMediaQuery
import com.renyxin.localalbum.core.model.DirectoryMediaQueryMapper
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.recommendation.DiscoveryConfig
import com.renyxin.localalbum.core.recommendation.DiscoveryMediaFilter
import com.renyxin.localalbum.core.recommendation.DiscoveryRecommendationCoordinator
import com.renyxin.localalbum.core.recommendation.DiscoveryState
import com.renyxin.localalbum.core.recommendation.EngagementSignalRecorder
import com.renyxin.localalbum.core.recommendation.NoOpVectorTasteRetriever
import com.renyxin.localalbum.core.recommendation.Recommendation
import com.renyxin.localalbum.core.recommendation.RecommendationDiversifier
import com.renyxin.localalbum.core.recommendation.RecommendationEngine
import com.renyxin.localalbum.core.recommendation.RecommendationFileRotator
import com.renyxin.localalbum.core.recommendation.RecommendationSnapshotStore
import com.renyxin.localalbum.core.recommendation.VectorTasteRetriever
import com.renyxin.localalbum.core.search.FtsQueryBuilder
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.core.search.SemanticSearcher
import com.renyxin.localalbum.data.backup.DatabaseExporter
import com.renyxin.localalbum.data.backup.DatabaseImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.entity.CoreScanState
import com.renyxin.localalbum.data.db.entity.EnhancementState
import com.renyxin.localalbum.data.db.entity.IndexAvailability
import com.renyxin.localalbum.data.db.entity.LibraryPipelineState
import com.renyxin.localalbum.data.db.entity.ScanLifecycle
import com.renyxin.localalbum.data.db.entity.ScanRunEntity
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.FaceClusterSummary
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.DirectorySummary
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.HomeMediaSnapshotEntity
import com.renyxin.localalbum.data.db.entity.MaintenanceRunEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.worker.DuplicateMaintenanceWorker
import com.renyxin.localalbum.data.source.MediaSource
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.data.worker.AnalysisResumePrefs
import com.renyxin.localalbum.data.worker.ScanServiceController
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.room.withTransaction
import androidx.paging.map
import androidx.paging.cachedIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import java.time.Instant

sealed interface ScanState {
    data object Idle : ScanState
    data class Scanning(
        val message: String,
        val processed: Int = 0,
        val total: Int = 0,
    ) : ScanState
    data object Done : ScanState
    data class CheckCompleted(val message: String) : ScanState
    data class Failed(val message: String) : ScanState
}

/** 相册快照与后台媒体校准状态；独立于 AI 分析进度。 */
sealed interface AlbumSyncState {
    data object Restoring : AlbumSyncState
    data object FirstBuild : AlbumSyncState
    data class Checking(val hasCachedAlbums: Boolean) : AlbumSyncState
    data class Updating(
        val hasCachedAlbums: Boolean,
        val processed: Int = 0,
        val total: Int = 0,
    ) : AlbumSyncState
    data class UpToDate(val updatedAtMs: Long) : AlbumSyncState
    data class Paused(val hasCachedAlbums: Boolean) : AlbumSyncState
    data class Failed(val message: String, val hasCachedAlbums: Boolean) : AlbumSyncState
}

data class AlbumStats(
    val totalCount: Int = 0,
    val favoriteCount: Int = 0,
    val trashedCount: Int = 0,
    val sceneTypeCounts: Map<String, Int> = emptyMap(),
)

/**
 * 重复照片组，基于 SHA-256 完全重复检测。
 */
typealias DuplicateGroup = DuplicateAnalyzer.DuplicateGroup

/**
 * 人脸聚类（Phase 3.3），用于人脸相册界面。
 * @param clusterId 聚类 ID
 * @param personName 人物名称（用户命名，未命名时为 null）
 * @param faceCount 该聚类包含的人脸数量
 * @param representativeThumb 代表缩略图路径
 * @param filePaths 该聚类包含的照片路径列表
 */
data class FaceCluster(
    val clusterId: String,
    val personName: String?,
    val faceCount: Int,
    val representativeThumb: String?,
    val filePaths: List<String>,
    val identityTags: List<String> = emptyList(),
    val clusterUuid: String? = null,
)

/**
 * 语义搜索结果（Phase 4.1），用于自然语言搜索界面。
 * @param mediaItem 匹配的媒体项
 * @param similarity 与查询的余弦相似度（0~1）
 */
data class SemanticSearchResult(
    val mediaItem: MediaItem,
    val similarity: Float,
    val initialSeekMs: Long? = null,
    val tier: com.renyxin.localalbum.core.search.SearchMatchTier =
        com.renyxin.localalbum.core.search.SearchMatchTier.HIGH,
    val matchSource: com.renyxin.localalbum.core.search.SearchMatchSource =
        com.renyxin.localalbum.core.search.SearchMatchSource.VISUAL_ONLY,
)

enum class MediaSourceScope {
    ALL,
    LOCAL_ONLY,
    EXTERNAL_ONLY,
}

/** 数据库分页搜索与时间线筛选上下文；所有筛选条件都参与 PagingSource 身份。 */
data class MediaSearchQuery(
    val text: String = "",
    val mediaType: MediaType? = null,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val model: String? = null,
    val mediaDomain: String? = null,
    val aigcModel: String? = null,
    val onlyAigc: Boolean = false,
    val onlyFavorite: Boolean = false,
    val excludeScreenshotsAndDocs: Boolean = false,
    val tagIds: List<Long> = emptyList(),
    val tagMatchAll: Boolean = true,
    val sourceScope: MediaSourceScope = MediaSourceScope.ALL,
) {
    val hasActiveFilters: Boolean
        get() = mediaType != null ||
            startMs != null ||
            endMs != null ||
            model != null ||
            mediaDomain != null ||
            aigcModel != null ||
            onlyAigc ||
            onlyFavorite ||
            excludeScreenshotsAndDocs ||
            tagIds.isNotEmpty() ||
            sourceScope != MediaSourceScope.ALL
}

/**
 * 语义搜索索引统计信息（Phase 4.1）。
 */
data class SemanticStats(
    val totalEmbeddings: Int = 0,
    val modelVersion: Int = 0,
    val embeddingDim: Int = 0,
)

/**
 * 语义搜索状态（用于 UI 区分"无匹配"与"搜索失败"）。
 */
enum class SemanticSearchState {
    /** 空闲 */
    IDLE,
    /** 搜索中 */
    SEARCHING,
    /** 搜索成功，有结果 */
    SUCCESS,
    /** 搜索完成，无匹配 */
    NO_RESULTS,
    /** 语义模型未加载（CLIP 模型加载失败） */
    MODEL_NOT_READY,
    /** 语义索引为空（尚未完成图片分析） */
    NO_INDEX,
    /** 激活的视觉模型已切换，旧向量空间与当前模型不匹配，需重建语义索引 */
    SPACE_MISMATCH,
}

private enum class ScanRequest {
    INCREMENTAL,
    RECONCILIATION,
}

private sealed interface ScanExecutionResult {
    data object Completed : ScanExecutionResult
    data object Deferred : ScanExecutionResult
    data object Skipped : ScanExecutionResult
    data class Failed(val scanId: String?, val error: String) : ScanExecutionResult
}

/**
 * Result of a durable changed-set recovery attempt.
 *
 * [Deferred] is deliberately different from [Failed]: a live lease, retry backoff, or temporarily
 * unavailable scan root is still valid durable work and must remain in Room for a later WorkManager
 * attempt. A failure carries the exact reserved identity so only that run can become terminal after
 * the WorkManager retry budget is exhausted.
 */
/** 单张照片内检测到的人物展示信息（供查看器信息面板显示头像与名称）。 */
data class PhotoFaceInfo(
    val faceId: Long,
    val clusterId: String?,
    val personName: String?,
    val avatarPath: String?,
)

/** 相似人物聚类合并建议（基于 active generation 原型余弦距离）。 */
data class FaceMergeSuggestion(
    val sourceClusterId: String,
    val targetClusterId: String,
    val similarity: Float,
)

internal sealed interface PersistedScanDrainResult {
    data object Completed : PersistedScanDrainResult
    data object Deferred : PersistedScanDrainResult
    data class Failed(val scanId: String?, val error: String) : PersistedScanDrainResult
}

class AlbumRepository(
    private val settingsRepository: SettingsRepository,
    private val mediaDao: MediaDao,
    private val database: AppDatabase? = null,
    private val faceDao: FaceDao? = null,
    private val embeddingDao: EmbeddingDao? = null,
    private val mediaSource: MediaSource = MediaSource(),
    private val albumBuilder: AlbumBuilder = AlbumBuilder(),
    private val recommendationEngine: RecommendationEngine = RecommendationEngine(
        semanticClusterRecommender = embeddingDao?.let {
            com.renyxin.localalbum.core.recommendation.SemanticClusterRecommender(
                embeddingDao = it,
                mediaDao = mediaDao,
                semanticDao = database?.semanticDao(),
            )
        },
    ),
    private val recommendationDiversifier: RecommendationDiversifier = RecommendationDiversifier(),
    private val recommendationFileRotator: RecommendationFileRotator = RecommendationFileRotator(),
    /** 推荐批次快照持久化（null 时退化为纯内存行为，测试用） */
    private val recommendationSnapshotStore: RecommendationSnapshotStore? = null,
    private val hybridIndexer: HybridIndexer? = null,
    private val libraryPipelineCoordinator: LibraryPipelineCoordinator? = null,
    private val thumbnailScheduler: ThumbnailScheduler? = null,
    private val deletionService: PersistentDeletionService? = null,
    private val mediaDeletionCoordinator: MediaDeletionCoordinator? = null,
    private val keywordSearchProfile: KeywordSearchProfile = KeywordSearchProfile.FULL,
    private val semanticSearchEnabled: Boolean = true,
    private val semanticProviderFactory: (() -> com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider?)? = null,
    private val ocrProviderFactory: (() -> com.renyxin.localalbum.core.plugin.capability.OcrProvider?)? = null,
    private val faceProviderFactory: (() -> com.renyxin.localalbum.core.plugin.capability.FaceProvider?)? = null,
    private val allowFaceClusterMaintenance: Boolean = true,
    context: android.content.Context? = null,
    private val customAlbumDao: com.renyxin.localalbum.data.db.dao.CustomAlbumDao? = database?.customAlbumDao(),
    private val userTagDao: com.renyxin.localalbum.data.db.dao.UserTagDao? = database?.userTagDao(),
    private val textCompanionLookup: com.renyxin.localalbum.core.plugin.modelimport.TextCompanionLookup? = null,
    private val videoSegmentEmbeddingDao: com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao? = database?.videoSegmentEmbeddingDao(),
    private val externalShareCache: com.renyxin.localalbum.core.storage.ExternalShareCache? = null,
    private val externalTrashPurgePort: com.renyxin.localalbum.core.portable.ExternalTrashPurgePort? = null,
    private val smbCredentialStore: com.renyxin.localalbum.core.storage.SmbCredentialStore? = null,
    private val onVolumeRemoved: (suspend (String) -> Unit)? = null,
    private val onPortableDeltasEnqueued: (suspend (Set<String>) -> Unit)? = null,
    private val storageBackendRegistry: com.renyxin.localalbum.core.storage.StorageBackendRegistry? = null,
    private val portableLibraryProbe: com.renyxin.localalbum.core.portable.PortableLibraryProbe? = null,
    private val portableMobileFallbackRunner: com.renyxin.localalbum.core.portable.PortableMobileFallbackRunner? = null,
    private val coldArchiveMigrator: com.renyxin.localalbum.core.portable.ColdArchiveMigrator? = null,
    private val portableArchiveExporter: com.renyxin.localalbum.data.backup.PortableArchiveExporter? = null,
    private val portableArchiveImporter: com.renyxin.localalbum.data.backup.PortableArchiveImporter? = null,
    private val onSyncVolumeNow: (suspend (String) -> Unit)? = null,
    private val smbConnectionPool: com.renyxin.localalbum.core.storage.SmbConnectionPool? = null,
    private val remoteCacheManager: com.renyxin.localalbum.core.storage.RemoteCacheManager? = null,
    private val remoteCachePrewarmer: com.renyxin.localalbum.core.storage.RemoteCachePrewarmer? = null,
    private val externalVolumePreferencesStore: com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore? = null,
    private val vectorTasteRetriever: VectorTasteRetriever = NoOpVectorTasteRetriever,
    private val discoveryCoordinator: DiscoveryRecommendationCoordinator? = null,
    private val engagementSignalRecorder: EngagementSignalRecorder? = null,
) {
    companion object {
        private const val TAG = "AlbumRepository"
        private const val DATABASE_DELETE_BATCH_SIZE = 500
        private const val TRASH_PURGE_BATCH_SIZE = 200

        /** 全量推荐池只保留给显式用户刷新；自动增强使用受影响目录窗口。 */
        private const val RECOMMENDATION_PAGE_SIZE = 1_000
        private const val RECOMMENDATION_DIRECTORY_LIMIT = 1_000

        /** 快照恢复回查的 IN 查询批大小（SQLite 宿主变量上限 999）。 */
        private const val SNAPSHOT_PATH_QUERY_BATCH = 500

        /** 失败任务页每条车道（分析/缩略图）的最大展示行数。 */
        private const val FAILURE_LIST_LIMIT = 200

        /** 语义搜索内部有界候选池上限（支持自适应分档、全候选池筛选与渐进加载更多）。 */
        private const val SEMANTIC_CANDIDATE_POOL_LIMIT = 400
        private const val SEMANTIC_FTS_CANDIDATE_LIMIT = 150

        /** 突发写入期间轻量/重型 Room Flow 自适应合并节流间隔与滑动突发窗口。 */
        private const val ROOM_FAST_BURST_THROTTLE_MS = 400L
        private const val ROOM_FAST_BURST_WINDOW_MS = 2_000L
        private const val ROOM_FACE_CLUSTER_BURST_THROTTLE_MS = 3_000L
        private const val ROOM_SMART_TAG_BURST_THROTTLE_MS = 5_000L
        private const val ROOM_HEAVY_BURST_WINDOW_MS = 15_000L

        /** 按需单图 OCR 纵深防御：拒绝将旧版或第三方错误哨兵文本写入 ocrText/FTS。 */
        private val OCR_ERROR_SENTINEL_PREFIXES = listOf(
            "OCR检测模型未就绪",
            "OCR识别模型未就绪",
            "模型未就绪",
            "OCR失败",
            "OCR识别失败",
        )
    }
    /** 与 Repository 生命周期绑定的协程作用域，替代 GlobalScope */
    private val scope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
                Log.w(TAG, "AlbumRepository 后台协程异常（已隔离）: ${throwable.message}")
            },
    )

    /** 应用上下文（用于构造分析管道） */
    private val appContext: android.content.Context? = context

    private val portableMutationClock = java.util.concurrent.atomic.AtomicLong(0L)

    private fun nextPortableMutationTimestamp(minExistingMs: Long = 0L): Long {
        val now = System.currentTimeMillis()
        return portableMutationClock.updateAndGet { prev ->
            maxOf(now, prev + 1L, minExistingMs + 1L)
        }
    }

    private suspend fun registeredLibraryIds(): List<String> =
        database?.libraryVolumeDao()?.getAll()?.map { it.libraryId }.orEmpty()

    private fun resolveExternalLibraryId(path: String, entityLibraryId: String? = null): String? =
        com.renyxin.localalbum.core.storage.MediaLocator.parseExternalPath(path)?.libraryId
            ?: entityLibraryId?.takeIf { it.isNotBlank() }

    private suspend fun loadMediaEntitiesByPath(paths: List<String>): Map<String, MediaEntity> {
        if (paths.isEmpty() || database == null) return emptyMap()
        return paths.distinct().chunked(SNAPSHOT_PATH_QUERY_BATCH).flatMap { chunk ->
            mediaDao.getByFilePathsLight(chunk)
        }.associateBy { it.filePath }
    }

    private suspend fun enqueuePendingDeltaOps(
        opsByLibrary: List<Pair<String, com.renyxin.localalbum.core.portable.PortableDeltaCodec.DeltaOp>>,
    ): Set<String> {
        if (opsByLibrary.isEmpty()) return emptySet()
        val db = database ?: return emptySet()
        val entities = opsByLibrary.map { (libId, op) ->
            com.renyxin.localalbum.data.db.entity.PendingPortableDeltaEntity(
                libraryId = libId,
                opId = op.opId,
                opType = op.opType,
                payloadJson = op.payloadJson,
                createdAtMs = op.timestampMs,
            )
        }
        db.pendingPortableDeltaDao().insertAll(entities)
        return opsByLibrary.mapTo(LinkedHashSet()) { it.first }
    }

    private suspend fun flushEnqueuedDeltas(libraryIds: Set<String>) {
        if (libraryIds.isNotEmpty()) {
            runCatching { onPortableDeltasEnqueued?.invoke(libraryIds) }
        }
    }

    private suspend fun ensureCustomAlbumUuid(
        dao: com.renyxin.localalbum.data.db.dao.CustomAlbumDao,
        album: com.renyxin.localalbum.data.db.entity.CustomAlbumEntity,
        now: Long,
    ): String {
        if (album.albumUuid.isNotBlank()) return album.albumUuid
        val backfilled = "alb-${album.albumId}"
        dao.updateAlbumUuid(album.albumId, backfilled, now)
        return backfilled
    }

    private suspend fun ensureUserTagUuid(
        dao: com.renyxin.localalbum.data.db.dao.UserTagDao,
        tag: com.renyxin.localalbum.data.db.entity.UserTagEntity,
        now: Long,
    ): String {
        if (tag.tagUuid.isNotBlank()) return tag.tagUuid
        val backfilled = "tag-${tag.tagId}"
        dao.updateTagUuid(tag.tagId, backfilled, now)
        return backfilled
    }

    /**
     * 构建语义搜索引擎。每次搜索时从 [semanticProviderFactory] 取当前激活的 Provider，
     * 保证搜索侧与索引侧使用同一向量空间（支持运行时切换 Provider）。
     *
     * 重构说明：原实现硬编码 [com.renyxin.localalbum.core.analysis.SemanticEmbedder]（概念向量），
     * 现改为注入 Provider 工厂，使 CLIP / 概念向量等任意 Provider 都能驱动搜索。
     */
    private fun buildSemanticSearcher(): SemanticSearcher? {
        if (!semanticSearchEnabled) return null
        val dao = embeddingDao
        if (dao == null) {
            Log.e(TAG, "buildSemanticSearcher: embeddingDao 为 null")
            return null
        }
        val provider = semanticProviderFactory?.invoke()
        if (provider == null) {
            Log.e(TAG, "buildSemanticSearcher: semanticProviderFactory 返回 null")
            return null
        }
        Log.i(TAG, "buildSemanticSearcher: 成功, provider=${provider.providerId}, dim=${provider.embeddingDim}")
        return SemanticSearcher(
            provider = provider,
            embeddingDao = dao,
            semanticDao = database?.semanticDao(),
            videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
            textCompanionLookup = textCompanionLookup,
        )
    }

    private val _albumTree = MutableStateFlow<List<Album>>(emptyList())
    val albumTree: StateFlow<List<Album>> = _albumTree.asStateFlow()

    private val _leafAlbums = MutableStateFlow<List<Album>>(emptyList())
    val leafAlbums: StateFlow<List<Album>> = _leafAlbums.asStateFlow()

    private val _recommendations = MutableStateFlow<List<Recommendation>>(emptyList())
    val recommendations: StateFlow<List<Recommendation>> = _recommendations.asStateFlow()

    private val _discoveryState = MutableStateFlow(DiscoveryState())
    val discoveryState: StateFlow<DiscoveryState> = _discoveryState.asStateFlow()

    private val resolvedEngagementRecorder: EngagementSignalRecorder? by lazy {
        engagementSignalRecorder ?: database?.mediaEngagementDao()?.let { dao ->
            EngagementSignalRecorder(
                dao = dao,
                scope = scope,
                onStrongSignalMutated = { vectorTasteRetriever.invalidate() },
            )
        }
    }

    private val resolvedDiscoveryCoordinator: DiscoveryRecommendationCoordinator? by lazy {
        discoveryCoordinator ?: database?.mediaEngagementDao()?.let { engDao ->
            DiscoveryRecommendationCoordinator(
                mediaDao = mediaDao,
                engagementDao = engDao,
                vectorTasteRetriever = vectorTasteRetriever,
                semanticDao = database.semanticDao(),
                userTagDao = userTagDao,
                customAlbumDao = customAlbumDao,
                faceClusterDao = database.faceClusterDao(),
                snapshotStore = recommendationSnapshotStore,
            )
        }
    }

    private val discoveryJobLock = Any()
    private var pendingQuadrantRefreshJob: kotlinx.coroutines.Job? = null

    // ---- 推荐去重追踪 ----

    /** 每批展示的推荐数量 */
    private val recommendationBatchSize: Int = 10

    /** 全量多样性有序推荐池（Phase 5: 替换原 shuffled 随机打乱） */
    private var diversifiedRecommendationPool: List<Recommendation> = emptyList()

    /** 当前批次指针 */
    private var recommendationCursor: Int = 0

    /** 推荐刷新互斥锁，保护共享的推荐池与游标 */
    private val recommendationMutex = Mutex()

    /**
     * 快照恢复出的轮换游标，等待池重建时消费一次。
     * 非空表示"进程重启后的首次刷新应从上次断点继续轮换，而不是重放第一批"。
     */
    private var pendingRestoredCursor: Int? = null

    init {
        // 冷启动恢复上次展示的推荐批次（含轮换游标）；无快照时在目录树就绪后
        // 自动建池一次，消除"每次打开都要手动刷新才有内容"。
        scope.launch { restoreRecommendationSnapshot() }
        if (externalVolumePreferencesStore != null) {
            scope.launch {
                allowOfflineExternalFlow.drop(1).collect {
                    runCatching { reloadAlbumTreeFromSnapshot() }
                    runCatching {
                        if (_discoveryState.value.feed.isNotEmpty() || _discoveryState.value.themes.isNotEmpty()) {
                            refreshDiscovery(incrementEpoch = false)
                        }
                    }
                }
            }
        }
    }

    /** 扫描/重分析互斥锁，串行化 rescan/forceReanalyzeAll/restoreFromDbIfNeeded，
     *  防止 ContentObserver 触发的增量扫描与用户手动扫描并发执行导致数据/FTS/状态竞态。 */
    private val scanMutex = Mutex()

    
    
    /**
     * WorkManager recovery entry: drains only requests already persisted in the journal.
     *
     * A non-claimable journal is not a failed scan. Keeping that distinction prevents
     * WorkManager's finite business-failure retry budget from abandoning a valid lease or a
     * retry-delayed event.
     */
    internal suspend fun drainPersistedScanRequests(): PersistedScanDrainResult =
        withContext(Dispatchers.IO) {
            scanMutex.withLock {
                val coordinator = libraryPipelineCoordinator
                    ?: return@withLock PersistedScanDrainResult.Failed(
                        scanId = null,
                        error = "pipeline_coordinator_missing",
                    )
                val stage = coordinator.admittedScanStage()
                val request = when (stage) {
                    com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.INITIAL_SCAN,
                    com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.REBUILD_SCAN,
                    -> ScanRequest.RECONCILIATION
                    com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.INCREMENTAL_SCAN ->
                        ScanRequest.INCREMENTAL
                    else -> return@withLock PersistedScanDrainResult.Completed
                }
                when (val result = rescanLocked(request)) {
                    is ScanExecutionResult.Failed -> PersistedScanDrainResult.Failed(
                        scanId = result.scanId,
                        error = result.error,
                    )
                    ScanExecutionResult.Deferred -> PersistedScanDrainResult.Deferred
                    ScanExecutionResult.Completed,
                    ScanExecutionResult.Skipped,
                    -> PersistedScanDrainResult.Completed
                }
            }
        }

    private val _scanState = MutableStateFlow<ScanState>(ScanState.Idle)
    val scanState: StateFlow<ScanState> = _scanState.asStateFlow()

    /** Durable scan lifecycle; UI reconstruction must use this instead of replaying an in-memory Done. */
    val scanLifecycle: StateFlow<ScanLifecycle> =
        (database?.scanRunDao()?.observeLatest()?.map { ScanLifecycle.from(it) }
            ?: flowOf(ScanLifecycle()))
            .stateIn(scope, SharingStarted.Eagerly, ScanLifecycle())

    val indexAvailability: StateFlow<IndexAvailability> = scanLifecycle
        .map { it.indexAvailability }
        .stateIn(scope, SharingStarted.Eagerly, IndexAvailability.EMPTY)

    val coreScanState: StateFlow<CoreScanState> = scanLifecycle
        .map { it.coreScanState }
        .stateIn(scope, SharingStarted.Eagerly, CoreScanState.IDLE)

    val enhancementState: StateFlow<EnhancementState> = scanLifecycle
        .map { it.enhancementState }
        .stateIn(scope, SharingStarted.Eagerly, EnhancementState.NOT_SCHEDULED)

    /** UI 的唯一流水线阶段事实，直接投影持久 Room 控制行。 */
    val libraryPipelineState: StateFlow<LibraryPipelineState> =
        (database?.libraryPipelineDao()?.observe()?.map(LibraryPipelineState::from)
            ?: flowOf(LibraryPipelineState()))
            .stateIn(scope, SharingStarted.Eagerly, LibraryPipelineState())

    private val _albumSyncState = MutableStateFlow<AlbumSyncState>(AlbumSyncState.Restoring)
    val albumSyncState: StateFlow<AlbumSyncState> = _albumSyncState.asStateFlow()

    /** Live failure counts come directly from Room so retries update settings without polling. */
    val failedThumbnailCount: Flow<Int> =
        database?.thumbnailTaskDao()?.observeFailedCount() ?: flowOf(0)

    val failedAnalysisTaskCount: Flow<Int> =
        database?.analysisTaskDao()?.observeFailedCount() ?: flowOf(0)

    val failedEnhancementOutboxCount: Flow<Int> =
        database?.enhancementOutboxDao()?.observeFailedCount() ?: flowOf(0)

    /** Persisted stage admission; UI must not approximate this with an in-memory scan flag. */
    val userTaskRetryAllowed: Flow<Boolean> =
        libraryPipelineCoordinator?.userTaskRetryAllowed ?: flowOf(false)

    @Volatile
    private var albumCacheRestored = false

    /** 语义搜索结果（Phase 4.1），含相似度评分 */
    private val _semanticSearchResults = MutableStateFlow<List<SemanticSearchResult>>(emptyList())
    val semanticSearchResults: StateFlow<List<SemanticSearchResult>> = _semanticSearchResults.asStateFlow()

    /** 语义搜索状态（区分无匹配与模型/索引问题） */
    private val _semanticSearchState = MutableStateFlow(SemanticSearchState.IDLE)
    val semanticSearchState: StateFlow<SemanticSearchState> = _semanticSearchState.asStateFlow()

    private val _lastSemanticQuery = MutableStateFlow("")
    val lastSemanticQuery: StateFlow<String> = _lastSemanticQuery.asStateFlow()

    private val _stats = MutableStateFlow(AlbumStats())
    val stats: StateFlow<AlbumStats> = _stats.asStateFlow()
// ---- 收藏与轻量统计 ----

    /**
     * 仅订阅聚合计数，禁止首页为展示收藏数而常驻完整媒体列表。
     * 大图库下完整实体 Flow 会在每一次索引写入时复制、映射并触发 Compose 重组。
     */
    private val allowOfflineExternalFlow: StateFlow<Boolean> =
        (externalVolumePreferencesStore?.allowOfflineCachedBrowse ?: flowOf(false))
            .stateIn(scope, SharingStarted.Eagerly, externalVolumePreferencesStore != null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val favoriteCount: StateFlow<Int> = allowOfflineExternalFlow
        .flatMapLatest { includeOffline -> mediaDao.getFavoriteCountFlow(includeOffline) }
        .coalesceRoomBursts(ROOM_FAST_BURST_THROTTLE_MS, ROOM_FAST_BURST_WINDOW_MS)
        .stateIn(scope, SharingStarted.Eagerly, 0)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val totalCount: StateFlow<Int> = allowOfflineExternalFlow
        .flatMapLatest { includeOffline -> mediaDao.getTotalCountFlow(includeOffline) }
        .coalesceRoomBursts(ROOM_FAST_BURST_THROTTLE_MS, ROOM_FAST_BURST_WINDOW_MS)
        .stateIn(scope, SharingStarted.Eagerly, 0)

    // ---- Paging 3 分页数据流 ----
    private val mediaPagingConfig = PagingConfig(
        pageSize = 50,
        prefetchDistance = 20,
        enablePlaceholders = false,
        initialLoadSize = 100,
    )

    /**
     * 主时间线与目录网格专用分页配置：开启占位符并扩大预取窗口，
     * 避免 Room 差量刷新引发网格条目位置跳动。
     */
    private val gridMediaPagingConfig = PagingConfig(
        pageSize = 60,
        prefetchDistance = 40,
        enablePlaceholders = true,
        initialLoadSize = 120,
        maxSize = 600,
    )

    /**
     * 查看器需要占位符来保留数据库中的绝对索引和总数。
     * 这样从图库中部打开文件时，Pager 既能准确显示“当前位置 / 总数”，
     * 也能在当前加载窗口边界继续向前、向后加载。
     */
    private val viewerPagingConfig = PagingConfig(
        pageSize = 50,
        prefetchDistance = 20,
        enablePlaceholders = true,
        initialLoadSize = 100,
    )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val pagedMedia: Flow<PagingData<MediaItem>> = allowOfflineExternalFlow
        .flatMapLatest { includeOffline ->
            database?.let { db ->
                Pager(
                    config = gridMediaPagingConfig,
                    pagingSourceFactory = { db.homeMediaSnapshotDao().pagingSource(includeOffline) },
                ).flow.map { pagingData -> pagingData.map { it.toMediaItem() } }
            } ?: Pager(
                // Compatibility for narrow unit-test constructors that intentionally omit AppDatabase.
                config = gridMediaPagingConfig,
                pagingSourceFactory = { mediaDao.pagingSource(includeOffline) },
            ).flow.map { pagingData -> pagingData.map { it.toMediaItem() } }
        }
        .cachedIn(scope)

    /** 收藏页独立分页，不能从全量媒体 Flow 过滤。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val pagedFavorites: Flow<PagingData<MediaItem>> = allowOfflineExternalFlow
        .flatMapLatest { includeOffline ->
            Pager(
                config = mediaPagingConfig,
                pagingSourceFactory = { mediaDao.favoritesPagingSource(includeOffline) },
            ).flow.map { pagingData -> pagingData.map { it.toMediaItem() } }
        }
        .cachedIn(scope)

    suspend fun requestThumbnail(item: MediaItem, sizeClass: String, priority: Int): String? {
        if (com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(item.filePath)) {
            return remoteCacheManager?.getCachedThumb(item.filePath, sizeClass)?.absolutePath
        }
        return thumbnailScheduler?.request(item, sizeClass, priority)
    }

    suspend fun requestThumbnails(requests: List<ThumbnailRequest>): List<String?> {
        if (requests.isEmpty()) return emptyList()
        val resolved = MutableList<String?>(requests.size) { null }
        val localIndices = ArrayList<Int>(requests.size)
        val localRequests = ArrayList<ThumbnailRequest>(requests.size)
        requests.forEachIndexed { index, req ->
            if (com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(req.item.filePath)) {
                resolved[index] = remoteCacheManager?.getCachedThumb(req.item.filePath, req.sizeClass)?.absolutePath
            } else {
                localIndices.add(index)
                localRequests.add(req)
            }
        }
        if (localRequests.isNotEmpty()) {
            val localResults = thumbnailScheduler?.requestBatch(localRequests) ?: List(localRequests.size) { null }
            localIndices.forEachIndexed { i, origIndex ->
                resolved[origIndex] = localResults.getOrNull(i)
            }
        }
        return resolved
    }

    val trashedCount: StateFlow<Int> = mediaDao.getTrashedCountFlow()
        .coalesceRoomBursts(ROOM_FAST_BURST_THROTTLE_MS, ROOM_FAST_BURST_WINDOW_MS)
        .stateIn(scope, SharingStarted.Eagerly, 0)

    /** P1-A：回收站页面独立分页。 */
    val pagedTrash: Flow<PagingData<MediaItem>> = Pager(
        config = mediaPagingConfig,
        pagingSourceFactory = { mediaDao.trashPagingSource() },
    ).flow.map { data -> data.map { it.toMediaItem() } }.cachedIn(scope)

    /** P1-A：人物详情独立分页。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun pagedMediaForFaceCluster(clusterId: String): Flow<PagingData<MediaItem>> = allowOfflineExternalFlow
        .flatMapLatest { includeOffline ->
            Pager(
                config = mediaPagingConfig,
                pagingSourceFactory = { mediaDao.faceClusterPagingSource(clusterId, includeOffline) },
            ).flow.map { data -> data.map { it.toMediaItem() } }
        }

    private fun escapeLikePattern(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun normalizedEscapedTagKeyword(trimmedText: String): String? =
        com.renyxin.localalbum.data.db.entity.UserTagEntity.normalizeName(trimmedText)
            .takeIf { it.isNotEmpty() }
            ?.let(::escapeLikePattern)

    /** P1-A + Phase 8 + 统一标签：关键词、自定义多标签（AND/OR）与智能标签筛选全部下推 Room。 */
    internal fun createSearchPagingSource(
        query: MediaSearchQuery,
        includeOfflineExternal: Boolean = allowOfflineExternalFlow.value,
    ): androidx.paging.PagingSource<Int, MediaEntity>? {
        val trimmedText = query.text.trim()
        val fts = toFtsQueryOrNull(trimmedText)
        val escapedTagKeyword = normalizedEscapedTagKeyword(trimmedText)
        if (fts == null && escapedTagKeyword == null && !query.hasActiveFilters) {
            return null
        }
        val cleanTagIds = query.tagIds.distinct()
        val hasTags = cleanTagIds.isNotEmpty()
        val sqlTagIds = if (hasTags) cleanTagIds else listOf(-1L)
        val requiredTagCount = if (query.tagMatchAll) cleanTagIds.size.coerceAtLeast(1) else 1
        return if (fts != null) {
            mediaDao.searchPagingSource(
                ftsQuery = fts,
                mediaType = query.mediaType?.name,
                startMs = query.startMs,
                endMs = query.endMs,
                model = query.model,
                mediaDomain = query.mediaDomain,
                aigcModel = query.aigcModel,
                onlyAigc = query.onlyAigc,
                onlyFavorite = query.onlyFavorite,
                excludeScreenshotsAndDocs = query.excludeScreenshotsAndDocs,
                hasTags = hasTags,
                tagIds = sqlTagIds,
                requiredTagCount = requiredTagCount,
                tagKeyword = escapedTagKeyword,
                sourceScope = query.sourceScope.name,
                includeOfflineExternal = includeOfflineExternal,
            )
        } else {
            mediaDao.filteredSearchPagingSource(
                mediaType = query.mediaType?.name,
                startMs = query.startMs,
                endMs = query.endMs,
                model = query.model,
                mediaDomain = query.mediaDomain,
                aigcModel = query.aigcModel,
                onlyAigc = query.onlyAigc,
                onlyFavorite = query.onlyFavorite,
                excludeScreenshotsAndDocs = query.excludeScreenshotsAndDocs,
                hasTags = hasTags,
                tagIds = sqlTagIds,
                requiredTagCount = requiredTagCount,
                tagKeyword = escapedTagKeyword,
                sourceScope = query.sourceScope.name,
                includeOfflineExternal = includeOfflineExternal,
            )
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun pagedSearch(query: MediaSearchQuery): Flow<PagingData<MediaItem>> {
        val trimmedText = query.text.trim()
        val fts = toFtsQueryOrNull(trimmedText)
        val escapedTagKeyword = normalizedEscapedTagKeyword(trimmedText)
        if (fts == null && escapedTagKeyword == null && !query.hasActiveFilters) {
            return kotlinx.coroutines.flow.flowOf(PagingData.empty())
        }
        return allowOfflineExternalFlow.flatMapLatest { includeOffline ->
            Pager(
                config = mediaPagingConfig,
                pagingSourceFactory = {
                    requireNotNull(createSearchPagingSource(query, includeOffline))
                },
            ).flow.map { data -> data.map { it.toMediaItem() } }
        }
    }

    suspend fun getSearchModels(): List<String> = withContext(Dispatchers.IO) {
        mediaDao.getDistinctModels()
    }

    suspend fun getSearchAigcModels(): List<String> = withContext(Dispatchers.IO) {
        mediaDao.getDistinctAigcModels()
    }

    suspend fun getTimelineMonthBuckets(
        mediaType: MediaType? = null,
        mediaDomain: String? = null,
        onlyAigc: Boolean = false,
        excludeScreenshotsAndDocs: Boolean = false,
        tagIds: List<Long> = emptyList(),
        tagMatchAll: Boolean = true,
        sourceScope: MediaSourceScope = MediaSourceScope.ALL,
    ): List<MediaDao.MonthBucket> = withContext(Dispatchers.IO) {
        val cleanTagIds = tagIds.distinct()
        val hasTags = cleanTagIds.isNotEmpty()
        mediaDao.getMonthBuckets(
            mediaType = mediaType?.name,
            mediaDomain = mediaDomain,
            onlyAigc = onlyAigc,
            excludeScreenshotsAndDocs = excludeScreenshotsAndDocs,
            hasTags = hasTags,
            tagIds = if (hasTags) cleanTagIds else listOf(-1L),
            requiredTagCount = if (tagMatchAll) cleanTagIds.size.coerceAtLeast(1) else 1,
            sourceScope = sourceScope.name,
        )
    }

    /** 根据稳定导航上下文重建查看器数据，并以 initialPath 所在数据库偏移作为首屏。 */
    fun viewerMedia(context: MediaQueryContext, initialPath: String): Flow<PagingData<MediaItem>> =
        kotlinx.coroutines.flow.flow {
            val initial = mediaDao.getByFilePathLight(initialPath)
            if (initial == null) {
                emit(PagingData.from(emptyList()))
                return@flow
            }
            if (context == MediaQueryContext.Single) {
                emit(PagingData.from(listOf(initial.toMediaItem())))
                return@flow
            }
            if (context is MediaQueryContext.StablePaths) {
                // 快速首帧：先渲染被点击项，随后持续订阅 Room，确保查看器内移入回收站/收藏即时收敛
                emit(PagingData.from(listOf(initial.toMediaItem())))
                if (context.paths.isEmpty()) {
                    emit(PagingData.from(emptyList()))
                    return@flow
                }
                emitAll(
                    mediaDao.observeNonTrashedByFilePaths(context.paths).map { entities ->
                        val byPath = entities.associateBy { it.filePath }
                        PagingData.from(context.paths.mapNotNull(byPath::get).map { it.toMediaItem() })
                    },
                )
                return@flow
            }

            val resolvedCustomAlbumIds: List<Long> = if (context is MediaQueryContext.CustomAlbum) {
                resolveCustomAlbumScopeIds(context.albumId, context.includeSubAlbums)
            } else {
                emptyList()
            }

            val includeOffline = allowOfflineExternalFlow.value
            val initialKey = when (context) {
                MediaQueryContext.Timeline -> mediaDao.timelineOffset(initial.capturedAtMs, initialPath, includeOffline)
                is MediaQueryContext.Directory -> mediaDao.directoryOffset(
                    DirectoryMediaQueryMapper.offset(
                        context.query.copy(includeOfflineExternal = includeOffline),
                        initial.toDirectoryAnchor(),
                    ).toRoomQuery(),
                )
                is MediaQueryContext.Search -> with(context.query) {
                    val trimmedText = text.trim()
                    val fts = toFtsQueryOrNull(trimmedText)
                    val escapedTagKeyword = normalizedEscapedTagKeyword(trimmedText)
                    val cleanTagIds = tagIds.distinct()
                    val hasTags = cleanTagIds.isNotEmpty()
                    val sqlTagIds = if (hasTags) cleanTagIds else listOf(-1L)
                    val requiredTagCount = if (tagMatchAll) cleanTagIds.size.coerceAtLeast(1) else 1
                    if (fts != null) {
                        mediaDao.searchOffset(
                            ftsQuery = fts,
                            mediaType = mediaType?.name,
                            startMs = startMs,
                            endMs = endMs,
                            model = model,
                            capturedAtMs = initial.capturedAtMs,
                            path = initialPath,
                            mediaDomain = mediaDomain,
                            aigcModel = aigcModel,
                            onlyAigc = onlyAigc,
                            onlyFavorite = onlyFavorite,
                            excludeScreenshotsAndDocs = excludeScreenshotsAndDocs,
                            hasTags = hasTags,
                            tagIds = sqlTagIds,
                            requiredTagCount = requiredTagCount,
                            tagKeyword = escapedTagKeyword,
                            sourceScope = sourceScope.name,
                            includeOfflineExternal = includeOffline,
                        )
                    } else {
                        mediaDao.filteredSearchOffset(
                            mediaType = mediaType?.name,
                            startMs = startMs,
                            endMs = endMs,
                            model = model,
                            capturedAtMs = initial.capturedAtMs,
                            path = initialPath,
                            mediaDomain = mediaDomain,
                            aigcModel = aigcModel,
                            onlyAigc = onlyAigc,
                            onlyFavorite = onlyFavorite,
                            excludeScreenshotsAndDocs = excludeScreenshotsAndDocs,
                            hasTags = hasTags,
                            tagIds = sqlTagIds,
                            requiredTagCount = requiredTagCount,
                            tagKeyword = escapedTagKeyword,
                            sourceScope = sourceScope.name,
                            includeOfflineExternal = includeOffline,
                        )
                    }
                }
                is MediaQueryContext.Face -> mediaDao.faceClusterOffset(
                    context.clusterId, initial.capturedAtMs, initialPath, includeOffline,
                )
                is MediaQueryContext.CustomAlbum -> {
                    val dao = customAlbumDao
                    if (dao != null && resolvedCustomAlbumIds.isNotEmpty()) {
                        dao.mediaOffsetForAlbums(
                            albumIds = resolvedCustomAlbumIds,
                            mediaType = context.mediaType?.name,
                            capturedAtMs = initial.capturedAtMs,
                            path = initialPath,
                            includeOfflineExternal = includeOffline,
                        )
                    } else {
                        0
                    }
                }
                MediaQueryContext.Favorites -> mediaDao.favoritesOffset(initial.capturedAtMs, initialPath, includeOffline)
                else -> 0
            }
            // 快速首帧：先用已取到的条目立即渲染（不等分页首页往返这一真正的慢源）。
            // 单条快照不含占位符，绝对索引未知——查看器先临时显示在第 0 页，
            // 并在首个多元素快照（分页窗口/完整列表）到达时定位到真实绝对索引。
            emit(PagingData.from(listOf(initial.toMediaItem())))
            val source = when (context) {
                MediaQueryContext.Timeline -> { { mediaDao.pagingSource(includeOffline) } }
                is MediaQueryContext.Directory -> { {
                    mediaDao.directoryPagingSource(
                        DirectoryMediaQueryMapper.paging(
                            context.query.copy(includeOfflineExternal = includeOffline),
                        ).toRoomQuery(),
                    )
                } }
                is MediaQueryContext.Search -> { {
                    with(context.query) {
                        val trimmedText = text.trim()
                        val fts = toFtsQueryOrNull(trimmedText)
                        val escapedTagKeyword = normalizedEscapedTagKeyword(trimmedText)
                        val cleanTagIds = tagIds.distinct()
                        val hasTags = cleanTagIds.isNotEmpty()
                        val sqlTagIds = if (hasTags) cleanTagIds else listOf(-1L)
                        val requiredTagCount = if (tagMatchAll) cleanTagIds.size.coerceAtLeast(1) else 1
                        if (fts != null) {
                            mediaDao.searchPagingSource(
                                ftsQuery = fts,
                                mediaType = mediaType?.name,
                                startMs = startMs,
                                endMs = endMs,
                                model = model,
                                mediaDomain = mediaDomain,
                                aigcModel = aigcModel,
                                onlyAigc = onlyAigc,
                                onlyFavorite = onlyFavorite,
                                excludeScreenshotsAndDocs = excludeScreenshotsAndDocs,
                                hasTags = hasTags,
                                tagIds = sqlTagIds,
                                requiredTagCount = requiredTagCount,
                                tagKeyword = escapedTagKeyword,
                                sourceScope = sourceScope.name,
                                includeOfflineExternal = includeOffline,
                            )
                        } else {
                            mediaDao.filteredSearchPagingSource(
                                mediaType = mediaType?.name,
                                startMs = startMs,
                                endMs = endMs,
                                model = model,
                                mediaDomain = mediaDomain,
                                aigcModel = aigcModel,
                                onlyAigc = onlyAigc,
                                onlyFavorite = onlyFavorite,
                                excludeScreenshotsAndDocs = excludeScreenshotsAndDocs,
                                hasTags = hasTags,
                                tagIds = sqlTagIds,
                                requiredTagCount = requiredTagCount,
                                tagKeyword = escapedTagKeyword,
                                sourceScope = sourceScope.name,
                                includeOfflineExternal = includeOffline,
                            )
                        }
                    }
                } }
                is MediaQueryContext.Face -> { { mediaDao.faceClusterPagingSource(context.clusterId, includeOffline) } }
                is MediaQueryContext.CustomAlbum -> { {
                    val dao = requireNotNull(customAlbumDao)
                    val scopeIds = resolvedCustomAlbumIds.ifEmpty { listOf(context.albumId) }
                    dao.mediaPagingSourceForAlbums(scopeIds, context.mediaType?.name, includeOffline)
                } }
                MediaQueryContext.Favorites -> { { mediaDao.favoritesPagingSource(includeOffline) } }
                else -> error("Unsupported paging context: $context")
            }
            emitAll(
                Pager(viewerPagingConfig, initialKey = initialKey, pagingSourceFactory = source)
                    .flow.map { data -> data.map { it.toMediaItem() } }
            )
        }

    suspend fun getMediaByPath(path: String): MediaItem? = withContext(Dispatchers.IO) {
        mediaDao.getByFilePathLight(path)?.toMediaItem()
    }

    suspend fun loadFromDb() = withContext(Dispatchers.IO) {
        publishCommittedAlbumSnapshot()
        refreshStats()
    }

    /**
     * 冷启动只读取最后完整发布的目录快照，不等待扫描锁，也不执行推荐和统计查询。
     * 迁移后的数据库会预填首份快照；快照缺失或与媒体表计数不一致（旧版本增量未发布快照、
     * 回收站移动等漂移）时才从媒体表聚合一次并立即持久化。
     */
    suspend fun restoreFromDbIfNeeded() = withContext(Dispatchers.IO) {
        if (albumCacheRestored) return@withContext
        _albumSyncState.value = AlbumSyncState.Restoring
        val snapshotDao = database?.albumSnapshotDao()
        var meta = snapshotDao?.getMeta()
        var summaries = snapshotDao?.getDirectories().orEmpty().map { it.toDirectorySummary() }
        // Drift heal: 目录摘要按非回收媒体聚合计数，快照行合计应与媒体表总数一致。
        // 不一致说明快照落后于 canonical（旧版本增量未发布快照、回收站移动等），
        // 用一次有界重聚合替代直接信任陈旧目录。
        if (summaries.isEmpty() || summaries.sumOf { it.mediaCount } != mediaDao.getCount()) {
            summaries = mediaDao.getDirectorySummaries()
            if (snapshotDao != null) {
                val version = System.currentTimeMillis()
                snapshotDao.replaceSnapshot(
                    entries = summaries.map { it.toSnapshotEntity(version) },
                    version = version,
                    updatedAtMs = version,
                )
                meta = snapshotDao.getMeta()
            }
            Log.i(TAG, "restoreFromDbIfNeeded: 快照与媒体表不一致，已重新聚合 ${summaries.size} 个目录")
        }
        if (summaries.isNotEmpty()) {
            rebuildTreeFromDirectorySummaries(summaries, rebuildRecommendations = false)
            _scanState.value = ScanState.Done
            _albumSyncState.value = AlbumSyncState.UpToDate(meta?.updatedAtMs ?: 0L)
        } else {
            _albumSyncState.value = AlbumSyncState.FirstBuild
        }
        albumCacheRestored = true
        Log.i(TAG, "restoreFromDbIfNeeded: 发布 ${summaries.size} 个缓存目录")
    }

    // ---- 扫描 ----
    /** Manual refresh first discovers missed MediaStore identities, then drains the durable journal. */
    suspend fun rescan(): Boolean = withContext(Dispatchers.IO) {
        // 用户显式发起扫描等同解除暂停（"继续扫描"的主路径之外的第二入口）
        appContext?.let { context ->
            com.renyxin.localalbum.data.worker.CoreScanPausePrefs.setRequested(context, false)
            AnalysisResumePrefs.setUserPaused(context, false)
        }
        database?.scanRunDao()?.resumeUserPausedEnhancements()
        val coordinator = libraryPipelineCoordinator ?: return@withContext false
        val pipeline = coordinator.ensureState()
        if (!pipeline.hasPublishedBaseline) {
            coordinator.requestUserScan()
            return@withContext true
        }
        _scanState.value = ScanState.Scanning("正在检查媒体更新…")
        // 快照而非持锁：发现遍历可达分钟级，不得占用设置互斥（会饿死扫描的设置读取）。
        val snapshot = settingsRepository.stableScanSettingsSnapshot()
        runCatching {
            requireNotNull(hybridIndexer).discoverMediaStoreChanges(
                roots = snapshot.scanRoots,
                ignorePatterns = snapshot.ignoreDirNames,
            )
        }.fold(
            onSuccess = { discovery ->
                val outstanding = requireNotNull(hybridIndexer).countOutstandingMediaChanges()
                Log.i(TAG, "manual incremental discovery: $discovery outstanding=$outstanding")
                coordinator.requestUserScan()
                // Observer events may already have been durable before this explicit discovery. Only
                // publish "up to date" when the complete precise journal is empty.
                if (outstanding == 0) {
                    _scanState.value = ScanState.CheckCompleted("已是最新状态")
                    _albumSyncState.value = AlbumSyncState.UpToDate(
                        database?.albumSnapshotDao()?.getMeta()?.updatedAtMs ?: System.currentTimeMillis(),
                    )
                }
                true
            },
            onFailure = { error ->
                Log.e(TAG, "手动增量检查失败", error)
                _scanState.value = ScanState.Failed(error.message ?: "检查媒体更新失败")
                false
            },
        )
    }

    /** Foreground compensation discovers changes missed while the observer was unregistered. */
    suspend fun discoverForegroundChanges(): Boolean = withContext(Dispatchers.IO) {
        val indexer = hybridIndexer ?: return@withContext false
        // 快照而非持锁：前台补偿的全量发现遍历同样不得占用设置互斥。
        val snapshot = settingsRepository.stableScanSettingsSnapshot()
        if (snapshot.scanRoots.isEmpty()) return@withContext false
        val discovery = indexer.discoverMediaStoreChanges(
            roots = snapshot.scanRoots,
            ignorePatterns = snapshot.ignoreDirNames,
        )
        Log.i(TAG, "foreground incremental discovery: $discovery")
        libraryPipelineCoordinator?.wake()
        discovery.hasChanges
    }

    /** Only this explicit action is allowed to request a complete root traversal. */
    suspend fun requestFullRebuild() = withContext(Dispatchers.IO) {
        appContext?.let { context ->
            com.renyxin.localalbum.data.worker.CoreScanPausePrefs.setRequested(context, false)
            AnalysisResumePrefs.setUserPaused(context, false)
        }
        database?.scanRunDao()?.resumeUserPausedEnhancements()
        libraryPipelineCoordinator?.requestExplicitRebuild()
    }

    /** 切换为「仅由电脑执行 AI 识别」时立即收敛在途手机端自动分析阶段。 */
    suspend fun onPcOnlyAiModeEnabled() = withContext(Dispatchers.IO) {
        libraryPipelineCoordinator?.onPcOnlyAiModeEnabled()
    }

    suspend fun retryFailedThumbnails(): FailedTaskRetryResult = withContext(Dispatchers.IO) {
        libraryPipelineCoordinator?.retryFailedThumbnails()
            ?: FailedTaskRetryResult(admitted = false)
    }

    suspend fun retryFailedAnalysis(): FailedTaskRetryResult = withContext(Dispatchers.IO) {
        libraryPipelineCoordinator?.retryFailedAnalysis()
            ?: FailedTaskRetryResult(admitted = false)
    }

    suspend fun retryFailedEnhancementOutbox(): EnhancementOutboxRetryResult =
        withContext(Dispatchers.IO) {
            libraryPipelineCoordinator?.retryFailedEnhancementOutbox()
                ?: EnhancementOutboxRetryResult(admitted = false)
        }

    /** 调用方必须持有 [scanMutex]。 */
    private suspend fun rescanLocked(request: ScanRequest): ScanExecutionResult {
        val coordinator = libraryPipelineCoordinator
        val admittedStage = coordinator?.admittedScanStage()
        if (coordinator != null && admittedStage?.isScan != true) {
            Log.d(TAG, "serialized pipeline rejected scan while stage=$admittedStage")
            return ScanExecutionResult.Skipped
        }
        val pipelineRequest = when (admittedStage) {
            com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.INITIAL_SCAN -> ScanRequest.RECONCILIATION
            com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.REBUILD_SCAN -> ScanRequest.RECONCILIATION
            com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.INCREMENTAL_SCAN -> ScanRequest.INCREMENTAL
            else -> request
        }
        if (pipelineRequest == ScanRequest.INCREMENTAL && hybridIndexer != null &&
            hybridIndexer.countOutstandingMediaChanges() > 0 &&
            !hybridIndexer.hasClaimableMediaChanges()
        ) {
            Log.d(TAG, "incremental journal exists but is lease/retry delayed; deferring before run reservation")
            return ScanExecutionResult.Deferred
        }
        restoreFromDbIfNeeded()
        val hadCachedAlbums = _albumTree.value.isNotEmpty()
        _albumSyncState.value = AlbumSyncState.Checking(hadCachedAlbums)
        _scanState.value = ScanState.Scanning("准备扫描…")
        Log.i(TAG, "rescan: 获得 scanMutex，设置 Scanning 状态")

        var serviceAcquired = false
        var activeScanId: String? = null
        appContext?.let(com.renyxin.localalbum.data.worker.RecommendationRefreshWorker::cancel)
        return try {
            // Scope mutations use the same mutex. Reading settings and reserving the durable run in
            // one critical section gives a linear order: an earlier mutation is consumed by this run;
            // a later mutation sees activeRunId and remains queued for explicit rebuilding.
            val admitted = withTimeoutOrNull(5000L) {
                settingsRepository.withStableScanSettings { settings ->
                    // 诊断：区分 5s 超时耗在设置读取（本行未打出）还是 run 预订（打出后超时）
                    Log.i(TAG, "rescan: 进入稳定设置块 roots=${settings.scanRoots.size}")
                    settings to if (settings.scanRoots.isEmpty()) {
                        null
                    } else {
                        coordinator?.getOrCreateAdmittedScanRun()
                    }
                }
            }
            val settings = admitted?.first
            if (settings == null) {
                Log.e(TAG, "rescan: 稳定扫描设置读取超时(5s)，保持持久阶段等待")
            } else {
                Log.i(TAG, "rescan: 获取稳定设置成功，scanRoots=${settings.scanRoots}")
            }

            val roots = settings?.scanRoots ?: emptyList()
            val allowNomedia = settings?.showNomediaDirectories ?: false
            val ignorePatterns = settings?.ignoreDirNames ?: emptyList()
            if (roots.isEmpty()) {
                Log.w(TAG, "rescan: scanRoots 为空，持久流水线等待可用配置")
                _scanState.value = ScanState.Idle
                _albumSyncState.value = if (_albumTree.value.isEmpty()) {
                    AlbumSyncState.FirstBuild
                } else {
                    AlbumSyncState.UpToDate(
                        database?.albumSnapshotDao()?.getMeta()?.updatedAtMs ?: 0L,
                    )
                }
                return ScanExecutionResult.Deferred
            }

            val reservedRun = admitted?.second
            activeScanId = reservedRun?.scanId
            appContext?.let { ScanServiceController.acquire(it, "正在扫描媒体…") }
            serviceAcquired = true

            val indexer = hybridIndexer
                ?: error("HybridIndexer 未注入，已拒绝执行高风险全量扫描兜底")
            val isFirstScan = mediaDao.getCount() == 0
            val requiresReconciliation = pipelineRequest == ScanRequest.RECONCILIATION
            _albumSyncState.value = AlbumSyncState.Updating(hadCachedAlbums)
            _scanState.value = ScanState.Scanning(
                when {
                    isFirstScan -> "首次全量扫描…"
                    requiresReconciliation -> "正在校准媒体库…"
                    else -> "正在应用媒体变更…"
                },
            )

            var publishedCoreResult: com.renyxin.localalbum.core.index.ScanCommitResult? = null
            suspend fun publishCore(result: com.renyxin.localalbum.core.index.ScanCommitResult) {
                // The album directory projection flips with the canonical commit (bounded patch for
                // incremental runs, full replace otherwise). Only the home grid projection keeps
                // waiting for thumbnail convergence inside the serialized pipeline's publish stage.
                if (result.scanType == com.renyxin.localalbum.data.db.entity.ScanRunEntity.TYPE_INCREMENTAL) {
                    publishIncrementalAlbumSnapshot(result.affectedDirectoryPaths)
                } else {
                    publishCommittedAlbumSnapshot()
                }
                indexer.publishCoreComplete(result)
                coordinator?.onCoreScanCompleted(
                    scanId = result.scanId,
                    generation = database?.scanRunDao()?.getById(result.scanId)?.generation ?: 0L,
                    changedCount = result.inserted + result.updated + result.deleted,
                )
                publishedCoreResult = result
            }

            // The process-local gate is acquired before the indexer creates its durable core run.
            // Automatic enhancement can therefore finish its already-running bounded section, but
            // no new model/CPU section can begin after this scan has requested the core lane.
            EnhancementResourceGate.withCoreScan(
                // Serialized admission means scanning never preempts a live enhancement stage.
                onRequested = {},
            ) {
                if (admittedStage == com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.INITIAL_SCAN || isFirstScan) {
                    indexer.fullScan(
                        roots = roots,
                        allowNomedia = allowNomedia,
                        ignorePatterns = ignorePatterns,
                        progress = { processed, total ->
                            _scanState.value = ScanState.Scanning("首次全量扫描…", processed, total)
                            _albumSyncState.value = AlbumSyncState.Updating(
                                hadCachedAlbums,
                                processed,
                                total,
                            )
                        },
                        reservedRun = reservedRun,
                        onCoreReady = ::publishCore,
                    )
                } else if (requiresReconciliation) {
                    indexer.reconciliationScan(
                        roots = roots,
                        allowNomedia = allowNomedia,
                        ignorePatterns = ignorePatterns,
                        reservedRun = reservedRun,
                        onCoreReady = ::publishCore,
                    )
                } else {
                    indexer.incrementalScan(
                        roots = roots,
                        allowNomedia = allowNomedia,
                        ignorePatterns = ignorePatterns,
                        reservedRun = reservedRun,
                        onCoreReady = ::publishCore,
                    )
                }
            }

            _scanState.value = ScanState.Done
            _albumSyncState.value = AlbumSyncState.UpToDate(
                database?.albumSnapshotDao()?.getMeta()?.updatedAtMs ?: System.currentTimeMillis(),
            )
            val changedCount = publishedCoreResult?.let { it.inserted + it.updated + it.deleted }
            if (changedCount == null || changedCount > 0) {
                scope.launch { refreshStats() }
                appContext?.let { context ->
                    com.renyxin.localalbum.data.worker.RecommendationRefreshWorker.enqueue(
                        context = context,
                        affectedDirectories = publishedCoreResult?.affectedDirectoryPaths.orEmpty(),
                    )
                }
            }
            ScanExecutionResult.Completed
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // 不把取消伪装成完成；HybridIndexer 已将当前 ScanRun 标记为 CANCELLED。
            Log.i(TAG, "扫描已取消，继续保留上次完整相册快照")
            _scanState.value = ScanState.Idle
            _albumSyncState.value = AlbumSyncState.Paused(_albumTree.value.isNotEmpty())
            throw cancelled
        } catch (error: Throwable) {
            Log.e(TAG, "扫描失败；保留同一持久运行等待 WorkManager 重试", error)
            val message = error.message ?: "扫描失败"
            val errorType = error.javaClass.simpleName.ifBlank { "scan_failed" }
            _scanState.value = ScanState.Failed(message)
            _albumSyncState.value = AlbumSyncState.Failed(message, _albumTree.value.isNotEmpty())
            ScanExecutionResult.Failed(scanId = activeScanId, error = errorType)
        } finally {
            // Releasing transient preemption must not schedule another scanner here. Success already
            // appended the next pipeline stage; failure must retain WorkManager backoff; cancellation
            // waits for an explicit/startup wake. User PAUSED runs remain untouched by the DAO.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                resumeTransientlyPreemptedEnhancements(wakePipeline = false)
            }
            if (serviceAcquired) {
                appContext?.let { ScanServiceController.release(it) }
            }
        }
    }

    private suspend fun resumeTransientlyPreemptedEnhancements(wakePipeline: Boolean) {
        // A following core/maintenance owner will perform its own release. Once both process-local
        // gates are free, restore only the durable lifecycle marker; the persisted library stage is
        // the sole authority allowed to choose handoff, thumbnail, or analysis work.
        if (EnhancementResourceGate.isCoreRequested || EnhancementResourceGate.isMaintenanceRequested) return
        database?.scanRunDao()?.resumePreemptedEnhancements()
        if (wakePipeline) libraryPipelineCoordinator?.wake()
    }

    /**
     * Serializes backup table snapshots/replacement with core scans and every admitted enhancement
     * resource section. Lock order is always scanMutex -> maintenance gate, matching core scans.
     */
    private suspend fun <T> withExclusiveBackupMaintenance(block: suspend () -> T): T =
        scanMutex.withLock {
            try {
                EnhancementResourceGate.withExclusiveMaintenance(
                    onRequested = {
                        // Persist a recoverable reason before cancelling durable consumers. User
                        // PAUSED and restore WAITING states are deliberately excluded by the DAO.
                        database?.scanRunDao()?.preemptAllActiveEnhancements()
                        appContext?.let { context ->
                            com.renyxin.localalbum.data.worker.AnalysisWorker
                                .cancelForCorePreemption(context)
                            com.renyxin.localalbum.data.worker.ThumbnailWorker
                                .cancelBackground(context)
                            com.renyxin.localalbum.data.worker.EnhancementHandoffWorker
                                .cancel(context)
                        }
                    },
                    block = block,
                )
            } finally {
                // withExclusiveMaintenance has released both lanes before returning/throwing.
                // Only PREEMPTED runs are re-released; a durable user pause remains authoritative.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    resumeTransientlyPreemptedEnhancements(wakePipeline = true)
                }
            }
        }

    /**
     * 强制对全部已有媒体文件重新执行 AI 分析管道（不重新扫描文件系统）。
     *
     * 用于以下场景：
     * - 从旧版本升级后，数据库中有媒体记录但无 AI 分析数据
     * - 用户手动触发"重新分析全部照片"
     *
     * 与 [rescan] 的区别：跳过 MediaStore/File API 扫描，直接对已有文件路径执行管道。
     */
    suspend fun forceReanalyzeAll() = withContext(Dispatchers.IO) {
        // 修复：与 rescan 共用 scanMutex 串行化，避免并发分析造成数据竞态
        scanMutex.withLock {
        val indexer = hybridIndexer ?: error("HybridIndexer 未注入，无法创建持久化重分析任务")
        _scanState.value = ScanState.Scanning("正在创建全量重分析任务…")
        indexer.requestFullReanalysis()
        _scanState.value = ScanState.Done
        refreshStats()
        Log.i(TAG, "forceReanalyzeAll: 持久化任务已重置并开始有界领取")
        } // scanMutex.withLock
    }

    /**
     * 仅重跑单个分析阶段（不重新扫描、不动其他阶段）。预处理/模型升级后由用户
     * 显式触发；modelVersion 升级本身只让检查点失效，不会自动排新任务。
     *
     * @return 排入后立即可领取的任务数。
     */
    suspend fun rerunAnalysisStage(stageId: String): Int = withContext(Dispatchers.IO) {
        scanMutex.withLock {
            val indexer = hybridIndexer
                ?: error("HybridIndexer 未注入，无法创建阶段重跑任务")
            _scanState.value = ScanState.Scanning("正在创建重跑任务…")
            try {
                indexer.requestStageRerun(stageId)
            } finally {
                _scanState.value = ScanState.Done
            }
        }
    }

    /** 按阶段重建页的清单（当前版本流水线的全部阶段，DAG 顺序）。 */
    suspend fun analysisStageRerunTargets(): List<com.renyxin.localalbum.core.index.StageRerunTarget> =
        withContext(Dispatchers.IO) {
            hybridIndexer?.stageRerunTargets().orEmpty()
        }

    /**
     * Phase 1: 分析完成度统计，供 UI 显示「已分析 x/y」。
     *
     * @return (已完成去重文件数, 媒体总数)
     */
    suspend fun getAnalysisCompletion(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val mediaCount = mediaDao.getCount()
        val done = hybridIndexer?.countAnalysisDonePaths() ?: 0
        done to mediaCount
    }

    /** Persists a user pause before WorkManager cancellation can terminate individual consumers. */
    suspend fun pauseEnhancementsByUser() = withContext(Dispatchers.IO) {
        database?.scanRunDao()?.pauseAllActiveEnhancements()
        val context = appContext ?: return@withContext
        AnalysisResumePrefs.setUserPaused(context, true)
        AnalysisResumePrefs.setPending(context, false)
    }

    /**
     * 用户暂停全部后台流水线：核心扫描运行标记 PAUSED（保留已发布快照），
     * 增强车道持久暂停。持久化的暂停标记由各 Worker 在阶段边界兑现。
     */
    suspend fun pausePipelineByUser() = withContext(Dispatchers.IO) {
        libraryPipelineCoordinator?.markActiveScanPausedByUser()
        pauseEnhancementsByUser()
    }

    /** 用户恢复：清除核心暂停标记、恢复分析准入，并按持久状态唤醒流水线。 */
    suspend fun resumePipelineByUser() = withContext(Dispatchers.IO) {
        appContext?.let { context ->
            com.renyxin.localalbum.data.worker.CoreScanPausePrefs.setRequested(context, false)
            AnalysisResumePrefs.resumeUserWork(context)
        }
        database?.scanRunDao()?.resumeUserPausedEnhancements()
        libraryPipelineCoordinator?.wake()
    }

    /** 持久暂停标记的读取（UI 据此显示"继续扫描"，覆盖无活动运行行也能暂停的场景）。 */
    suspend fun isCorePauseRequested(): Boolean = withContext(Dispatchers.IO) {
        appContext?.let { com.renyxin.localalbum.data.worker.CoreScanPausePrefs.isRequested(it) }
            ?: false
    }

    /**
     * 分析车道的历史用户暂停标记（旧版"停止本次分析"遗留的 userPaused）。
     * 它同样会停摆分析队列且此前无任何 UI 恢复入口——"继续扫描"按钮必须覆盖。
     */
    suspend fun isAnalysisUserPaused(): Boolean = withContext(Dispatchers.IO) {
        appContext?.let { AnalysisResumePrefs.isUserPaused(it) } ?: false
    }

    // ---- 删除/回收站 ----
    suspend fun deleteMediaItems(paths: List<String>) = withContext(Dispatchers.IO) {
        val distinct = paths.distinct()
        if (distinct.isEmpty()) return@withContext
        val deletedAt = nextPortableMutationTimestamp()
        val enqueuedLibs = if (database != null) {
            database.withTransaction {
                val mediaByPath = loadMediaEntitiesByPath(distinct)
                distinct.chunked(MediaDeletionCoordinator.CHUNK_SIZE).forEach { chunk ->
                    mediaDao.moveToTrash(chunk, deletedAt)
                    database.homeMediaSnapshotDao().deleteByPaths(chunk)
                }
                val ops = distinct.mapNotNull { path ->
                    val entity = mediaByPath[path]
                    val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@mapNotNull null
                    val op = com.renyxin.localalbum.core.portable.PortableDeltaCodec.trashOp(
                        opId = java.util.UUID.randomUUID().toString(),
                        deviceId = "local",
                        timestampMs = deletedAt,
                        filePath = path,
                        mediaKey = entity?.mediaKey,
                        isTrashed = true,
                        deletedAtMs = deletedAt,
                    )
                    libId to op
                }
                enqueuePendingDeltaOps(ops)
            }
        } else {
            mediaDao.moveToTrash(distinct, deletedAt)
            emptySet()
        }
        flushEnqueuedDeltas(enqueuedLibs)
        val removedSet = distinct.toSet()
        removeFromMemoryTree(removedSet)
        pruneSemanticSearchResults(removedSet)
        com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
        refreshStats()
    }

    // ---- 失败任务裁决（大概率是损坏文件，交用户决定忽略或删除） ----

    /**
     * 三条车道（分析/缩略图/交接）的可见 FAILED 清单合并，按更新时间倒序。
     * 仅列未被用户裁决过的文件（未回收、未标记损坏）；清单是 Room Flow，
     * 忽略/删除后自动刷新，设置页失败计数同步联动。
     */
    val failedTaskItems: kotlinx.coroutines.flow.Flow<List<com.renyxin.localalbum.core.model.FailedTaskItem>> =
        kotlinx.coroutines.flow.combine(
            database?.analysisTaskDao()?.observeVisibleFailures(FAILURE_LIST_LIMIT)
                ?: kotlinx.coroutines.flow.flowOf(emptyList()),
            database?.thumbnailTaskDao()?.observeVisibleFailures(FAILURE_LIST_LIMIT)
                ?: kotlinx.coroutines.flow.flowOf(emptyList()),
            database?.enhancementOutboxDao()?.observeVisibleFailures(FAILURE_LIST_LIMIT)
                ?: kotlinx.coroutines.flow.flowOf(emptyList()),
        ) { analysis, thumbnails, handoff ->
            (analysis.map { row -> row.toItem(FailedTaskKind.ANALYSIS) } +
                thumbnails.map { row -> row.toItem(FailedTaskKind.THUMBNAIL) } +
                handoff.map { row -> row.toItem(FailedTaskKind.HANDOFF) })
                .sortedByDescending { it.updatedAt }
        }

    /** 忽略：标记损坏并终止三条车道的排队/失败行，文件保留在图库中不再参与增强。 */
    suspend fun ignoreFailedTaskFiles(paths: List<String>) = withContext(Dispatchers.IO) {
        val distinct = paths.distinct()
        if (distinct.isEmpty()) return@withContext 0
        val now = System.currentTimeMillis()
        val superseded = if (database != null) {
            database.withTransaction {
                var total = 0
                distinct.chunked(MediaDeletionCoordinator.CHUNK_SIZE).forEach { chunk ->
                    mediaDao.markCorruptedBatch(chunk)
                    total += database.analysisTaskDao().supersedeByPaths(chunk, now) +
                        database.thumbnailTaskDao().supersedeByPaths(chunk, now) +
                        database.enhancementOutboxDao().supersedeByPaths(chunk, now)
                }
                total
            }
        } else {
            distinct.chunked(MediaDeletionCoordinator.CHUNK_SIZE).forEach { chunk ->
                mediaDao.markCorruptedBatch(chunk)
            }
            0
        }
        superseded
    }

    /** 删除：移入回收站（可恢复）并终止三条车道的任务行，失败清单即时收敛。 */
    suspend fun deleteFailedTaskFiles(paths: List<String>) = withContext(Dispatchers.IO) {
        val distinct = paths.distinct()
        if (distinct.isEmpty()) return@withContext
        val deletedAt = nextPortableMutationTimestamp()
        val now = deletedAt
        val enqueuedLibs = if (database != null) {
            database.withTransaction {
                val mediaByPath = loadMediaEntitiesByPath(distinct)
                distinct.chunked(MediaDeletionCoordinator.CHUNK_SIZE).forEach { chunk ->
                    mediaDao.moveToTrash(chunk, deletedAt)
                    database.homeMediaSnapshotDao().deleteByPaths(chunk)
                    database.analysisTaskDao().supersedeByPaths(chunk, now)
                    database.thumbnailTaskDao().supersedeByPaths(chunk, now)
                    database.enhancementOutboxDao().supersedeByPaths(chunk, now)
                }
                val ops = distinct.mapNotNull { path ->
                    val entity = mediaByPath[path]
                    val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@mapNotNull null
                    val op = com.renyxin.localalbum.core.portable.PortableDeltaCodec.trashOp(
                        opId = java.util.UUID.randomUUID().toString(),
                        deviceId = "local",
                        timestampMs = deletedAt,
                        filePath = path,
                        mediaKey = entity?.mediaKey,
                        isTrashed = true,
                        deletedAtMs = deletedAt,
                    )
                    libId to op
                }
                enqueuePendingDeltaOps(ops)
            }
        } else {
            distinct.chunked(MediaDeletionCoordinator.CHUNK_SIZE).forEach { chunk ->
                mediaDao.moveToTrash(chunk, deletedAt)
            }
            emptySet()
        }
        flushEnqueuedDeltas(enqueuedLibs)
        val removedSet = distinct.toSet()
        removeFromMemoryTree(removedSet)
        pruneSemanticSearchResults(removedSet)
        com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
        refreshStats()
    }

    data class TrashOperationResult(
        val requested: Int,
        val completed: Int,
    ) {
        val failed: Int get() = (requested - completed).coerceAtLeast(0)
    }

    /**
     * 彻底删除物理文件，并且只清理删除成功或原本已不存在路径的数据库记录。
     *
     * 删除失败项保留原数据库/回收站状态，避免无权限删除时记录先消失、随后又被扫描复活。
     * `ext://` 路径通过 [externalTrashPurgePort] 路由，未接线或只读挂载时 fail-closed 保留。
     */
    suspend fun permanentlyDelete(paths: List<String>): TrashOperationResult = withContext(Dispatchers.IO) {
        val distinct = paths.distinct()
        if (distinct.isEmpty()) return@withContext TrashOperationResult(0, 0)
        val (extPaths, localPaths) = distinct.partition {
            com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(it)
        }
        val localDeleted = if (localPaths.isNotEmpty()) {
            val service = requireNotNull(deletionService) { "PersistentDeletionService 未注入" }
            service.delete(
                localPaths,
                com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity.OP_USER_PERMANENT,
            )
        } else {
            emptyList()
        }
        val extDeleted = purgeExternalTrash(extPaths)
        val physicallyDeleted = (localDeleted + extDeleted).distinct()
        if (physicallyDeleted.isNotEmpty()) {
            val removedSet = physicallyDeleted.toSet()
            removeFromMemoryTree(removedSet)
            pruneSemanticSearchResults(removedSet)
            refreshStats()
        }
        if (localPaths.isNotEmpty()) {
            appContext?.let { com.renyxin.localalbum.data.worker.DeletionRetryWorker.enqueue(it) }
        }
        TrashOperationResult(distinct.size, physicallyDeleted.size)
    }

    private suspend fun purgeExternalTrash(extPaths: List<String>): List<String> {
        if (extPaths.isEmpty()) return emptyList()
        val port = externalTrashPurgePort ?: return emptyList()
        return when (val outcome = port.purgeExternalTrashItems(extPaths)) {
            is com.renyxin.localalbum.core.portable.ExternalTrashPurgePort.PurgeOutcome.Completed ->
                outcome.purgedPaths
            is com.renyxin.localalbum.core.portable.ExternalTrashPurgePort.PurgeOutcome.ReadOnlyDenied ->
                emptyList()
        }
    }

    suspend fun restoreFromTrash(paths: List<String>) = withContext(Dispatchers.IO) {
        val distinct = paths.distinct()
        if (distinct.isEmpty()) return@withContext
        val restoredAt = nextPortableMutationTimestamp()
        // 显式 restore 是唯一清除删除意图的操作；canonical、删除意图、FTS 索引与已发布主页
        // 在同一 Room 事务提交，并补齐回收站期间跳过 FTS v2 回填的条目。初始主页门禁尚未开放时，DAO 不会提前插入快照。
        val enqueuedLibs = if (database != null) {
            database.withTransaction {
                val mediaByPath = loadMediaEntitiesByPath(distinct)
                distinct.chunked(MediaDeletionCoordinator.CHUNK_SIZE).forEach { chunk ->
                    deletionService?.restore(chunk)
                    mediaDao.restoreFromTrash(chunk)
                    mediaDao.syncFtsRowsFromMainTable(chunk)
                    database.homeMediaSnapshotDao().restoreFromCanonical(chunk)
                }
                val ops = distinct.mapNotNull { path ->
                    val entity = mediaByPath[path]
                    val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@mapNotNull null
                    val op = com.renyxin.localalbum.core.portable.PortableDeltaCodec.trashOp(
                        opId = java.util.UUID.randomUUID().toString(),
                        deviceId = "local",
                        timestampMs = restoredAt,
                        filePath = path,
                        mediaKey = entity?.mediaKey,
                        isTrashed = false,
                        deletedAtMs = null,
                    )
                    libId to op
                }
                enqueuePendingDeltaOps(ops)
            }
        } else {
            deletionService?.restore(distinct)
            mediaDao.restoreFromTrash(distinct)
            distinct.chunked(MediaDeletionCoordinator.CHUNK_SIZE).forEach { chunk ->
                mediaDao.syncFtsRowsFromMainTable(chunk)
            }
            emptySet()
        }
        flushEnqueuedDeltas(enqueuedLibs)
        loadFromDb()
        com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
    }

    /** 为 Android 11+ 系统删除授权按稳定路径分页收集回收站路径。 */
    suspend fun getAllTrashedPaths(): List<String> = withContext(Dispatchers.IO) {
        val result = mutableListOf<String>()
        var afterPath = ""
        while (true) {
            val page = mediaDao.getTrashedPathsAfter(afterPath, TRASH_PURGE_BATCH_SIZE)
            if (page.isEmpty()) break
            result += page
            afterPath = page.last()
            if (page.size < TRASH_PURGE_BATCH_SIZE) break
        }
        result
    }

    /**
     * 清空回收站：按路径 keyset 有界读取，只清理物理删除成功或原文件已不存在的路径。
     *
     * 游标始终推进到本次读取批次的末尾，因此删除失败项不会反复占据首批形成死循环；
     * 它们保留在回收站中，用户下次操作时可重试。
     */
    suspend fun clearTrash(): TrashOperationResult = withContext(Dispatchers.IO) {
        var afterPath = ""
        var requested = 0
        var completed = 0
        var hadLocalPaths = false
        while (true) {
            val paths = mediaDao.getTrashedPathsAfter(afterPath, TRASH_PURGE_BATCH_SIZE)
            if (paths.isEmpty()) break
            afterPath = paths.last()
            requested += paths.size
            val (extPaths, localPaths) = paths.partition {
                com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(it)
            }
            val localDeleted = if (localPaths.isNotEmpty()) {
                hadLocalPaths = true
                requireNotNull(deletionService) { "PersistentDeletionService 未注入" }.delete(
                    localPaths,
                    com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity.OP_CLEAR_TRASH,
                )
            } else {
                emptyList()
            }
            val extDeleted = purgeExternalTrash(extPaths)
            completed += (localDeleted + extDeleted).distinct().size
            if (paths.size < TRASH_PURGE_BATCH_SIZE) break
        }
        if (completed > 0) {
            rebuildTreeFromDirectorySummaries()
            refreshStats()
        }
        if (hadLocalPaths) {
            appContext?.let { com.renyxin.localalbum.data.worker.DeletionRetryWorker.enqueue(it) }
        }
        TrashOperationResult(requested, completed)
    }

    
    /** 过期回收站批次结果；[lastPath] 用于 Worker 继续扫描，避免失败项阻塞后续记录。 */
    data class ExpiredTrashBatchResult(val scanned: Int, val deleted: Int, val lastPath: String?)

    /**
     * 供后台回收站清理复用的一致删除入口。
     * 仅在物理文件已删除或原文件已不存在时清理数据库，删除失败路径保留供后续重试。
     */
    suspend fun purgeExpiredTrashBatch(
        before: Long,
        afterPath: String = "",
        limit: Int = 200,
    ): ExpiredTrashBatchResult = withContext(Dispatchers.IO) {
        val paths = mediaDao.getExpiredTrashPathsAfter(before, afterPath, limit)
        if (paths.isEmpty()) return@withContext ExpiredTrashBatchResult(0, 0, null)
        val physicallyDeleted = requireNotNull(deletionService) { "PersistentDeletionService 未注入" }.delete(
            paths,
            com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity.OP_EXPIRED_TRASH,
        )
        removeFromMemoryTree(physicallyDeleted.toSet())
        runCatching { resolvedEngagementRecorder?.deleteForPaths(physicallyDeleted) }
        ExpiredTrashBatchResult(paths.size, physicallyDeleted.size, paths.last())
    }

    
    /** 用户词只在 edition 允许的 FTS 列中匹配；Lite 即使导入 OCR 数据也不会命中它。 */
    private fun toFtsQueryOrNull(input: String): String? = FtsQueryBuilder.buildOrNull(input, keywordSearchProfile)

    // ---- 语义搜索 (Phase 4.1) ----

    /**
     * 语义搜索：将自然语言查询编码为语义向量，通过余弦相似度检索匹配媒体。
     *
     * 支持跨语言搜索（中文查询 ↔ 英文概念 ↔ 图像特征），
     * 例如搜索"日落"可匹配到实际包含日落场景的图片，即使文件名/OCR 中无"日落"二字。
     *
     * @param query 自然语言查询（中文或英文）
     */
    suspend fun semanticSearch(query: String, visualOnly: Boolean = false) = withContext(Dispatchers.IO) {
        if (!semanticSearchEnabled) {
            clearSemanticSearch()
            return@withContext
        }
        val trimmed = query.trim()
        if (trimmed.isBlank()) {
            _lastSemanticQuery.value = ""
            _semanticSearchResults.value = emptyList()
            _semanticSearchState.value = SemanticSearchState.IDLE
            return@withContext
        }

        _semanticSearchState.value = SemanticSearchState.SEARCHING
        val searchPreferences = com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime.current
        val candidateLimit = SEMANTIC_CANDIDATE_POOL_LIMIT
        val trashPadding = trashedCount.value.coerceIn(0, 100)
        val fetchTopK = candidateLimit + trashPadding

        // 1. FTS4 有界关键词召回（命中文件名、OCR、人物名、AI 标签、AIGC 提示词与模型）；纯视觉模式跳过 FTS4
        val ftsQuery = if (visualOnly) null else toFtsQueryOrNull(trimmed)
        val keywordPaths = if (ftsQuery != null) {
            runCatching { mediaDao.searchTopPathsByFts(ftsQuery, SEMANTIC_FTS_CANDIDATE_LIMIT) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        // 2. 多空间视觉语义召回（主空间 + 伴侣空间各自独立编码与检索）
        val searcher = buildSemanticSearcher()
        val multi = searcher?.searchMultiSpaceDetailed(
            query = trimmed,
            topK = fetchTopK,
            minSimilarity = searchPreferences.semanticSearchStrictness.minSimilarity,
        )
        val diagnostics = multi?.primaryDiagnostics

        // 3. 自适应分档 + 倒数排名融合（RRF）：每空间独立按分布分档后再融合
        val tierPolicy = com.renyxin.localalbum.core.search.HybridSearchRanker.AdaptiveTierPolicy.forStrictness(
            searchPreferences.semanticSearchStrictness,
        )
        val fused = com.renyxin.localalbum.core.search.HybridSearchRanker.fuseMultiSpaceResults(
            semanticLists = multi?.resultsBySpace?.values?.toList().orEmpty(),
            keywordPaths = keywordPaths,
            limit = fetchTopK,
            tierPolicy = tierPolicy,
        )

        if (fused.isEmpty()) {
            _lastSemanticQuery.value = trimmed
            _semanticSearchResults.value = emptyList()
            _semanticSearchState.value = when {
                searcher == null ||
                    (multi?.anySpaceSucceeded != true &&
                        (multi?.anyCompanionEncodeFailed == true || diagnostics?.queryEncoded == false)) ->
                    SemanticSearchState.MODEL_NOT_READY
                diagnostics?.indexState == com.renyxin.localalbum.core.search.SemanticSearcher.IndexState.SPACE_MISMATCH &&
                    multi?.anySpaceSucceeded != true ->
                    SemanticSearchState.SPACE_MISMATCH
                diagnostics != null && diagnostics.indexSize == 0 && multi?.anySpaceSucceeded != true ->
                    SemanticSearchState.NO_INDEX
                else ->
                    SemanticSearchState.NO_RESULTS
            }
            return@withContext
        }

        // 批量查询 MediaEntity（分块 500，替代旧 N+1 逐条查询）
        val entityMap = HashMap<String, MediaEntity>(fused.size)
        fused.map { it.filePath }.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
            mediaDao.getEntitiesByPaths(chunk).forEach { entity ->
                if (!entity.isTrashed && entity.isOnline) entityMap[entity.filePath] = entity
            }
        }

        val semanticResults = fused.mapNotNull { hit ->
            val entity = entityMap[hit.filePath] ?: return@mapNotNull null
            SemanticSearchResult(
                mediaItem = entity.toMediaItem(),
                similarity = hit.displayScore,
                initialSeekMs = hit.bestTimestampMs,
                tier = hit.tier,
                matchSource = hit.matchSource,
            )
        }.take(candidateLimit)
        _lastSemanticQuery.value = trimmed
        _semanticSearchResults.value = semanticResults
        _semanticSearchState.value = if (semanticResults.isNotEmpty()) SemanticSearchState.SUCCESS else SemanticSearchState.NO_RESULTS
    }

    fun clearSemanticSearch() {
        _lastSemanticQuery.value = ""
        _semanticSearchResults.value = emptyList()
        _semanticSearchState.value = SemanticSearchState.IDLE
    }

    /**
     * 以图/以视频搜图（找相似）：解耦活跃 SemanticEmbedProvider 实例，
     * 只要持久化向量存在（含 PC 伴侣写入与视频分段向量）即可零推理耗时检索。
     */
    suspend fun findSimilarMedia(filePath: String, topK: Int = 30): List<MediaItem> = withContext(Dispatchers.IO) {
        if (!semanticSearchEnabled) return@withContext emptyList()
        val embDao = embeddingDao ?: return@withContext emptyList()
        val requestedLimit = topK.coerceAtLeast(1)
        val fetchTopK = requestedLimit + trashedCount.value.coerceIn(0, requestedLimit)
        val hits = runCatching {
            com.renyxin.localalbum.core.search.SemanticSearcher.findSimilarFromPersistedVectors(
                embeddingDao = embDao,
                videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
                filePath = filePath,
                topK = fetchTopK,
                excludeSelf = true,
            )
        }.getOrDefault(emptyList())
        runCatching {
            resolvedEngagementRecorder?.recordFindSimilar(
                filePath = filePath,
                parentPath = filePath.substringBeforeLast('/', ""),
            )
        }
        if (hits.isEmpty()) return@withContext emptyList()

        val entityMap = HashMap<String, MediaEntity>(hits.size)
        hits.map { it.filePath }.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
            mediaDao.getEntitiesByPaths(chunk).forEach { entity ->
                if (!entity.isTrashed && entity.isOnline) entityMap[entity.filePath] = entity
            }
        }
        hits.mapNotNull { entityMap[it.filePath]?.toMediaItem() }.take(requestedLimit)
    }

    /**
     * 基于已有 CLIP 语义向量检测连拍与视觉高度相似照片组（有界 keyset 分页，单次最多扫 1500 条向量）。
     */
    suspend fun loadSimilarPhotoGroups(
        limitEmbeddings: Int = 1_500,
    ): List<com.renyxin.localalbum.core.analysis.SimilarPhotoGrouper.SimilarGroup> = withContext(Dispatchers.IO) {
        if (!semanticSearchEnabled) return@withContext emptyList()
        val embDao = embeddingDao ?: return@withContext emptyList()
        val space = database?.semanticDao()?.getActiveIndexMeta() ?: return@withContext emptyList()

        val vectors = ArrayList<Pair<String, FloatArray>>(minOf(limitEmbeddings, 512))
        var cursor: String? = null
        while (vectors.size < limitEmbeddings) {
            val page = embDao.getPagedAfterInSpace(space.spaceId, cursor, 256)
            if (page.isEmpty()) break
            for (row in page) {
                val blob = row.embeddingBlob ?: continue
                val vec = runCatching { com.renyxin.localalbum.core.search.EmbeddingCodec.decode(blob) }.getOrNull()
                    ?: continue
                if (vec.size == space.dimension) {
                    vectors += row.filePath to vec
                    if (vectors.size >= limitEmbeddings) break
                }
            }
            cursor = page.last().filePath
            if (page.size < 256) break
        }
        if (vectors.size < 2) return@withContext emptyList()

        val entityMap = HashMap<String, MediaEntity>(vectors.size)
        vectors.map { it.first }.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
            mediaDao.getEntitiesByPaths(chunk).forEach { entity ->
                if (!entity.isTrashed && entity.isOnline) entityMap[entity.filePath] = entity
            }
        }

        val candidates = vectors.mapNotNull { (path, vec) ->
            val entity = entityMap[path] ?: return@mapNotNull null
            com.renyxin.localalbum.core.analysis.SimilarPhotoGrouper.Candidate(
                filePath = path,
                capturedAtMs = entity.capturedAtMs,
                fileSize = entity.fileSize,
                width = entity.width,
                height = entity.height,
                qualityScore = entity.qualityScore,
                modifiedAtMs = entity.modifiedAtMs,
                embedding = vec,
            )
        }
        com.renyxin.localalbum.core.analysis.SimilarPhotoGrouper.group(candidates)
    }

    /**
     * 查看器单图按需 OCR（"提取文字"）：在后台默认仅对文档/截图跑 OCR 时，
     * 允许用户对任意单张图片即点即识别，并将结果写回主表与 FTS 索引。
     * 经 [EnhancementResourceGate.withInteractiveAi] 序列化交互推理，过滤错误哨兵，并在结束后释放模型会话。
     */
    suspend fun recognizeOcrOnDemand(filePath: String): String? = withContext(Dispatchers.IO) {
        val existing = mediaDao.getByFilePathLight(filePath)?.ocrText
            ?.trim()
            ?.takeIf { it.isNotBlank() && !isOcrErrorSentinel(it) }
        if (existing != null) return@withContext existing
        val provider = ocrProviderFactory?.invoke() ?: return@withContext null
        val file = if (com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(filePath)) {
            externalShareCache?.getOrFetch(filePath)
        } else {
            java.io.File(filePath).takeIf { it.isFile }
        } ?: return@withContext null
        val text = try {
            com.renyxin.localalbum.core.concurrent.EnhancementResourceGate.withInteractiveAi {
                runCatching { provider.recognize(file) }
                    .onFailure { Log.w(TAG, "按需单图 OCR 失败: $filePath", it) }
                    .getOrNull()
                    ?.let { result ->
                        val candidate = result.fullText.trim()
                        val isSentinel = result.blocks.isEmpty() && result.averageConfidence <= 0f &&
                            isOcrErrorSentinel(candidate)
                        if (candidate.isBlank() || isSentinel) null else candidate.take(2000)
                    }
            }
        } finally {
            runCatching { provider.release() }
        } ?: return@withContext null
        mediaDao.setOcrText(filePath, text)
        mediaDao.syncFtsRowsFromMainTable(listOf(filePath))
        text
    }

    private fun isOcrErrorSentinel(text: String): Boolean =
        OCR_ERROR_SENTINEL_PREFIXES.any { text.startsWith(it) }

    
    // ---- 数据库导入导出 (Phase 4.2) ----

    /** 数据库导出器（Phase 4.2） */
    private val databaseExporter: DatabaseExporter? by lazy {
        DatabaseExporter(mediaDao, faceDao, embeddingDao, database)
    }

    /** 数据库导入器（Phase 4.2）；导入只恢复数据并持久化显式校验需求。 */
    private val databaseImporter: DatabaseImporter? by lazy {
        DatabaseImporter(
            mediaDao = mediaDao,
            faceDao = faceDao,
            embeddingDao = embeddingDao,
            database = database,
        )
    }

    /**
     * 导出数据库为 JSON 文件（Phase 4.2）。
     *
     * 将全部索引数据（媒体记录、人脸记录、语义嵌入、FTS 索引）序列化导出，
     * 用于换设备后一键恢复，避免重新扫描。
     *
     * @param outputFile 目标文件
     * @param deviceModel 设备型号（写入元数据）
     * @return 导出结果
     */
    suspend fun exportDatabase(
        outputFile: java.io.File,
        deviceModel: String = android.os.Build.MODEL,
    ): DatabaseExporter.ExportResult = withContext(Dispatchers.IO) {
        val exporter = databaseExporter
            ?: return@withContext DatabaseExporter.ExportResult(
                success = false,
                errorMessage = "DatabaseExporter 未初始化",
            )
        // 导出会全量读取多张表；若与扫描的批量 REPLACE、FTS 重建及 AI 写库交错，
        // 峰值内存、SQLite WAL 和游标数量都会放大，1W+ 文件时容易触发闪退。
        // 同时持有扫描锁与维护 gate，确保核心事务、自动增强和可视缩略图都已排空。
        withExclusiveBackupMaintenance {
            exporter.exportToFile(outputFile, deviceModel)
        }
    }

    /**
     * 导入数据库 JSON 文件（Phase 4.2）。
     *
     * 覆盖式恢复：清空现有数据后从 JSON 文件导入全部索引数据。
     * 导入完成后自动重建相册树。
     *
     * @param inputFile 导出的 JSON 文件
     * @return 导入结果
     */
    suspend fun importDatabase(inputFile: java.io.File): DatabaseImporter.ImportResult =
        withContext(Dispatchers.IO) {
            val importer = databaseImporter
                ?: return@withContext DatabaseImporter.ImportResult(
                    success = false,
                    errorMessage = "DatabaseImporter 未初始化",
                )
            // 覆盖切表与快照重建必须同时排斥核心扫描、自动增强和可视缩略图。
            // loadFromDb/refreshStats 也留在同一临界区，禁止发布半恢复的内存快照。
            val result = withExclusiveBackupMaintenance {
                val r = importer.importFromFile(inputFile)
                if (r.success) {
                    loadFromDb()
                    refreshStats()
                }
                r
            }
            if (result.success) {
                com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
                // 导入覆盖了整个图库，旧推荐池全部路径失效：先清池再从新库全量重建并
                // 持久化，避免精选页继续展示旧库照片（点击进入空白，审计 F-P1-6）。
                resetRecommendationsAfterImport()
                // Import is not authority to traverse every configured root. The seeder persists a
                // reconciliation advisory and WAITING_FOR_CORE work; only explicit user confirmation
                // may turn that advisory into a complete rebuild. This also keeps the imported home
                // projection stable instead of replacing it during the import call.
                libraryPipelineCoordinator?.markRebuildRequired("backup_import_requires_validation")
                libraryPipelineCoordinator?.wake()
                Log.i(TAG, "importDatabase: 导入成功，已排队显式校验请求；未自动遍历扫描根")
            }
            result
        }

    /** 清空推荐池/游标后从当前图库全量重建（导入覆盖后唯一正确的恢复路径）。 */
    private suspend fun resetRecommendationsAfterImport() {
        recommendationMutex.withLock {
            diversifiedRecommendationPool = emptyList()
            recommendationCursor = 0
            pendingRestoredCursor = null
        }
        // 池为空时 refreshRecommendations 走重建分支并立即持久化快照。
        runCatching { rebuildRecommendationPool(_leafAlbums.value) }
            .onFailure { Log.w(TAG, "导入后推荐池重建失败", it) }
    }

    /**
     * 校验导入文件格式（Phase 4.2），不执行实际导入。
     *
     * @param inputFile 待校验的 JSON 文件
     * @return 校验通过返回 counts JSON，失败返回错误信息
     */
    fun validateImportFile(inputFile: java.io.File): Pair<org.json.JSONObject?, String?> {
        val importer = databaseImporter ?: return null to "DatabaseImporter 未初始化"
        return importer.validateFile(inputFile)
    }

    // ---- 收藏 ----
    suspend fun toggleFavorite(path: String) = withContext(Dispatchers.IO) {
        // canonical 与主页 read model 原子更新；AI/缩略图写回仍不会触发主页失效。
        val ts = nextPortableMutationTimestamp()
        var enqueuedLibs: Set<String> = emptySet()
        val favorite = if (database != null) {
            database.withTransaction {
                val entity = mediaDao.getByFilePathLight(path)
                val next = !(entity?.isFavorite ?: mediaDao.getFavoriteByPath(path) ?: false)
                mediaDao.setFavorite(path, next)
                database.homeMediaSnapshotDao().setFavorite(path, next)
                val libId = resolveExternalLibraryId(path, entity?.libraryId)
                if (libId != null) {
                    val op = com.renyxin.localalbum.core.portable.PortableDeltaCodec.favoriteOp(
                        opId = java.util.UUID.randomUUID().toString(),
                        deviceId = "local",
                        timestampMs = ts,
                        filePath = path,
                        mediaKey = entity?.mediaKey,
                        isFavorite = next,
                    )
                    enqueuedLibs = enqueuePendingDeltaOps(listOf(libId to op))
                }
                next
            }
        } else {
            val next = !(mediaDao.getFavoriteByPath(path) ?: false)
            mediaDao.setFavorite(path, next)
            next
        }
        flushEnqueuedDeltas(enqueuedLibs)
        updateFavoriteInMemory(path, favorite)
    }

    suspend fun batchSetFavorite(paths: List<String>, favorite: Boolean) = withContext(Dispatchers.IO) {
        val distinct = paths.distinct()
        if (distinct.isEmpty()) return@withContext
        val ts = nextPortableMutationTimestamp()
        val enqueuedLibs = if (database != null) {
            database.withTransaction {
                val mediaByPath = loadMediaEntitiesByPath(distinct)
                distinct.chunked(MediaDeletionCoordinator.CHUNK_SIZE).forEach { chunk ->
                    mediaDao.batchSetFavorite(chunk, favorite)
                    database.homeMediaSnapshotDao().setFavoriteByPaths(chunk, favorite)
                }
                val ops = distinct.mapNotNull { path ->
                    val entity = mediaByPath[path]
                    val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@mapNotNull null
                    val op = com.renyxin.localalbum.core.portable.PortableDeltaCodec.favoriteOp(
                        opId = java.util.UUID.randomUUID().toString(),
                        deviceId = "local",
                        timestampMs = ts,
                        filePath = path,
                        mediaKey = entity?.mediaKey,
                        isFavorite = favorite,
                    )
                    libId to op
                }
                enqueuePendingDeltaOps(ops)
            }
        } else {
            mediaDao.batchSetFavorite(distinct, favorite)
            emptySet()
        }
        flushEnqueuedDeltas(enqueuedLibs)
        distinct.forEach { updateFavoriteInMemory(it, favorite) }
    }

    // ---- 按场景类型查询 ----

    // ---- 按日期范围查询 ----

    // ---- 地理位置 ----

    // ---- 重复照片离线维护 ----

    private val duplicateDao get() = database?.duplicateMaintenanceDao()

    val duplicateMaintenanceRun: Flow<MaintenanceRunEntity?> = duplicateDao
        ?.observeLatestRun(MaintenanceRunEntity.TASK_DUPLICATE_EXACT)
        ?: kotlinx.coroutines.flow.flowOf(null)

    /** UI 只观察 active generation 的有限组窗口。 */
    fun observeDuplicateGroups(limit: Int = 50): Flow<List<DuplicateGroup>> =
        duplicateDao?.observeActiveGroups(MaintenanceRunEntity.TASK_DUPLICATE_EXACT, limit, 0)
            ?.map { groups ->
                groups.map { group ->
                    val members = duplicateDao?.getMembersBounded(group.generation, group.groupId, 100).orEmpty()
                    DuplicateGroup(
                        groupId = group.groupId,
                        filePaths = members.map { it.filePath },
                        fileSizes = members.associate { it.filePath to it.fileSize },
                        qualityScores = members.associate { it.filePath to it.qualityScore },
                        modifiedTimes = members.associate { it.filePath to it.modifiedAtMs },
                    )
                }
            } ?: kotlinx.coroutines.flow.flowOf(emptyList())

    /** 仅调度唯一后台任务，不在调用协程检测文件。 */
    fun startDuplicateMaintenance() {
        appContext?.let(DuplicateMaintenanceWorker::enqueue)
    }

    /**
     * 从 active generation 持久成员按 keyset 分批移入回收站；绝不重新检测。
     * 组在操作前先失效，避免 UI 在多批更新中展示不一致快照。
     */
    suspend fun keepOneDeleteRest(groupId: String, keepPath: String? = null): List<String> =
        withContext(Dispatchers.IO) {
            val db = database ?: return@withContext emptyList()
            val dao = db.duplicateMaintenanceDao()
            val run = dao.getActiveRun(MaintenanceRunEntity.TASK_DUPLICATE_EXACT)
                ?: return@withContext emptyList()
            val group = dao.getValidGroup(run.generation, groupId) ?: return@withContext emptyList()
            val keep = keepPath?.takeIf { candidate ->
                dao.getMembersBounded(run.generation, groupId, 100).any { it.filePath == candidate }
            } ?: group.recommendedKeepPath
            if (dao.invalidateGroup(run.generation, groupId) != 1) return@withContext emptyList()

            val removed = mutableListOf<String>()
            val enqueuedLibs = LinkedHashSet<String>()
            var cursor = ""
            while (true) {
                val batch = dao.getDeletionPathsAfter(run.generation, groupId, keep, cursor, 200)
                if (batch.isEmpty()) break
                val deletedAt = nextPortableMutationTimestamp()
                db.withTransaction {
                    val mediaByPath = loadMediaEntitiesByPath(batch)
                    mediaDao.moveToTrash(batch, deletedAt)
                    db.homeMediaSnapshotDao().deleteByPaths(batch)
                    dao.deleteMembers(run.generation, groupId, batch)
                    val ops = batch.mapNotNull { path ->
                        val entity = mediaByPath[path]
                        val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@mapNotNull null
                        val op = com.renyxin.localalbum.core.portable.PortableDeltaCodec.trashOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = deletedAt,
                            filePath = path,
                            mediaKey = entity?.mediaKey,
                            isTrashed = true,
                            deletedAtMs = deletedAt,
                        )
                        libId to op
                    }
                    enqueuedLibs += enqueuePendingDeltaOps(ops)
                }
                removeFromMemoryTree(batch.toSet())
                removed += batch
                cursor = batch.last()
            }
            flushEnqueuedDeltas(enqueuedLibs)
            if (removed.isNotEmpty()) {
                com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
                refreshStats()
            }
            removed
        }

    // ---- 人脸聚类管理 (Phase 3.3) ----

    private fun resolveExternalFaceAvatarPath(
        filePath: String?,
        thumbnailPath: String?,
        faceKey: String?,
    ): String? {
        if (!thumbnailPath.isNullOrBlank()) return thumbnailPath
        val fk = faceKey?.trim()?.lowercase(java.util.Locale.ROOT)?.takeIf { it.length >= 4 } ?: return null
        val libId = filePath?.let { com.renyxin.localalbum.core.storage.MediaLocator.parseExternalPath(it)?.libraryId }
            ?: return null
        return runCatching {
            com.renyxin.localalbum.core.storage.MediaLocator.toExternalPath(
                libId,
                com.renyxin.localalbum.core.storage.MediaLocator.thumbRelPath("faces", fk),
            )
        }.getOrNull()
    }

    private fun FaceClusterSummary.toFaceCluster(
        tagsByUuid: Map<String, List<String>> = emptyMap(),
    ): FaceCluster {
        val resolvedUuid = clusterUuid?.takeIf { it.isNotBlank() }
            ?: com.renyxin.localalbum.data.db.dao.FaceClusterDao.defaultClusterUuid(clusterId)
        val resolvedThumb = resolveExternalFaceAvatarPath(
            filePath = representativeFilePath,
            thumbnailPath = representativeThumb,
            faceKey = representativeFaceKey,
        )
        return FaceCluster(
            clusterId = clusterId,
            personName = personName,
            faceCount = faceCount,
            representativeThumb = resolvedThumb,
            // 摘要只保留一个回退封面路径，人物详情通过 PagingSource 查询。
            filePaths = listOfNotNull(representativeFilePath),
            identityTags = tagsByUuid[resolvedUuid].orEmpty(),
            clusterUuid = resolvedUuid,
        )
    }

    private val activeFaceClusterTagsByUuid: Flow<Map<String, List<String>>> =
        database?.faceClusterTagDao()?.observeAllActive()
            ?.map { rows ->
                rows.groupBy { it.clusterUuid }
                    .mapValues { (_, list) -> list.map { it.tagName }.distinct() }
            }
            ?: flowOf(emptyMap())

    /**
     * Room 是人物页的权威来源；每个人脸阶段批次提交后自动发射，不依赖 UI 轮询。
     */
    val faceClusters: Flow<List<FaceCluster>> = faceDao?.getClusterSummariesFlow()
        ?.coalesceRoomBursts(ROOM_FACE_CLUSTER_BURST_THROTTLE_MS, ROOM_HEAVY_BURST_WINDOW_MS)
        ?.combine(activeFaceClusterTagsByUuid) { summaries, tagsByUuid ->
            summaries.map { it.toFaceCluster(tagsByUuid) }
        }
        ?: flowOf(emptyList())

    /** 已隐藏人物聚类列表（供用户在人物页恢复显示）。 */
    val hiddenFaceClusters: Flow<List<FaceCluster>> = faceDao?.getHiddenClusterSummariesFlow()
        ?.coalesceRoomBursts(ROOM_FACE_CLUSTER_BURST_THROTTLE_MS, ROOM_HEAVY_BURST_WINDOW_MS)
        ?.combine(activeFaceClusterTagsByUuid) { summaries, tagsByUuid ->
            summaries.map { it.toFaceCluster(tagsByUuid) }
        }
        ?: flowOf(emptyList())

    /** 人物统计与摘要观察同一张 faces 表，保证卡片和计数同步失效。 */
    val faceStats: Flow<FaceStats> = faceDao?.getStatsFlow()
        ?.coalesceRoomBursts(ROOM_FAST_BURST_THROTTLE_MS, ROOM_FAST_BURST_WINDOW_MS)
        ?.map { stats ->
            FaceStats(
                totalFaces = stats.totalFaces,
                clusteredFaces = stats.clusteredFaces,
                clusterCount = stats.clusterCount,
            )
        }
        ?: flowOf(FaceStats())

    /** 为聚类命名；metadata 为权威映射，同时保留 faces.personName 兼容双写并同步 FTS 索引。 */
    suspend fun setPersonName(clusterId: String, name: String?) = withContext(Dispatchers.IO) {
        val normalized = name?.trim()?.ifBlank { null }
        val ts = nextPortableMutationTimestamp()
        val db = database
        val enqueuedLibs = if (db != null) {
            db.withTransaction {
                val fcDao = db.faceClusterDao()
                val clusterUuid = fcDao.ensureClusterUuid(clusterId, ts)
                fcDao.setPersonName(clusterId, normalized, ts)
                val libs = registeredLibraryIds()
                if (libs.isNotEmpty()) {
                    val ops = libs.map { libId ->
                        libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.personNameSetOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = ts,
                            clusterUuid = clusterUuid,
                            personName = normalized,
                        )
                    }
                    enqueuePendingDeltaOps(ops)
                } else {
                    emptySet()
                }
            }
        } else {
            faceDao?.setPersonName(clusterId, normalized)
            emptySet()
        }
        flushEnqueuedDeltas(enqueuedLibs)
        val affectedPaths = faceDao?.getFilePathsForCluster(clusterId).orEmpty()
        affectedPaths.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
            mediaDao.syncFtsRowsFromMainTable(chunk)
        }
    }

    /** 为聚类添加多身份标签/别名（如“家人”“同事”），同步 FTS 与便携库 delta。 */
    suspend fun addPersonIdentityTag(clusterId: String, tagName: String): Boolean =
        withContext(Dispatchers.IO) {
            val dispTag = com.renyxin.localalbum.data.db.entity.UserTagEntity.displayName(tagName)
            val normTag = com.renyxin.localalbum.data.db.entity.UserTagEntity.normalizeName(tagName)
            if (normTag.isBlank() || dispTag.isBlank()) return@withContext false
            val db = database ?: return@withContext false
            val ts = nextPortableMutationTimestamp()
            val enqueuedLibs = db.withTransaction {
                val fcDao = db.faceClusterDao()
                val tagDao = db.faceClusterTagDao()
                val clusterUuid = fcDao.ensureClusterUuid(clusterId, ts)
                val existing = tagDao.getActiveForCluster(clusterUuid)
                    .firstOrNull { it.normalizedTag == normTag }
                tagDao.upsert(
                    com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity(
                        clusterUuid = clusterUuid,
                        normalizedTag = normTag,
                        tagName = dispTag,
                        createdAtMs = existing?.createdAtMs ?: ts,
                        updatedAtMs = ts,
                        isDeleted = false,
                    ),
                )
                val libs = registeredLibraryIds()
                if (libs.isNotEmpty()) {
                    val ops = libs.map { libId ->
                        libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.personTagAddOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = ts,
                            clusterUuid = clusterUuid,
                            tagName = dispTag,
                            normalizedTag = normTag,
                        )
                    }
                    enqueuePendingDeltaOps(ops)
                } else {
                    emptySet()
                }
            }
            flushEnqueuedDeltas(enqueuedLibs)
            val affectedPaths = faceDao?.getFilePathsForCluster(clusterId).orEmpty()
            affectedPaths.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
                mediaDao.syncFtsRowsFromMainTable(chunk)
            }
            true
        }

    /** 从聚类移除指定身份标签/别名（写入 tombstone），同步 FTS 与便携库 delta。 */
    suspend fun removePersonIdentityTag(clusterId: String, tagName: String): Boolean =
        withContext(Dispatchers.IO) {
            val dispTag = com.renyxin.localalbum.data.db.entity.UserTagEntity.displayName(tagName)
            val normTag = com.renyxin.localalbum.data.db.entity.UserTagEntity.normalizeName(tagName)
            if (normTag.isBlank()) return@withContext false
            val db = database ?: return@withContext false
            val ts = nextPortableMutationTimestamp()
            var removed = false
            val enqueuedLibs = db.withTransaction {
                val fcDao = db.faceClusterDao()
                val tagDao = db.faceClusterTagDao()
                val clusterUuid = fcDao.ensureClusterUuid(clusterId, ts)
                val existing = tagDao.getActiveForCluster(clusterUuid)
                    .firstOrNull { it.normalizedTag == normTag }
                val updated = tagDao.markDeleted(clusterUuid, normTag, ts)
                removed = updated > 0
                if (removed) {
                    val libs = registeredLibraryIds()
                    if (libs.isNotEmpty()) {
                        val effectiveName = existing?.tagName ?: dispTag.ifBlank { normTag }
                        val ops = libs.map { libId ->
                            libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.personTagRemoveOp(
                                opId = java.util.UUID.randomUUID().toString(),
                                deviceId = "local",
                                timestampMs = ts,
                                clusterUuid = clusterUuid,
                                tagName = effectiveName,
                                normalizedTag = normTag,
                            )
                        }
                        enqueuePendingDeltaOps(ops)
                    } else {
                        emptySet()
                    }
                } else {
                    emptySet()
                }
            }
            if (removed) {
                flushEnqueuedDeltas(enqueuedLibs)
                val affectedPaths = faceDao?.getFilePathsForCluster(clusterId).orEmpty()
                affectedPaths.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
                    mediaDao.syncFtsRowsFromMainTable(chunk)
                }
            }
            removed
        }

    /** 读取指定文件在 `feature_store` 中某插件的原始 JSON 载荷（如 `video:timeline_markers`）。 */
    suspend fun getFeatureStoreDataJson(filePath: String, pluginId: String): String? =
        withContext(Dispatchers.IO) {
            database?.featureStoreDao()?.getByFilePathAndPlugin(filePath, pluginId)?.dataJson
        }

    /** 隐藏或取消隐藏指定人物聚类（保留数据不删除，支持随时恢复），并同步 FTS 索引避免隐藏人物残留检索命中。 */
    suspend fun setFaceClusterHidden(clusterId: String, hidden: Boolean) = withContext(Dispatchers.IO) {
        val status = if (hidden) {
            com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity.STATUS_HIDDEN
        } else {
            com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity.STATUS_ACTIVE
        }
        val ts = nextPortableMutationTimestamp()
        val db = database
        val enqueuedLibs = if (db != null) {
            db.withTransaction {
                val fcDao = db.faceClusterDao()
                val clusterUuid = fcDao.ensureClusterUuid(clusterId, ts)
                fcDao.setClusterStatus(clusterId, status, ts)
                val libs = registeredLibraryIds()
                if (libs.isNotEmpty()) {
                    val ops = libs.map { libId ->
                        libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.personHideOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = ts,
                            clusterUuid = clusterUuid,
                            hidden = hidden,
                        )
                    }
                    enqueuePendingDeltaOps(ops)
                } else {
                    emptySet()
                }
            }
        } else {
            emptySet()
        }
        flushEnqueuedDeltas(enqueuedLibs)
        val affectedPaths = faceDao?.getFilePathsForCluster(clusterId).orEmpty()
        affectedPaths.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
            mediaDao.syncFtsRowsFromMainTable(chunk)
        }
    }

    /**
     * 将 [sourceClusterId] 合并入 [targetClusterId]：
     * - 迁移所有 faces.clusterId，并仅改写原本指向 sourceClusterId（或空）的 media_items.faceClusterId，
     *   避免覆盖合照上第三人的主聚类；
     * - 若目标尚未命名而源已有名称，自动继承源名称（兼容 face_cluster_meta 与 legacy faces.personName）；
     * - 在上限内把源聚类原型迁入目标聚类，再清理源聚类原型与元数据；
     * - 同步受影响照片的 FTS 索引（继承名称时同时刷新目标原有照片）。
     */
    suspend fun mergeFaceClusters(sourceClusterId: String, targetClusterId: String): Boolean =
        withContext(Dispatchers.IO) {
            if (sourceClusterId == targetClusterId) return@withContext false
            val fDao = faceDao ?: return@withContext false
            val db = database ?: return@withContext false
            val fcDao = db.faceClusterDao()
            val affectedPaths = fDao.getFilePathsForCluster(sourceClusterId)
            val sourceName = fcDao.latestPersonName(sourceClusterId)?.takeIf { it.isNotBlank() }
                ?: fDao.getPersonNameForCluster(sourceClusterId)?.takeIf { it.isNotBlank() }
            val targetName = fcDao.latestPersonName(targetClusterId)?.takeIf { it.isNotBlank() }
                ?: fDao.getPersonNameForCluster(targetClusterId)?.takeIf { it.isNotBlank() }
            val willInheritSourceName = targetName == null && sourceName != null
            val targetPathsBeforeMerge = fDao.getFilePathsForCluster(targetClusterId)
            val ts = nextPortableMutationTimestamp()

            var migratedSourceTags = false
            val enqueuedLibs = db.withTransaction {
                val sourceUuid = fcDao.ensureClusterUuid(sourceClusterId, ts)
                val targetUuid = fcDao.ensureClusterUuid(targetClusterId, ts)
                fDao.reassignCluster(sourceClusterId, targetClusterId)
                db.openHelper.writableDatabase.execSQL(
                    "UPDATE faces SET clusterUuid = ? WHERE clusterId = ?",
                    arrayOf(targetUuid, targetClusterId),
                )
                affectedPaths.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
                    mediaDao.updateFaceClusterIdWhereMatches(chunk, sourceClusterId, targetClusterId)
                }
                if (willInheritSourceName) {
                    fcDao.setPersonName(targetClusterId, sourceName, ts)
                } else if (targetName != null) {
                    fDao.setPersonName(targetClusterId, targetName)
                }
                val tagDao = db.faceClusterTagDao()
                val sourceTags = tagDao.getActiveForCluster(sourceUuid)
                if (sourceTags.isNotEmpty()) {
                    val existingTargetTags = tagDao.getActiveForCluster(targetUuid)
                        .associateBy { it.normalizedTag }
                    val migrated = sourceTags.filter { it.normalizedTag !in existingTargetTags }.map {
                        it.copy(clusterUuid = targetUuid, updatedAtMs = ts)
                    }
                    if (migrated.isNotEmpty()) {
                        tagDao.upsertAll(migrated)
                        migratedSourceTags = true
                    }
                    sourceTags.forEach { st ->
                        tagDao.markDeleted(sourceUuid, st.normalizedTag, ts)
                    }
                }
                val activeGen = fcDao.activeRun()?.generation
                if (activeGen != null) {
                    val maxProtos = com.renyxin.localalbum.core.analysis.FacePrototypePolicy.MAX_PROTOTYPES_PER_CLUSTER
                    val targetProtos = fcDao.prototypesForCluster(activeGen, targetClusterId, maxProtos)
                    val remainingSlots = (maxProtos - targetProtos.size).coerceAtLeast(0)
                    if (remainingSlots > 0) {
                        val sourceProtos = fcDao.prototypesForCluster(activeGen, sourceClusterId, remainingSlots)
                        val usedIndices = targetProtos.map { it.prototypeIndex }.toMutableSet()
                        val migrated = buildList {
                            for (proto in sourceProtos) {
                                val nextIndex = (0 until maxProtos).firstOrNull { it !in usedIndices } ?: break
                                usedIndices += nextIndex
                                add(proto.copy(clusterId = targetClusterId, prototypeIndex = nextIndex))
                            }
                        }
                        if (migrated.isNotEmpty()) {
                            fcDao.upsertPrototypes(migrated)
                        }
                    }
                }
                fcDao.deletePrototypesForCluster(sourceClusterId)
                fcDao.deleteMetaForCluster(sourceClusterId)

                val libs = registeredLibraryIds()
                if (libs.isNotEmpty()) {
                    val ops = libs.map { libId ->
                        libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.faceMergeOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = ts,
                            sourceClusterUuid = sourceUuid,
                            targetClusterUuid = targetUuid,
                        )
                    }
                    enqueuePendingDeltaOps(ops)
                } else {
                    emptySet()
                }
            }
            flushEnqueuedDeltas(enqueuedLibs)
            val pathsToSync = if (willInheritSourceName || migratedSourceTags) {
                (affectedPaths + targetPathsBeforeMerge).distinct()
            } else {
                affectedPaths
            }
            pathsToSync.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { chunk ->
                mediaDao.syncFtsRowsFromMainTable(chunk)
            }
            true
        }

    /**
     * 将指定照片从 [clusterId] 移除（用于修正单张误聚照片），并同步刷新该图的主聚类与 FTS 索引。
     */
    suspend fun removePhotoFromFaceCluster(clusterId: String, filePath: String) =
        withContext(Dispatchers.IO) {
            val fDao = faceDao ?: return@withContext
            val db = database
            val ts = nextPortableMutationTimestamp()
            val work: suspend () -> Set<String> = {
                val facesToRemove = fDao.getByFilePath(filePath).filter { it.clusterId == clusterId }
                val entity = if (db != null) mediaDao.getByFilePathLight(filePath) else null
                fDao.removePhotoFromCluster(clusterId, filePath)
                val remaining = fDao.getRemainingClusterIdForPhoto(filePath)
                if (remaining != null) {
                    mediaDao.setFaceClusterId(filePath, remaining)
                } else {
                    mediaDao.clearFaceClusterId(listOf(filePath))
                }
                val libId = resolveExternalLibraryId(filePath, entity?.libraryId)
                if (libId != null && db != null) {
                    val ops = facesToRemove.mapNotNull { face ->
                        val fk = face.faceKey?.takeIf { it.isNotBlank() }
                            ?: entity?.mediaKey?.takeIf { it.isNotBlank() }?.let { mk ->
                                com.renyxin.localalbum.core.storage.MediaLocator.computeFaceKey(
                                    mk, face.boxLeft, face.boxTop, face.boxRight, face.boxBottom,
                                )
                            }
                        if (fk.isNullOrBlank()) return@mapNotNull null
                        libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.faceRemoveOrReassignOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = ts,
                            faceKey = fk,
                            action = "REMOVE",
                            filePath = filePath,
                            mediaKey = entity?.mediaKey,
                        )
                    }
                    enqueuePendingDeltaOps(ops)
                } else {
                    emptySet()
                }
            }
            val enqueuedLibs = if (db != null) db.withTransaction { work() } else work()
            flushEnqueuedDeltas(enqueuedLibs)
            mediaDao.syncFtsRowsFromMainTable(listOf(filePath))
        }

    /**
     * 基于 active generation 持久原型计算相似人物合并建议（严格有界，最多读 512 个原型）。
     */
    suspend fun getFaceMergeSuggestions(maxDistance: Float = 0.42f): List<FaceMergeSuggestion> =
        withContext(Dispatchers.IO) {
            val fcDao = database?.faceClusterDao() ?: return@withContext emptyList()
            val provider = faceProviderFactory?.invoke()
            val providerScope = provider?.providerId ?: "builtin:face-detector"
            val modelScope = provider?.let { "dim:${it.embeddingDim}" } ?: "builtin:face-embedding-v1"
            val codec = com.renyxin.localalbum.core.analysis.FaceClusterer()

            val prototypes = fcDao.activePrototypesAfter(
                providerScope = providerScope,
                modelScope = modelScope,
                afterClusterId = "",
                afterPrototypeIndex = -1,
                limit = 512,
            )
            if (prototypes.size < 2) return@withContext emptyList()

            val byCluster = LinkedHashMap<String, MutableList<FloatArray>>()
            prototypes.forEach { proto ->
                val vec = runCatching { codec.parseEmbedding(proto.embedding) }.getOrNull() ?: return@forEach
                byCluster.getOrPut(proto.clusterId) { mutableListOf() }.add(vec)
            }
            val clusterIds = byCluster.keys.toList()
            if (clusterIds.size < 2) return@withContext emptyList()

            val suggestions = mutableListOf<FaceMergeSuggestion>()
            for (i in clusterIds.indices) {
                val c1 = clusterIds[i]
                val v1s = byCluster[c1] ?: continue
                for (j in (i + 1) until clusterIds.size) {
                    val c2 = clusterIds[j]
                    val v2s = byCluster[c2] ?: continue
                    var minDist = Float.POSITIVE_INFINITY
                    for (a in v1s) {
                        for (b in v2s) {
                            val d = com.renyxin.localalbum.core.analysis.FacePrototypePolicy.cosineDistance(a, b)
                            if (d < minDist) minDist = d
                        }
                    }
                    if (minDist <= maxDistance) {
                        suggestions += FaceMergeSuggestion(
                            sourceClusterId = c1,
                            targetClusterId = c2,
                            similarity = (1f - minDist).coerceIn(0f, 1f),
                        )
                    }
                }
            }
            suggestions.sortedByDescending { it.similarity }.take(20)
        }

    /** 查询单张照片中检测到的人物列表（用于查看器信息面板显示人脸头像与名称）。 */
    suspend fun getFacesForPhoto(filePath: String): List<PhotoFaceInfo> = withContext(Dispatchers.IO) {
        faceDao?.getFacesForPhoto(filePath).orEmpty().map { row ->
            PhotoFaceInfo(
                faceId = row.faceId,
                clusterId = row.clusterId,
                personName = row.personName,
                avatarPath = resolveExternalFaceAvatarPath(
                    filePath = filePath,
                    thumbnailPath = row.thumbnailPath,
                    faceKey = row.faceKey,
                ),
            )
        }
    }

    /** 显式调度人物原型维护；与强制重分析完全分离。 */
    fun startFaceClusterMaintenance() {
        if (!allowFaceClusterMaintenance) return
        appContext?.let(EditionConfiguration::enqueueFaceClusterMaintenance)
    }

    
    
    // ---- 统计 ----
    private suspend fun refreshStats() = withContext(Dispatchers.IO) {
        val sceneStats = mediaDao.getSceneTypeStats().associate { it.sceneType to it.cnt }
        _stats.value = AlbumStats(
            totalCount = mediaDao.getCount(),
            favoriteCount = mediaDao.getFavoriteCount(),
            // P2-3: 使用 COUNT 查询替代 getTrashed().size，避免全量加载回收站行
            trashedCount = mediaDao.getTrashedCount(),
            sceneTypeCounts = sceneStats,
        )
    }

    // ---- 树操作 ----
    fun findAlbumById(id: String): Album? {
        val roots = _albumTree.value
        return findAlbumInTree(roots, id)
    }

    private fun findAlbumInTree(albums: List<Album>, id: String): Album? {
        for (album in albums) {
            if (album.id == id) return album
            val found = findAlbumInTree(album.children, id)
            if (found != null) return found
        }
        return null
    }

    suspend fun updateAlbumCover(albumId: String, coverPath: String) {
        val album = findAlbumById(albumId) ?: return
        val updated = album.copy(summaryCoverPaths = listOf(coverPath))
        val newTree = replaceAlbumInTree(_albumTree.value, updated)
        _albumTree.value = newTree
    }

    private fun replaceAlbumInTree(albums: List<Album>, updated: Album): List<Album> {
        return albums.map { album ->
            if (album.id == updated.id) updated
            else album.copy(children = replaceAlbumInTree(album.children, updated))
        }
    }

    private val fallbackSmbConnectionPoolRef = java.util.concurrent.atomic.AtomicReference<com.renyxin.localalbum.core.storage.SmbConnectionPool?>(null)

    private fun resolveSmbConnectionPool(): com.renyxin.localalbum.core.storage.SmbConnectionPool {
        smbConnectionPool?.let { return it }
        fallbackSmbConnectionPoolRef.get()?.let { return it }
        val created = com.renyxin.localalbum.core.storage.SmbConnectionPool(
            credentialStore = smbCredentialStore,
            config = com.renyxin.localalbum.core.storage.SmbPoolConfig.forMobileRuntime(),
        )
        return if (fallbackSmbConnectionPoolRef.compareAndSet(null, created)) {
            created
        } else {
            created.close()
            fallbackSmbConnectionPoolRef.get()!!
        }
    }

    /**
     * 自适应突发节流：首次发射与空闲态单次变更零延迟透传；仅当短时间内连续收到 Room 表失效
     * （如缩略图Worker / 人脸维护后台任务批量写入）时，挂起收集器使 Room
     * 的 CONFLATED 失效通道自动合并，避免对 5.5 万+ 媒体表重复执行全表扫描。
     */
    private fun <T> Flow<T>.coalesceRoomBursts(
        minIntervalMs: Long,
        burstWindowMs: Long = maxOf(minIntervalMs * 2L, minIntervalMs),
    ): Flow<T> = flow {
        var lastEmitCompletedMs = 0L
        collect { value ->
            val nowMs = System.nanoTime() / 1_000_000L
            val sinceLast = if (lastEmitCompletedMs == 0L) Long.MAX_VALUE else (nowMs - lastEmitCompletedMs)
            emit(value)
            lastEmitCompletedMs = System.nanoTime() / 1_000_000L
            if (sinceLast < burstWindowMs && minIntervalMs > 0L) {
                delay(minIntervalMs)
            }
        }
    }

    /** 关闭 Repository 时释放协程作用域（由 AppContainer 管理生命周期时调用） */
    fun dispose() {
        // P1-1: 取消协程作用域，释放 stateIn 订阅和挂起任务
        scope.cancel()
        fallbackSmbConnectionPoolRef.getAndSet(null)?.let { pool ->
            runCatching { pool.close() }
        }
    }

    // ---- 内部方法 ----

    /** 目录详情独立 Paging 数据源；查询对象变化会重建 Pager。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun pagedMediaForDirectory(query: DirectoryMediaQuery): Flow<PagingData<MediaItem>> =
        allowOfflineExternalFlow.flatMapLatest { includeOffline ->
            val effectiveQuery = query.copy(includeOfflineExternal = includeOffline)
            Pager(
                config = gridMediaPagingConfig,
                pagingSourceFactory = {
                    mediaDao.directoryPagingSource(DirectoryMediaQueryMapper.paging(effectiveQuery).toRoomQuery())
                },
            ).flow.map { pagingData -> pagingData.map { it.toMediaItem() } }
        }

    private suspend fun rebuildTreeFromDirectorySummaries(
        summaries: List<DirectorySummary>? = null,
        rebuildRecommendations: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        val directorySummaries = summaries ?: mediaDao.getDirectorySummaries()
        if (directorySummaries.isEmpty()) {
            clearAll()
            return@withContext
        }
        val settings = withTimeoutOrNull(5000L) { settingsRepository.state.first() }
        val volumeAliases = database?.libraryVolumeDao()?.getAll()
            ?.associate { it.libraryId to it.alias }
            .orEmpty()
        val (tree, leaves) = albumBuilder.buildFromDirectorySummaries(
            summaries = directorySummaries,
            roots = settings?.scanRoots ?: emptyList(),
            sortMode = settings?.albumSortMode ?: 0,
            volumeAliases = volumeAliases,
        )
        _albumTree.value = tree
        _leafAlbums.value = leaves
        // 目录树保持轻量摘要；精选通过独立的有界候选查询补充真实媒体属性。
        // 每次数据库重建（包括扫描完成）都同步重建推荐，避免精选页永久为空。
        if (rebuildRecommendations) rebuildRecommendationPool(leaves)
    }

    private suspend fun publishIncrementalAlbumSnapshot(affectedDirectoryPaths: Set<String>) {
        val snapshotDao = database?.albumSnapshotDao()
            ?: return publishCommittedAlbumSnapshot()
        val affected = affectedDirectoryPaths.filter(String::isNotBlank).distinct()
        val now = System.currentTimeMillis()
        val summaries = affected.chunked(400).flatMap { chunk ->
            mediaDao.getDirectorySummariesForPaths(chunk)
        }
        snapshotDao.patchSnapshot(
            affectedDirectoryPaths = affected,
            entries = summaries.map { it.toSnapshotEntity(now) },
            version = now,
            updatedAtMs = now,
        )
        if (affected.isNotEmpty()) {
            rebuildTreeFromDirectorySummaries(
                snapshotDao.getDirectories().map { it.toDirectorySummary() },
                rebuildRecommendations = false,
            )
        }
    }

    /** 完整扫描成功后构造并原子发布新快照，再更新内存树。 */
    private suspend fun publishCommittedAlbumSnapshot() {
        val summaries = mediaDao.getDirectorySummaries()
        val now = System.currentTimeMillis()
        database?.albumSnapshotDao()?.replaceSnapshot(
            entries = summaries.map { it.toSnapshotEntity(now) },
            version = now,
            updatedAtMs = now,
        )
        rebuildTreeFromDirectorySummaries(summaries, rebuildRecommendations = false)
    }

    /** 缩略图发布阶段刷新相册快照后，重载内存相册树使封面立即可见（空摘要时清空内存树）。 */
    suspend fun reloadAlbumTreeFromSnapshot() {
        val includeOffline = allowOfflineExternalFlow.value
        val summaries = database?.albumSnapshotDao()?.getDirectories(includeOffline)?.map { it.toDirectorySummary() }
            ?: return
        rebuildTreeFromDirectorySummaries(summaries, rebuildRecommendations = false)
    }

    // ---- 外置卷挂载生命周期与清理隔离 (M5A Task 16) ----

    val libraryVolumes: Flow<List<com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity>> =
        database?.libraryVolumeDao()?.observeAll() ?: flowOf(emptyList())

    val hasOnlineExternalMedia: Flow<Boolean> = mediaDao.hasOnlineExternalMediaFlow()
        .coalesceRoomBursts(ROOM_FAST_BURST_THROTTLE_MS, ROOM_FAST_BURST_WINDOW_MS)

    private val _activePortableLeases =
        MutableStateFlow<Map<String, com.renyxin.localalbum.core.portable.PortableLeaseStatus>>(emptyMap())
    val activePortableLeases: StateFlow<List<com.renyxin.localalbum.core.portable.PortableLeaseStatus>> =
        _activePortableLeases
            .map { it.values.sortedBy { lease -> lease.alias } }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _activePortableSyncs =
        MutableStateFlow<Map<String, com.renyxin.localalbum.core.portable.PortableSyncProgress>>(emptyMap())
    val activePortableSyncs: StateFlow<List<com.renyxin.localalbum.core.portable.PortableSyncProgress>> =
        _activePortableSyncs
            .map { it.values.sortedBy { sync -> sync.alias } }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    fun updatePortableSyncProgress(
        libraryId: String,
        progress: com.renyxin.localalbum.core.portable.PortableSyncProgress?,
    ) {
        val current = _activePortableSyncs.value.toMutableMap()
        if (progress == null) {
            current.remove(libraryId)
        } else {
            current[libraryId] = progress
        }
        _activePortableSyncs.value = current
    }

    fun updatePortableLease(
        libraryId: String,
        lease: com.renyxin.localalbum.core.portable.PortableLeaseStatus?,
    ) {
        val current = _activePortableLeases.value.toMutableMap()
        if (lease == null || !isLeaseStillActive(lease)) {
            current.remove(libraryId)
        } else {
            current[libraryId] = lease
        }
        _activePortableLeases.value = current
    }

    private fun isLeaseStillActive(lease: com.renyxin.localalbum.core.portable.PortableLeaseStatus): Boolean =
        lease.leaseExpiresAtMs > 0L && System.currentTimeMillis() <= lease.leaseExpiresAtMs

    suspend fun findDualBackedUpPaths(paths: List<String>): Set<String> = withContext(Dispatchers.IO) {
        val distinct = paths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty()) return@withContext emptySet()
        val result = LinkedHashSet<String>()
        distinct.chunked(250).forEach { chunk ->
            result += mediaDao.findDualBackedUpPaths(chunk)
        }
        result
    }

    suspend fun prewarmExternalMediaKeys(paths: List<String>) = withContext(Dispatchers.IO) {
        val missing = paths.asSequence()
            .filter { com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(it) }
            .distinct()
            .filter { com.renyxin.localalbum.core.storage.PortableMediaCoilFetcher.getCachedMediaKey(it) == null }
            .toList()
        if (missing.isEmpty()) return@withContext
        val resolved = LinkedHashMap<String, String>(missing.size)
        missing.chunked(250).forEach { chunk ->
            mediaDao.getMediaKeysByFilePaths(chunk).forEach { row ->
                if (row.mediaKey.isNotBlank()) {
                    resolved[row.filePath] = row.mediaKey
                }
            }
        }
        if (resolved.isNotEmpty()) {
            com.renyxin.localalbum.core.storage.PortableMediaCoilFetcher.putCachedMediaKeys(resolved)
        }
    }

    fun isVolumeChannelWritable(libraryId: String): Boolean {
        val backend = storageBackendRegistry?.getBackend(libraryId)
        return backend?.isWritable == true
    }

    suspend fun probePortableCandidate(
        candidate: com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate,
        timeoutMs: Long = com.renyxin.localalbum.core.portable.PortableLibraryProbe.DEFAULT_PROBE_TIMEOUT_MS,
    ): Pair<com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeResult, com.renyxin.localalbum.core.storage.StorageBackend?> =
        withContext(Dispatchers.IO) {
            val probe = portableLibraryProbe
                ?: return@withContext com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeResult.Unreachable(
                    "便携库探测器未初始化",
                ) to null
            val ephemeralCredKey = if (
                candidate is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Smb &&
                !candidate.password.isNullOrEmpty() &&
                smbCredentialStore != null
            ) {
                val key = "probe_cred_${java.util.UUID.randomUUID().toString().replace("-", "").take(16)}"
                val chars = candidate.password.toCharArray()
                try {
                    smbCredentialStore.putSecret(key, chars)
                } finally {
                    java.util.Arrays.fill(chars, '\u0000')
                }
                key
            } else {
                null
            }
            var tempBackend: com.renyxin.localalbum.core.storage.StorageBackend? = null
            try {
                val effectiveTimeout = timeoutMs.coerceAtLeast(100L)
                val outcome = kotlinx.coroutines.withTimeoutOrNull(effectiveTimeout) {
                    val backend = buildTemporaryProbeBackend(candidate, ephemeralCredKey) { created ->
                        tempBackend = created
                    }
                        ?: return@withTimeoutOrNull com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeResult.Unreachable(
                            "无法构造该通道的存储后端",
                        ) to null
                    tempBackend = backend
                    val result = probe.probe(backend, candidate, effectiveTimeout)
                    result to backend
                }
                outcome ?: (com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeResult.Timeout(effectiveTimeout) to null)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeResult.Unreachable(
                    t.message ?: t::class.java.simpleName,
                ) to null
            } finally {
                if (ephemeralCredKey != null) {
                    runCatching { smbCredentialStore?.deleteSecret(ephemeralCredKey) }
                }
                (tempBackend as? com.renyxin.localalbum.core.storage.SmbStorageBackend)?.let { smb ->
                    smb.clearTransientPassword()
                    smbConnectionPool?.evictShare(smb.endpoint)
                    fallbackSmbConnectionPoolRef.get()?.evictShare(smb.endpoint)
                }
            }
        }

    suspend fun claimOrMergePortableCandidate(
        candidate: com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate,
        backend: com.renyxin.localalbum.core.storage.StorageBackend,
        metadata: com.renyxin.localalbum.core.portable.PortableLibraryProbe.LibraryMetadata? = null,
        initializeIfMissing: Boolean = false,
        aliasOverride: String? = null,
        syncInBackground: Boolean = false,
    ): com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity = withContext(Dispatchers.IO) {
        val probe = requireNotNull(portableLibraryProbe) { "PortableLibraryProbe 未初始化" }
        var credKey: String? = null
        if (candidate is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Smb &&
            !candidate.password.isNullOrEmpty()
        ) {
            val store = smbCredentialStore
            if (store != null) {
                credKey = "smb_${java.util.UUID.randomUUID().toString().replace("-", "").take(16)}"
                val chars = candidate.password.toCharArray()
                try {
                    store.putSecret(credKey, chars)
                } finally {
                    java.util.Arrays.fill(chars, '\u0000')
                }
            }
        }
        var claimBackend: com.renyxin.localalbum.core.storage.StorageBackend? = null
        var persisted = false
        try {
            // If the passed-in backend was an ephemeral SMB probe backend whose temporary secret was cleaned up,
            // construct a working SMB backend backed by the persisted credKey (or transient password) for claim I/O.
            val activeClaimBackend: com.renyxin.localalbum.core.storage.StorageBackend =
                if (candidate is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Smb &&
                    backend is com.renyxin.localalbum.core.storage.SmbStorageBackend &&
                    backend.libraryId.startsWith("probe-")
                ) {
                    val claimVolume = backend.volume.copy(
                        smbCredentialKey = credKey ?: backend.volume.smbCredentialKey,
                        smbReadOnly = !backend.isWritable,
                    )
                    val transientChars = if (credKey == null && !candidate.password.isNullOrEmpty()) {
                        candidate.password.toCharArray()
                    } else {
                        null
                    }
                    try {
                        com.renyxin.localalbum.core.storage.SmbStorageBackend(
                            volume = claimVolume,
                            pool = resolveSmbConnectionPool(),
                            transientPassword = transientChars,
                        )
                    } finally {
                        if (transientChars != null) {
                            java.util.Arrays.fill(transientChars, '\u0000')
                        }
                    }
                } else {
                    backend
                }
            claimBackend = activeClaimBackend

            val volume = probe.claimOrMergeVolume(
                backend = activeClaimBackend,
                candidate = candidate,
                metadata = metadata,
                initializeIfMissing = initializeIfMissing,
                aliasOverride = aliasOverride,
                smbCredentialKey = credKey,
            )
            persisted = true
            // Never leak temporary probe-<uuid> registrations in StorageBackendRegistry
            if (backend.libraryId != volume.libraryId) {
                storageBackendRegistry?.unregister(backend.libraryId)
            }
            if (activeClaimBackend.libraryId != volume.libraryId) {
                storageBackendRegistry?.unregister(activeClaimBackend.libraryId)
            }
            // Register real backend under final volume.libraryId
            if (backend.libraryId != volume.libraryId ||
                candidate is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Smb
            ) {
                buildConfiguredBackendForVolume(volume, candidate, probeChannelWritable = false)?.let { realBackend ->
                    storageBackendRegistry?.register(realBackend)
                }
            }
            if (syncInBackground) {
                updatePortableSyncProgress(
                    volume.libraryId,
                    com.renyxin.localalbum.core.portable.PortableSyncProgress(
                        libraryId = volume.libraryId,
                        alias = volume.alias,
                        phase = com.renyxin.localalbum.core.portable.PortableSyncProgress.SyncPhase.CONNECTING,
                        stageLabel = "准备同步外置库索引…",
                    ),
                )
                scope.launch {
                    try {
                        onSyncVolumeNow?.invoke(volume.libraryId)
                    } finally {
                        if (_activePortableSyncs.value[volume.libraryId]?.phase ==
                            com.renyxin.localalbum.core.portable.PortableSyncProgress.SyncPhase.CONNECTING
                        ) {
                            updatePortableSyncProgress(volume.libraryId, null)
                        }
                    }
                }
            } else {
                onSyncVolumeNow?.invoke(volume.libraryId)
            }
            volume
        } finally {
            if (!persisted && credKey != null) {
                runCatching { smbCredentialStore?.deleteSecret(credKey) }
            }
            val cb = claimBackend
            if (cb != null && cb !== backend && cb is com.renyxin.localalbum.core.storage.SmbStorageBackend) {
                cb.clearTransientPassword()
                smbConnectionPool?.evictShare(cb.endpoint)
                fallbackSmbConnectionPoolRef.get()?.evictShare(cb.endpoint)
            }
        }
    }

    suspend fun triggerVolumeSyncNow(libraryId: String) = withContext(Dispatchers.IO) {
        onSyncVolumeNow?.invoke(libraryId)
    }

    suspend fun runPortableMobileFallback(
        libraryId: String,
    ): com.renyxin.localalbum.core.portable.MobileFallbackOutcome = withContext(Dispatchers.IO) {
        val runner = portableMobileFallbackRunner
            ?: return@withContext com.renyxin.localalbum.core.portable.MobileFallbackOutcome(
                success = false,
                errorMessage = "当前版本不支持本机兜底识别",
            )
        runner.runManualFallback(libraryId)
    }

    suspend fun exportDatabaseToStream(
        outputStream: java.io.OutputStream,
        scratchParentDir: java.io.File? = null,
        deviceModel: String = android.os.Build.MODEL,
    ): DatabaseExporter.ExportResult = withContext(Dispatchers.IO) {
        val exporter = databaseExporter
            ?: return@withContext DatabaseExporter.ExportResult(
                success = false,
                errorMessage = "DatabaseExporter 未初始化",
            )
        withExclusiveBackupMaintenance {
            exporter.exportToStream(
                outputStream = outputStream,
                scratchParentDir = scratchParentDir,
                deviceModel = deviceModel,
            )
        }
    }

    suspend fun exportPortableArchiveStreaming(
        outputStream: java.io.OutputStream,
        scope: com.renyxin.localalbum.data.backup.PortableArchiveExporter.ExportScope =
            com.renyxin.localalbum.data.backup.PortableArchiveExporter.ExportScope.All,
        includeOriginals: Boolean = false,
    ): com.renyxin.localalbum.data.backup.PortableArchiveExporter.PortableExportResult =
        withContext(Dispatchers.IO) {
            val exporter = portableArchiveExporter
                ?: return@withContext com.renyxin.localalbum.data.backup.PortableArchiveExporter.PortableExportResult(
                    success = false,
                    errorMessage = "PortableArchiveExporter 未初始化",
                )
            withExclusiveBackupMaintenance {
                exporter.exportStreaming(
                    outputStream = outputStream,
                    scope = scope,
                    includeOriginals = includeOriginals,
                    storageBackendRegistry = storageBackendRegistry,
                )
            }
        }

    suspend fun mergePortableArchiveFromStream(
        inputStream: java.io.InputStream,
        rootMapping: Map<String, String> = emptyMap(),
    ): com.renyxin.localalbum.data.backup.PortableArchiveImporter.PortableMergeResult =
        withContext(Dispatchers.IO) {
            val importer = portableArchiveImporter
                ?: return@withContext com.renyxin.localalbum.data.backup.PortableArchiveImporter.PortableMergeResult(
                    success = false,
                    errorMessage = "PortableArchiveImporter 未初始化",
                )
            val result = withExclusiveBackupMaintenance {
                importer.mergeFromStream(inputStream = inputStream, rootMapping = rootMapping)
            }
            if (result.success) {
                reloadAlbumTreeFromSnapshot()
                refreshStats()
            }
            result
        }

    suspend fun coldArchiveToVolume(
        localPaths: List<String>,
        targetLibraryId: String,
        targetSubdir: String,
        cleanupPolicy: com.renyxin.localalbum.core.portable.ColdArchiveMigrator.LocalCleanupPolicy,
    ): com.renyxin.localalbum.core.portable.ColdArchiveMigrator.ColdArchiveResult =
        withContext(Dispatchers.IO) {
            val migrator = coldArchiveMigrator
                ?: return@withContext com.renyxin.localalbum.core.portable.ColdArchiveMigrator.ColdArchiveResult(
                    success = false,
                    failedPaths = localPaths,
                    errorMessage = "ColdArchiveMigrator 未初始化",
                )
            val volume = database?.libraryVolumeDao()?.getById(targetLibraryId)
                ?: return@withContext com.renyxin.localalbum.core.portable.ColdArchiveMigrator.ColdArchiveResult(
                    success = false,
                    failedPaths = localPaths,
                    errorMessage = "未找到目标外置卷",
                )
            val backend = storageBackendRegistry?.getBackend(targetLibraryId)
                ?: return@withContext com.renyxin.localalbum.core.portable.ColdArchiveMigrator.ColdArchiveResult(
                    success = false,
                    failedPaths = localPaths,
                    deniedReadOnly = true,
                    errorMessage = "目标外置卷未挂载",
                )
            val result = migrator.migrateToVolume(
                localPaths = localPaths,
                targetVolume = volume,
                targetBackend = backend,
                targetSubdir = targetSubdir,
                cleanupPolicy = cleanupPolicy,
            )
            if (result.migratedCount > 0) {
                reloadAlbumTreeFromSnapshot()
                refreshStats()
            }
            result
        }

    private suspend fun buildTemporaryProbeBackend(
        candidate: com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate,
        ephemeralSmbCredKey: String? = null,
        onBackendCreated: ((com.renyxin.localalbum.core.storage.StorageBackend) -> Unit)? = null,
    ): com.renyxin.localalbum.core.storage.StorageBackend? {
        val tempLibId = "probe-${java.util.UUID.randomUUID().toString().replace("-", "").take(12)}"
        return buildConfiguredBackendForVolume(
            volume = when (candidate) {
                is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Local ->
                    com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity(
                        libraryId = tempLibId,
                        alias = candidate.alias ?: "probe",
                        transportKind = com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity.TRANSPORT_LOCAL,
                        localRootPath = candidate.rootPath,
                    )
                is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Saf ->
                    com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity(
                        libraryId = tempLibId,
                        alias = candidate.displayName ?: "probe",
                        transportKind = com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity.TRANSPORT_SAF,
                        safTreeUri = candidate.treeUri,
                    )
                is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Smb ->
                    com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity(
                        libraryId = tempLibId,
                        alias = candidate.alias ?: candidate.share,
                        transportKind = com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity.TRANSPORT_SMB,
                        smbHost = candidate.host,
                        smbPort = candidate.port,
                        smbShare = candidate.share,
                        smbSubdir = candidate.subdir.ifBlank { null },
                        smbUsername = candidate.username,
                        smbCredentialKey = ephemeralSmbCredKey,
                    )
            },
            candidate = candidate,
            probeChannelWritable = true,
            onBackendCreated = onBackendCreated,
        )
    }

    private suspend fun buildConfiguredBackendForVolume(
        volume: com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity,
        candidate: com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate,
        probeChannelWritable: Boolean = true,
        onBackendCreated: ((com.renyxin.localalbum.core.storage.StorageBackend) -> Unit)? = null,
    ): com.renyxin.localalbum.core.storage.StorageBackend? {
        return when (candidate) {
            is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Local -> {
                val root = java.io.File(candidate.rootPath)
                if (!root.isDirectory) return null
                val b = com.renyxin.localalbum.core.storage.LocalStorageBackend(
                    libraryId = volume.libraryId,
                    rootDir = root,
                    initialWritable = !volume.localReadOnly,
                )
                onBackendCreated?.invoke(b)
                if (probeChannelWritable) b.probeWritable()
                b
            }
            is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Saf -> {
                val ctx = appContext ?: return null
                val uri = runCatching { android.net.Uri.parse(candidate.treeUri) }.getOrNull() ?: return null
                val b = com.renyxin.localalbum.core.storage.SafStorageBackend(
                    context = ctx,
                    libraryId = volume.libraryId,
                    treeUri = uri,
                    initialWritable = !volume.safReadOnly,
                )
                onBackendCreated?.invoke(b)
                if (probeChannelWritable) b.probeWritable()
                b
            }
            is com.renyxin.localalbum.core.portable.PortableLibraryProbe.ProbeCandidate.Smb -> {
                val pool = resolveSmbConnectionPool()
                val transientChars = if (
                    volume.smbCredentialKey == null &&
                    !candidate.password.isNullOrEmpty()
                ) {
                    candidate.password.toCharArray()
                } else {
                    null
                }
                val b = com.renyxin.localalbum.core.storage.SmbStorageBackend(
                    volume = volume,
                    pool = pool,
                    transientPassword = transientChars,
                )
                if (transientChars != null) {
                    java.util.Arrays.fill(transientChars, '\u0000')
                }
                onBackendCreated?.invoke(b)
                try {
                    if (probeChannelWritable) b.probeWritable()
                } catch (t: Throwable) {
                    b.clearTransientPassword()
                    smbConnectionPool?.evictShare(b.endpoint)
                    fallbackSmbConnectionPoolRef.get()?.evictShare(b.endpoint)
                    throw t
                }
                b
            }
        }
    }

    suspend fun setVolumeClearThumbsOnDisconnect(libraryId: String, enabled: Boolean) =
        withContext(Dispatchers.IO) {
            database?.libraryVolumeDao()?.setClearThumbsOnDisconnect(libraryId, enabled)
        }

    suspend fun onExternalVolumeMediaReady(libraryId: String) = withContext(Dispatchers.IO) {
        reloadAlbumTreeFromSnapshot()
        refreshStats()
        resetRecommendationPoolForVolumeChange()
    }

    suspend fun onExternalVolumeMounted(libraryId: String) = withContext(Dispatchers.IO) {
        remoteCachePrewarmer?.scheduleWarmup(libraryId)
        com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
        reloadAlbumTreeFromSnapshot()
        refreshStats()
        resetRecommendationPoolForVolumeChange()
        if (!isCoreScanActive() && mediaDao.getCount() > 0) {
            scope.launch {
                runCatching { refreshRecommendations() }
                    .onFailure { Log.w(TAG, "外置卷挂载后刷新精选推荐失败: $libraryId", it) }
            }
        }
        maybeScheduleUnclusteredFaceMaintenance()
    }

    suspend fun onExternalVolumeDisconnected(
        libraryId: String,
        clearExternalThumbs: Boolean,
    ) = withContext(Dispatchers.IO) {
        remoteCachePrewarmer?.cancelLibrary(libraryId)
        updatePortableLease(libraryId, null)
        com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
        pruneSemanticSearchResultsForLibrary(libraryId)
        reloadAlbumTreeFromSnapshot()
        refreshStats()
        invalidateRecommendations()
        if (!isCoreScanActive() && mediaDao.getCount() > 0) {
            scope.launch {
                runCatching { refreshRecommendations() }
                    .onFailure { Log.w(TAG, "外置卷断开后重建精选推荐失败: $libraryId", it) }
            }
        }
        if (clearExternalThumbs) {
            clearExternalThumbCache(libraryId)
        }
    }

    private suspend fun resetRecommendationPoolForVolumeChange() {
        recommendationMutex.withLock {
            diversifiedRecommendationPool = emptyList()
            recommendationCursor = 0
            pendingRestoredCursor = null
        }
    }

    private suspend fun maybeScheduleUnclusteredFaceMaintenance() {
        if (!allowFaceClusterMaintenance) return
        val unclusteredCount = runCatching {
            database?.faceDao()?.countUnclusteredOnlineFaces() ?: 0
        }.getOrDefault(0)
        if (unclusteredCount > 0) {
            startFaceClusterMaintenance()
        }
    }

    suspend fun disconnectVolume(
        libraryId: String,
        clearExternalThumbs: Boolean,
    ) = withContext(Dispatchers.IO) {
        updatePortableSyncProgress(libraryId, null)
        val db = database
        if (db != null) {
            db.withTransaction {
                db.libraryVolumeDao().setOnlineState(libraryId, false)
                mediaDao.setVolumeOnlineState(libraryId, false)
            }
        } else {
            mediaDao.setVolumeOnlineState(libraryId, false)
        }
        onExternalVolumeDisconnected(libraryId, clearExternalThumbs)
    }

    suspend fun clearExternalThumbCache(libraryId: String? = null) = withContext(Dispatchers.IO) {
        val db = database
        if (libraryId != null) {
            if (db != null) {
                clearCachedThumbsForLibrary(db, libraryId)
            }
            remoteCacheManager?.evictLibrary(libraryId)
            externalShareCache?.evictByPrefix(libraryId)
            appContext?.let { ctx ->
                runCatching {
                    val memCache = coil.Coil.imageLoader(ctx).memoryCache ?: return@runCatching
                    val marker = "ext://$libraryId/"
                    val toRemove = memCache.keys.filter { it.key.contains(marker) }
                    toRemove.forEach { memCache.remove(it) }
                }
            }
        } else {
            if (db != null) {
                db.libraryVolumeDao().getAll().forEach { vol ->
                    clearCachedThumbsForLibrary(db, vol.libraryId)
                }
            }
            remoteCacheManager?.evictAll()
            externalShareCache?.evictAll()
            appContext?.let { ctx ->
                runCatching { coil.Coil.imageLoader(ctx).memoryCache?.clear() }
            }
        }
    }

    suspend fun removeVolumeCompletely(libraryId: String) = withContext(Dispatchers.IO) {
        val db = database
        val volume = db?.libraryVolumeDao()?.getById(libraryId)

        // Cancel in-flight syncs and tear down active SMB sockets first so DB writes never block.
        remoteCachePrewarmer?.cancelLibrary(libraryId)
        onVolumeRemoved?.invoke(libraryId)
        updatePortableSyncProgress(libraryId, null)
        updatePortableLease(libraryId, null)

        if (db != null) {
            db.withTransaction {
                db.libraryVolumeDao().deleteById(libraryId)
                db.syncDeviceCursorDao().deleteByLibrary(libraryId)
                db.pendingPortableDeltaDao().deleteByLibrary(libraryId)
            }
        }

        clearExternalThumbCache(libraryId)

        var afterPath = ""
        while (true) {
            val chunk = mediaDao.getPathsByLibraryIdAfter(
                libraryId = libraryId,
                afterPath = afterPath,
                limit = MediaDeletionCoordinator.CHUNK_SIZE,
            )
            if (chunk.isEmpty()) break
            afterPath = chunk.last()
            mediaDeletionCoordinator?.purge(chunk, removeFromHomeSnapshot = true)
            if (chunk.size < MediaDeletionCoordinator.CHUNK_SIZE) break
        }

        if (db != null) {
            db.withTransaction {
                val summaries = db.mediaDao().getDirectorySummaries()
                db.albumSnapshotDao().rebuildFromDirectorySummaries(
                    summaries = summaries,
                    version = System.currentTimeMillis(),
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
        }

        volume?.smbCredentialKey
            ?.takeIf { it.isNotBlank() }
            ?.let { key -> smbCredentialStore?.deleteSecret(key) }

        pruneSemanticSearchResultsForLibrary(libraryId)
        com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
        reloadAlbumTreeFromSnapshot()
        refreshStats()
    }

    private suspend fun clearCachedThumbsForLibrary(db: AppDatabase, libraryId: String) {
        val cacheDao = db.thumbnailCacheDao()
        var afterPath = ""
        while (true) {
            val chunk = mediaDao.getPathsByLibraryIdAfter(
                libraryId = libraryId,
                afterPath = afterPath,
                limit = DATABASE_DELETE_BATCH_SIZE,
            )
            if (chunk.isEmpty()) break
            afterPath = chunk.last()
            val entries = cacheDao.getByPaths(chunk)
            entries.forEach { entry ->
                runCatching { java.io.File(entry.path).delete() }
            }
            cacheDao.deleteByPaths(chunk)
            if (chunk.size < DATABASE_DELETE_BATCH_SIZE) break
        }
    }

    private fun pruneSemanticSearchResultsForLibrary(libraryId: String) {
        val prefix = "${com.renyxin.localalbum.core.storage.MediaLocator.EXT_SCHEME}$libraryId/"
        val current = _semanticSearchResults.value
        if (current.isEmpty()) return
        val filtered = current.filterNot { it.mediaItem.filePath.startsWith(prefix) }
        if (filtered.size != current.size) {
            _semanticSearchResults.value = filtered
        }
    }

    

    fun isCoreScanActive(): Boolean = when (coreScanState.value) {
        CoreScanState.DISCOVERING,
        CoreScanState.APPLYING_CHANGES,
        CoreScanState.RECONCILING_DELETES,
        CoreScanState.PUBLISHING,
        -> true
        else -> false
    }

    private suspend fun currentDiscoveryConfig(): DiscoveryConfig {
        val settings = settingsRepository.state.first()
        val allowOffline = externalVolumePreferencesStore?.allowOfflineCachedBrowse?.first() ?: false
        val hasOfflineVols = database?.libraryVolumeDao()?.getAll()
            ?.any { vol -> storageBackendRegistry?.getBackend(vol.libraryId) == null } ?: false
        return DiscoveryConfig(
            x = settings.recommendationTasteExploreX,
            y = settings.recommendationVarietyFocusY,
            hideUtilityMedia = settings.recommendationHideUtilityMedia,
            mediaFilter = settings.recommendationMediaFilter,
            allowOfflineCachedBrowse = allowOffline,
            hasOfflineExternalVolumes = hasOfflineVols,
            enableSemanticSearch = semanticSearchEnabled,
            showPeopleAlbums = allowFaceClusterMaintenance,
        )
    }

    suspend fun refreshDiscovery(incrementEpoch: Boolean = true) = withContext(Dispatchers.IO) {
        val coordinator = resolvedDiscoveryCoordinator ?: run {
            rebuildRecommendationPool(_leafAlbums.value)
            return@withContext
        }
        val config = currentDiscoveryConfig()
        _discoveryState.value = _discoveryState.value.copy(
            isLoading = true,
            moodParams = com.renyxin.localalbum.core.recommendation.RecommendationQuadrantPolicy.resolve(config.x, config.y),
        )
        val next = coordinator.refresh(config = config, incrementEpoch = incrementEpoch)
        _discoveryState.value = next
        _recommendations.value = next.themes.map { it.toRecommendation() }
    }

    suspend fun loadMoreDiscovery() = withContext(Dispatchers.IO) {
        val coordinator = resolvedDiscoveryCoordinator ?: return@withContext
        val current = _discoveryState.value
        if (current.isLoading || current.isLoadingMore || !current.hasMore) return@withContext
        _discoveryState.value = current.copy(isLoadingMore = true)
        val next = coordinator.loadMore(currentDiscoveryConfig())
        _discoveryState.value = next
    }

    suspend fun setRecommendationQuadrant(x: Float, y: Float) {
        settingsRepository.setRecommendationQuadrant(x, y)
        val params = com.renyxin.localalbum.core.recommendation.RecommendationQuadrantPolicy.resolve(x, y)
        _discoveryState.value = _discoveryState.value.copy(moodParams = params)
        synchronized(discoveryJobLock) {
            pendingQuadrantRefreshJob?.cancel()
            pendingQuadrantRefreshJob = scope.launch {
                kotlinx.coroutines.delay(150L)
                runCatching { refreshDiscovery(incrementEpoch = true) }
            }
        }
    }

    suspend fun setRecommendationHideUtilityMedia(hide: Boolean) {
        settingsRepository.setRecommendationHideUtilityMedia(hide)
        refreshDiscovery(incrementEpoch = false)
    }

    suspend fun setRecommendationMediaFilter(filter: DiscoveryMediaFilter) {
        settingsRepository.setRecommendationMediaFilter(filter)
        refreshDiscovery(incrementEpoch = false)
    }

    suspend fun recordViewerVisit(
        filePath: String,
        rawDwellMs: Long,
        videoWatchRatio: Float = 0f,
        zoomed: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            resolvedEngagementRecorder?.recordViewerVisit(
                filePath = filePath,
                parentPath = filePath.substringBeforeLast('/', ""),
                rawDwellMs = rawDwellMs,
                videoWatchRatio = videoWatchRatio,
                zoomed = zoomed,
            )
        }
    }

    fun recordDiscoveryExposure(filePath: String) {
        resolvedEngagementRecorder?.recordExposure(
            filePath = filePath,
            parentPath = filePath.substringBeforeLast('/', ""),
        )
    }

    suspend fun flushDiscoveryExposures() = withContext(Dispatchers.IO) {
        runCatching { resolvedEngagementRecorder?.flushNow() }
    }

    suspend fun dislikeMedia(filePath: String): Long = withContext(Dispatchers.IO) {
        val ts = resolvedEngagementRecorder?.markDisliked(
            filePath = filePath,
            parentPath = filePath.substringBeforeLast('/', ""),
        ) ?: 0L
        resolvedDiscoveryCoordinator?.let { coord ->
            coord.removeDislikedFromCurrentState(filePath)
            _discoveryState.value = coord.snapshotState()
        }
        ts
    }

    suspend fun undoDislikeMedia(filePath: String) = withContext(Dispatchers.IO) {
        resolvedEngagementRecorder?.undoDislike(filePath)
        resolvedDiscoveryCoordinator?.let { coord ->
            coord.restoreUndislikedState(filePath)
            _discoveryState.value = coord.snapshotState()
        }
    }

    suspend fun clearRecommendationHistory() = withContext(Dispatchers.IO) {
        resolvedEngagementRecorder?.clearAll()
        resolvedDiscoveryCoordinator?.invalidateAll()
        refreshDiscovery(incrementEpoch = true)
    }

    /** User-triggered refresh now drives the 4-stage discovery coordinator. */
    suspend fun refreshRecommendations() = withContext(Dispatchers.IO) {
        if (isCoreScanActive()) return@withContext
        refreshDiscovery(incrementEpoch = true)
    }

    /**
     * 扫描结束后的后台增强回调：不再运行旧推荐引擎或覆写非空推荐流；
     * 仅失效陈旧向量品味缓存，且仅在当前推荐快照为空（冷启动首次扫描完成）时触发一次首批生成。
     */
    suspend fun refreshRecommendationsForDirectories(directoryPaths: Set<String>) = withContext(Dispatchers.IO) {
        if (isCoreScanActive() || directoryPaths.isEmpty()) return@withContext
        vectorTasteRetriever.invalidate()
        val current = _discoveryState.value
        if (current.feed.isEmpty() && current.themes.isEmpty()) {
            refreshDiscovery(incrementEpoch = false)
        }
    }

    /**
     * 将轻量目录摘要与数据库中的全部媒体合并为推荐输入。
     * 数据库使用稳定 keyset 分页读取；构建出的轮换池覆盖全部未回收媒体。
     */
    private suspend fun rebuildRecommendationPool(leafs: List<Album>) {
        val allMedia = mutableListOf<MediaItem>()
        var afterPath: String? = null
        do {
            val page = mediaDao.getRecommendationPageAfter(afterPath, RECOMMENDATION_PAGE_SIZE)
            allMedia += page.map { it.toMediaItem() }
            afterPath = page.lastOrNull()?.filePath
        } while (page.size == RECOMMENDATION_PAGE_SIZE)

        val candidatesByDirectory = allMedia.groupBy { it.filePath.substringBeforeLast('/', "") }
        val albumsByPath = leafs.associateBy { it.directoryPath }
        val hydrated = candidatesByDirectory.map { (directoryPath, items) ->
            albumsByPath[directoryPath]?.copy(
                mediaItems = items,
                directMediaCount = items.size,
            ) ?: Album(
                id = java.util.UUID.nameUUIDFromBytes(directoryPath.toByteArray()).toString(),
                name = directoryPath.substringAfterLast('/').ifEmpty { directoryPath },
                directoryPath = directoryPath,
                mediaItems = items,
                directMediaCount = items.size,
            )
        }
        // 不要在每次刷新时清空推荐池和游标。旧实现会令下面的内部刷新每次都从
        // 同一个确定性排序的首批开始，导致刷新按钮看起来完全失效。
        refreshRecommendations(hydrated)
    }

    /**
     * 内部刷新逻辑：基于给定的叶子相册列表生成推荐批次。
     */
    private suspend fun refreshRecommendations(leafs: List<Album>) {
        // P3-1: 加锁保护共享的推荐池/游标，避免并发刷新导致状态错乱
        recommendationMutex.withLock {
            if (diversifiedRecommendationPool.isEmpty()) {
                rebuildRecommendationPoolLocked(leafs)
                // 进程重启后的首次刷新：沿用快照恢复的游标继续轮换，而不是从
                // 确定性排序的首批重放——否则用户感知为"重启后刷新永远同样内容"。
                recommendationCursor = (pendingRestoredCursor ?: 0)
                    .coerceIn(0, diversifiedRecommendationPool.size)
                if (recommendationCursor >= diversifiedRecommendationPool.size) {
                    // 快照时恰好轮完一整轮：从头开始新一轮
                    recommendationCursor = 0
                }
                pendingRestoredCursor = null
            } else if (recommendationCursor >= diversifiedRecommendationPool.size) {
                // 仅在全部文件完成一轮后重建。每个文件在一轮中只属于一个推荐。
                rebuildRecommendationPoolLocked(leafs)
                recommendationCursor = 0
            }

            val nextBatch = diversifiedRecommendationPool
                .drop(recommendationCursor)
                .take(recommendationBatchSize)

            recommendationCursor += nextBatch.size
            _recommendations.value = nextBatch
            persistRecommendationSnapshot()
        }
    }

    /** 池重建（调用方必须已持有 [recommendationMutex]）。 */
    private suspend fun rebuildRecommendationPoolLocked(leafs: List<Album>) {
        val allMedia = leafs.flatMap { it.mediaItems }
        val allRecs = recommendationEngine.generateAll(leafs)
        val diversified = recommendationDiversifier.selectAll(allRecs)
        diversifiedRecommendationPool = recommendationFileRotator.build(diversified, allMedia)
    }

    /** 清除内存与磁盘上的推荐缓存（用于语义/场景模型切换后失效旧向量空间推荐）。 */
    suspend fun invalidateRecommendations() {
        vectorTasteRetriever.invalidate()
        resolvedDiscoveryCoordinator?.invalidateAll()
        _discoveryState.value = DiscoveryState()
        recommendationMutex.withLock {
            diversifiedRecommendationPool = emptyList()
            recommendationCursor = 0
            pendingRestoredCursor = null
            _recommendations.value = emptyList()
            recommendationSnapshotStore?.clear()
        }
    }

    /** 把当前批次与游标写入快照（调用方必须已持有 [recommendationMutex]）。 */
    private fun persistRecommendationSnapshot() {
        val store = recommendationSnapshotStore ?: return
        store.save(cursor = recommendationCursor, batch = _recommendations.value)
    }

    /**
     * 冷启动恢复：快照批次按路径回查数据库重建 MediaItem 后直接上屏；
     * 游标暂存 [pendingRestoredCursor] 供首次刷新续轮。无快照（首次安装/快照
     * 失效）时等目录树就绪且不在核心扫描期，自动建池一次。
     */
    private suspend fun restoreRecommendationSnapshot() {
        val store = recommendationSnapshotStore
        if (store == null) {
            maybeScheduleUnclusteredFaceMaintenance()
            return
        }
        val coord = resolvedDiscoveryCoordinator
        if (coord != null) {
            val restored = runCatching { coord.restoreSnapshot(currentDiscoveryConfig()) }.getOrNull()
            if (restored != null) {
                _discoveryState.value = restored
                _recommendations.value = restored.themes.map { it.toRecommendation() }
                maybeScheduleUnclusteredFaceMaintenance()
                return
            }
        }
        val snapshot = store.load()
        if (snapshot == null || snapshot.entries.isEmpty()) {
            if (mediaDao.getCount() > 0) {
                _leafAlbums.first { it.isNotEmpty() }
                if (!isCoreScanActive()) {
                    runCatching { refreshRecommendations() }
                        .onFailure { Log.w(TAG, "启动自动建池失败", it) }
                }
            }
            maybeScheduleUnclusteredFaceMaintenance()
            return
        }
        val itemsByPath = lookupMediaByPaths(snapshot.entries.flatMap { it.paths }.distinct())
        val restored = snapshot.entries.mapNotNull { entry ->
            val items = entry.paths.mapNotNull { itemsByPath[it] }
            if (items.isEmpty()) {
                null
            } else {
                Recommendation(
                    albumId = entry.albumId,
                    albumName = entry.albumName,
                    directoryPath = entry.directoryPath,
                    windowStart = Instant.ofEpochMilli(entry.windowStartMs),
                    windowEnd = Instant.ofEpochMilli(entry.windowEndMs),
                    mediaItems = items,
                    reason = entry.reason,
                    score = entry.score,
                    category = entry.category,
                )
            }
        }
        if (restored.isEmpty()) {
            if (mediaDao.getCount() > 0 && !isCoreScanActive()) {
                runCatching { refreshRecommendations() }
                    .onFailure { Log.w(TAG, "快照失效后重建精选推荐失败", it) }
            }
            maybeScheduleUnclusteredFaceMaintenance()
            return
        }
        recommendationMutex.withLock {
            // 恢复期间若已有更新鲜的批次发布（如增量扫描触发的目录级刷新），不覆盖
            if (_recommendations.value.isEmpty()) {
                pendingRestoredCursor = snapshot.cursor
                _recommendations.value = restored
            }
        }
        maybeScheduleUnclusteredFaceMaintenance()
    }

    /** 按路径批量回查媒体行；IN 查询按 SQLite 宿主变量上限分批。 */
    private suspend fun lookupMediaByPaths(paths: List<String>): Map<String, MediaItem> {
        if (paths.isEmpty()) return emptyMap()
        val result = HashMap<String, MediaItem>(paths.size)
        paths.chunked(SNAPSHOT_PATH_QUERY_BATCH).forEach { batch ->
            mediaDao.getMediaByPaths(batch).forEach { entity ->
                result[entity.filePath] = entity.toMediaItem()
            }
        }
        return result
    }

    private fun clearAll() {
        _albumTree.value = emptyList()
        _leafAlbums.value = emptyList()
        _recommendations.value = emptyList()
    }

    private suspend fun removeFromMemoryTree(@Suppress("UNUSED_PARAMETER") paths: Set<String>) =
        rebuildTreeFromDirectorySummaries()

    /** 暴露 MediaDao 供兼容 Worker 使用。 */
    internal fun getMediaDao(): MediaDao = mediaDao

    // ---- 统一智能标签可用性（隐藏 0 命中项，Full / Lite 通用） ----

    val smartTagAvailability: Flow<com.renyxin.localalbum.core.model.SmartTagAvailability> by lazy {
        @Suppress("USELESS_ELVIS")
        val domainFlow = (mediaDao.observeMediaDomainCounts() ?: flowOf(emptyList()))
            .coalesceRoomBursts(ROOM_SMART_TAG_BURST_THROTTLE_MS, ROOM_HEAVY_BURST_WINDOW_MS)
        @Suppress("USELESS_ELVIS")
        val aigcFlow = (mediaDao.observeAigcCount() ?: flowOf(0))
            .coalesceRoomBursts(ROOM_SMART_TAG_BURST_THROTTLE_MS, ROOM_HEAVY_BURST_WINDOW_MS)
        kotlinx.coroutines.flow.combine(domainFlow, aigcFlow) { domainCounts, aigcCount ->
            val map = linkedMapOf<com.renyxin.localalbum.core.model.SmartTagKey, Int>()
            domainCounts.forEach { row ->
                val key = com.renyxin.localalbum.core.model.SmartTagKey.fromDomain(row.mediaDomain)
                if (key != null && row.cnt > 0) {
                    map[key] = (map[key] ?: 0) + row.cnt
                }
            }
            if (aigcCount > 0) {
                map[com.renyxin.localalbum.core.model.SmartTagKey.AIGC] = aigcCount
            }
            com.renyxin.localalbum.core.model.SmartTagAvailability(map)
        }
    }

    // ---- 自定义多级虚拟相册（纯索引，不移动/复制原文件） ----

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val customAlbumTree: Flow<List<com.renyxin.localalbum.core.model.CustomAlbumNode>> by lazy {
        val dao = customAlbumDao
        if (dao == null) {
            flowOf(emptyList())
        } else {
            allowOfflineExternalFlow.flatMapLatest { includeOffline ->
                @Suppress("USELESS_ELVIS")
                val albumsFlow = dao.observeVisibleAlbums(includeOffline) ?: flowOf(emptyList())
                @Suppress("USELESS_ELVIS")
                val statsFlow = dao.observeDirectStats(includeOffline) ?: flowOf(emptyList())
                @Suppress("USELESS_ELVIS")
                val subtreeCountsFlow = dao.observeSubtreeCounts(includeOffline) ?: flowOf(emptyList())
                @Suppress("USELESS_ELVIS")
                val sortFlow = settingsRepository.state?.map { it.albumSortMode } ?: flowOf(0)
                kotlinx.coroutines.flow.combine(
                    albumsFlow,
                    statsFlow,
                    subtreeCountsFlow,
                    sortFlow,
                ) { albums, stats, subtreeList, sortMode ->
                    com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder.buildTree(
                        albums = albums,
                        directStats = stats,
                        sortMode = sortMode,
                        subtreeCounts = subtreeList.associate { it.albumId to it.totalMediaCount },
                    )
                }
            }
        }
    }

    private suspend fun resolveCustomAlbumScopeIds(albumId: Long, includeSubAlbums: Boolean): List<Long> {
        val dao = customAlbumDao ?: return listOf(albumId)
        if (!includeSubAlbums) return listOf(albumId)
        val allAlbums = dao.getAllAlbums()
        return com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder.collectSubtreeIds(albumId, allAlbums)
            .ifEmpty { listOf(albumId) }
    }

    /** 按自定义相册（单级或含子分类）分页读取有效媒体，底层全程 Room Paging 3。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun pagedCustomAlbumMedia(
        albumId: Long,
        includeSubAlbums: Boolean = true,
        mediaType: MediaType? = null,
    ): Flow<PagingData<MediaItem>> {
        val dao = customAlbumDao ?: return flowOf(PagingData.empty())
        if (!includeSubAlbums) {
            return allowOfflineExternalFlow.flatMapLatest { includeOffline ->
                Pager(
                    config = mediaPagingConfig,
                    pagingSourceFactory = { dao.mediaPagingSourceForAlbums(listOf(albumId), mediaType?.name, includeOffline) },
                ).flow.map { pagingData -> pagingData.map { it.toMediaItem() } }
            }
        }
        return allowOfflineExternalFlow.flatMapLatest { includeOffline ->
            dao.observeVisibleAlbums(includeOffline)
                .map { allAlbums ->
                    com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder.collectSubtreeIds(albumId, allAlbums)
                        .ifEmpty { listOf(albumId) }
                }
                .distinctUntilChanged()
                .flatMapLatest { scopeIds ->
                    Pager(
                        config = mediaPagingConfig,
                        pagingSourceFactory = {
                            dao.mediaPagingSourceForAlbums(scopeIds, mediaType?.name, includeOffline)
                        },
                    ).flow.map { pagingData -> pagingData.map { it.toMediaItem() } }
                }
        }
    }

    suspend fun createCustomAlbum(name: String, parentId: Long? = null): Long? = withContext(Dispatchers.IO) {
        val dao = customAlbumDao ?: return@withContext null
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return@withContext null
        val now = nextPortableMutationTimestamp()
        val albumUuid = java.util.UUID.randomUUID().toString()
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Long = {
            val parent = parentId?.let { dao.getAlbumById(it) }
            val safeParentId = parent?.albumId
            val parentUuid = parent?.let { ensureCustomAlbumUuid(dao, it, now) }
            val insertedId = dao.insertAlbum(
                com.renyxin.localalbum.data.db.entity.CustomAlbumEntity(
                    parentId = safeParentId,
                    name = trimmed,
                    createdAtMs = now,
                    updatedAtMs = now,
                    albumUuid = albumUuid,
                    isDeleted = false,
                ),
            )
            val libs = registeredLibraryIds()
            if (libs.isNotEmpty()) {
                enqueuedLibs = enqueuePendingDeltaOps(
                    libs.map { libId ->
                        libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumUpsertOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = now,
                            albumUuid = albumUuid,
                            name = trimmed,
                            parentUuid = parentUuid,
                            sortOrder = 0,
                            coverPath = null,
                            createdAtMs = now,
                        )
                    },
                )
            }
            insertedId
        }
        val resultId = if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
        resultId
    }

    suspend fun renameCustomAlbum(albumId: Long, newName: String): Boolean = withContext(Dispatchers.IO) {
        val dao = customAlbumDao ?: return@withContext false
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return@withContext false
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Boolean = {
            val existing = dao.getAlbumById(albumId)
            val ts = nextPortableMutationTimestamp(existing?.updatedAtMs ?: 0L)
            dao.renameAlbum(albumId, trimmed, ts)
            if (existing != null && database != null) {
                val uuid = ensureCustomAlbumUuid(dao, existing, ts)
                val parentUuid = existing.parentId?.let { pid ->
                    dao.getAlbumById(pid)?.let { ensureCustomAlbumUuid(dao, it, ts) }
                }
                val libs = registeredLibraryIds()
                if (libs.isNotEmpty()) {
                    enqueuedLibs = enqueuePendingDeltaOps(
                        libs.map { libId ->
                            libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumUpsertOp(
                                opId = java.util.UUID.randomUUID().toString(),
                                deviceId = "local",
                                timestampMs = ts,
                                albumUuid = uuid,
                                name = trimmed,
                                parentUuid = parentUuid,
                                sortOrder = existing.sortOrder,
                                coverPath = existing.coverPath,
                                createdAtMs = existing.createdAtMs,
                            )
                        },
                    )
                }
            }
            true
        }
        val ok = if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
        ok
    }

    /** 调整自定义分类的父级（事务内原子防环校验，绝不移动任何磁盘原文件）。 */
    suspend fun moveCustomAlbum(albumId: Long, newParentId: Long?): Boolean = withContext(Dispatchers.IO) {
        val dao = customAlbumDao ?: return@withContext false
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Boolean = {
            val allAlbums = dao.getAllAlbums()
            val moved = allAlbums.firstOrNull { it.albumId == albumId }
            val newParent = newParentId?.let { pid -> allAlbums.firstOrNull { it.albumId == pid } }
            when {
                moved == null -> false
                newParentId != null && newParent == null -> false
                com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder.wouldCreateCycle(
                    allAlbums,
                    albumId,
                    newParentId,
                ) -> false
                else -> {
                    val ts = nextPortableMutationTimestamp(moved.updatedAtMs)
                    dao.updateParent(albumId, newParentId, ts)
                    if (database != null) {
                        val movedUuid = ensureCustomAlbumUuid(dao, moved, ts)
                        val parentUuid = newParent?.let { ensureCustomAlbumUuid(dao, it, ts) }
                        val libs = registeredLibraryIds()
                        if (libs.isNotEmpty()) {
                            enqueuedLibs = enqueuePendingDeltaOps(
                                libs.map { libId ->
                                    libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumMoveOp(
                                        opId = java.util.UUID.randomUUID().toString(),
                                        deviceId = "local",
                                        timestampMs = ts,
                                        albumUuid = movedUuid,
                                        parentUuid = parentUuid,
                                    )
                                },
                            )
                        }
                    }
                    true
                }
            }
        }
        val ok = if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
        ok
    }

    /** 删除自定义分类及其子分类节点（事务内原子收集并软删虚拟分类索引，绝不删除磁盘原始照片或视频）。 */
    suspend fun deleteCustomAlbum(albumId: Long) = withContext(Dispatchers.IO) {
        val dao = customAlbumDao ?: return@withContext
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Unit = {
            val allAlbums = dao.getAllAlbums()
            val byId = allAlbums.associateBy { it.albumId }
            val toDelete = com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder.collectSubtreeIds(albumId, allAlbums)
            val ts = nextPortableMutationTimestamp()
            val deletedUuids = toDelete.map { id ->
                byId[id]?.albumUuid?.takeIf { it.isNotBlank() } ?: "alb-$id"
            }
            toDelete.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                dao.deleteMembersByAlbumIds(chunk)
                dao.softDeleteAlbumsByIds(chunk, ts)
            }
            if (database != null && deletedUuids.isNotEmpty()) {
                val libs = registeredLibraryIds()
                if (libs.isNotEmpty()) {
                    val ops = libs.flatMap { libId ->
                        deletedUuids.map { uuid ->
                            libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumDeleteOp(
                                opId = java.util.UUID.randomUUID().toString(),
                                deviceId = "local",
                                timestampMs = ts,
                                albumUuid = uuid,
                            )
                        }
                    }
                    enqueuedLibs = enqueuePendingDeltaOps(ops)
                }
            }
        }
        if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
    }

    suspend fun addMediaToCustomAlbum(albumId: Long, filePaths: List<String>) = withContext(Dispatchers.IO) {
        val dao = customAlbumDao ?: return@withContext
        val distinct = filePaths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty()) return@withContext
        val now = nextPortableMutationTimestamp()
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Unit = {
            val mediaByPath = loadMediaEntitiesByPath(distinct)
            distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                dao.insertMembers(
                    chunk.map { path ->
                        com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity(
                            albumId = albumId,
                            filePath = path,
                            addedAtMs = now,
                        )
                    },
                )
            }
            if (database != null) {
                val albumUuid = dao.getAlbumById(albumId)?.let { ensureCustomAlbumUuid(dao, it, now) } ?: "alb-$albumId"
                val ops = distinct.mapNotNull { path ->
                    val entity = mediaByPath[path]
                    val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@mapNotNull null
                    libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumMemberAddOp(
                        opId = java.util.UUID.randomUUID().toString(),
                        deviceId = "local",
                        timestampMs = now,
                        albumUuid = albumUuid,
                        filePath = path,
                        mediaKey = entity?.mediaKey,
                        addedAtMs = now,
                    )
                }
                enqueuedLibs = enqueuePendingDeltaOps(ops)
            }
        }
        if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
    }

    suspend fun removeMediaFromCustomAlbum(
        albumId: Long,
        filePaths: List<String>,
        includeSubAlbums: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val dao = customAlbumDao ?: return@withContext
        val distinct = filePaths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty()) return@withContext
        val scopeIds = resolveCustomAlbumScopeIds(albumId, includeSubAlbums)
        val now = nextPortableMutationTimestamp()
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Unit = {
            val mediaByPath = loadMediaEntitiesByPath(distinct)
            scopeIds.forEach { targetId ->
                distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                    dao.removeMembers(targetId, chunk)
                }
            }
            if (database != null) {
                val ops = mutableListOf<Pair<String, com.renyxin.localalbum.core.portable.PortableDeltaCodec.DeltaOp>>()
                scopeIds.forEach { targetId ->
                    val albumUuid = dao.getAlbumById(targetId)?.let { ensureCustomAlbumUuid(dao, it, now) } ?: "alb-$targetId"
                    distinct.forEach { path ->
                        val entity = mediaByPath[path]
                        val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@forEach
                        ops += libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumMemberRemoveOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = now,
                            albumUuid = albumUuid,
                            filePath = path,
                            mediaKey = entity?.mediaKey,
                        )
                    }
                }
                enqueuedLibs = enqueuePendingDeltaOps(ops)
            }
        }
        if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
    }

    /** 虚拟移动：在同一事务中将选中媒体从原自定义分类（或含子分类视图的整棵子树）移至目标自定义分类（零文件 IO）。 */
    suspend fun moveMediaBetweenCustomAlbums(
        fromAlbumId: Long,
        toAlbumId: Long,
        filePaths: List<String>,
        includeSubAlbums: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        if (fromAlbumId == toAlbumId && !includeSubAlbums) return@withContext
        val dao = customAlbumDao ?: return@withContext
        val distinct = filePaths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty()) return@withContext
        val now = nextPortableMutationTimestamp()
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Unit = {
            val mediaByPath = loadMediaEntitiesByPath(distinct)
            val removeFromIds = resolveCustomAlbumScopeIds(fromAlbumId, includeSubAlbums)
                .filter { it != toAlbumId }
            distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                dao.insertMembers(
                    chunk.map { path ->
                        com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity(
                            albumId = toAlbumId,
                            filePath = path,
                            addedAtMs = now,
                        )
                    },
                )
            }
            removeFromIds.forEach { sourceId ->
                distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                    dao.removeMembers(sourceId, chunk)
                }
            }
            if (database != null) {
                val ops = mutableListOf<Pair<String, com.renyxin.localalbum.core.portable.PortableDeltaCodec.DeltaOp>>()
                val toUuid = dao.getAlbumById(toAlbumId)?.let { ensureCustomAlbumUuid(dao, it, now) } ?: "alb-$toAlbumId"
                distinct.forEach { path ->
                    val entity = mediaByPath[path]
                    val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@forEach
                    ops += libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumMemberAddOp(
                        opId = java.util.UUID.randomUUID().toString(),
                        deviceId = "local",
                        timestampMs = now,
                        albumUuid = toUuid,
                        filePath = path,
                        mediaKey = entity?.mediaKey,
                        addedAtMs = now,
                    )
                }
                removeFromIds.forEach { sourceId ->
                    val srcUuid = dao.getAlbumById(sourceId)?.let { ensureCustomAlbumUuid(dao, it, now) } ?: "alb-$sourceId"
                    distinct.forEach { path ->
                        val entity = mediaByPath[path]
                        val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@forEach
                        ops += libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumMemberRemoveOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = now,
                            albumUuid = srcUuid,
                            filePath = path,
                            mediaKey = entity?.mediaKey,
                        )
                    }
                }
                enqueuedLibs = enqueuePendingDeltaOps(ops)
            }
        }
        if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
    }

    suspend fun getBatchCustomAlbumStates(
        filePaths: List<String>,
    ): Map<Long, com.renyxin.localalbum.core.model.BatchSelectionState> = withContext(Dispatchers.IO) {
        val dao = customAlbumDao ?: return@withContext emptyMap()
        val distinct = filePaths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty()) return@withContext emptyMap()
        val countByAlbum = LinkedHashMap<Long, Int>()
        distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
            dao.getMembershipsForFiles(chunk).forEach { m ->
                countByAlbum[m.albumId] = (countByAlbum[m.albumId] ?: 0) + 1
            }
        }
        val total = distinct.size
        countByAlbum.mapValues { (_, count) ->
            when {
                count >= total -> com.renyxin.localalbum.core.model.BatchSelectionState.ON
                count > 0 -> com.renyxin.localalbum.core.model.BatchSelectionState.INDETERMINATE
                else -> com.renyxin.localalbum.core.model.BatchSelectionState.OFF
            }
        }
    }

    suspend fun applyBatchCustomAlbumChanges(
        filePaths: List<String>,
        addedAlbumIds: Set<Long>,
        removedAlbumIds: Set<Long>,
    ) = withContext(Dispatchers.IO) {
        val dao = customAlbumDao ?: return@withContext
        val distinct = filePaths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty() || (addedAlbumIds.isEmpty() && removedAlbumIds.isEmpty())) return@withContext
        val now = nextPortableMutationTimestamp()
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Unit = {
            val mediaByPath = loadMediaEntitiesByPath(distinct)
            addedAlbumIds.forEach { albumId ->
                distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                    dao.insertMembers(
                        chunk.map { path ->
                            com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity(
                                albumId = albumId,
                                filePath = path,
                                addedAtMs = now,
                            )
                        },
                    )
                }
            }
            removedAlbumIds.forEach { albumId ->
                distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                    dao.removeMembers(albumId, chunk)
                }
            }
            if (database != null) {
                val ops = mutableListOf<Pair<String, com.renyxin.localalbum.core.portable.PortableDeltaCodec.DeltaOp>>()
                addedAlbumIds.forEach { albumId ->
                    val uuid = dao.getAlbumById(albumId)?.let { ensureCustomAlbumUuid(dao, it, now) } ?: "alb-$albumId"
                    distinct.forEach { path ->
                        val entity = mediaByPath[path]
                        val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@forEach
                        ops += libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumMemberAddOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = now,
                            albumUuid = uuid,
                            filePath = path,
                            mediaKey = entity?.mediaKey,
                            addedAtMs = now,
                        )
                    }
                }
                removedAlbumIds.forEach { albumId ->
                    val uuid = dao.getAlbumById(albumId)?.let { ensureCustomAlbumUuid(dao, it, now) } ?: "alb-$albumId"
                    distinct.forEach { path ->
                        val entity = mediaByPath[path]
                        val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@forEach
                        ops += libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.albumMemberRemoveOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = now,
                            albumUuid = uuid,
                            filePath = path,
                            mediaKey = entity?.mediaKey,
                        )
                    }
                }
                enqueuedLibs = enqueuePendingDeltaOps(ops)
            }
        }
        if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
    }

    // ---- 用户自定义标签管理与打标（Full / Lite 通用 + FTS 同步） ----

    val userTags: Flow<List<com.renyxin.localalbum.data.db.dao.UserTagDao.TagWithCount>> by lazy {
        @Suppress("USELESS_ELVIS")
        userTagDao?.observeTagsWithCounts() ?: flowOf(emptyList())
    }

    fun observeTagsForFile(filePath: String): Flow<List<com.renyxin.localalbum.data.db.entity.UserTagEntity>> =
        userTagDao?.observeTagsForFile(filePath) ?: flowOf(emptyList())

    suspend fun createOrGetUserTag(
        rawName: String,
        colorHex: String? = null,
        pinned: Boolean = false,
    ): com.renyxin.localalbum.data.db.entity.UserTagEntity? = withContext(Dispatchers.IO) {
        val dao = userTagDao ?: return@withContext null
        val display = com.renyxin.localalbum.data.db.entity.UserTagEntity.displayName(rawName)
        val normalized = com.renyxin.localalbum.data.db.entity.UserTagEntity.normalizeName(rawName)
        if (display.isEmpty() || normalized.isEmpty()) return@withContext null

        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> com.renyxin.localalbum.data.db.entity.UserTagEntity? = {
            val existing = dao.getByNormalizedNameAnyState(normalized) ?: dao.getByNormalizedName(normalized)
            if (existing != null) {
                if (!existing.isDeleted) {
                    if (existing.tagUuid.isBlank()) {
                        val ts = nextPortableMutationTimestamp(existing.updatedAtMs)
                        val uuid = ensureUserTagUuid(dao, existing, ts)
                        val updated = existing.copy(tagUuid = uuid, updatedAtMs = ts)
                        val libs = registeredLibraryIds()
                        if (libs.isNotEmpty()) {
                            enqueuedLibs = enqueuePendingDeltaOps(
                                libs.map { libId ->
                                    libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.tagUpsertOp(
                                        opId = java.util.UUID.randomUUID().toString(),
                                        deviceId = "local",
                                        timestampMs = ts,
                                        tagUuid = uuid,
                                        name = updated.name,
                                        normalizedName = updated.normalizedName,
                                        colorHex = updated.colorHex,
                                        pinned = updated.pinned,
                                        createdAtMs = updated.createdAtMs,
                                    )
                                },
                            )
                        }
                        updated
                    } else {
                        existing
                    }
                } else {
                    val ts = nextPortableMutationTimestamp(existing.updatedAtMs)
                    val uuid = existing.tagUuid.ifBlank { "tag-${existing.tagId}" }
                    dao.resurrectTag(
                        tagId = existing.tagId,
                        name = display,
                        normalizedName = normalized,
                        colorHex = colorHex,
                        pinned = pinned,
                        tagUuid = uuid,
                        updatedAtMs = ts,
                    )
                    val resurrected = dao.getById(existing.tagId) ?: existing.copy(
                        name = display,
                        normalizedName = normalized,
                        colorHex = colorHex,
                        pinned = pinned,
                        tagUuid = uuid,
                        isDeleted = false,
                        updatedAtMs = ts,
                    )
                    val libs = registeredLibraryIds()
                    if (libs.isNotEmpty()) {
                        enqueuedLibs = enqueuePendingDeltaOps(
                            libs.map { libId ->
                                libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.tagUpsertOp(
                                    opId = java.util.UUID.randomUUID().toString(),
                                    deviceId = "local",
                                    timestampMs = ts,
                                    tagUuid = uuid,
                                    name = resurrected.name,
                                    normalizedName = resurrected.normalizedName,
                                    colorHex = resurrected.colorHex,
                                    pinned = resurrected.pinned,
                                    createdAtMs = resurrected.createdAtMs,
                                )
                            },
                        )
                    }
                    resurrected
                }
            } else {
                val ts = nextPortableMutationTimestamp()
                val tagUuid = java.util.UUID.randomUUID().toString()
                val insertedId = dao.insertTag(
                    com.renyxin.localalbum.data.db.entity.UserTagEntity(
                        name = display,
                        normalizedName = normalized,
                        colorHex = colorHex,
                        pinned = pinned,
                        createdAtMs = ts,
                        updatedAtMs = ts,
                        tagUuid = tagUuid,
                        isDeleted = false,
                    ),
                )
                val created = if (insertedId > 0L) {
                    dao.getById(insertedId)
                } else {
                    dao.getByNormalizedNameAnyState(normalized) ?: dao.getByNormalizedName(normalized)
                }
                if (created != null && database != null) {
                    val libs = registeredLibraryIds()
                    if (libs.isNotEmpty()) {
                        val uuid = ensureUserTagUuid(dao, created, ts)
                        enqueuedLibs = enqueuePendingDeltaOps(
                            libs.map { libId ->
                                libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.tagUpsertOp(
                                    opId = java.util.UUID.randomUUID().toString(),
                                    deviceId = "local",
                                    timestampMs = ts,
                                    tagUuid = uuid,
                                    name = created.name,
                                    normalizedName = created.normalizedName,
                                    colorHex = created.colorHex,
                                    pinned = created.pinned,
                                    createdAtMs = created.createdAtMs,
                                )
                            },
                        )
                    }
                }
                created
            }
        }
        val tag = if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
        tag
    }

    suspend fun updateUserTag(
        tagId: Long,
        newName: String,
        colorHex: String?,
        pinned: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val dao = userTagDao ?: return@withContext false
        val display = com.renyxin.localalbum.data.db.entity.UserTagEntity.displayName(newName)
        val normalized = com.renyxin.localalbum.data.db.entity.UserTagEntity.normalizeName(newName)
        if (display.isEmpty() || normalized.isEmpty()) return@withContext false
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Boolean = {
            val conflict = dao.getByNormalizedNameAnyState(normalized) ?: dao.getByNormalizedName(normalized)
            if (conflict != null && conflict.tagId != tagId && !conflict.isDeleted) {
                false
            } else {
                val current = dao.getById(tagId)
                val ts = nextPortableMutationTimestamp(current?.updatedAtMs ?: 0L)
                if (conflict != null && conflict.tagId != tagId && conflict.isDeleted) {
                    dao.retireTombstonedNormalizedName(conflict.tagId, "__deleted_${conflict.tagId}_$normalized", ts)
                }
                val resolvedUuid = current?.tagUuid?.takeIf { it.isNotBlank() } ?: "tag-$tagId"
                if (current?.isDeleted == true || (current != null && current.tagUuid.isBlank())) {
                    dao.resurrectTag(tagId, display, normalized, colorHex, pinned, resolvedUuid, ts)
                } else {
                    dao.updateTag(tagId, display, normalized, colorHex, pinned, ts)
                }
                if (database != null) {
                    val libs = registeredLibraryIds()
                    if (libs.isNotEmpty()) {
                        enqueuedLibs = enqueuePendingDeltaOps(
                            libs.map { libId ->
                                libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.tagUpsertOp(
                                    opId = java.util.UUID.randomUUID().toString(),
                                    deviceId = "local",
                                    timestampMs = ts,
                                    tagUuid = resolvedUuid,
                                    name = display,
                                    normalizedName = normalized,
                                    colorHex = colorHex,
                                    pinned = pinned,
                                    createdAtMs = current?.createdAtMs ?: ts,
                                )
                            },
                        )
                    }
                }
                true
            }
        }
        val updated = if (database != null) database.withTransaction { work() } else work()
        if (!updated) return@withContext false
        flushEnqueuedDeltas(enqueuedLibs)
        syncFtsForTagId(tagId)
        true
    }

    suspend fun setUserTagPinned(tagId: Long, pinned: Boolean) = withContext(Dispatchers.IO) {
        val dao = userTagDao ?: return@withContext
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Unit = {
            val current = dao.getById(tagId)
            val ts = nextPortableMutationTimestamp(current?.updatedAtMs ?: 0L)
            dao.setPinned(tagId, pinned, ts)
            if (current != null && database != null) {
                val uuid = ensureUserTagUuid(dao, current, ts)
                val libs = registeredLibraryIds()
                if (libs.isNotEmpty()) {
                    enqueuedLibs = enqueuePendingDeltaOps(
                        libs.map { libId ->
                            libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.tagUpsertOp(
                                opId = java.util.UUID.randomUUID().toString(),
                                deviceId = "local",
                                timestampMs = ts,
                                tagUuid = uuid,
                                name = current.name,
                                normalizedName = current.normalizedName,
                                colorHex = current.colorHex,
                                pinned = pinned,
                                createdAtMs = current.createdAtMs,
                            )
                        },
                    )
                }
            }
        }
        if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
    }

    /** 删除用户标签及其关联（软删标签索引并保留 tombstone，不动磁盘原文件，并有界分批刷新受影响条目的 FTS）。 */
    suspend fun deleteUserTag(tagId: Long) = withContext(Dispatchers.IO) {
        val dao = userTagDao ?: return@withContext
        val affectedPages = mutableListOf<List<String>>()
        var afterPath: String? = null
        while (true) {
            val page = dao.getFilePathsByTagIdAfter(tagId, afterPath, DATABASE_DELETE_BATCH_SIZE)
            if (page.isEmpty()) break
            affectedPages += page
            afterPath = page.last()
            if (page.size < DATABASE_DELETE_BATCH_SIZE) break
        }
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Unit = {
            val current = dao.getById(tagId)
            val ts = nextPortableMutationTimestamp(current?.updatedAtMs ?: 0L)
            val tagUuid = current?.let { ensureUserTagUuid(dao, it, ts) } ?: "tag-$tagId"
            dao.deleteRefsByTagId(tagId)
            dao.softDeleteTagById(tagId, ts)
            if (database != null) {
                val libs = registeredLibraryIds()
                if (libs.isNotEmpty()) {
                    enqueuedLibs = enqueuePendingDeltaOps(
                        libs.map { libId ->
                            libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.tagDeleteOp(
                                opId = java.util.UUID.randomUUID().toString(),
                                deviceId = "local",
                                timestampMs = ts,
                                tagUuid = tagUuid,
                            )
                        },
                    )
                }
            }
        }
        if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
        affectedPages.forEach { batch -> mediaDao.syncFtsRowsFromMainTable(batch) }
    }

    /** 批量删除多个用户标签及其关联（仅删标签索引，不动磁盘原文件）。 */
    suspend fun deleteUserTags(tagIds: List<Long>) = withContext(Dispatchers.IO) {
        tagIds.distinct().forEach { id -> deleteUserTag(id) }
    }

    suspend fun getBatchTagStates(
        filePaths: List<String>,
    ): Map<Long, com.renyxin.localalbum.core.model.BatchSelectionState> = withContext(Dispatchers.IO) {
        val dao = userTagDao ?: return@withContext emptyMap()
        val distinct = filePaths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty()) return@withContext emptyMap()
        val countByTag = LinkedHashMap<Long, Int>()
        distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
            dao.getTagPairsForFiles(chunk).forEach { pair ->
                countByTag[pair.tagId] = (countByTag[pair.tagId] ?: 0) + 1
            }
        }
        val total = distinct.size
        countByTag.mapValues { (_, count) ->
            when {
                count >= total -> com.renyxin.localalbum.core.model.BatchSelectionState.ON
                count > 0 -> com.renyxin.localalbum.core.model.BatchSelectionState.INDETERMINATE
                else -> com.renyxin.localalbum.core.model.BatchSelectionState.OFF
            }
        }
    }

    suspend fun applyBatchTagChanges(
        filePaths: List<String>,
        addedTagIds: Set<Long>,
        removedTagIds: Set<Long>,
    ) = withContext(Dispatchers.IO) {
        val dao = userTagDao ?: return@withContext
        val distinct = filePaths.distinct().filter { it.isNotBlank() }
        if (distinct.isEmpty() || (addedTagIds.isEmpty() && removedTagIds.isEmpty())) return@withContext
        val now = nextPortableMutationTimestamp()
        var enqueuedLibs: Set<String> = emptySet()
        val work: suspend () -> Unit = {
            val mediaByPath = loadMediaEntitiesByPath(distinct)
            addedTagIds.forEach { tagId ->
                distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                    dao.insertRefs(
                        chunk.map { path ->
                            com.renyxin.localalbum.data.db.entity.MediaTagRefEntity(
                                filePath = path,
                                tagId = tagId,
                                createdAtMs = now,
                            )
                        },
                    )
                }
            }
            removedTagIds.forEach { tagId ->
                distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                    dao.deleteRefsForTagAndFiles(tagId, chunk)
                }
            }
            distinct.chunked(DATABASE_DELETE_BATCH_SIZE).forEach { chunk ->
                mediaDao.syncFtsRowsFromMainTable(chunk)
            }
            if (database != null) {
                val ops = mutableListOf<Pair<String, com.renyxin.localalbum.core.portable.PortableDeltaCodec.DeltaOp>>()
                addedTagIds.forEach { tagId ->
                    val tagUuid = dao.getById(tagId)?.let { ensureUserTagUuid(dao, it, now) } ?: "tag-$tagId"
                    distinct.forEach { path ->
                        val entity = mediaByPath[path]
                        val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@forEach
                        ops += libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.tagRefAddOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = now,
                            tagUuid = tagUuid,
                            filePath = path,
                            mediaKey = entity?.mediaKey,
                            createdAtMs = now,
                        )
                    }
                }
                removedTagIds.forEach { tagId ->
                    val tagUuid = dao.getById(tagId)?.let { ensureUserTagUuid(dao, it, now) } ?: "tag-$tagId"
                    distinct.forEach { path ->
                        val entity = mediaByPath[path]
                        val libId = resolveExternalLibraryId(path, entity?.libraryId) ?: return@forEach
                        ops += libId to com.renyxin.localalbum.core.portable.PortableDeltaCodec.tagRefRemoveOp(
                            opId = java.util.UUID.randomUUID().toString(),
                            deviceId = "local",
                            timestampMs = now,
                            tagUuid = tagUuid,
                            filePath = path,
                            mediaKey = entity?.mediaKey,
                        )
                    }
                }
                enqueuedLibs = enqueuePendingDeltaOps(ops)
            }
        }
        if (database != null) database.withTransaction { work() } else work()
        flushEnqueuedDeltas(enqueuedLibs)
    }

    private suspend fun syncFtsForTagId(tagId: Long) {
        val dao = userTagDao ?: return
        var afterPath: String? = null
        while (true) {
            val page = dao.getFilePathsByTagIdAfter(tagId, afterPath, DATABASE_DELETE_BATCH_SIZE)
            if (page.isEmpty()) break
            mediaDao.syncFtsRowsFromMainTable(page)
            afterPath = page.last()
            if (page.size < DATABASE_DELETE_BATCH_SIZE) break
        }
    }

    private fun pruneSemanticSearchResults(removedPaths: Set<String>) {
        if (removedPaths.isEmpty()) return
        val current = _semanticSearchResults.value
        if (current.isEmpty()) return
        val filtered = current.filterNot { it.mediaItem.filePath in removedPaths }
        if (filtered.size != current.size) {
            _semanticSearchResults.value = filtered
        }
    }

    private fun updateFavoriteInMemory(
        path: String,
        favorite: Boolean,
    ) {
        // 轻量目录树不缓存媒体收藏状态；仅同步内存中的语义搜索结果，避免多选收藏后语义结果过期。
        val current = _semanticSearchResults.value
        if (current.isEmpty()) return
        var changed = false
        val updated = current.map { result ->
            if (result.mediaItem.filePath == path && result.mediaItem.isFavorite != favorite) {
                changed = true
                result.copy(mediaItem = result.mediaItem.copy(isFavorite = favorite))
            } else {
                result
            }
        }
        if (changed) {
            _semanticSearchResults.value = updated
        }
    }

    // ---- 实体映射 ----
    private fun MediaItem.toEntity() = MediaEntity(
        filePath = filePath,
        fileName = fileName,
        mediaType = type,
        capturedAtMs = capturedAt.toEpochMilli(),
        modifiedAtMs = modifiedAt.toEpochMilli(),
        parentPath = filePath.substringBeforeLast('/', ""),
        fileSize = fileSize,
        isFavorite = isFavorite,
        isTrashed = isTrashed,
        deletedAtMs = deletedAtMs,
        width = width,
        height = height,
        mimeType = mimeType,
        durationMs = durationMs,
        latitude = latitude,
        longitude = longitude,
        make = make,
        model = model,
        aperture = aperture,
        focalLength = focalLength,
        iso = iso,
        exposureTime = exposureTime,
        orientation = orientation,
        sceneType = sceneType,
        thumbnailPath = thumbnailPath,
        isCorrupted = isCorrupted,
        faceClusterId = null,
    )

    private fun MediaEntity.toMediaItem() = MediaItem(
        id = java.util.UUID.nameUUIDFromBytes(filePath.toByteArray()).toString(),
        filePath = filePath,
        fileName = fileName,
        type = mediaType,
        capturedAt = Instant.ofEpochMilli(capturedAtMs),
        modifiedAt = Instant.ofEpochMilli(modifiedAtMs),
        fileSize = fileSize,
        isFavorite = isFavorite,
        isTrashed = isTrashed,
        deletedAtMs = deletedAtMs,
        width = width,
        height = height,
        mimeType = mimeType,
        durationMs = durationMs,
        latitude = latitude,
        longitude = longitude,
        make = make,
        model = model,
        aperture = aperture,
        focalLength = focalLength,
        iso = iso,
        exposureTime = exposureTime,
        orientation = orientation,
        aiLabels = aiLabels?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
        mediaDomain = mediaDomain,
        sceneType = sceneType,
        qualityScore = qualityScore,
        thumbnailPath = thumbnailPath,
        isCorrupted = isCorrupted,
        faceClusterId = faceClusterId,
        ocrText = ocrText,
        aigcPrompt = aigcPrompt,
        aigcModel = aigcModel,
        libraryId = libraryId,
        isOnline = isOnline,
        mediaKey = mediaKey,
    )

    /** Home projection intentionally excludes AI fields so AI writes never invalidate timeline Paging. */
    private fun HomeMediaSnapshotEntity.toMediaItem() = MediaItem(
        id = java.util.UUID.nameUUIDFromBytes(filePath.toByteArray()).toString(),
        filePath = filePath,
        fileName = fileName,
        type = mediaType,
        capturedAt = Instant.ofEpochMilli(capturedAtMs),
        modifiedAt = Instant.ofEpochMilli(modifiedAtMs),
        fileSize = fileSize,
        isFavorite = isFavorite,
        width = width,
        height = height,
        mimeType = mimeType,
        durationMs = durationMs,
        latitude = latitude,
        longitude = longitude,
        make = make,
        model = model,
        aperture = aperture,
        focalLength = focalLength,
        iso = iso,
        exposureTime = exposureTime,
        orientation = orientation,
        thumbnailPath = thumbnailPath,
        isCorrupted = isCorrupted,
        libraryId = libraryId,
        isOnline = isOnline,
    )
}

private fun com.renyxin.localalbum.core.model.DirectorySqlSpec.toRoomQuery() =
    androidx.sqlite.db.SimpleSQLiteQuery(sql, args.toTypedArray())

private fun DirectorySummary.toSnapshotEntity(version: Long) = AlbumSnapshotDirectoryEntity(
    directoryPath = parentPath,
    mediaCount = mediaCount,
    latestCapturedAtMs = latestCapturedAtMs,
    coverThumbnailPath = coverThumbnailPath,
    coverFilePath = coverFilePath,
    snapshotVersion = version,
)

private fun AlbumSnapshotDirectoryEntity.toDirectorySummary() = DirectorySummary(
    parentPath = directoryPath,
    mediaCount = mediaCount,
    latestCapturedAtMs = latestCapturedAtMs,
    coverThumbnailPath = coverThumbnailPath,
    coverFilePath = coverFilePath,
)

private fun MediaEntity.toDirectoryAnchor() = DirectoryMediaAnchor(
    filePath = filePath,
    fileName = fileName,
    capturedAtMs = capturedAtMs,
    modifiedAtMs = modifiedAtMs,
    fileSize = fileSize,
)

/**
 * 人脸统计信息（Phase 3.3）。
 */
data class FaceStats(
    val totalFaces: Int = 0,
    val clusteredFaces: Int = 0,
    val clusterCount: Int = 0,
)