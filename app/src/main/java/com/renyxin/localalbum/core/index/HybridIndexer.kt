package com.renyxin.localalbum.core.index

import android.content.Context
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.room.withTransaction
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline
import com.renyxin.localalbum.core.thumbnail.HeadFingerprint
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.MediaChangeDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.ScanRunDao
import com.renyxin.localalbum.data.db.dao.ScanStagingDao
import com.renyxin.localalbum.data.db.dao.DeletionTombstoneDao
import com.renyxin.localalbum.data.db.entity.AnalysisTaskEntity
import com.renyxin.localalbum.data.db.entity.EnhancementOutboxEntity
import com.renyxin.localalbum.data.db.entity.MediaChangeEventEntity
import com.renyxin.localalbum.data.db.entity.MediaStoreReferenceEntity
import com.renyxin.localalbum.data.db.entity.ScanRunEntity
import com.renyxin.localalbum.data.db.entity.ScanStagingEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.worker.AnalysisWorker
import com.renyxin.localalbum.data.db.entity.MediaFts
import com.renyxin.localalbum.data.db.entity.indexedMediaFtsOf
import com.renyxin.localalbum.data.repo.DeletionFailurePolicy
import com.renyxin.localalbum.data.source.MediaSource
import com.renyxin.localalbum.data.source.MediaStoreLookupStatus
import com.renyxin.localalbum.data.source.ResolvedMediaStoreItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * 混合增量索引引擎。
 *
 * 策略 (按 PRODUCT_SPEC_V2 §5.2):
 * - MediaStore 负责高频增量检测（快速感知新增/删除）
 * - File API 负责完整性回补和异常修复
 * - fingerprintHead 作为 modifiedAt 变化时的内容真实性二次校验（mtime 相同视为未变更，跳过指纹计算）
 * - 扫描流水线：枚举 → 元数据提取 → 缩略图 → 入库
 */
/**
 * 构造参数契约（主构造 18 个参数，其中 11 个可空 DAO/组件）：
 *
 * - [context] / [profileId] / [mediaDao] / [mediaSource]：必有。profileId 区分 full/lite
 *   扫描 profile（隔离扫描运行记录与删除协调器）。
 * - [database]：可空。仅事务性复合写入（staging 提交等）需要；null 时相关路径退化为
 *   非事务写入，主要为旧测试构造保留。
 * - [faceDao] / [embeddingDao] / [featureStoreDao]：可空。null 时扫描不持久化对应的
 *   AI 特征表（人脸/语义向量/异构特征），增强阶段直接跳过。
 * - [pluginPipeline]：可空。null 时扫描完成后不驱动 AI 分析管道（纯索引模式）。
 * - [analysisStateDao] / [analysisTaskDao]：可空。null 时无断点续跑与持久分析任务
 *   （重分析/续跑相关 API 变为 no-op）。
 * - [enhancementOutboxDao]：可空。null 时扫描核心完成后不入队增强 outbox。
 * - [scanRunDao] / [scanStagingDao]：可空。null 时无扫描运行记录与 staging 流水线
 *   （[latestScanRun] / [publishCoreComplete] 等会经 requireScanRunDao() 抛异常）。
 * - [mediaChangeDao]：可空。null 时 ContentObserver 变更不持久化。
 * - [deletionTombstoneDao] / [mediaDeletionCoordinator]：可空。null 时媒体删除不走
 *   墓碑/协调器链路（删除语义退化为直接操作）。
 * - [scanTelemetry]：默认 [LogScanTelemetry]，测量事件写 Logcat。
 *
 * 生产环境（AppContainer）注入全部非空；「仅 mediaDao + 少量 DAO」的组合是测试专用形态。
 */
class HybridIndexer(
    private val context: Context,
    private val profileId: String,
    private val mediaDao: MediaDao,
    private val database: com.renyxin.localalbum.data.db.AppDatabase? = null,
    private val faceDao: FaceDao? = null,
    private val embeddingDao: com.renyxin.localalbum.data.db.dao.EmbeddingDao? = null,
    private val mediaSource: MediaSource = MediaSource(context),
    private val pluginPipeline: PluginAnalysisPipeline? = null,
    private val analysisStateDao: com.renyxin.localalbum.data.db.dao.AnalysisStateDao? = null,
    private val analysisTaskDao: com.renyxin.localalbum.data.db.dao.AnalysisTaskDao? = null,
    private val featureStoreDao: com.renyxin.localalbum.data.db.dao.FeatureStoreDao? = null,
    private val enhancementOutboxDao: com.renyxin.localalbum.data.db.dao.EnhancementOutboxDao? = null,
    private val scanRunDao: ScanRunDao? = null,
    private val scanStagingDao: ScanStagingDao? = null,
    private val mediaChangeDao: MediaChangeDao? = null,
    private val deletionTombstoneDao: DeletionTombstoneDao? = null,
    private val mediaDeletionCoordinator: com.renyxin.localalbum.data.repo.MediaDeletionCoordinator? = null,
    private val scanTelemetry: ScanTelemetry = LogScanTelemetry(),
    private val pluginPipelineSupplier: (() -> PluginAnalysisPipeline?)? = null,
    private val onStageRerunPrepared: (suspend (String) -> Unit)? = null,
) {
    private val currentPluginPipeline: PluginAnalysisPipeline?
        get() = pluginPipelineSupplier?.invoke() ?: pluginPipeline
    /**
     * 最近一次扫描运行记录。
     *
     * @return 最近一条 [ScanRunEntity]；无任何记录（未扫描过）时返回 null
     * @throws IllegalStateException 未注入 [scanRunDao]（测试专用构造形态）
     */
    suspend fun latestScanRun(): ScanRunEntity? = requireScanRunDao().getLatest()

    /**
     * 发布扫描核心终态（SNAPSHOT_PUBLISHED → CORE_SCAN_COMPLETED 双里程碑）。
     *
     * 契约：
     * 1. 先经 [requireScanRunDao].markSnapshotPublished 将该 scanId 标记为快照已发布；
     *    `check` 失败（影响行数 != 1）意味着 scanId 不存在或状态不满足前置条件，直接抛
     *    [IllegalStateException]——核心终态提交绝不容忍静默丢失；
     * 2. 依次记录 [ScanMilestone.SNAPSHOT_PUBLISHED] 与 [ScanMilestone.CORE_SCAN_COMPLETED]
     *    两段 telemetry 里程碑（elapsedMs 均相对 result.startedAtMs）；
     * 3. 若本次扫描有增强 outbox 条目，只标记持久增强已排队。这里绝不唤醒 handoff、
     *    缩略图或分析 Worker；严格串行图库协调器会在对应持久阶段消费这些条目。
     *
     * @param result 本次扫描核心阶段的提交结果（scanId、起止计数、outbox 计数等）
     */
    suspend fun publishCoreComplete(result: ScanCommitResult) {
        val completedAt = System.currentTimeMillis()
        check(requireScanRunDao().markSnapshotPublished(result.scanId, completedAt) == 1) {
            "扫描核心终态提交失败"
        }
        scanTelemetry.record(
            ScanMeasurementEvent(
                scanId = result.scanId,
                scanType = result.scanType,
                milestone = ScanMilestone.SNAPSHOT_PUBLISHED,
                elapsedMs = completedAt - result.startedAtMs,
                mediaCount = result.indexed,
                changedCount = result.inserted + result.updated + result.deleted,
            ),
        )
        scanTelemetry.record(
            ScanMeasurementEvent(
                scanId = result.scanId,
                scanType = result.scanType,
                milestone = ScanMilestone.CORE_SCAN_COMPLETED,
                elapsedMs = completedAt - result.startedAtMs,
                mediaCount = result.indexed,
                changedCount = result.inserted + result.updated + result.deleted,
            ),
        )
        if (result.enhancementOutboxCount > 0) {
            requireScanRunDao().markEnhancementQueued(result.scanId)
            Log.i(
                TAG,
                "enhancement handoff persisted for serialized pipeline: " +
                    "scanIdHash=${result.scanId.hashCode()} outbox=${result.enhancementOutboxCount}",
            )
        }
    }

    /**
     * 标记一次扫描在「索引已入库之后、核心终态发布之前」失败。
     *
     * 与直接废弃不同：媒体数据已落库，仅扫描运行记录被标记为失败态，
     * 下次扫描可在此基础上做增量修复。errorType 会被截断到 80 字符以防溢出列宽。
     *
     * @param scanId 目标扫描运行 ID
     * @param errorType 稳定的失败分类标识（非用户可读文案）
     */
    suspend fun markCoreFailedAfterIndex(scanId: String, errorType: String) {
        requireScanRunDao().markCoreFailedAfterIndex(
            errorType = errorType.take(80),
            scanId = scanId,
            now = System.currentTimeMillis(),
        )
    }

    /**
     * Phase 1: 清空全部分析断点状态。forceReanalyzeAll 全量重分析前调用，
     * 确保断点续跑不会跳过需重跑的文件。
     */
    suspend fun clearAnalysisState() {
        analysisStateDao?.deleteAll()
    }

    /**
     * Phase 1: 按路径失效分析断点状态（彻底删除媒体时调用，避免残留）。
     */
    suspend fun invalidateAnalysisState(paths: List<String>) {
        if (paths.isEmpty() || analysisStateDao == null) return
        paths.chunked(CHANGE_BATCH_SIZE).forEach { chunk ->
            analysisStateDao.deleteByPaths(chunk)
        }
    }

    /**
     * Phase 1: 已完成分析（任意阶段）的去重文件数，供 UI 显示分析完成度。
     */
    suspend fun countAnalysisDonePaths(): Int {
        return analysisStateDao?.countDistinctDonePaths() ?: 0
    }
    companion object {
        private const val TAG = "HybridIndexer"
        private const val CHANGE_BATCH_SIZE = 500
        private const val CHANGE_LEASE_MS = 60_000L
        private const val CHANGE_RETRY_DELAY_MS = 5_000L
        /** 单条变更事件的最大尝试次数；超限转 FAILED 终态，防止毒事件无限阻塞流水线。 */
        private const val CHANGE_MAX_ATTEMPTS = 5
        internal const val CHANGE_DISCOVERY_PAGE_SIZE = 250
        /** Full/reconciliation recommendation refresh also uses a bounded changed-directory window. */
        private const val RECOMMENDATION_DIRECTORY_WINDOW_LIMIT = 100
        /** 每批入库上限：限制大相册扫描时实体列表和单次 SQLite 事务的内存峰值。 */
        private const val DATABASE_BATCH_SIZE = 500
        /**
         * AI 管道的有界批次大小。阶段内虽已有限并发，但若向 runFullScan 传入整库路径，
         * DAG 层仍会持有全量输入并等待整层完成，造成长时间不可用和内存峰值。
         */
        private const val ENUMERATION_BATCH_SIZE = 250
        private const val CHANGE_RESOLVE_BATCH_SIZE = 250
        private const val ENUMERATION_CHANNEL_CAPACITY = 2
        private const val SOURCE_MEDIA_STORE = 1
        private const val SOURCE_FILE_SYSTEM = 2

        internal val VIDEO_ANALYSIS_STAGE_IDS = setOf(
            com.renyxin.localalbum.core.pipeline.AnalysisStage.STAGE_SEMANTIC,
            com.renyxin.localalbum.core.pipeline.AnalysisStage.STAGE_SCENE,
            com.renyxin.localalbum.core.pipeline.AnalysisStage.STAGE_FACE,
        )

        private const val MAX_MEDIASTORE_ROOT_PREDICATES = 32

        /**
         * 为 MediaStore 查询构造根目录前缀过滤条件，避免在全机数万条媒体记录上逐行跨进程拉取并做 stat。
         * `_` 在 SQLite LIKE 中为单字符通配符（仅构成严格超集，后续仍由 Kotlin 精确过滤，不会漏文件）；
         * 若任一根路径含 `%` 或数量超限，安全回退为 null（无 SQL 过滤，走 Kotlin 过滤）。
         */
        internal fun buildMediaStoreRootSelection(
            roots: List<String>,
            normalizedRoots: List<String>,
        ): Pair<String?, Array<String>?> {
            val prefixes = linkedSetOf<String>()
            for (raw in roots + normalizedRoots) {
                val trimmed = raw.trim().trimEnd('/')
                if (trimmed.isEmpty() || '%' in trimmed) {
                    return null to null
                }
                prefixes += trimmed
                if (prefixes.size > MAX_MEDIASTORE_ROOT_PREDICATES) {
                    return null to null
                }
            }
            if (prefixes.isEmpty()) return null to null
            val selection = prefixes.joinToString(" OR ") { "${MediaStore.MediaColumns.DATA} LIKE ?" }
            val args = prefixes.map { "$it/%" }.toTypedArray()
            return selection to args
        }
    }


    /** 获取插件化分析管道，供兼容调用使用。 */
    internal fun getPluginPipeline() = currentPluginPipeline

    /**
     * Atomically creates explicit user tasks for every current image without materializing paths or
     * placing them in WorkManager Data. Per-Stage identities avoid replaying the aggregate DAG once
     * per scope; legacy aggregate scopes are retired before the user run starts.
     */
    suspend fun requestFullReanalysis() {
        val pipeline = currentPluginPipeline ?: return
        val dao = analysisTaskDao ?: return
        val stageScopes = pipeline.stageTaskScopes.entries.toList()
        if (stageScopes.isEmpty()) {
            Log.w(TAG, "full-reanalysis ignored: current edition has no executable analysis stages")
            return
        }

        // Replace the old unique chain before mutating checkpoints. Cancellation releases any live
        // lease; the shared lane then provides a strict boundary against an in-flight Stage writing
        // analysis_state after this request cleared it.
        AnalysisWorker.cancelForQueueReplacement(context)
        EnhancementResourceGate.withInteractiveAi {
            val now = System.currentTimeMillis()
            dao.recoverInterruptedLeases(now)
            database?.withTransaction {
                analysisStateDao?.deleteAll()
                pipeline.claimablePipelineScopes.forEach { legacyScope ->
                    dao.supersedeScope(legacyScope, "user_reanalysis_uses_stage_tasks", now)
                }
                stageScopes.forEach { (stageId, scope) ->
                    val prepared = prepareUserReanalysisScope(
                        dao = dao,
                        stageId = stageId,
                        scope = scope,
                        now = now,
                    )
                    Log.i(
                        TAG,
                        "full-reanalysis prepared: scopeHash=${scope.hashCode()} " +
                            "reset=${prepared.reset} inserted=${prepared.inserted} " +
                            "superseded=${prepared.superseded}",
                    )
                }
            } ?: run {
                analysisStateDao?.deleteAll()
                stageScopes.forEach { (_, scope) ->
                    dao.resetAll(AnalysisTaskEntity.PRIORITY_USER, now, scope)
                }
            }
        }
        val runnable = stageScopes.sumOf { (_, scope) -> dao.countRunnable(scope) }
        Log.i(TAG, "full-reanalysis diagnostic: scopes=${stageScopes.size} runnable=$runnable")
        AnalysisWorker.publishQueueReplacement(context, hasRunnableTasks = runnable > 0)
        stageScopes.forEach { (stageId, _) ->
            onStageRerunPrepared?.invoke(stageId)
        }
    }

    /**
     * 仅重跑单个分析阶段的用户任务：清理该阶段的 `analysis_state` 检查点（不动其他阶段），
     * 并为该阶段覆盖的媒体类型（图片，以及支持视频分析的 `core:semantic`/`core:scene`/`core:face`
     * 阶段的视频）按当前 stage-task scope 重排 PENDING 用户优先级任务。
     *
     * @return 排入后立即可领取的任务数（0 表示该阶段在当前版本下无待执行任务）。
     */
    suspend fun requestStageRerun(stageId: String): Int {
        val pipeline = currentPluginPipeline ?: return 0
        val dao = analysisTaskDao ?: return 0
        val scope = pipeline.stageTaskScopes[stageId]
        if (scope == null) {
            Log.w(TAG, "stage-rerun ignored: current edition has no stage $stageId")
            return 0
        }

        // 与全量重分析同语义的队列边界：取消旧链并回收中断租约，防止在途 Stage
        // 批次与本请求的种子写入交错。
        AnalysisWorker.cancelForQueueReplacement(context)
        EnhancementResourceGate.withInteractiveAi {
            val now = System.currentTimeMillis()
            dao.recoverInterruptedLeases(now)
            database?.withTransaction {
                analysisStateDao?.deleteByStage(stageId)
                prepareUserReanalysisScope(
                    dao = dao,
                    stageId = stageId,
                    scope = scope,
                    now = now,
                )
            } ?: run {
                analysisStateDao?.deleteByStage(stageId)
                dao.resetAll(AnalysisTaskEntity.PRIORITY_USER, now, scope)
            }
        }
        val runnable = dao.countRunnable(scope)
        val otherScopes = (pipeline.claimableTaskScopes + pipeline.stageTaskScopes.values).distinct()
        val anyRunnable = runnable > 0 || otherScopes.any { otherScope ->
            otherScope != scope && dao.countRunnable(otherScope) > 0
        }
        Log.i(TAG, "stage-rerun prepared: stage=$stageId runnable=$runnable anyRunnable=$anyRunnable")
        AnalysisWorker.publishQueueReplacement(context, hasRunnableTasks = anyRunnable)
        onStageRerunPrepared?.invoke(stageId)
        return runnable
    }

    /**
     * 在同一 Room 事务内为指定阶段准备用户重分析任务：
     * 1. 先通过 Room DAO 准备全部有效 IMAGE 任务（同步触发 InvalidationTracker 并淘汰过期源版本）；
     * 2. 对支持视频的阶段，在同一事务内直接重置/补种有效 VIDEO 任务，避免二次调用
     *    `prepareFullReanalysisScope(VIDEO)` 把刚准备好的 IMAGE 任务误标为 SUPERSEDED。
     */
    internal suspend fun prepareUserReanalysisScope(
        dao: com.renyxin.localalbum.data.db.dao.AnalysisTaskDao,
        stageId: String,
        scope: String,
        now: Long,
    ): com.renyxin.localalbum.data.db.dao.FullReanalysisScopeResult {
        val imagePrepared = dao.prepareFullReanalysisScope(
            scope = scope,
            scanId = null,
            mediaType = MediaType.IMAGE.name,
            priority = AnalysisTaskEntity.PRIORITY_USER,
            now = now,
        )
        if (stageId !in VIDEO_ANALYSIS_STAGE_IDS) return imagePrepared

        val db = runCatching { database?.openHelper?.writableDatabase }.getOrNull()
            ?: return imagePrepared
        db.execSQL(
            "UPDATE analysis_tasks SET status = 'PENDING', attemptCount = 0, nextRetryAt = 0, " +
                "leaseUntil = 0, leaseToken = NULL, lastError = NULL, priority = ?, " +
                "scanId = NULL, updatedAt = ? " +
                "WHERE pipelineScope = ? AND status != 'RUNNING' AND EXISTS (" +
                "SELECT 1 FROM media_items media " +
                "WHERE media.filePath = analysis_tasks.filePath AND media.isTrashed = 0 " +
                "AND media.isOnline = 1 AND media.libraryId IS NULL " +
                "AND media.mediaType = ? " +
                "AND analysis_tasks.sourceVersion = CAST(media.modifiedAtMs AS TEXT) || ':' || " +
                "CAST(media.fileSize AS TEXT))",
            arrayOf<Any>(
                AnalysisTaskEntity.PRIORITY_USER,
                now,
                scope,
                MediaType.VIDEO.name,
            ),
        )
        val videoReset = querySqlChanges(db)
        db.execSQL(
            "INSERT OR IGNORE INTO analysis_tasks (" +
                "filePath, sourceVersion, pipelineScope, priority, status, attemptCount, " +
                "nextRetryAt, leaseUntil, leaseToken, lastError, createdAt, updatedAt, scanId) " +
                "SELECT media.filePath, CAST(media.modifiedAtMs AS TEXT) || ':' || " +
                "CAST(media.fileSize AS TEXT), ?, ?, 'PENDING', 0, 0, 0, NULL, NULL, " +
                "?, ?, NULL FROM media_items media " +
                "WHERE media.isTrashed = 0 AND media.isOnline = 1 AND media.libraryId IS NULL AND media.mediaType = ?",
            arrayOf<Any>(
                scope,
                AnalysisTaskEntity.PRIORITY_USER,
                now,
                now,
                MediaType.VIDEO.name,
            ),
        )
        val videoInserted = querySqlChanges(db)
        return com.renyxin.localalbum.data.db.dao.FullReanalysisScopeResult(
            reset = imagePrepared.reset + videoReset,
            inserted = imagePrepared.inserted + videoInserted,
            superseded = (imagePrepared.superseded - videoReset).coerceAtLeast(0),
        )
    }

    private fun querySqlChanges(db: androidx.sqlite.db.SupportSQLiteDatabase): Int =
        db.query("SELECT changes()")?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        } ?: 0

    /** 按阶段重建页的清单：当前版本流水线的全部阶段（DAG 顺序）。 */
    suspend fun stageRerunTargets(): List<StageRerunTarget> {
        val pipeline = currentPluginPipeline ?: return emptyList()
        return pipeline.admittedStages.map { stage ->
            StageRerunTarget(
                stageId = stage.stageId,
                displayName = stage.displayName,
                modelVersion = stage.modelVersion,
            )
        }
    }

    /** 当前已注册的 ContentObserver，用于注销时引用 */
    private val observerLock = Any()

    @Volatile
    private var registeredObserver: MediaContentObserver? = null

    /** Registers a bounded observer; the callback must persist changes before requesting a scan. */
    fun registerContentObserver(onChanges: (List<MediaStoreChangeNotification>) -> Unit) {
        synchronized(observerLock) {
            if (registeredObserver != null) {
                Log.w(TAG, "ContentObserver 已注册，跳过重复注册")
                return
            }
            val observer = MediaContentObserver(onChanges)
            try {
                // 监听图片和视频两个 URI
                context.contentResolver.registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    true, // 通知子级变更
                    observer,
                )
                context.contentResolver.registerContentObserver(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    true,
                    observer,
                )
            } catch (error: Throwable) {
                runCatching { context.contentResolver.unregisterContentObserver(observer) }
                observer.markUnregistered()
                throw error
            }
            observer.markRegistered()
            registeredObserver = observer
            Log.i(TAG, "MediaContentObserver 已注册")
        }
    }

    suspend fun recordMediaChanges(changes: List<MediaStoreChangeNotification>) {
        if (changes.isEmpty()) return
        requireMediaChangeDao().recordAll(
            changes.map { MediaStoreChangeResolver.toEvent(profileId, it) },
        )
    }

    /**
     * Discovers precise MediaStore identities that may have changed while no observer was active.
     *
     * MediaStore is streamed in fixed batches and never materialized as a full-library list. Existing
     * references are then validated by bounded keyset pages so deletions are also journaled. The method
     * writes only durable MEDIA events; the serialized pipeline remains the sole scan admission owner.
     */
    suspend fun discoverMediaStoreChanges(
        roots: List<String>,
        ignorePatterns: List<String> = emptyList(),
        now: Long = System.currentTimeMillis(),
        allowNomedia: Boolean = false,
    ): MediaChangeDiscoveryResult = withContext(Dispatchers.IO) {
        val changeDao = requireMediaChangeDao()
        var observed = 0
        var journaled = 0
        enumerateMediaStoreBatches(
            roots = ScanRootPolicy.normalize(roots),
            allowNomedia = allowNomedia,
            ignorePatterns = ignorePatterns,
        ) { items ->
            observed += items.size
            val references = changeDao.getReferences(
                items.map { indexed -> indexed.identity.stableKey(profileId) },
            ).associateBy { it.stableKey }
            val events = items.mapNotNull { indexed ->
                val item = indexed.item
                val key = indexed.identity.stableKey(profileId)
                val reference = references[key]
                val canonicalPath = com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
                    .canonicalizePath(item.filePath)
                val decodedReference = reference?.sourceVersion?.let(
                    com.renyxin.localalbum.core.thumbnail.SourceVersionCodec::decode,
                )
                val itemModifiedMs = item.modifiedAt.toEpochMilli()
                val physicalMatches = when {
                    decodedReference == null || itemModifiedMs < 0L || item.fileSize < 0L -> false
                    // MediaStore DATE_MODIFIED 仅提供整秒精度，而增量入库持久化的 sourceVersion 来自
                    // File.lastModified()（毫秒精度）；整秒观测时按秒与文件大小比对，避免对未变更文件无限重排。
                    itemModifiedMs % 1_000L == 0L ->
                        decodedReference.modifiedAtMs / 1_000L == itemModifiedMs / 1_000L &&
                            decodedReference.fileSize == item.fileSize
                    else ->
                        com.renyxin.localalbum.core.thumbnail.SourceVersionCodec.matchesPhysical(
                            encoded = reference.sourceVersion,
                            modifiedAtMs = itemModifiedMs,
                            fileSize = item.fileSize,
                            // Discovery intentionally avoids file I/O. Supplying the persisted fingerprint
                            // makes this comparison cover only MediaStore-visible mtime/size metadata.
                            fingerprintHead = decodedReference.fingerprintHead,
                        )
                }
                val metadataMatches = reference != null &&
                    reference.filePath == canonicalPath &&
                    physicalMatches
                if (metadataMatches) null else discoveryEvent(indexed.identity, now)
            }
            if (events.isNotEmpty()) {
                changeDao.recordAll(events)
                journaled += events.size
            }
        }

        var afterKey: String? = null
        while (true) {
            val page = changeDao.getReferencePageAfter(
                profileId = profileId,
                afterKey = afterKey,
                limit = CHANGE_DISCOVERY_PAGE_SIZE,
            )
            if (page.isEmpty()) break
            val identities = page.map { reference ->
                MediaStoreIdentity(
                    volumeName = reference.volumeName,
                    mediaType = MediaType.valueOf(reference.mediaType),
                    mediaStoreId = reference.mediaStoreId,
                )
            }
            val validation = mediaSource.resolveMediaStoreItems(
                identities = identities,
                rootPaths = roots,
                allowNomedia = allowNomedia,
                ignorePatterns = ignorePatterns,
            ).associateBy { resolved -> resolved.identity.stableKey(profileId) }
            val missingEvents = page.asSequence()
                .filter { reference ->
                    when (validation[reference.stableKey]?.status) {
                        MediaStoreLookupStatus.INCLUDED,
                        MediaStoreLookupStatus.UNRESOLVED,
                        -> false
                        MediaStoreLookupStatus.EXCLUDED,
                        null,
                        -> true
                    }
                }
                .map { reference ->
                    discoveryEvent(
                        MediaStoreIdentity(
                            volumeName = reference.volumeName,
                            mediaType = MediaType.valueOf(reference.mediaType),
                            mediaStoreId = reference.mediaStoreId,
                        ),
                        now,
                    )
                }
                .toList()
            if (missingEvents.isNotEmpty()) {
                changeDao.recordAll(missingEvents)
                journaled += missingEvents.size
            }
            afterKey = page.last().stableKey
            if (page.size < CHANGE_DISCOVERY_PAGE_SIZE) break
        }
        MediaChangeDiscoveryResult(observed = observed, journaled = journaled)
    }

    private fun discoveryEvent(identity: MediaStoreIdentity, now: Long) = MediaChangeEventEntity(
        eventKey = identity.stableKey(profileId),
        profileId = profileId,
        eventType = MediaChangeEventEntity.TYPE_MEDIA,
        volumeName = identity.volumeName,
        mediaType = identity.mediaType.name,
        mediaStoreId = identity.mediaStoreId,
        contentUri = identity.canonicalContentUri(),
        firstObservedAtMs = now,
        observedAtMs = now,
    )

    suspend fun requestReconciliation(now: Long = System.currentTimeMillis()) {
        requireMediaChangeDao().record(
            MediaChangeEventEntity(
                eventKey = MediaStoreChangeResolver.reconciliationKey(profileId),
                profileId = profileId,
                eventType = MediaChangeEventEntity.TYPE_RECONCILIATION,
                firstObservedAtMs = now,
                observedAtMs = now,
            ),
        )
    }

    suspend fun hasPendingReconciliation(): Boolean =
        requireMediaChangeDao().hasReconciliationHint(profileId)

    suspend fun consumeReconciliationHintAsAdvisory(): Boolean {
        val dao = requireMediaChangeDao()
        val pending = dao.hasReconciliationHint(profileId)
        if (pending) dao.clearReconciliationHint(profileId)
        return pending
    }

    suspend fun countOutstandingMediaChanges(): Int =
        requireMediaChangeDao().countOutstandingMediaChanges(profileId)

    /**
     * Returns the durable changed-set state when this indexer is fully wired. A null result means
     * the journal DAO was intentionally omitted by a lightweight test-only construction; callers
     * that make an admission decision must treat that state as unknown, not as an empty journal.
     * Production [com.renyxin.localalbum.AppContainer] construction always injects the DAO.
     */
    suspend fun hasOutstandingMediaChangesOrNull(): Boolean? =
        mediaChangeDao?.hasOutstandingMediaChanges(profileId)

    suspend fun hasOutstandingMediaChanges(): Boolean =
        requireMediaChangeDao().hasOutstandingMediaChanges(profileId)

    suspend fun hasClaimableMediaChanges(now: Long = System.currentTimeMillis()): Boolean =
        requireMediaChangeDao().hasClaimableMediaChanges(profileId, now)

    /**
     * 注销已注册的 [MediaContentObserver]，释放资源。
     */
    fun unregisterContentObserver() {
        val observer = synchronized(observerLock) {
            val current = registeredObserver ?: return
            registeredObserver = null
            current
        }
        try {
            context.contentResolver.unregisterContentObserver(observer)
        } finally {
            observer.markUnregistered()
        }
        Log.i(TAG, "MediaContentObserver 已注销")
    }

    private val imageProjection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DATA,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.DATE_TAKEN,
        MediaStore.Images.Media.DATE_MODIFIED,
        MediaStore.Images.Media.SIZE,
        MediaStore.Images.Media.MIME_TYPE,
        MediaStore.Images.Media.WIDTH,
        MediaStore.Images.Media.HEIGHT,
        MediaStore.Images.Media.ORIENTATION,
    )

    private val videoProjection = arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DATA,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.DATE_TAKEN,
        MediaStore.Video.Media.DATE_MODIFIED,
        MediaStore.Video.Media.SIZE,
        MediaStore.Video.Media.MIME_TYPE,
        MediaStore.Video.Media.WIDTH,
        MediaStore.Video.Media.HEIGHT,
        MediaStore.Video.Media.DURATION,
    )

    /**
     * 全量扫描：清空数据库，从 MediaStore + File API 重建索引。
     * @param roots 用户配置的扫描根目录列表
     * @param allowNomedia 为 true 时不再跳过含 .nomedia 的目录
     * @return 索引的媒体项总数
     */
    suspend fun fullScan(
        roots: List<String>,
        allowNomedia: Boolean = false,
        ignorePatterns: List<String> = emptyList(),
        progress: ((processed: Int, total: Int) -> Unit)? = null,
        reservedRun: ScanRunEntity? = null,
        onCoreReady: suspend (ScanCommitResult) -> Unit = { result -> finalizeCoreRun(result) },
    ): Int {
        val normalizedRoots = ScanRootPolicy.normalize(roots)
        return executeScanRun(ScanRunEntity.TYPE_FULL, normalizedRoots, reservedRun) { scanId, generation, startedAtMs ->
            val result = scanViaStaging(
                scanType = ScanRunEntity.TYPE_FULL,
                scanId = scanId,
                generation = generation,
                startedAtMs = startedAtMs,
                roots = normalizedRoots,
                allowNomedia = allowNomedia,
                ignorePatterns = ignorePatterns,
                progress = progress,
            )
            onCoreReady(result)
            result.indexed
        }
    }

    /** Full source reconciliation. This is deliberately distinct from changed-set incremental. */
    suspend fun reconciliationScan(
        roots: List<String>,
        allowNomedia: Boolean = false,
        ignorePatterns: List<String> = emptyList(),
        reservedRun: ScanRunEntity? = null,
        onCoreReady: suspend (ScanCommitResult) -> Unit = { result -> finalizeCoreRun(result) },
    ): IncrementalResult {
        val normalizedRoots = ScanRootPolicy.normalize(roots)
        return executeScanRun(ScanRunEntity.TYPE_RECONCILIATION, normalizedRoots, reservedRun) {
                scanId, generation, startedAtMs ->
            val result = scanViaStaging(
                scanType = ScanRunEntity.TYPE_RECONCILIATION,
                scanId = scanId,
                generation = generation,
                startedAtMs = startedAtMs,
                roots = normalizedRoots,
                allowNomedia = allowNomedia,
                ignorePatterns = ignorePatterns,
                progress = null,
            )
            onCoreReady(result)
            IncrementalResult(
                inserted = result.inserted,
                updated = result.updated,
                deleted = result.deleted,
                elapsedMs = System.currentTimeMillis() - startedAtMs,
            )
        }
    }

    /** Consumes only durable MediaStore identities claimed from the changed-set journal. */
    suspend fun incrementalScan(
        roots: List<String>,
        allowNomedia: Boolean = false,
        ignorePatterns: List<String> = emptyList(),
        reservedRun: ScanRunEntity? = null,
        onCoreReady: suspend (ScanCommitResult) -> Unit = { result -> finalizeCoreRun(result) },
    ): IncrementalResult {
        val normalizedRoots = ScanRootPolicy.normalize(roots)
        return executeScanRun(ScanRunEntity.TYPE_INCREMENTAL, normalizedRoots, reservedRun) {
                scanId, generation, startedAtMs ->
            val drained = drainChangedSet(
                scanId = scanId,
                generation = generation,
                startedAtMs = startedAtMs,
                roots = normalizedRoots,
                allowNomedia = allowNomedia,
                ignorePatterns = ignorePatterns,
            )
            onCoreReady(drained.result)
            drained.acknowledgements.forEach { acknowledgement ->
                try {
                    requireMediaChangeDao().acknowledgeLease(
                        leaseToken = acknowledgement.leaseToken,
                        deletedStableKeys = acknowledgement.deletedStableKeys,
                    )
                } catch (error: Throwable) {
                    // Core and snapshot are already published. Leaving the lease for idempotent
                    // replay is safer than reporting a completed scan as failed.
                    Log.e(TAG, "changed-set 确认失败，将在租约恢复后重放", error)
                }
            }
            IncrementalResult(
                inserted = drained.result.inserted,
                updated = drained.result.updated,
                deleted = drained.result.deleted,
                elapsedMs = System.currentTimeMillis() - startedAtMs,
                affectedDirectoryPaths = drained.result.affectedDirectoryPaths,
                reconciliationRequired = requireMediaChangeDao().hasReconciliationHint(profileId),
            )
        }
    }

    private suspend fun finalizeCoreRun(result: ScanCommitResult) = publishCoreComplete(result)

    private suspend fun drainChangedSet(
        scanId: String,
        generation: Long,
        startedAtMs: Long,
        roots: List<String>,
        allowNomedia: Boolean,
        ignorePatterns: List<String>,
    ): DeltaDrainResult {
        val changeDao = requireMediaChangeDao()
        // 与全量扫描同语义的运行级缓存：指纹去重 + 视频超时黑名单，随本次增量运行丢弃。
        val runCache = ScanRunCache()
        val acknowledgements = mutableListOf<ChangeAcknowledgement>()
        val affectedDirectories = linkedSetOf<String>()
        var inserted = 0
        var updated = 0
        var deleted = 0
        var processed = 0
        var firstChangePublished = false

        while (true) {
            val claimedAt = System.currentTimeMillis()
            if (acknowledgements.isNotEmpty()) {
                acknowledgements.map(ChangeAcknowledgement::leaseToken)
                    .chunked(DATABASE_BATCH_SIZE)
                    .forEach { chunk ->
                        changeDao.renewLeases(
                            leaseTokens = chunk,
                            leaseUntil = claimedAt + CHANGE_LEASE_MS,
                            now = claimedAt,
                        )
                    }
            }
            val leaseToken = java.util.UUID.randomUUID().toString()
            val events = changeDao.claimBatch(
                profileId = profileId,
                now = claimedAt,
                limit = CHANGE_BATCH_SIZE,
                leaseDurationMs = CHANGE_LEASE_MS,
                leaseToken = leaseToken,
            )
            if (events.isEmpty()) break
            try {
                val identities = events.mapNotNull(MediaStoreChangeResolver::identityOf)
                val lookups = identities.chunked(CHANGE_RESOLVE_BATCH_SIZE).flatMap { chunk ->
                    val resolved = mediaSource.resolveMediaStoreItems(
                        identities = chunk,
                        rootPaths = roots,
                        allowNomedia = allowNomedia,
                        ignorePatterns = ignorePatterns,
                        scanCache = runCache,
                    )
                    changeDao.renewLease(
                        leaseToken = leaseToken,
                        leaseUntil = System.currentTimeMillis() + CHANGE_LEASE_MS,
                        now = System.currentTimeMillis(),
                    )
                    resolved
                }
                val committed = commitDeltaBatch(
                    events = events,
                    lookups = lookups,
                    generation = generation,
                    scanId = scanId,
                    runCache = runCache,
                )
                // Ambiguous identities are persisted as a rebuild advisory. The pipeline never
                // turns them into an automatic root traversal; only explicit rebuild may do that.
                if (committed.reconciliationRequired) requestReconciliation()
                inserted += committed.inserted
                updated += committed.updated
                deleted += committed.deleted
                processed += events.size
                affectedDirectories += committed.affectedDirectoryPaths
                acknowledgements += ChangeAcknowledgement(
                    leaseToken = leaseToken,
                    deletedStableKeys = committed.deletedStableKeys,
                )

                if (!firstChangePublished && committed.changedCount > 0) {
                    firstChangePublished = true
                    val availableAt = System.currentTimeMillis()
                    requireScanRunDao().markIndexAvailable(scanId, now = availableAt)
                    scanTelemetry.record(
                        ScanMeasurementEvent(
                            scanId = scanId,
                            scanType = ScanRunEntity.TYPE_INCREMENTAL,
                            milestone = ScanMilestone.FIRST_BATCH_COMMITTED,
                            elapsedMs = availableAt - startedAtMs,
                            mediaCount = events.size,
                            changedCount = committed.changedCount,
                        ),
                    )
                    scanTelemetry.record(
                        ScanMeasurementEvent(
                            scanId = scanId,
                            scanType = ScanRunEntity.TYPE_INCREMENTAL,
                            milestone = ScanMilestone.INDEX_AVAILABLE,
                            elapsedMs = availableAt - startedAtMs,
                            mediaCount = events.size,
                            changedCount = committed.changedCount,
                        ),
                    )
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    changeDao.releaseLease(leaseToken, System.currentTimeMillis())
                }
                throw cancelled
            } catch (error: Throwable) {
                val now = System.currentTimeMillis()
                changeDao.failLease(
                    leaseToken = leaseToken,
                    maxAttempts = CHANGE_MAX_ATTEMPTS,
                    nextAttemptAt = now + CHANGE_RETRY_DELAY_MS,
                    error = error.javaClass.simpleName.take(80),
                    now = now,
                )
                throw error
            }
        }

        requireScanRunDao().markMediaStoreCompleted(scanId)
        requireScanRunDao().markFileSystemCompleted(scanId)
        check(requireScanRunDao().markCoreReadyForSnapshot(scanId)) {
            "增量 changed-set 完成后无法进入快照发布状态"
        }
        return DeltaDrainResult(
            result = ScanCommitResult(
                scanId = scanId,
                scanType = ScanRunEntity.TYPE_INCREMENTAL,
                startedAtMs = startedAtMs,
                indexed = processed,
                inserted = inserted,
                updated = updated,
                deleted = deleted,
                enhancementOutboxCount = enhancementOutboxDao?.countActiveForScan(scanId) ?: 0,
                affectedDirectoryPaths = affectedDirectories,
            ),
            acknowledgements = acknowledgements,
        )
    }

    private suspend fun commitDeltaBatch(
        events: List<MediaChangeEventEntity>,
        lookups: List<ResolvedMediaStoreItem>,
        generation: Long,
        scanId: String,
        runCache: ScanRunCache? = null,
    ): DeltaBatchCommit {
        val changeDao = requireMediaChangeDao()
        val coordinator = requireNotNull(mediaDeletionCoordinator) {
            "MediaDeletionCoordinator 未注入，拒绝提交增量删除或路径迁移"
        }
        val lookupsByKey = lookups.associateBy { it.identity.stableKey(profileId) }
        val referencesByKey = changeDao.getReferences(events.map { it.eventKey })
            .associateBy { it.stableKey }
        val candidatePaths = buildList {
            referencesByKey.values.map { it.filePath }.forEach { rawPath ->
                add(rawPath)
                add(com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.canonicalizePath(rawPath))
            }
            lookups.mapNotNull { it.filePath }.forEach { rawPath ->
                add(rawPath)
                add(com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.canonicalizePath(rawPath))
            }
        }.distinct()
        val existingByPath = candidatePaths.chunked(DATABASE_BATCH_SIZE)
            .flatMap { paths -> mediaDao.getByFilePathsLight(paths) }
            .associateBy { it.filePath }
        val tombstones = if (candidatePaths.isEmpty() || deletionTombstoneDao == null) {
            emptyMap()
        } else {
            candidatePaths.chunked(DATABASE_BATCH_SIZE)
                .flatMap { paths -> deletionTombstoneDao.getByPaths(paths) }
                .associateBy { it.filePath }
        }
        // 预先识别本批中迁出的源路径与原地保留/重建的目标路径，防止同批删除+重建、迁出+新建、
        // 以及路径互换（A <-> B）时发生误删、状态窃取或墓碑回弹。
        val movedSourcePaths = hashSetOf<String>()
        val inPlaceIncludedPaths = hashSetOf<String>()
        events.forEach { event ->
            val identity = MediaStoreChangeResolver.identityOf(event) ?: return@forEach
            val stableKey = identity.stableKey(profileId)
            val lookup = lookupsByKey[stableKey]
            if (lookup?.status == MediaStoreLookupStatus.INCLUDED) {
                val mediaItem = lookup.mediaItem ?: return@forEach
                val canonicalFreshPath = com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
                    .canonicalizePath(mediaItem.filePath)
                val oldPath = referencesByKey[stableKey]?.filePath
                val canonicalOldPath = oldPath?.let(
                    com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity::canonicalizePath,
                )
                if (oldPath != null && canonicalOldPath != canonicalFreshPath) {
                    movedSourcePaths += oldPath
                    if (canonicalOldPath != null) movedSourcePaths += canonicalOldPath
                } else {
                    inPlaceIncludedPaths += canonicalFreshPath
                    inPlaceIncludedPaths += mediaItem.filePath
                }
            }
        }
        val affectedDirectories = linkedSetOf<String>()
        val upserts = mutableListOf<DeltaUpsert>()
        val deletedPaths = linkedSetOf<String>()
        val deletedStableKeys = linkedSetOf<String>()
        var reconciliationRequired = false

        events.forEach { event ->
            val identity = MediaStoreChangeResolver.identityOf(event)
            if (identity == null) {
                reconciliationRequired = true
                return@forEach
            }
            val stableKey = identity.stableKey(profileId)
            val reference = referencesByKey[stableKey]
            val lookup = lookupsByKey[stableKey]
            when (lookup?.status) {
                MediaStoreLookupStatus.INCLUDED -> {
                    val mediaItem = lookup.mediaItem
                    if (mediaItem == null) {
                        reconciliationRequired = true
                        return@forEach
                    }
                    val oldPath = reference?.filePath
                    val canonicalOldPath = oldPath?.let(
                        com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity::canonicalizePath,
                    )
                    val fresh = mediaItem.toEntity(runCache)
                    val targetVacatedByMove = fresh.filePath in movedSourcePaths ||
                        mediaItem.filePath in movedSourcePaths
                    val sourceExisting = oldPath?.let(existingByPath::get)
                        ?: canonicalOldPath?.let(existingByPath::get)
                        ?: if (!targetVacatedByMove) {
                            existingByPath[fresh.filePath] ?: existingByPath[mediaItem.filePath]
                        } else {
                            null
                        }
                    val pathChanged = sourceExisting != null && sourceExisting.filePath != fresh.filePath
                    val coreChanged = sourceExisting == null || coreIndexChanged(sourceExisting, fresh)
                    val changed = pathChanged || coreChanged
                    val sourceTombstone = oldPath?.let(tombstones::get)
                        ?: canonicalOldPath?.let(tombstones::get)
                        ?: sourceExisting?.filePath?.let(tombstones::get)
                    val targetTombstone = if (!targetVacatedByMove) {
                        tombstones[fresh.filePath] ?: tombstones[mediaItem.filePath]
                    } else {
                        null
                    }
                    val tombstone = when {
                        sourceTombstone != null && targetTombstone != null ->
                            if (targetTombstone.deletedAtMs >= sourceTombstone.deletedAtMs) {
                                targetTombstone
                            } else {
                                sourceTombstone
                            }
                        else -> sourceTombstone ?: targetTombstone
                    }
                    val tombstoneSourcePath = when {
                        oldPath != null && oldPath != fresh.filePath && oldPath in tombstones -> oldPath
                        canonicalOldPath != null && canonicalOldPath != fresh.filePath && canonicalOldPath in tombstones ->
                            canonicalOldPath
                        sourceExisting != null && sourceExisting.filePath != fresh.filePath && sourceExisting.filePath in tombstones ->
                            sourceExisting.filePath
                        else -> null
                    }
                    val preserved = preserveIndexedState(
                        fresh = fresh,
                        existing = sourceExisting,
                        tombstone = tombstone,
                        generation = generation,
                        clearRegenerable = changed,
                    )
                    upserts += DeltaUpsert(
                        stableKey = stableKey,
                        lookup = lookup,
                        entity = preserved,
                        previous = sourceExisting,
                        changed = changed,
                        pathChanged = pathChanged,
                        tombstoneSourcePath = tombstoneSourcePath,
                    )
                    if (changed) {
                        affectedDirectories += preserved.parentPath
                        sourceExisting?.parentPath?.let(affectedDirectories::add)
                    }
                }

                MediaStoreLookupStatus.EXCLUDED -> {
                    val rawPath = reference?.filePath ?: lookup.filePath
                    val canonical = rawPath?.let(
                        com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity::canonicalizePath,
                    )
                    val path = when {
                        rawPath != null && existingByPath[rawPath] != null -> rawPath
                        canonical != null && existingByPath[canonical] != null -> canonical
                        else -> null
                    }
                    if (path != null) {
                        deletedPaths += path
                    }
                    if (reference != null) deletedStableKeys += stableKey
                }

                MediaStoreLookupStatus.UNRESOLVED -> reconciliationRequired = true
                null -> {
                    if (reference == null) {
                        // A deleted ID without a prior stable mapping cannot identify the old path safely.
                        reconciliationRequired = true
                    } else {
                        deletedPaths += reference.filePath
                        deletedStableKeys += stableKey
                    }
                }
            }
        }

        // 若同批中旧 MediaStore ID 被删除且新 ID 原地复用相同路径，则不得把该路径当作删除清洗。
        deletedPaths.removeAll(inPlaceIncludedPaths)
        deletedPaths.forEach { path ->
            affectedDirectories += path.substringBeforeLast('/', "")
        }

        val changedUpserts = upserts.filter { it.changed }
        val replacementOldPaths = changedUpserts.mapNotNull { it.previous?.filePath }.toSet()
        val pathMigrations = buildMap<String, String> {
            changedUpserts.forEach { upsert ->
                val oldPath = upsert.previous?.filePath ?: return@forEach
                put(oldPath, upsert.entity.filePath)
            }
        }
        val pathsToPurge = (deletedPaths + replacementOldPaths).toList()
        val now = System.currentTimeMillis()
        coordinator.replacePaths(
            oldPaths = pathsToPurge,
            deleteSourceReferences = false,
            pathMigrations = pathMigrations,
        ) {
            if (deletionTombstoneDao != null) {
                val movedTombstones = changedUpserts.mapNotNull { upsert ->
                    val oldPath = upsert.tombstoneSourcePath ?: return@mapNotNull null
                    val sourceTombstone = tombstones[oldPath] ?: return@mapNotNull null
                    val newPath = upsert.entity.filePath
                    val existingTarget = if (newPath !in movedSourcePaths) tombstones[newPath] else null
                    val retained = existingTarget ?: sourceTombstone
                    Triple(
                        oldPath,
                        existingTarget?.filePath,
                        retained.copy(
                            pathKey = DeletionFailurePolicy.pathKey(newPath),
                            filePath = newPath,
                            state = com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity.STATE_PENDING,
                            attemptCount = 0,
                            nextRetryAt = 0L,
                            leaseUntil = 0L,
                            leaseToken = null,
                            lastErrorType = null,
                            lastErrorCode = null,
                            lastErrorMessage = null,
                            sourceVersion = sourceVersion(upsert.entity),
                            deletedAtMs = maxOf(sourceTombstone.deletedAtMs, existingTarget?.deletedAtMs ?: 0L),
                            firstAttemptAt = 0L,
                            lastAttemptAt = 0L,
                            createdAt = minOf(sourceTombstone.createdAt, existingTarget?.createdAt ?: sourceTombstone.createdAt),
                            updatedAt = now,
                        ),
                    )
                }
                if (movedTombstones.isNotEmpty()) {
                    val pathsToClear = movedTombstones.flatMap { (oldPath, existingTargetPath, _) ->
                        listOfNotNull(oldPath, existingTargetPath)
                    }.distinct()
                    pathsToClear.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                        deletionTombstoneDao.clearForRestore(chunk)
                    }
                    movedTombstones.map { it.third }.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                        deletionTombstoneDao.upsertAll(chunk)
                    }
                }
            }
            val entities = changedUpserts.map { it.entity }
            if (entities.isNotEmpty()) {
                mediaDao.insertAll(entities)
                entities.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                    mediaDao.rebuildFtsRowsFromEntities(chunk)
                }
                enqueueEnhancementOutbox(entities, scanId, now)
            }
            val references = upserts.map { upsert ->
                MediaStoreReferenceEntity(
                    stableKey = upsert.stableKey,
                    profileId = profileId,
                    volumeName = upsert.lookup.identity.volumeName,
                    mediaType = upsert.lookup.identity.mediaType.name,
                    mediaStoreId = upsert.lookup.identity.mediaStoreId,
                    contentUri = upsert.lookup.contentUri,
                    filePath = upsert.entity.filePath,
                    sourceVersion = sourceVersion(upsert.entity),
                    observedAtMs = now,
                    scanGeneration = generation,
                )
            }
            if (references.isNotEmpty()) changeDao.upsertReferences(references)
        }

        return DeltaBatchCommit(
            inserted = changedUpserts.count { it.previous == null },
            updated = changedUpserts.count { it.previous != null },
            deleted = deletedPaths.size,
            deletedStableKeys = deletedStableKeys.toList(),
            affectedDirectoryPaths = affectedDirectories,
            reconciliationRequired = reconciliationRequired,
        )
    }

    private fun preserveIndexedState(
        fresh: MediaEntity,
        existing: MediaEntity?,
        tombstone: com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity?,
        generation: Long,
        clearRegenerable: Boolean,
    ): MediaEntity {
        val preserved = if (existing == null) {
            fresh.copy(
                isTrashed = tombstone != null,
                deletedAtMs = tombstone?.deletedAtMs ?: 0L,
                scanGeneration = generation,
            )
        } else {
            fresh.copy(
                isFavorite = existing.isFavorite,
                isTrashed = existing.isTrashed,
                thumbnailPath = if (clearRegenerable) null else existing.thumbnailPath,
                sceneType = if (clearRegenerable) null else existing.sceneType,
                mediaDomain = if (clearRegenerable) null else existing.mediaDomain,
                aiLabels = if (clearRegenerable) null else existing.aiLabels,
                aigcPrompt = fresh.aigcPrompt ?: if (clearRegenerable) null else existing.aigcPrompt,
                aigcModel = fresh.aigcModel ?: if (clearRegenerable) null else existing.aigcModel,
                perceptualHash = if (clearRegenerable) 0L else existing.perceptualHash,
                ocrText = if (clearRegenerable) null else existing.ocrText,
                qualityScore = if (clearRegenerable) 0f else existing.qualityScore,
                deletedAtMs = existing.deletedAtMs,
                faceClusterId = if (clearRegenerable) null else existing.faceClusterId,
                scanGeneration = generation,
            )
        }
        return if (tombstone == null) preserved else preserved.copy(
            isTrashed = true,
            deletedAtMs = maxOf(preserved.deletedAtMs, tombstone.deletedAtMs),
        )
    }

    private fun coreIndexChanged(existing: MediaEntity, fresh: MediaEntity): Boolean =
        existing.fileName != fresh.fileName ||
            existing.mediaType != fresh.mediaType ||
            existing.capturedAtMs != fresh.capturedAtMs ||
            existing.modifiedAtMs != fresh.modifiedAtMs ||
            existing.parentPath != fresh.parentPath ||
            existing.fileSize != fresh.fileSize ||
            existing.width != fresh.width ||
            existing.height != fresh.height ||
            existing.mimeType != fresh.mimeType ||
            existing.durationMs != fresh.durationMs ||
            existing.latitude != fresh.latitude ||
            existing.longitude != fresh.longitude ||
            existing.make != fresh.make ||
            existing.model != fresh.model ||
            existing.aperture != fresh.aperture ||
            existing.focalLength != fresh.focalLength ||
            existing.iso != fresh.iso ||
            existing.exposureTime != fresh.exposureTime ||
            existing.orientation != fresh.orientation ||
            existing.fingerprintHead != fresh.fingerprintHead ||
            existing.isCorrupted != fresh.isCorrupted

    internal fun sourceVersion(entity: MediaEntity): String =
        com.renyxin.localalbum.core.thumbnail.SourceVersionCodec.encode(
            entity.modifiedAtMs.coerceAtLeast(0L),
            entity.fileSize.coerceAtLeast(0L),
            entity.fingerprintHead,
        )

    internal fun thumbnailIdentityChanged(existing: MediaEntity, fresh: MediaEntity): Boolean =
        com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.canonicalizePath(existing.filePath) !=
            com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.canonicalizePath(fresh.filePath) ||
            existing.mediaType != fresh.mediaType ||
            existing.modifiedAtMs != fresh.modifiedAtMs ||
            existing.fileSize != fresh.fileSize ||
            existing.fingerprintHead != fresh.fingerprintHead

    private suspend fun scanViaStaging(
        scanType: String,
        scanId: String,
        generation: Long,
        startedAtMs: Long,
        roots: List<String>,
        allowNomedia: Boolean,
        ignorePatterns: List<String>,
        progress: ((processed: Int, total: Int) -> Unit)?,
    ): ScanCommitResult = coroutineScope {
        // 扫描运行级缓存：头指纹去重 + 视频元数据超时黑名单，随本次扫描结束丢弃。
        val runCache = ScanRunCache()
        val staging = requireScanStagingDao()
        val channel = Channel<List<ScanStagingEntity>>(ENUMERATION_CHANNEL_CAPACITY)
        val insertedCounter = AtomicInteger(0)
        val updatedCounter = AtomicInteger(0)
        val affectedDirectories = linkedSetOf<String>()
        val firstBatchPublished = java.util.concurrent.atomic.AtomicBoolean(false)
        val consumer = launch(Dispatchers.IO) {
            for (batch in channel) {
                staging.mergeBatch(batch)
                val mergedRows = staging.getByPaths(scanId, batch.map { it.filePath })
                val committed = commitStagedBatch(
                    mergedRows.map { ScanMediaCodec.merge(it.mediaStoreJson, it.fileSystemJson) },
                    generation,
                    scanId,
                    runCache,
                )
                insertedCounter.addAndGet(committed.inserted)
                updatedCounter.addAndGet(committed.updated)
                committed.affectedDirectoryPaths.forEach { directory ->
                    if (affectedDirectories.size < RECOMMENDATION_DIRECTORY_WINDOW_LIMIT) {
                        affectedDirectories += directory
                    }
                }
                if (firstBatchPublished.compareAndSet(false, true)) {
                    val availableAt = System.currentTimeMillis()
                    requireScanRunDao().markIndexAvailable(scanId, now = availableAt)
                    scanTelemetry.record(
                        ScanMeasurementEvent(
                            scanId = scanId,
                            scanType = scanType,
                            milestone = ScanMilestone.FIRST_BATCH_COMMITTED,
                            elapsedMs = availableAt - startedAtMs,
                            mediaCount = mergedRows.size,
                            changedCount = committed.inserted + committed.updated,
                        ),
                    )
                    scanTelemetry.record(
                        ScanMeasurementEvent(
                            scanId = scanId,
                            scanType = scanType,
                            milestone = ScanMilestone.INDEX_AVAILABLE,
                            elapsedMs = availableAt - startedAtMs,
                            mediaCount = mergedRows.size,
                            changedCount = committed.inserted + committed.updated,
                        ),
                    )
                }
                val visible = staging.count(scanId)
                progress?.invoke(visible, visible)
            }
        }
        val scanStartedAt = SystemClock.elapsedRealtime()
        val movedPaths = java.util.concurrent.ConcurrentHashMap<String, String>()
        try {
            // MediaStore 查询与文件系统 EXIF 枚举彼此独立，均投递至同一有界 staging 通道，
            // 由单个 consumer 通过 ScanMediaCodec.merge 幂等合并；并发执行将总枚举耗时从
            // T_ms + T_fs 压缩至 max(T_ms, T_fs)，并共享 ScanRunCache 复用头指纹读取。
            coroutineScope {
                val mediaStoreJob = launch(Dispatchers.IO) {
                    val mediaStoreStartedAt = SystemClock.elapsedRealtime()
                    enumerateMediaStoreBatches(
                        roots = roots,
                        allowNomedia = allowNomedia,
                        ignorePatterns = ignorePatterns,
                    ) { indexedItems ->
                        val now = System.currentTimeMillis()
                        runCache.prefetchFingerprints(indexedItems.map { it.item.filePath })
                        if (mediaChangeDao != null && indexedItems.isNotEmpty()) {
                            val existingRefs = mediaChangeDao.getReferences(
                                indexedItems.map { it.identity.stableKey(profileId) },
                            ).associateBy { it.stableKey }
                            indexedItems.forEach { indexed ->
                                val key = indexed.identity.stableKey(profileId)
                                val oldPath = existingRefs[key]?.filePath
                                val newPath = com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
                                    .canonicalizePath(indexed.item.filePath)
                                if (oldPath != null && oldPath != newPath) {
                                    movedPaths[oldPath] = newPath
                                }
                            }
                        }
                        channel.send(indexedItems.map { indexed ->
                            val item = indexed.item
                            ScanStagingEntity(scanId, item.filePath, SOURCE_MEDIA_STORE, mediaStoreJson = ScanMediaCodec.encode(item))
                        })
                        mediaChangeDao?.upsertReferences(indexedItems.map { indexed ->
                            val item = indexed.item
                            MediaStoreReferenceEntity(
                                stableKey = indexed.identity.stableKey(profileId),
                                profileId = profileId,
                                volumeName = indexed.identity.volumeName,
                                mediaType = indexed.identity.mediaType.name,
                                mediaStoreId = indexed.identity.mediaStoreId,
                                contentUri = indexed.identity.canonicalContentUri(),
                                filePath = com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
                                    .canonicalizePath(item.filePath),
                                sourceVersion = com.renyxin.localalbum.core.thumbnail.SourceVersionCodec.encode(
                                    item.modifiedAt.toEpochMilli().coerceAtLeast(0L),
                                    item.fileSize.coerceAtLeast(0L),
                                    runCache.fingerprintHead(item.filePath),
                                ),
                                observedAtMs = now,
                                scanGeneration = generation,
                            )
                        })
                    }
                    requireScanRunDao().markMediaStoreCompleted(scanId)
                    Log.i(TAG, "scan phase=mediastore-enumerate elapsedMs=${SystemClock.elapsedRealtime() - mediaStoreStartedAt}")
                }
                val fileSystemJob = launch(Dispatchers.IO) {
                    val fileSystemStartedAt = SystemClock.elapsedRealtime()
                    mediaSource.enumerateMediaBatches(
                        roots,
                        allowNomedia = allowNomedia,
                        ignorePatterns = ignorePatterns,
                        batchSize = ENUMERATION_BATCH_SIZE,
                        scanCache = runCache,
                    ) { items ->
                        channel.send(items.map { item ->
                            ScanStagingEntity(scanId, item.filePath, SOURCE_FILE_SYSTEM, fileSystemJson = ScanMediaCodec.encode(item))
                        })
                    }
                    requireScanRunDao().markFileSystemCompleted(scanId)
                    Log.i(TAG, "scan phase=filesystem-enumerate elapsedMs=${SystemClock.elapsedRealtime() - fileSystemStartedAt}")
                }
                mediaStoreJob.join()
                fileSystemJob.join()
            }
        } finally {
            channel.close()
        }
        consumer.join()
        Log.i(TAG, "scan phase=staging-commit-total elapsedMs=${SystemClock.elapsedRealtime() - scanStartedAt}")

        check(requireScanRunDao().canDeleteOrphans(scanId) == true) {
            "扫描来源未完整完成，拒绝提交 staging"
        }
        // 每个来源批次在 staging 合并后已立即提交正式表，因此首批无需等待完整枚举即可由 Paging 读取。
        val indexed = staging.count(scanId)
        requireScanRunDao().markCoreState(scanId, com.renyxin.localalbum.data.db.entity.CoreScanState.RECONCILING_DELETES.name)
        var deleted = 0
        while (true) {
            val rawOrphaned = mediaDao.getPathsOutsideGeneration(generation, DATABASE_BATCH_SIZE)
            if (rawOrphaned.isEmpty()) break
            val orphaned = rawOrphaned.filterNot { it.startsWith("ext://") }
            if (orphaned.isEmpty()) break
            orphaned.forEach { path ->
                if (affectedDirectories.size < RECOMMENDATION_DIRECTORY_WINDOW_LIMIT) {
                    affectedDirectories += path.substringBeforeLast('/', "")
                }
            }
            val coordinator = mediaDeletionCoordinator
                ?: error("MediaDeletionCoordinator 未注入，拒绝直接删除扫描孤儿")
            val candidateMigrations = orphaned.mapNotNull { old ->
                movedPaths[old]?.takeIf { it != old }?.let { old to it }
            }.toMap()
            if (candidateMigrations.isEmpty()) {
                coordinator.purge(orphaned)
            } else {
                val targetEntitiesByPath = candidateMigrations.values.distinct()
                    .chunked(DATABASE_BATCH_SIZE)
                    .flatMap { mediaDao.getByFilePathsLight(it) }
                    .associateBy { it.filePath }
                val validMigrations = candidateMigrations.filterValues { it in targetEntitiesByPath }
                if (validMigrations.isEmpty()) {
                    coordinator.purge(orphaned)
                } else {
                    val oldEntitiesByPath = validMigrations.keys.toList()
                        .chunked(DATABASE_BATCH_SIZE)
                        .flatMap { mediaDao.getByFilePathsLight(it) }
                        .associateBy { it.filePath }
                    val favoriteTargets = validMigrations.mapNotNull { (oldPath, newPath) ->
                        if (oldEntitiesByPath[oldPath]?.isFavorite == true) newPath else null
                    }.distinct()
                    val now = System.currentTimeMillis()
                    val trashedTargetsByDeletedAt = LinkedHashMap<Long, MutableList<String>>()
                    validMigrations.forEach { (oldPath, newPath) ->
                        val old = oldEntitiesByPath[oldPath] ?: return@forEach
                        if (old.isTrashed) {
                            val existingTargetDeletedAt = targetEntitiesByPath[newPath]
                                ?.takeIf { it.isTrashed }
                                ?.deletedAtMs
                                ?: 0L
                            val deletedAtMs = maxOf(
                                old.deletedAtMs.takeIf { it > 0L } ?: now,
                                existingTargetDeletedAt,
                            )
                            trashedTargetsByDeletedAt.getOrPut(deletedAtMs) { mutableListOf() } += newPath
                        }
                    }
                    coordinator.replacePaths(
                        oldPaths = orphaned,
                        deleteSourceReferences = true,
                        pathMigrations = validMigrations,
                    ) {
                        if (favoriteTargets.isNotEmpty()) {
                            favoriteTargets.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                                mediaDao.batchSetFavorite(chunk, true)
                            }
                        }
                        trashedTargetsByDeletedAt.forEach { (deletedAtMs, paths) ->
                            paths.distinct().chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                                mediaDao.moveToTrash(chunk, deletedAtMs)
                            }
                        }
                        validMigrations.forEach { (oldPath, newPath) ->
                            targetEntitiesByPath[newPath]?.let { targetEntity ->
                                deletionTombstoneDao?.moveToPath(
                                    oldPath = oldPath,
                                    newPath = newPath,
                                    newPathKey = DeletionFailurePolicy.pathKey(newPath),
                                    sourceVersion = sourceVersion(targetEntity),
                                    now = now,
                                )
                            }
                        }
                        validMigrations.values.distinct().chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                            mediaDao.syncFtsRowsFromMainTable(chunk)
                        }
                    }
                }
            }
            deleted += orphaned.size
        }
        if (mediaChangeDao != null) {
            while (true) {
                val staleReferencePaths = mediaChangeDao.getReferencePathsOutsideGeneration(
                    profileId = profileId,
                    generation = generation,
                    limit = DATABASE_BATCH_SIZE,
                )
                if (staleReferencePaths.isEmpty()) break
                mediaChangeDao.deleteReferencesOutsideGeneration(
                    profileId = profileId,
                    generation = generation,
                    paths = staleReferencePaths,
                )
            }
        }
        check(
            requireScanRunDao().markCoreReadyForSnapshot(scanId),
        ) {
            "扫描核心阶段切换到 Publishing 失败"
        }
        staging.deleteByScanId(scanId)
        ScanCommitResult(
            scanId = scanId,
            scanType = scanType,
            startedAtMs = startedAtMs,
            indexed = indexed,
            inserted = insertedCounter.get(),
            updated = updatedCounter.get(),
            deleted = deleted,
            // Query once after all batches. Per-batch values are cumulative for this scan
            // and must not be added together.
            enhancementOutboxCount = enhancementOutboxDao?.countActiveForScan(scanId) ?: 0,
            affectedDirectoryPaths = affectedDirectories,
        )
    }

    private suspend fun commitStagedBatch(
        items: List<MediaItem>,
        generation: Long,
        scanId: String,
        runCache: ScanRunCache? = null,
    ): BatchCommitCount {
        val fresh = items.map { item -> item.toEntity(runCache) }
        val paths = fresh.map { it.filePath }.distinct()
        val existingByPath = paths.chunked(DATABASE_BATCH_SIZE)
            .flatMap { mediaDao.getByFilePathsLight(it) }
            .associateBy { it.filePath }
        val tombstones = if (paths.isEmpty() || deletionTombstoneDao == null) {
            emptyMap()
        } else {
            paths.chunked(DATABASE_BATCH_SIZE)
                .flatMap { deletionTombstoneDao.getByPaths(it) }
                .associateBy { it.filePath }
        }
        val identityChangedPaths = fresh.mapNotNull { entity ->
            existingByPath[entity.filePath]
                ?.takeIf { thumbnailIdentityChanged(it, entity) }
                ?.filePath
        }.toSet()
        val upserts = fresh.map { entity ->
            val existing = existingByPath[entity.filePath]
            val tombstone = tombstones[entity.filePath]
            preserveIndexedState(
                fresh = entity,
                existing = existing,
                tombstone = tombstone,
                generation = generation,
                clearRegenerable = entity.filePath in identityChangedPaths,
            )
        }
        val insertedCount = upserts.count { existingByPath[it.filePath] == null }
        val changed = upserts.filter { entity ->
            val old = existingByPath[entity.filePath]
            old == null || thumbnailIdentityChanged(old, entity)
        }
        val affectedDirectoryPaths = changed.asSequence()
            .flatMap { entity ->
                sequenceOf(
                    entity.parentPath,
                    existingByPath[entity.filePath]?.parentPath,
                )
            }
            .filterNotNull()
            .filter(String::isNotBlank)
            .take(RECOMMENDATION_DIRECTORY_WINDOW_LIMIT)
            .toCollection(linkedSetOf())
        val now = System.currentTimeMillis()
        suspend fun commit() {
            if (identityChangedPaths.isNotEmpty()) {
                val invalidated = identityChangedPaths.toList()
                analysisStateDao?.deleteByPaths(invalidated)
                faceDao?.deleteByFilePaths(invalidated)
                embeddingDao?.deleteByFilePaths(invalidated)
                com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex.invalidate()
                featureStoreDao?.deleteByFilePaths(invalidated)
            }
            mediaDao.insertAll(upserts)
            upserts.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                mediaDao.rebuildFtsRowsFromEntities(chunk)
            }
            enqueueEnhancementOutbox(changed, scanId, now)
        }
        if (database != null) database.withTransaction { commit() } else commit()
        return BatchCommitCount(
            inserted = insertedCount,
            updated = changed.size - insertedCount,
            affectedDirectoryPaths = affectedDirectoryPaths,
        )
    }

    private fun requireScanStagingDao(): ScanStagingDao =
        scanStagingDao ?: error("ScanStagingDao 未注入，拒绝回退全量内存扫描")

    private fun requireMediaChangeDao(): MediaChangeDao =
        mediaChangeDao ?: error("MediaChangeDao 未注入，拒绝执行无持久 changed-set 的增量扫描")

    private fun requireScanRunDao(): ScanRunDao =
        scanRunDao ?: error("ScanRunDao 未注入，拒绝执行无完整性门禁的扫描")

    private suspend fun <T> executeScanRun(
        scanType: String,
        roots: List<String>,
        reservedRun: ScanRunEntity? = null,
        block: suspend (scanId: String, generation: Long, startedAtMs: Long) -> T,
    ): T = withContext(Dispatchers.IO) {
        validateScanRoots(roots)
        val dao = requireScanRunDao()
        val run = if (reservedRun == null) {
            dao.abortStaleRunning(System.currentTimeMillis())
            val now = System.currentTimeMillis()
            ScanRunEntity(
                scanId = java.util.UUID.randomUUID().toString(),
                generation = maxOf(now, (dao.getMaxGeneration() ?: 0L) + 1L),
                scanType = scanType,
                startedAt = now,
            ).also { created -> dao.insert(created) }
        } else {
            require(reservedRun.scanType == scanType) {
                "Reserved scan type ${reservedRun.scanType} does not match $scanType"
            }
            check(
                dao.resumeReservedCoreRun(
                    reservedRun.scanId,
                    reservedRun.generation,
                    scanType,
                ) == 1,
            ) { "Reserved core run is not resumable: ${reservedRun.scanId}" }
            reservedRun
        }
        val scanId = run.scanId
        val generation = run.generation
        val startedAtMs = run.startedAt
        scanTelemetry.record(
            ScanMeasurementEvent(
                scanId = scanId,
                scanType = scanType,
                milestone = ScanMilestone.TRIGGERED,
                elapsedMs = 0L,
            ),
        )
        dao.markCoreState(scanId, com.renyxin.localalbum.data.db.entity.CoreScanState.DISCOVERING.name)
        try {
            // Full/reconciliation enumeration is replayed idempotently under the same run identity.
            // Incremental journal acknowledgements remain leased until publication and are likewise replay-safe.
            requireScanStagingDao().deleteByScanId(scanId)
            block(scanId, generation, startedAtMs)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable) {
                dao.markTerminal(
                    scanId,
                    ScanRunEntity.STATUS_ABORTED,
                    System.currentTimeMillis(),
                    "cancelled",
                )
            }
            // Keep partial staging under the same reserved identity. Resume may replay enumeration
            // idempotently and merge those rows instead of allocating another run/generation.
            throw cancelled
        } catch (error: Throwable) {
            dao.markTerminal(
                scanId,
                ScanRunEntity.STATUS_FAILED,
                System.currentTimeMillis(),
                error.javaClass.simpleName.take(80),
            )
            requireScanStagingDao().deleteByScanId(scanId)
            throw error
        }
    }

    private fun validateScanRoots(roots: List<String>) {
        require(roots.isNotEmpty()) { "扫描根目录为空" }
        roots.forEach { path ->
            val root = File(path)
            require(root.exists() && root.isDirectory && root.canRead()) {
                "扫描根目录不可访问: ${root.name}"
            }
        }
    }

    private fun currentPipelineScope(): String =
        currentPluginPipeline?.pipelineScope ?: AnalysisTaskEntity.DEFAULT_PIPELINE_SCOPE

    /** Core transactions write only this compact handoff; no Stage/thumbnail task is created here. */
    private suspend fun enqueueEnhancementOutbox(
        entities: List<MediaEntity>,
        scanId: String,
        now: Long,
    ) {
        val dao = enhancementOutboxDao ?: return
        if (entities.isEmpty()) return
        val scope = currentPipelineScope()
        val pcOnlyAi = com.renyxin.localalbum.data.worker.AnalysisResumePrefs.isPcOnlyAiMode(context)
        val analysisEnabled = !pcOnlyAi && currentPluginPipeline?.requiredStageIds?.isNotEmpty() == true
        dao.enqueueAll(
            entities.map { entity ->
                EnhancementOutboxEntity(
                    scanId = scanId,
                    profileId = profileId,
                    filePath = entity.filePath,
                    sourceVersion = sourceVersion(entity),
                    mediaType = entity.mediaType.name,
                    pipelineScope = scope,
                    enqueueAnalysis = analysisEnabled && (
                        entity.mediaType == MediaType.IMAGE || entity.mediaType == MediaType.VIDEO
                    ),
                    enqueueThumbnail = true,
                    parentPath = entity.parentPath,
                    createdAt = now,
                    updatedAt = now,
                )
            },
        )
    }

    /**
     * 从 MediaStore 查询所有图片和视频。
     */
    /**
     * 安全获取 cursor 列索引，若列不存在则返回 -1 而非抛异常。
     * 兼容不同 ROM 对 MediaStore 列的差异支持。
     */
    private fun android.database.Cursor.getColumnIndexSafe(columnName: String): Int {
        return try {
            getColumnIndexOrThrow(columnName)
        } catch (_: IllegalArgumentException) {
            -1
        }
    }

    private suspend fun enumerateMediaStoreBatches(
        roots: List<String>,
        allowNomedia: Boolean = false,
        ignorePatterns: List<String>,
        emit: suspend (List<MediaStoreIndexedItem>) -> Unit,
    ) {
        val normalizedRoots = ScanRootPolicy.normalize(roots)
        val (rootSelection, rootSelectionArgs) = buildMediaStoreRootSelection(roots, normalizedRoots)
        val compiledIgnore = IgnorePatternMatcher.compile(ignorePatterns)
        val directoryDecisionCache = HashMap<String, Boolean>()
        val canonicalParentCache = HashMap<String, String>()
        val batch = ArrayList<MediaStoreIndexedItem>(ENUMERATION_BATCH_SIZE)
        suspend fun add(item: MediaStoreIndexedItem) {
            batch += item
            if (batch.size == ENUMERATION_BATCH_SIZE) {
                emit(batch.toList())
                batch.clear()
            }
        }
        suspend fun enumerate(
            uri: android.net.Uri,
            projection: Array<String>,
            type: MediaType,
            volumeName: String,
        ) {
            val sort = if (type == MediaType.IMAGE) MediaStore.Images.Media.DATE_TAKEN else MediaStore.Video.Media.DATE_TAKEN
            val cursor = (if (rootSelection != null) {
                try {
                    context.contentResolver.query(uri, projection, rootSelection, rootSelectionArgs, "$sort DESC")
                } catch (e: RuntimeException) {
                    if (e is IllegalArgumentException || e is android.database.sqlite.SQLiteException) {
                        Log.w(TAG, "MediaStore 前缀过滤不受支持，回退全量查询: ${e.message}")
                        context.contentResolver.query(uri, projection, null, null, "$sort DESC")
                    } else {
                        throw e
                    }
                }
            } else {
                context.contentResolver.query(uri, projection, null, null, "$sort DESC")
            }) ?: error("MediaStore ${type.name} 查询返回空 Cursor")
            cursor.use {
                val dataCol = it.getColumnIndexSafe(MediaStore.MediaColumns.DATA)
                val nameCol = it.getColumnIndexSafe(MediaStore.MediaColumns.DISPLAY_NAME)
                val takenCol = it.getColumnIndexSafe(MediaStore.MediaColumns.DATE_TAKEN)
                val modifiedCol = it.getColumnIndexSafe(MediaStore.MediaColumns.DATE_MODIFIED)
                val sizeCol = it.getColumnIndexSafe(MediaStore.MediaColumns.SIZE)
                val mimeCol = it.getColumnIndexSafe(MediaStore.MediaColumns.MIME_TYPE)
                val widthCol = it.getColumnIndexSafe(MediaStore.MediaColumns.WIDTH)
                val heightCol = it.getColumnIndexSafe(MediaStore.MediaColumns.HEIGHT)
                val orientationCol = if (type == MediaType.IMAGE) it.getColumnIndexSafe(MediaStore.Images.Media.ORIENTATION) else -1
                val durationCol = if (type == MediaType.VIDEO) it.getColumnIndexSafe(MediaStore.Video.Media.DURATION) else -1
                val idCol = it.getColumnIndexSafe(MediaStore.MediaColumns._ID)
                while (it.moveToNext()) {
                    if (idCol < 0 || dataCol < 0) continue
                    val mediaStoreId = it.getLong(idCol)
                    val path = it.getString(dataCol) ?: continue
                    val file = File(path)
                    if (!mediaSource.isAllowedMediaFile(
                            file = file,
                            normalizedRoots = normalizedRoots,
                            allowNomedia = allowNomedia,
                            compiledIgnore = compiledIgnore,
                            directoryDecisionCache = directoryDecisionCache,
                        )
                    ) continue
                    if (!file.exists() || !file.isFile) continue
                    val canonicalPath = file.parentFile?.let { parent ->
                        val canonicalParent = canonicalParentCache.getOrPut(parent.path) {
                            runCatching { parent.canonicalPath }.getOrElse { parent.absolutePath }
                        }
                        File(canonicalParent, file.name).path
                    } ?: com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.canonicalizePath(path)
                    val rawDateTakenMs = if (takenCol >= 0 && !it.isNull(takenCol)) it.getLong(takenCol) else 0L
                    val capturedAtMs = if (rawDateTakenMs > 0L) rawDateTakenMs else 0L
                    val rawModifiedSec = if (modifiedCol >= 0 && !it.isNull(modifiedCol)) it.getLong(modifiedCol) else 0L
                    val modifiedAtMs = (if (rawModifiedSec > 0L) rawModifiedSec * 1_000L else file.lastModified()).coerceAtLeast(0L)
                    val rawSize = if (sizeCol >= 0 && !it.isNull(sizeCol)) it.getLong(sizeCol) else 0L
                    val fileSize = (if (rawSize > 0L) rawSize else file.length()).coerceAtLeast(0L)
                    add(
                        MediaStoreIndexedItem(
                            identity = MediaStoreIdentity(volumeName, type, mediaStoreId),
                            item = MediaItem(
                                id = java.util.UUID.nameUUIDFromBytes(canonicalPath.toByteArray()).toString(),
                                filePath = canonicalPath,
                                fileName = if (nameCol >= 0 && !it.isNull(nameCol)) it.getString(nameCol) ?: file.name else file.name,
                                type = type,
                                capturedAt = Instant.ofEpochMilli(capturedAtMs),
                                modifiedAt = Instant.ofEpochMilli(modifiedAtMs),
                                fileSize = fileSize,
                                mimeType = if (mimeCol >= 0 && !it.isNull(mimeCol)) it.getString(mimeCol) ?: "" else "",
                                width = if (widthCol >= 0 && !it.isNull(widthCol)) it.getInt(widthCol).coerceAtLeast(0) else 0,
                                height = if (heightCol >= 0 && !it.isNull(heightCol)) it.getInt(heightCol).coerceAtLeast(0) else 0,
                                durationMs = if (durationCol >= 0 && !it.isNull(durationCol)) it.getLong(durationCol).coerceAtLeast(0L) else 0L,
                                // MediaStore 经纬度列已弃用且在新系统中不可靠；后续 File/EXIF 扫描负责补齐位置。
                                latitude = null,
                                longitude = null,
                                orientation = if (orientationCol >= 0 && !it.isNull(orientationCol)) it.getInt(orientationCol) else 0,
                            ),
                        ),
                    )
                }
            }
        }
        val volumeName = MediaStore.Images.Media.EXTERNAL_CONTENT_URI.pathSegments.firstOrNull()
            ?: "external"
        enumerate(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imageProjection, MediaType.IMAGE, volumeName)
        enumerate(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, videoProjection, MediaType.VIDEO, volumeName)
        if (batch.isNotEmpty()) emit(batch.toList())
    }

    /** 计算持久化文件头指纹；协议由 [HeadFingerprint] 统一定义。 */
    fun computeFingerprintHead(filePath: String): String? {
        return try {
            val file = File(filePath)
            if (!file.exists() || !file.isFile) return null
            HeadFingerprint.compute(file)
        } catch (e: Exception) {
            Log.w(TAG, "计算头部哈希失败: $filePath", e)
            null
        }
    }

    /**
     * 判断文件内容是否确实发生变化。
     * 若 same modifiedAt 但 fingerprintHead 不同，或者 dbEntry 无 fingerprintHead，则视为变化。
     */
    /**
     * 将 MediaItem 转换为 MediaEntity（含新字段映射）。
     */
    /**
     * 将 MediaItem 转换为 MediaEntity（含 EXIF 字段映射）。
     */
    internal fun MediaItem.toEntity(runCache: ScanRunCache? = null): MediaEntity {
        val canonicalPath = com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.canonicalizePath(filePath)
        val capturedAtMs = capturedAt.toEpochMilli()
        val modifiedAtMs = modifiedAt.toEpochMilli().coerceAtLeast(0L)
        val indexedAtMs = System.currentTimeMillis()
        val fingerprint = runCache?.fingerprintHead(canonicalPath) ?: computeFingerprintHead(canonicalPath)

        return MediaEntity(
            filePath = canonicalPath,
            fileName = fileName,
            mediaType = type,
            capturedAtMs = capturedAtMs,
            modifiedAtMs = modifiedAtMs,
            indexedAtMs = indexedAtMs,
            parentPath = canonicalPath.substringBeforeLast('/', ""),
            fileSize = fileSize.coerceAtLeast(0L),
            isFavorite = isFavorite,
            isTrashed = isTrashed,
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
            fingerprintHead = fingerprint,
            perceptualHash = 0L,
            ocrText = null,
            qualityScore = 0f,
            deletedAtMs = if (isTrashed) modifiedAtMs else 0L,
            isCorrupted = isCorrupted,
            faceClusterId = null,
            mediaDomain = mediaDomain,
            aiLabels = aiLabels.takeIf { it.isNotEmpty() }?.joinToString(","),
            aigcPrompt = aigcPrompt,
            aigcModel = aigcModel,
        )
    }
}

/**
 * 增量扫描结果。
 */
private data class MediaStoreIndexedItem(
    val identity: MediaStoreIdentity,
    val item: MediaItem,
)

private data class BatchCommitCount(
    val inserted: Int,
    val updated: Int,
    val affectedDirectoryPaths: Set<String>,
)

data class ScanCommitResult(
    val scanId: String,
    val scanType: String,
    val startedAtMs: Long,
    val indexed: Int,
    val inserted: Int,
    val updated: Int,
    val deleted: Int,
    val enhancementOutboxCount: Int = 0,
    val affectedDirectoryPaths: Set<String> = emptySet(),
)

data class MediaChangeDiscoveryResult(
    val observed: Int,
    val journaled: Int,
) {
    val hasChanges: Boolean get() = journaled > 0
}

data class IncrementalResult(
    val inserted: Int,
    val updated: Int,
    val deleted: Int,
    val elapsedMs: Long,
    val affectedDirectoryPaths: Set<String> = emptySet(),
    val reconciliationRequired: Boolean = false,
)

private data class DeltaUpsert(
    val stableKey: String,
    val lookup: ResolvedMediaStoreItem,
    val entity: MediaEntity,
    val previous: MediaEntity?,
    val changed: Boolean,
    val pathChanged: Boolean,
    val tombstoneSourcePath: String? = null,
)

private data class DeltaBatchCommit(
    val inserted: Int,
    val updated: Int,
    val deleted: Int,
    val deletedStableKeys: List<String>,
    val affectedDirectoryPaths: Set<String>,
    val reconciliationRequired: Boolean,
) {
    val changedCount: Int get() = inserted + updated + deleted
}

private data class ChangeAcknowledgement(
    val leaseToken: String,
    val deletedStableKeys: List<String>,
)

private data class DeltaDrainResult(
    val result: ScanCommitResult,
    val acknowledgements: List<ChangeAcknowledgement>,
)
/** 按阶段重建页的展示项：阶段身份、用户向名称与当前模型版本。 */
data class StageRerunTarget(
    val stageId: String,
    val displayName: String,
    val modelVersion: Int,
)
