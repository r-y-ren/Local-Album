package com.renyxin.localalbum.core.pipeline.stages

import android.util.Log
import androidx.room.withTransaction
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.analysis.IncrementalFaceClusterAssigner
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.EnhancedProgressCallback
import com.renyxin.localalbum.core.pipeline.ParallelFileProcessor
import com.renyxin.localalbum.core.pipeline.StageResult
import com.renyxin.localalbum.core.pipeline.StageType
import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.FeatureStoreDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.entity.FaceEntity
import java.io.File

/**
 * 人脸检测与增量聚类阶段。
 *
 * 工作流：域过滤跳过非实拍图 → 分批检测人脸 + 提取嵌入 + 复用源图裁剪头像 →
 * 批内单事务原子替换（仅清理本批成功路径的旧记录 → 写入 `faces` → 增量归类 → 同步 FTS）。
 *
 * 当温控暂停（[com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException]）或任务取消发生时，
 * 已完成批次已落库生效，未处理批次的既有人脸与人物聚类保持原样不被清空。
 */
class FaceStage(
    private val faceProviderSupplier: () -> FaceProvider,
    private val mediaDao: MediaDao,
    private val faceDao: FaceDao,
    faceClusterDao: FaceClusterDao,
    @Suppress("UNUSED_PARAMETER")
    private val featureStoreDao: FeatureStoreDao? = null, // 保留构造兼容；已停止冗余双写
    private val database: com.renyxin.localalbum.data.db.AppDatabase? = null,
    private val faceThumbDir: File? = null,
) : AnalysisStage {

    constructor(
        faceProvider: FaceProvider,
        mediaDao: MediaDao,
        faceDao: FaceDao,
        faceClusterDao: FaceClusterDao,
        featureStoreDao: FeatureStoreDao? = null,
        database: com.renyxin.localalbum.data.db.AppDatabase? = null,
        faceThumbDir: File? = null,
    ) : this(
        faceProviderSupplier = { faceProvider },
        mediaDao = mediaDao,
        faceDao = faceDao,
        faceClusterDao = faceClusterDao,
        featureStoreDao = featureStoreDao,
        database = database,
        faceThumbDir = faceThumbDir,
    )

    override val stageId = "core:face"
    override val stageType = StageType.BUILTIN
    override val displayName = "人脸识别"
    // 依赖场景/域分类，以便在开启智能跳过开关时对插画/漫画/截图/文档/3D渲染/AIGC免做人脸推理。
    override val dependencies = listOf(AnalysisStage.STAGE_SCENE)
    override val fileConcurrency = 2
    override val reportsCommittedBatches: Boolean = true

    private val faceClusterDao = faceClusterDao
    private val faceClusterer = FaceClusterer()

    companion object {
        /** SQL IN 参数安全上限。 */
        private const val DATABASE_BATCH_SIZE = 500
        /** 分批检测与原子事务提交大小：限制温控暂停/取消时的在途范围并增量落库。 */
        internal const val FACE_WRITE_BATCH_SIZE = 24
        private const val FACE_AVATAR_SIZE = 192
        private const val FACE_AVATAR_PADDING = 0.35f
        private val SKIPPED_NON_PHOTO_DOMAINS = setOf("illustration", "comic", "document", "screenshot", "render3d")

        internal fun isManagedAvatarFile(thumbPath: String?, thumbDir: File?): Boolean {
            if (thumbPath.isNullOrBlank() || thumbDir == null) return false
            return runCatching {
                val base = thumbDir.canonicalFile.toPath()
                val target = File(thumbPath).canonicalFile.toPath()
                target.startsWith(base) && target != base
            }.getOrDefault(false)
        }
    }

    override suspend fun execute(
        filePaths: List<String>,
        progressCallback: suspend (Int, Int) -> Unit,
    ): StageResult {
        return executeEnhanced(filePaths) { processed, total, _, _ ->
            progressCallback(processed, total)
        }
    }

    override suspend fun executeEnhanced(
        filePaths: List<String>,
        enhancedCallback: EnhancedProgressCallback,
    ): StageResult = executeWithCommitTracking(filePaths, enhancedCallback)

    override suspend fun executeWithCommitTracking(
        filePaths: List<String>,
        enhancedCallback: EnhancedProgressCallback,
        onBatchCommitted: suspend (committedPaths: Collection<String>) -> Unit,
    ): StageResult {
        val faceProvider = faceProviderSupplier()
        val total = filePaths.size
        var faceCount = 0
        var clusterCount = 0
        var noiseCount = 0
        var failed = 0
        val failedPaths = linkedSetOf<String>()

        try {
            enhancedCallback(0, total, null, null)

            // 1. 先根据 mediaDomain 与 AIGC 元数据过滤非真人实拍图（插画/漫画/文档/截图/3D渲染/AIGC）；
            //    被跳过的照片绝不删除既有人脸记录与人物聚类 ID，避免已有命名人物与 FTS 命中被清空。
            val facePreferences = com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime.current
            val targetPaths = if (facePreferences.skipNonPhotoFaceDetection) {
                val domainByPath = LinkedHashMap<String, String?>(filePaths.size)
                val aigcPaths = HashSet<String>()
                filePaths.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                    (mediaDao.getFileDomainInfos(chunk) as List<MediaDao.FileDomainInfo>?).orEmpty().forEach { info ->
                        domainByPath[info.filePath] = info.mediaDomain
                    }
                    (mediaDao.getByFilePathsLight(chunk) as List<com.renyxin.localalbum.data.db.entity.MediaEntity>?).orEmpty().forEach { entity ->
                        if (domainByPath[entity.filePath] == null && entity.mediaDomain != null) {
                            domainByPath[entity.filePath] = entity.mediaDomain
                        }
                        if (!entity.aigcModel.isNullOrBlank() || !entity.aigcPrompt.isNullOrBlank()) {
                            aigcPaths.add(entity.filePath)
                        }
                    }
                }
                filePaths.filter { path ->
                    val domain = domainByPath[path]?.lowercase()
                    (domain == null || domain !in SKIPPED_NON_PHOTO_DOMAINS) && path !in aigcPaths
                }
            } else {
                filePaths
            }
            val targetPathSet = targetPaths.toHashSet()
            val skippedPaths = filePaths.filter { it !in targetPathSet }
            val skippedCount = skippedPaths.size
            if (skippedPaths.isNotEmpty()) {
                onBatchCommitted(skippedPaths)
            }
            if (targetPaths.isEmpty()) {
                enhancedCallback(total, total, null, null)
                return StageResult(
                    successCount = total,
                    failedCount = 0,
                    extra = mapOf(
                        "faceCount" to "0",
                        "clusterCount" to "0",
                        "noiseCount" to "0",
                        "skippedNonPhoto" to skippedCount.toString(),
                        "providerId" to faceProvider.providerId,
                    ),
                )
            }
            if (skippedCount > 0) {
                enhancedCallback(skippedCount, total, null, null)
            }

            // 2. 构造本轮增量人物归类器（每个窗口按最新用户严格度配置生效）。
            val grouping = facePreferences.faceGroupingStrictness
            val clusterAssigner = IncrementalFaceClusterAssigner(
                mediaDao = mediaDao,
                faceDao = faceDao,
                faceClusterDao = faceClusterDao,
                providerScope = faceProvider.providerId,
                modelScope = "dim:${faceProvider.embeddingDim}",
                faceClusterer = FaceClusterer(grouping.clusterEps, facePreferences.faceMinimumGroupSize),
                matchEps = grouping.matchEps,
                database = database,
            )

            // 3. 分小批并发检测并在批末同一事务中「删本批成功路径旧数据 → 写新人脸 → 增量归类 → 同步 FTS」：
            //    - 温控暂停或取消时，已完成批次保留结果，未处理批次既有人脸/聚类完好无损；
            //    - 单图检测失败时不误删该图原有数据；
            //    - 事务内校验 media_items 仍存活且未进回收站，防止孤儿人脸复活；
            //    - 事务提交后清理被替换的旧头像缓存文件。
            var completedBeforeBatch = 0
            for (pathsInBatch in targetPaths.chunked(FACE_WRITE_BATCH_SIZE)) {
                val batchOffset = completedBeforeBatch
                val results = ParallelFileProcessor.mapParallel(
                    pathsInBatch,
                    { done, _, path, status ->
                        enhancedCallback(skippedCount + batchOffset + done, total, path, status)
                    },
                    concurrency = com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
                        .effectiveStageConcurrency(stageId, fileConcurrency),
                ) { path ->
                    val file = File(path)
                    val detection = faceProvider.detectFacesWithSource(file)
                    val faces = detection.faces
                    val avatarPaths = if (faces.isNotEmpty() && faceThumbDir != null) {
                        cropFaceAvatars(file, faces, faceThumbDir, detection.sourceBitmap)
                    } else {
                        emptyList()
                    }
                    faces.mapIndexed { idx, face ->
                        FaceEntity(
                            filePath = path,
                            embedding = faceClusterer.serializeEmbedding(face.embedding),
                            boxLeft = face.box.left,
                            boxTop = face.box.top,
                            boxRight = face.box.right,
                            boxBottom = face.box.bottom,
                            detectedAtMs = System.currentTimeMillis(),
                            thumbnailPath = avatarPaths.getOrNull(idx) ?: path,
                        )
                    }
                }

                val succeededPaths = ArrayList<String>(pathsInBatch.size)
                val batchFaceEntities = mutableListOf<FaceEntity>()
                for (r in results) {
                    if (r.success) {
                        succeededPaths.add(r.path)
                        r.value?.let { batchFaceEntities.addAll(it) }
                    } else {
                        failed++
                        failedPaths.add(r.path)
                        Log.w("FaceStage", "人脸检测失败: ${r.path}", r.error)
                    }
                }

                if (succeededPaths.isNotEmpty()) {
                    val staleAvatarPaths = linkedSetOf<String>()
                    val keptAvatarPaths = linkedSetOf<String>()
                    val commitBatch: suspend () -> Triple<IncrementalFaceClusterAssigner.AssignmentResult, List<String>, Int> = {
                        if (faceThumbDir != null) {
                            succeededPaths.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                                (faceDao.getByFilePaths(chunk) as List<FaceEntity>?).orEmpty().forEach { oldFace ->
                                    val thumb = oldFace.thumbnailPath
                                    if (thumb != null && isManagedAvatarFile(thumb, faceThumbDir)) {
                                        staleAvatarPaths.add(thumb)
                                    }
                                }
                            }
                        }
                        val livePaths: Set<String>? = if (database != null) {
                            succeededPaths.chunked(DATABASE_BATCH_SIZE)
                                .flatMap { chunk -> mediaDao.getByFilePathsLight(chunk) }
                                .asSequence()
                                .filter { !it.isTrashed }
                                .map { it.filePath }
                                .toHashSet()
                        } else {
                            null
                        }
                        succeededPaths.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                            faceDao.deleteByFilePaths(chunk)
                            mediaDao.clearFaceClusterId(chunk)
                        }
                        val liveSucceededPaths = if (livePaths != null) {
                            succeededPaths.filter { it in livePaths }
                        } else {
                            succeededPaths
                        }
                        val liveFaceEntities = if (livePaths != null) {
                            batchFaceEntities.filter { it.filePath in livePaths }
                        } else {
                            batchFaceEntities
                        }
                        if (faceThumbDir != null) {
                            batchFaceEntities.forEach { newFace ->
                                val thumb = newFace.thumbnailPath
                                if (thumb != null && isManagedAvatarFile(thumb, faceThumbDir)) {
                                    if (livePaths == null || newFace.filePath in livePaths) {
                                        keptAvatarPaths.add(thumb)
                                    } else {
                                        staleAvatarPaths.add(thumb)
                                    }
                                }
                            }
                        }
                        if (liveFaceEntities.isNotEmpty()) {
                            faceDao.insertFaces(liveFaceEntities)
                        }
                        val assignment = if (liveFaceEntities.isNotEmpty() && liveSucceededPaths.isNotEmpty()) {
                            clusterAssigner.assign(liveSucceededPaths)
                        } else {
                            IncrementalFaceClusterAssigner.AssignmentResult(0, 0)
                        }
                        // 新归类人物或已清空旧人物的照片立即同步 FTS（OcrStage 默认跳过人像图）
                        liveSucceededPaths.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                            mediaDao.syncFtsRowsFromMainTable(chunk)
                        }
                        Triple(assignment, liveSucceededPaths, liveFaceEntities.size)
                    }
                    val (assignment, committedBatchPaths, insertedFaceCount) = if (database != null) {
                        database.withTransaction { commitBatch() }
                    } else {
                        commitBatch()
                    }
                    // 清理已替换或并发删除照片对应的旧头像文件，绝不误删新头像或原图
                    staleAvatarPaths
                        .filter { it !in keptAvatarPaths }
                        .forEach { oldPath -> runCatching { File(oldPath).delete() } }

                    if (committedBatchPaths.isNotEmpty()) {
                        onBatchCommitted(committedBatchPaths)
                    }
                    faceCount += insertedFaceCount
                    clusterCount += assignment.matchedClusterCount
                    noiseCount += assignment.pendingFaceCount
                }

                completedBeforeBatch += pathsInBatch.size
            }

            enhancedCallback(total, total, null, null)

            return StageResult(
                successCount = total - failed,
                failedCount = failed,
                extra = mapOf(
                    "faceCount" to faceCount.toString(),
                    "clusterCount" to clusterCount.toString(),
                    "noiseCount" to noiseCount.toString(),
                    "skippedNonPhoto" to skippedCount.toString(),
                    "providerId" to faceProvider.providerId,
                ),
                failedPaths = failedPaths,
            )
        } catch (pause: com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException) {
            throw pause
        } catch (preempted: com.renyxin.localalbum.core.concurrent.AutomaticWorkPreemptedException) {
            throw preempted
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("FaceStage", "人脸检测阶段失败", e)
            return StageResult(successCount = 0, failedCount = total, failedPaths = filePaths.toSet())
        }
    }

    /**
     * 为检测到的每张人脸裁剪 192×192 带 35% 留白的正方形头像并缓存到 [thumbDir]。
     * 优先直接复用 [predecodedSource]（与人脸检测同一帧，零二次解码且归一化坐标 100% 对齐）；
     * 未提供时再经 [com.renyxin.localalbum.core.image.AnalysisBitmapResolver] 按原图完整比例解码
     * （禁用居中裁剪的 `SIZE_GRID` 回退），并在结束后回收自行解码的临时位图。
     */
    private suspend fun cropFaceAvatars(
        file: File,
        faces: List<FaceProvider.DetectedFace>,
        thumbDir: File,
        predecodedSource: android.graphics.Bitmap? = null,
    ): List<String?> {
        if (faces.isEmpty()) return emptyList()
        val ownsSource = predecodedSource == null
        val source = predecodedSource ?: com.renyxin.localalbum.core.image.AnalysisBitmapResolver.decodeForAnalysis(
            originalFile = file,
            maxDim = 1024,
            minAcceptableCacheDim = 512,
            allowVideoPoster = true,
            allowCroppedGridFallback = false,
        ) ?: return List(faces.size) { null }
        return try {
            val w = source.width
            val h = source.height
            if (w <= 0 || h <= 0) return List(faces.size) { null }

            runCatching { thumbDir.mkdirs() }
            val pathHash = java.security.MessageDigest.getInstance("SHA-256")
                .digest("${file.absolutePath}|${file.lastModified()}".toByteArray())
                .take(8)
                .joinToString("") { "%02x".format(it) }

            faces.mapIndexed { idx, face ->
                runCatching {
                    val box = face.box
                    val isNormalized = maxOf(box.right, box.bottom) <= 1.5f
                    val left = if (isNormalized) box.left * w else box.left
                    val top = if (isNormalized) box.top * h else box.top
                    val right = if (isNormalized) box.right * w else box.right
                    val bottom = if (isNormalized) box.bottom * h else box.bottom
                    val bw = (right - left).coerceAtLeast(1f)
                    val bh = (bottom - top).coerceAtLeast(1f)
                    val side = maxOf(bw, bh) * (1f + 2f * FACE_AVATAR_PADDING)
                    val cx = (left + right) * 0.5f
                    val cy = (top + bottom) * 0.5f

                    val cropSide = side.toInt().coerceIn(16, minOf(w, h))
                    val x0 = (cx - cropSide * 0.5f).toInt().coerceIn(0, (w - cropSide).coerceAtLeast(0))
                    val y0 = (cy - cropSide * 0.5f).toInt().coerceIn(0, (h - cropSide).coerceAtLeast(0))
                    val cw = cropSide.coerceAtMost(w - x0)
                    val ch = cropSide.coerceAtMost(h - y0)
                    if (cw <= 0 || ch <= 0) return@runCatching null

                    val cropped = android.graphics.Bitmap.createBitmap(source, x0, y0, cw, ch)
                    val scaled = if (cw != FACE_AVATAR_SIZE || ch != FACE_AVATAR_SIZE) {
                        android.graphics.Bitmap.createScaledBitmap(cropped, FACE_AVATAR_SIZE, FACE_AVATAR_SIZE, true)
                            .also { if (cropped !== source) cropped.recycle() }
                    } else {
                        cropped
                    }
                    val outFile = File(thumbDir, "face_${pathHash}_$idx.jpg")
                    try {
                        outFile.outputStream().buffered().use { os ->
                            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, os)
                        }
                    } finally {
                        if (scaled !== source) scaled.recycle()
                    }
                    outFile.absolutePath.takeIf { outFile.isFile && outFile.length() > 0L }
                }.getOrNull()
            }
        } finally {
            if (ownsSource && !source.isRecycled) {
                source.recycle()
            }
        }
    }

}
