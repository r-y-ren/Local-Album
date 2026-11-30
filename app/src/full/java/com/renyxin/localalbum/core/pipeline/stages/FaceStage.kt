package com.renyxin.localalbum.core.pipeline.stages

import android.util.Log
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.analysis.IncrementalFaceClusterAssigner
import com.renyxin.localalbum.core.plugin.FeatureSchema
import com.renyxin.localalbum.core.plugin.PluginJsonCodec
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.EnhancedProgressCallback
import com.renyxin.localalbum.core.pipeline.FileProcessingStatus
import com.renyxin.localalbum.core.pipeline.ParallelFileProcessor
import com.renyxin.localalbum.core.pipeline.StageResult
import com.renyxin.localalbum.core.pipeline.StageType
import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.FeatureStoreDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import java.io.File

/**
 * 人脸检测与聚类阶段（Phase 2/5 重构）。
 *
 * 工作流：清除旧记录 → 逐图检测人脸 + 提取嵌入 → 双写 faces 表 + feature_store 表 → DBSCAN 聚类。
 *
 * Phase 5: 双写到 [FeatureStoreDao]（featureType="face"），
 * 为后续统一特征存储迁移做准备。
 */
class FaceStage(
    private val faceProvider: FaceProvider,
    private val mediaDao: MediaDao,
    private val faceDao: FaceDao,
    faceClusterDao: FaceClusterDao,
    private val featureStoreDao: FeatureStoreDao? = null, // Phase 5: 可选注入
    private val database: com.renyxin.localalbum.data.db.AppDatabase? = null,
    private val faceThumbDir: File? = null,
) : AnalysisStage {

    override val stageId = "core:face"
    override val stageType = StageType.BUILTIN
    override val displayName = "人脸识别"
    // 依赖场景/域分类，以便在开启智能跳过开关时对插画/漫画/截图/文档免做人脸推理。
    override val dependencies = listOf(AnalysisStage.STAGE_SCENE)
    override val fileConcurrency = 2

    private val faceClusterDao = faceClusterDao
    private val faceClusterer = FaceClusterer()

    companion object {
        /** SQL IN 参数安全上限。 */
        private const val DATABASE_BATCH_SIZE = 500
        private const val FACE_AVATAR_SIZE = 192
        private const val FACE_AVATAR_PADDING = 0.35f
        private val SKIPPED_NON_PHOTO_DOMAINS = setOf("illustration", "comic", "document", "screenshot")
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
    ): StageResult {
        val total = filePaths.size
        var faceCount = 0
        var processed = 0
        var failed = 0

        try {
            enhancedCallback(0, total, null, null)

            // 1. 先根据 mediaDomain 过滤非真人实拍图（插画/漫画/文档/截图）；
            //    被跳过的照片绝不删除既有人脸记录与人物聚类 ID，避免已有命名人物与 FTS 命中被清空。
            val facePreferences = com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime.current
            val targetPaths = if (facePreferences.skipNonPhotoFaceDetection) {
                val domainByPath = LinkedHashMap<String, String?>(filePaths.size)
                filePaths.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                    mediaDao.getFileDomainInfos(chunk).forEach { info ->
                        domainByPath[info.filePath] = info.mediaDomain
                    }
                }
                filePaths.filter { path ->
                    val domain = domainByPath[path]?.lowercase()
                    domain == null || domain !in SKIPPED_NON_PHOTO_DOMAINS
                }
            } else {
                filePaths
            }
            val skippedCount = (total - targetPaths.size).coerceAtLeast(0)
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

            // 1.5 仅清除即将重新检测的 targetPaths 的旧人脸记录与 faceClusterId，
            //     避免不再含人脸的照片残留旧聚类 ID，同时保留被跳过照片的已有数据。
            targetPaths.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                faceDao.deleteByFilePaths(chunk)
                mediaDao.clearFaceClusterId(chunk)
            }

            // 2. 并发检测人脸；并发上限与 ONNX session 池容量一致，避免提前解码后排队。
            val allFaceEntities = mutableListOf<FaceEntity>()
            val results = ParallelFileProcessor.mapParallel(
                targetPaths,
                { done, _, path, status ->
                    enhancedCallback(skippedCount + done, total, path, status)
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
            processed = skippedCount
            for (r in results) {
                if (r.success) {
                    processed++
                    r.value?.let { allFaceEntities.addAll(it) }
                } else {
                    failed++
                    processed++
                    Log.w("FaceStage", "人脸检测失败: ${r.path}", r.error)
                }
            }
            enhancedCallback(processed, total, null, null)

            // 3. 写入人脸记录
            if (allFaceEntities.isNotEmpty()) {
                faceDao.insertFaces(allFaceEntities)
                faceCount = allFaceEntities.size
            }

            // 4. 每个窗口按保存的用户偏好构造归类器，确保首次聚类与增量匹配成组变化。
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
            val assignment = if (allFaceEntities.isNotEmpty()) {
                val res = clusterAssigner.assign(targetPaths)
                // 新归类到已命名人物的照片立即同步 FTS（OcrStage 默认跳过人像图，必须在此处补齐同步）
                targetPaths.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                    mediaDao.syncFtsRowsFromMainTable(chunk)
                }
                res
            } else {
                IncrementalFaceClusterAssigner.AssignmentResult(0, 0)
            }
            val clusterCount = assignment.matchedClusterCount
            val noiseCount = assignment.pendingFaceCount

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
                failedPaths = results.filterNot { it.success }.mapTo(linkedSetOf()) { it.path },
            )
        } catch (pause: com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException) {
            throw pause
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
     * （禁用居中裁剪的 `SIZE_GRID` 回退）。
     */
    private suspend fun cropFaceAvatars(
        file: File,
        faces: List<FaceProvider.DetectedFace>,
        thumbDir: File,
        predecodedSource: android.graphics.Bitmap? = null,
    ): List<String?> {
        if (faces.isEmpty()) return emptyList()
        val source = predecodedSource ?: com.renyxin.localalbum.core.image.AnalysisBitmapResolver.decodeForAnalysis(
            originalFile = file,
            maxDim = 1024,
            minAcceptableCacheDim = 512,
            allowVideoPoster = true,
            allowCroppedGridFallback = false,
        ) ?: return List(faces.size) { null }
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0) return List(faces.size) { null }

        runCatching { thumbDir.mkdirs() }
        val pathHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest("${file.absolutePath}|${file.lastModified()}".toByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }

        return faces.mapIndexed { idx, face ->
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
    }

}
