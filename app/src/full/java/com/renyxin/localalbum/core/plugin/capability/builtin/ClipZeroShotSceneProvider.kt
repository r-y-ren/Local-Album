package com.renyxin.localalbum.core.plugin.capability.builtin

import android.content.Context
import android.util.Log
import com.renyxin.localalbum.core.plugin.capability.AnchorCacheableSceneProvider
import com.renyxin.localalbum.core.plugin.capability.BatchSceneProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 基于 EVA02-CLIP 已有向量的零样本场景与媒体域分类器（Full-only）。
 *
 * 彻底复用意图：
 * - [com.renyxin.localalbum.core.pipeline.stages.SemanticStage] 已经为每张图片计算了高质量跨模态向量；
 * - 本 Provider 直接从 [EmbeddingDao] 读取该 BLOB 向量并与 46 个预计算锚点做余弦点积（< 0.1ms/张），
 *   **无需再次解码图片，也不需加载额外的 MobileNetV3 模型**；
 * - 锚点文本向量按 `spaceId` 持久化在 `filesDir/models/clip_anchors_*.bin`，仅首次计算一次；
 * - 若单图尚无语义向量（如单独手动触发场景阶段），自动透明回退到 [fallbackProvider]。
 */
class ClipZeroShotSceneProvider(
    private val context: Context,
    private val embeddingDao: EmbeddingDao,
    private val semanticProviderFactory: () -> SemanticEmbedProvider?,
    private val fallbackProvider: SceneProvider,
) : BatchSceneProvider, AnchorCacheableSceneProvider {

    companion object {
        private const val TAG = "ClipZeroShotScene"
        const val PROVIDER_ID = "builtin:clip_zero_shot"
        private const val CACHE_MAGIC = 0x434C414E // "CLAN"
    }

    override val providerId: String = PROVIDER_ID
    override val displayName: String = "EVA02-CLIP 零样本双域分类（照片/插画/文档）"
    override val labels: List<String> = ClipZeroShotTaxonomy.ALL_LABEL_IDS
    override val requiresSemanticEmbedding: Boolean = true

    private val anchorMutex = Mutex()
    @Volatile private var cachedSpaceId: String? = null
    @Volatile private var cachedAnchors: Map<String, FloatArray>? = null

    /**
     * 获取当前语义空间的预计算文本锚点（供零样本场景分类与语义主题命名共享）。
     */
    suspend fun getOrComputeAnchors(): Pair<SemanticVectorSpace, Map<String, FloatArray>>? =
        withContext(Dispatchers.IO) {
            val semantic = semanticProviderFactory() ?: return@withContext null
            val space = SemanticVectorSpace.from(semantic)
            val memAnchors = cachedAnchors
            if (cachedSpaceId == space.spaceId && !memAnchors.isNullOrEmpty()) {
                return@withContext space to memAnchors
            }
            anchorMutex.withLock {
                val again = cachedAnchors
                if (cachedSpaceId == space.spaceId && !again.isNullOrEmpty()) {
                    return@withLock space to again
                }
                val cacheFile = anchorCacheFile(space.spaceId)
                val loaded = readAnchorCache(cacheFile, expectedDim = space.dimension)
                if (loaded != null) {
                    cachedSpaceId = space.spaceId
                    cachedAnchors = loaded
                    Log.i(TAG, "已从本地缓存加载 ${loaded.size} 个 CLIP 零样本锚点 (${space.modelId})")
                    return@withLock space to loaded
                }

                // 仅使用文本编码器（Eva02ClipProvider 已拆分视觉/文本加载，不占视觉模型内存）
                val prompts = ClipZeroShotTaxonomy.orderedPrompts()
                val computed = LinkedHashMap<String, FloatArray>(prompts.size)
                for ((key, prompt) in prompts) {
                    val vec = semantic.embedText(prompt)
                    if (vec.size == space.dimension && vec.any { it != 0f }) {
                        computed[key] = vec
                    }
                }
                if (computed.size < ClipZeroShotTaxonomy.DOMAINS.size) {
                    Log.w(TAG, "CLIP 锚点编码不完整(${computed.size}/${prompts.size})，本次将回退备用分类器")
                    return@withLock null
                }
                writeAnchorCache(cacheFile, space.dimension, computed)
                cachedSpaceId = space.spaceId
                cachedAnchors = computed
                Log.i(TAG, "已生成并缓存 ${computed.size} 个 CLIP 零样本锚点 (${space.modelId})")
                space to computed
            }
        }

    private suspend fun getOrComputeAnchorsSafely(): Pair<SemanticVectorSpace, Map<String, FloatArray>>? =
        try {
            getOrComputeAnchors()
        } catch (e: Throwable) {
            if (
                e is kotlinx.coroutines.CancellationException ||
                e is com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException ||
                e is com.renyxin.localalbum.core.concurrent.AutomaticWorkPreemptedException
            ) {
                throw e
            }
            Log.w(TAG, "获取 CLIP 锚点失败，回退备用分类器: ${e.message}")
            null
        }

    override suspend fun classify(file: File): SceneProvider.SceneResult = withContext(Dispatchers.IO) {
        val anchorBundle = getOrComputeAnchorsSafely()
        if (anchorBundle != null) {
            val (space, anchors) = anchorBundle
            // 严格隔离向量空间：仅读取当前 CLIP spaceId 的向量；缺失时走下方 fallbackProvider，
            // 禁止跨空间回退到其他同维度模型（如 MobileCLIP / 旧版模型）导致域分类错乱。
            val row = embeddingDao.getByFilePathInSpace(file.absolutePath, space.spaceId)
            val blob = row?.embeddingBlob
            if (blob != null) {
                val imageVec = runCatching { EmbeddingCodec.decode(blob) }.getOrNull()
                if (imageVec != null && imageVec.size == space.dimension) {
                    val classified = ClipZeroShotTaxonomy.classifyEmbedding(imageVec, anchors)
                    if (classified != null) {
                        return@withContext SceneProvider.SceneResult(
                            topLabel = classified.topSceneLabel,
                            confidence = classified.topSceneConfidence,
                            allScores = classified.allScores,
                            mediaDomain = classified.mediaDomain,
                            aiLabels = classified.topTags,
                        )
                    }
                }
            }
        }
        // 缺少语义向量时平滑降级到 MobileNet / 启发式，保证手动单阶段重跑依然可用
        fallbackProvider.classify(file)
    }

    override suspend fun classifyBatch(files: List<File>): Map<String, Result<SceneProvider.SceneResult>> =
        withContext(Dispatchers.IO) {
            if (files.isEmpty()) return@withContext emptyMap()
            val results = LinkedHashMap<String, Result<SceneProvider.SceneResult>>(files.size)
            val fallbackFiles = ArrayList<File>()
            val anchorBundle = getOrComputeAnchorsSafely()
            if (anchorBundle != null) {
                val (space, anchors) = anchorBundle
                val paths = files.map { it.absolutePath }
                val rowsByPath = LinkedHashMap<String, com.renyxin.localalbum.data.db.entity.MediaEmbedding>(paths.size)
                paths.chunked(500).forEach { chunk ->
                    @Suppress("USELESS_CAST")
                    (embeddingDao.getByFilePathsInSpace(chunk, space.spaceId) as List<com.renyxin.localalbum.data.db.entity.MediaEmbedding>?)
                        .orEmpty()
                        .forEach { row ->
                            rowsByPath[row.filePath] = row
                        }
                }
                for (file in files) {
                    val blob = rowsByPath[file.absolutePath]?.embeddingBlob
                    val imageVec = blob?.let { runCatching { EmbeddingCodec.decode(it) }.getOrNull() }
                    val classified = if (imageVec != null && imageVec.size == space.dimension) {
                        ClipZeroShotTaxonomy.classifyEmbedding(imageVec, anchors)
                    } else {
                        null
                    }
                    if (classified != null) {
                        results[file.absolutePath] = Result.success(
                            SceneProvider.SceneResult(
                                topLabel = classified.topSceneLabel,
                                confidence = classified.topSceneConfidence,
                                allScores = classified.allScores,
                                mediaDomain = classified.mediaDomain,
                                aiLabels = classified.topTags,
                            ),
                        )
                    } else {
                        fallbackFiles += file
                    }
                }
            } else {
                fallbackFiles.addAll(files)
            }
            for (file in fallbackFiles) {
                com.renyxin.localalbum.core.concurrent.EnhancementResourceGate.checkAutomaticPreemption()
                results[file.absolutePath] = try {
                    Result.success(fallbackProvider.classify(file))
                } catch (e: Throwable) {
                    if (
                        e is kotlinx.coroutines.CancellationException ||
                        e is com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException ||
                        e is com.renyxin.localalbum.core.concurrent.AutomaticWorkPreemptedException
                    ) {
                        throw e
                    }
                    Result.failure(e)
                }
            }
            results
        }

    override suspend fun release() {
        fallbackProvider.release()
    }

    override suspend fun invalidateAnchors(spaceId: String?) {
        anchorMutex.withLock {
            if (spaceId == null) {
                cachedSpaceId = null
                cachedAnchors = null
                val dir = File(context.filesDir, "models")
                if (dir.isDirectory) {
                    dir.listFiles { file ->
                        file.isFile &&
                            file.name.startsWith("clip_anchors_v") &&
                            (file.name.endsWith(".bin") || file.name.endsWith(".bin.tmp"))
                    }?.forEach { runCatching { it.delete() } }
                }
            } else {
                if (cachedSpaceId == spaceId) {
                    cachedSpaceId = null
                    cachedAnchors = null
                }
                val file = anchorCacheFile(spaceId)
                runCatching { file.delete() }
                runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
            }
        }
    }

    private fun anchorCacheFile(spaceId: String): File {
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        val safeId = spaceId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(dir, "clip_anchors_v${ClipZeroShotTaxonomy.TAXONOMY_VERSION}_$safeId.bin")
    }

    private fun readAnchorCache(file: File, expectedDim: Int): Map<String, FloatArray>? {
        if (!file.isFile || file.length() <= 12L) return null
        return runCatching {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                val dim = input.readInt()
                val count = input.readInt()
                if (magic != CACHE_MAGIC || version != ClipZeroShotTaxonomy.TAXONOMY_VERSION || dim != expectedDim || count <= 0) {
                    return null
                }
                val result = LinkedHashMap<String, FloatArray>(count)
                repeat(count) {
                    val key = input.readUTF()
                    val vec = FloatArray(dim) { input.readFloat() }
                    result[key] = vec
                }
                result
            }
        }.onFailure {
            Log.w(TAG, "读取 CLIP 锚点缓存失败，将重建: ${it.message}")
            runCatching { file.delete() }
        }.getOrNull()
    }

    private fun writeAnchorCache(file: File, dim: Int, anchors: Map<String, FloatArray>) {
        runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeInt(CACHE_MAGIC)
                out.writeInt(ClipZeroShotTaxonomy.TAXONOMY_VERSION)
                out.writeInt(dim)
                out.writeInt(anchors.size)
                anchors.forEach { (key, vec) ->
                    out.writeUTF(key)
                    for (v in vec) out.writeFloat(v)
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "写入 CLIP 锚点缓存失败: ${it.message}")
        }
    }
}
