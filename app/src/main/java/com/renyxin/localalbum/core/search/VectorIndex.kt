package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import kotlinx.coroutines.sync.withLock
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * 向量检索的稳定抽象。
 *
 * 当前默认实现保持精确 keyset 分页扫描，内存仅与单页及 Top-K 成正比；后续可在不修改
 * 搜索调用方的前提下接入 HNSW 等近似索引。索引实现必须自行保证增量写入与删除的可见性。
 */
interface VectorIndex {
    data class QueryResult(
        val filePath: String,
        val similarity: Float,
        val bestSegmentStartMs: Long? = null,
    )

    data class SearchResult(
        val results: List<QueryResult>,
        val scannedCount: Int,
        val spaceId: String,
    )

    data class MultiQueryGroup(
        val groupId: String,
        val queries: List<FloatArray>,
        val topK: Int,
        val minSimilarity: Float = 0.20f,
        val maxSimilarity: Float = 1.0f,
    )

    data class MultiQueryHit(
        val filePath: String,
        val maxSimilarity: Float,
        val bestQueryIndex: Int,
        val bestSegmentStartMs: Long? = null,
    )

    data class MultiQueryResult(
        val hitsByGroup: Map<String, List<MultiQueryHit>>,
        val negativeMaxSimByPath: Map<String, Float>,
        val scannedCount: Int,
        val spaceId: String,
    )

    /** 所有查询必须显式携带向量空间，禁止无 scope 的精确或 ANN 查询。 */
    suspend fun search(
        spaceId: String,
        queryVector: FloatArray,
        topK: Int,
        minSimilarity: Float,
        excludedPath: String? = null,
    ): SearchResult
}

internal suspend fun searchVideoSegmentMaxPooling(
    videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao?,
    spaceId: String,
    queryVector: FloatArray,
    topK: Int,
    minSimilarity: Float,
    excludedPath: String?,
    pageSize: Int,
    cosineSimilarity: (FloatArray, FloatArray) -> Float,
    onInvalidEmbedding: (String, Throwable?) -> Unit,
): Pair<List<VectorIndex.QueryResult>, Int> {
    if (videoSegmentEmbeddingDao == null) return emptyList<VectorIndex.QueryResult>() to 0
    val safeTopK = topK.coerceAtLeast(1)
    val heap = PriorityQueue<VectorIndex.QueryResult>(compareBy { it.similarity })
    var afterPath: String? = null
    var afterSegment = -1
    var scannedSegments = 0

    var currentPath: String? = null
    var currentMaxSim = Float.NEGATIVE_INFINITY
    var currentBestStartMs: Long? = null

    fun flushCurrentVideo() {
        val path = currentPath ?: return
        if (path != excludedPath && currentMaxSim.isFinite() && currentMaxSim >= minSimilarity) {
            val candidate = VectorIndex.QueryResult(
                filePath = path,
                similarity = currentMaxSim,
                bestSegmentStartMs = currentBestStartMs,
            )
            if (heap.size < safeTopK) {
                heap += candidate
            } else {
                val lowest = heap.peek()
                if (lowest != null && candidate.similarity > lowest.similarity) {
                    heap.poll()
                    heap += candidate
                }
            }
        }
        currentPath = null
        currentMaxSim = Float.NEGATIVE_INFINITY
        currentBestStartMs = null
    }

    while (true) {
        val page = videoSegmentEmbeddingDao.getPagedAfterInSpace(
            spaceId = spaceId,
            afterPath = afterPath,
            afterSegment = afterSegment,
            limit = pageSize,
        )
        if (page.isEmpty()) break
        scannedSegments += page.size
        for (seg in page) {
            if (seg.filePath != currentPath) {
                flushCurrentVideo()
                currentPath = seg.filePath
            }
            if (seg.filePath == excludedPath) continue
            val vec = try {
                EmbeddingCodec.decode(seg.embeddingBlob)
            } catch (error: Throwable) {
                onInvalidEmbedding(seg.filePath, error)
                continue
            }
            if (vec.size != queryVector.size) {
                onInvalidEmbedding(seg.filePath, null)
                continue
            }
            val sim = cosineSimilarity(queryVector, vec)
            if (sim.isFinite() && sim > currentMaxSim) {
                currentMaxSim = sim
                currentBestStartMs = seg.startMs
            }
        }
        if (page.size < pageSize) break
        val last = page.last()
        afterPath = last.filePath
        afterSegment = last.segmentIndex
    }
    flushCurrentVideo()

    return heap.toList().sortedByDescending { it.similarity } to scannedSegments
}

internal fun mergeImageAndVideoResults(
    imageResults: List<VectorIndex.QueryResult>,
    videoResults: List<VectorIndex.QueryResult>,
    safeTopK: Int,
): List<VectorIndex.QueryResult> {
    if (videoResults.isEmpty()) return imageResults.sortedByDescending { it.similarity }.take(safeTopK)
    if (imageResults.isEmpty()) return videoResults.sortedByDescending { it.similarity }.take(safeTopK)
    val merged = LinkedHashMap<String, VectorIndex.QueryResult>(imageResults.size + videoResults.size)
    for (img in imageResults) {
        val prev = merged[img.filePath]
        if (prev == null || img.similarity > prev.similarity) {
            merged[img.filePath] = img
        }
    }
    for (vid in videoResults) {
        val prev = merged[vid.filePath]
        if (prev == null || vid.similarity >= prev.similarity) {
            merged[vid.filePath] = vid
        }
    }
    return merged.values
        .sortedWith(compareByDescending<VectorIndex.QueryResult> { it.similarity }.thenBy { it.filePath })
        .take(safeTopK)
}

internal fun cosineSimilarityUnitSafe(a: FloatArray, b: FloatArray): Float {
    if (a.size != b.size) return 0f
    var dot = 0.0
    var normA = 0.0
    var normB = 0.0
    for (i in a.indices) {
        dot += (a[i] * b[i]).toDouble()
        normA += (a[i] * a[i]).toDouble()
        normB += (b[i] * b[i]).toDouble()
    }
    val denom = kotlin.math.sqrt(normA) * kotlin.math.sqrt(normB)
    return if (denom > 0.0) (dot / denom).toFloat() else 0f
}

/**
 * Room 之上的精确分页向量索引基线。
 *
 * 与 ANN 实现不同，它不维护额外文件，也不会出现索引与数据库提交不同步的问题；代价是查询
 * 时间随嵌入数线性增长。损坏向量或维度不匹配的记录被隔离跳过，不中断整次搜索。
 */
class ExactPagedVectorIndex(
    private val embeddingDao: EmbeddingDao,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val decode: (MediaEmbedding) -> FloatArray,
    private val cosineSimilarity: (FloatArray, FloatArray) -> Float,
    private val onInvalidEmbedding: (String, Throwable?) -> Unit = { _, _ -> },
    private val videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao? = null,
) : VectorIndex {
    companion object {
        const val DEFAULT_PAGE_SIZE = 500
    }

    override suspend fun search(
        spaceId: String,
        queryVector: FloatArray,
        topK: Int,
        minSimilarity: Float,
        excludedPath: String?,
    ): VectorIndex.SearchResult {
        require(spaceId.isNotBlank()) { "向量查询必须指定 spaceId" }
        val heap = PriorityQueue<VectorIndex.QueryResult>(compareBy { it.similarity })
        val safeTopK = topK.coerceAtLeast(1)
        var afterPath: String? = null
        var scannedCount = 0

        while (true) {
            val page = embeddingDao.getPagedAfterInSpace(spaceId, afterPath, pageSize)
            if (page.isEmpty()) break
            scannedCount += page.size
            for (embedding in page) {
                if (embedding.filePath == excludedPath) continue
                val vector = try {
                    decode(embedding)
                } catch (error: Throwable) {
                    onInvalidEmbedding(embedding.filePath, error)
                    continue
                }
                if (vector.size != queryVector.size) {
                    onInvalidEmbedding(embedding.filePath, null)
                    continue
                }
                val candidate = VectorIndex.QueryResult(
                    embedding.filePath,
                    cosineSimilarity(queryVector, vector),
                )
                if (candidate.similarity < minSimilarity) continue
                if (heap.size < safeTopK) {
                    heap += candidate
                } else {
                    val lowest = heap.peek()
                    if (lowest != null && candidate.similarity > lowest.similarity) {
                        heap.poll()
                        heap += candidate
                    }
                }
            }
            if (page.size < pageSize) break
            afterPath = page.last().filePath
        }

        val (videoResults, videoScanned) = searchVideoSegmentMaxPooling(
            videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
            spaceId = spaceId,
            queryVector = queryVector,
            topK = safeTopK,
            minSimilarity = minSimilarity,
            excludedPath = excludedPath,
            pageSize = pageSize,
            cosineSimilarity = cosineSimilarity,
            onInvalidEmbedding = onInvalidEmbedding,
        )
        val merged = mergeImageAndVideoResults(heap.toList(), videoResults, safeTopK)
        return VectorIndex.SearchResult(merged, scannedCount + videoScanned, spaceId)
    }
}

/**
 * 有界内存 Int8 紧凑量化向量索引（图像与视频分段双轨 Tier-1 内存矩阵 + Tier-2 零分配 SQ8 流式精确扫描）。
 *
 * - 图像与视频分段均在预算内构建连续 `ByteArray(N * dim)` 紧凑矩阵，
 *   每个 DAO 最多 LRU 缓存 3 个空间（[DEFAULT_MAX_CACHED_SPACES_PER_DAO]），避免多空间 RRF 颠簸；
 * - 超过向量数/内存预算或发生 OOM 时自动平滑切到零分配 SQ8 分页流式扫描，同时保留 [fallback] 兼容性；
 * - 每次搜索校验 `(spaceId, dbRowCount, invalidationVersion)`，在语义写入/删除/离线切换时即时失效。
 */
class CompactQuantizedVectorIndex(
    private val embeddingDao: EmbeddingDao,
    private val fallback: VectorIndex,
    private val pageSize: Int = ExactPagedVectorIndex.DEFAULT_PAGE_SIZE,
    private val maxCachedVectors: Int = DEFAULT_MAX_CACHED_VECTORS,
    private val onInvalidEmbedding: (String, Throwable?) -> Unit = { _, _ -> },
    private val videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao? = null,
    private val maxCachedVideoSegments: Int = DEFAULT_MAX_CACHED_VIDEO_SEGMENTS,
    private val maxImageMatrixBytes: Long = DEFAULT_MAX_IMAGE_MATRIX_BYTES,
    private val maxVideoMatrixBytes: Long = DEFAULT_MAX_VIDEO_MATRIX_BYTES,
) : VectorIndex {

    companion object {
        const val DEFAULT_MAX_CACHED_VECTORS = 120_000
        const val DEFAULT_MAX_CACHED_VIDEO_SEGMENTS = 120_000
        const val DEFAULT_MAX_CACHED_SPACES_PER_DAO = 3
        const val DEFAULT_MAX_IMAGE_MATRIX_BYTES = 96L * 1024L * 1024L
        const val DEFAULT_MAX_VIDEO_MATRIX_BYTES = 64L * 1024L * 1024L

        private val globalVersion = AtomicLong(0L)
        private val globalResetVersion = AtomicLong(0L)
        private val spaceVersions = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private val cacheByDao = java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<EmbeddingDao, SpaceMatrixLruCache>(),
        )
        private val videoCacheByDao = java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<VideoSegmentEmbeddingDao, VideoMatrixLruCache>(),
        )

        private fun expectedVersionFor(spaceId: String): Long =
            maxOf(globalResetVersion.get(), spaceVersions[spaceId] ?: 0L)

        /** 语义向量发生写入、删除或回填后调用，确保下一次查询立即重建紧凑矩阵。 */
        fun invalidate(spaceId: String? = null) {
            val next = globalVersion.incrementAndGet()
            if (spaceId != null) {
                spaceVersions[spaceId] = next
                synchronized(cacheByDao) {
                    cacheByDao.values.forEach { it.remove(spaceId) }
                }
                synchronized(videoCacheByDao) {
                    videoCacheByDao.values.forEach { it.remove(spaceId) }
                }
            } else {
                globalResetVersion.set(next)
                spaceVersions.clear()
                synchronized(cacheByDao) { cacheByDao.clear() }
                synchronized(videoCacheByDao) { videoCacheByDao.clear() }
            }
        }
    }

    private class SpaceMatrixLruCache(
        private val maxSpaces: Int,
        private val maxTotalVectors: Int,
        private val maxTotalBytes: Long,
    ) {
        private val entries = LinkedHashMap<String, CachedSpaceMatrix>(maxSpaces + 1, 0.75f, true)
        private var totalVectors = 0
        private var totalBytes = 0L

        fun get(spaceId: String): CachedSpaceMatrix? = entries[spaceId]

        fun put(spaceId: String, matrix: CachedSpaceMatrix) {
            entries.remove(spaceId)?.let { old ->
                totalVectors = (totalVectors - old.count).coerceAtLeast(0)
                totalBytes = (totalBytes - old.matrix.size.toLong()).coerceAtLeast(0L)
            }
            val incomingBytes = matrix.matrix.size.toLong()
            while (
                entries.size >= maxSpaces ||
                (entries.isNotEmpty() && (totalVectors + matrix.count > maxTotalVectors || totalBytes + incomingBytes > maxTotalBytes))
            ) {
                val eldest = entries.entries.iterator().next()
                totalVectors = (totalVectors - eldest.value.count).coerceAtLeast(0)
                totalBytes = (totalBytes - eldest.value.matrix.size.toLong()).coerceAtLeast(0L)
                entries.remove(eldest.key)
            }
            entries[spaceId] = matrix
            totalVectors += matrix.count
            totalBytes += incomingBytes
        }

        fun remove(spaceId: String) {
            entries.remove(spaceId)?.let { old ->
                totalVectors = (totalVectors - old.count).coerceAtLeast(0)
                totalBytes = (totalBytes - old.matrix.size.toLong()).coerceAtLeast(0L)
            }
        }
    }

    private class VideoMatrixLruCache(
        private val maxSpaces: Int,
        private val maxTotalBytes: Long,
    ) {
        private val entries = LinkedHashMap<String, CachedVideoSegmentMatrix>(maxSpaces + 1, 0.75f, true)
        private var totalBytes = 0L

        fun get(spaceId: String): CachedVideoSegmentMatrix? = entries[spaceId]

        fun put(spaceId: String, matrix: CachedVideoSegmentMatrix) {
            entries.remove(spaceId)?.let { old ->
                totalBytes = (totalBytes - old.matrix.size.toLong()).coerceAtLeast(0L)
            }
            val incomingBytes = matrix.matrix.size.toLong()
            while (entries.size >= maxSpaces || (entries.isNotEmpty() && totalBytes + incomingBytes > maxTotalBytes)) {
                val eldest = entries.entries.iterator().next()
                totalBytes = (totalBytes - eldest.value.matrix.size.toLong()).coerceAtLeast(0L)
                entries.remove(eldest.key)
            }
            entries[spaceId] = matrix
            totalBytes += incomingBytes
        }

        fun remove(spaceId: String) {
            entries.remove(spaceId)?.let { old ->
                totalBytes = (totalBytes - old.matrix.size.toLong()).coerceAtLeast(0L)
            }
        }
    }

    private class CachedSpaceMatrix(
        val spaceId: String,
        val dbRowCount: Int,
        val version: Long,
        val dimension: Int,
        val count: Int,
        val paths: Array<String>,
        val scales: FloatArray,
        val matrix: ByteArray,
    )

    private class CachedVideoSegmentMatrix(
        val spaceId: String,
        val dbRowCount: Int,
        val version: Long,
        val dimension: Int,
        val segmentCount: Int,
        val videoPaths: Array<String>,
        val videoIndices: IntArray,
        val startMs: LongArray,
        val scales: FloatArray,
        val matrix: ByteArray,
    )

    private val loadMutex = kotlinx.coroutines.sync.Mutex()
    private val videoLoadMutex = kotlinx.coroutines.sync.Mutex()

    private fun effectiveImageBudgetBytes(): Long {
        val heapCap = Runtime.getRuntime().maxMemory().coerceAtLeast(64L * 1024L * 1024L)
        return minOf(maxImageMatrixBytes, heapCap / 4L).coerceAtLeast(0L)
    }

    private fun effectiveVideoBudgetBytes(): Long {
        val heapCap = Runtime.getRuntime().maxMemory().coerceAtLeast(64L * 1024L * 1024L)
        return minOf(maxVideoMatrixBytes, heapCap / 5L).coerceAtLeast(0L)
    }

    private fun normalizeUnitOrNull(vec: FloatArray): FloatArray? {
        if (vec.isEmpty()) return null
        var normSq = 0.0
        for (v in vec) {
            if (!v.isFinite()) return null
            normSq += (v * v).toDouble()
        }
        val norm = sqrt(normSq)
        if (!norm.isFinite() || norm <= 1e-12) return null
        val inv = (1.0 / norm).toFloat()
        return FloatArray(vec.size) { vec[it] * inv }
    }

    /**
     * 按路径有界读取当前空间的向量（供 MMR 语义去重使用），仅解码 [paths] 命中的条目。
     */
    suspend fun getCandidateVectors(
        spaceId: String,
        paths: Collection<String>,
    ): Map<String, FloatArray> {
        if (spaceId.isBlank() || paths.isEmpty()) return emptyMap()
        val unique = paths.distinct()
        val out = LinkedHashMap<String, FloatArray>(unique.size)
        unique.chunked(500).forEach { chunk ->
            val rows = embeddingDao.getByFilePathsInSpace(chunk, spaceId)
            for (row in rows) {
                val blob = row.embeddingBlob ?: continue
                runCatching { EmbeddingCodec.decode(blob) }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() && it.all(Float::isFinite) }
                    ?.let { out[row.filePath] = it }
            }
        }
        val videoDao = videoSegmentEmbeddingDao
        if (videoDao != null) {
            val missing = unique.filterNot { it in out }
            for (path in missing) {
                val segs = videoDao.getByFilePathInSpace(path, spaceId)
                if (segs.isEmpty()) continue
                var sum: FloatArray? = null
                var count = 0
                for (seg in segs) {
                    val vec = runCatching { EmbeddingCodec.decode(seg.embeddingBlob) }.getOrNull() ?: continue
                    if (vec.isEmpty() || !vec.all(Float::isFinite)) continue
                    val acc = sum
                    if (acc == null) {
                        sum = vec.copyOf()
                        count = 1
                    } else if (acc.size == vec.size) {
                        for (i in acc.indices) acc[i] += vec[i]
                        count++
                    }
                }
                val finalVec = sum?.let { normalizeUnitOrNull(it) }
                if (finalVec != null && count > 0) {
                    out[path] = finalVec
                }
            }
        }
        return out
    }

    /**
     * 单遍多查询 SQ8 紧凑矩阵扫描（含超预算流式回退与视频分段 max-pooling）。
     * 一次遍历同时计算所有正向查询组与负向排斥原型相似度，严禁跨 `spaceId` 混算。
     */
    suspend fun searchMultiQuery(
        spaceId: String,
        groups: List<VectorIndex.MultiQueryGroup>,
        negativeQueries: List<FloatArray> = emptyList(),
        negativeThreshold: Float = 0.65f,
        excludedPaths: Set<String> = emptySet(),
    ): VectorIndex.MultiQueryResult {
        require(spaceId.isNotBlank()) { "向量查询必须指定 spaceId" }

        data class PreparedGroup(
            val groupId: String,
            val unitQueries: List<FloatArray>,
            val topK: Int,
            val minSim: Float,
            val maxSim: Float,
            val heap: PriorityQueue<VectorIndex.MultiQueryHit>,
        )

        val preparedGroups = groups.mapNotNull { g ->
            val safeTopK = g.topK.coerceAtLeast(0)
            if (safeTopK <= 0) return@mapNotNull null
            val unit = g.queries.mapNotNull(::normalizeUnitOrNull)
            if (unit.isEmpty()) return@mapNotNull null
            PreparedGroup(
                groupId = g.groupId,
                unitQueries = unit,
                topK = safeTopK,
                minSim = g.minSimilarity,
                maxSim = g.maxSimilarity,
                heap = PriorityQueue(compareBy { it.maxSimilarity }),
            )
        }
        val expectedDim = preparedGroups.firstOrNull()?.unitQueries?.firstOrNull()?.size
            ?: negativeQueries.firstNotNullOfOrNull(::normalizeUnitOrNull)?.size
            ?: return VectorIndex.MultiQueryResult(emptyMap(), emptyMap(), 0, spaceId)

        val validGroups = preparedGroups.mapNotNull { pg ->
            val filtered = pg.unitQueries.filter { it.size == expectedDim }
            if (filtered.isEmpty()) null else pg.copy(unitQueries = filtered)
        }
        val validNeg = negativeQueries.mapNotNull(::normalizeUnitOrNull).filter { it.size == expectedDim }
        if (validGroups.isEmpty()) {
            return VectorIndex.MultiQueryResult(emptyMap(), emptyMap(), 0, spaceId)
        }

        val negativeMaxSimByPath = HashMap<String, Float>()
        val expectedVersion = expectedVersionFor(spaceId)

        fun pushHit(pg: PreparedGroup, path: String, sim: Float, bestIdx: Int, startMs: Long?) {
            if (!sim.isFinite() || sim < pg.minSim || sim > pg.maxSim) return
            val cand = VectorIndex.MultiQueryHit(path, sim, bestIdx, startMs)
            if (pg.heap.size < pg.topK) {
                pg.heap += cand
            } else {
                val lowest = pg.heap.peek()
                if (lowest != null && cand.maxSimilarity > lowest.maxSimilarity) {
                    pg.heap.poll()
                    pg.heap += cand
                }
            }
        }

        // ---- 图像矩阵单遍扫描（Tier-1 缓存 / Tier-2 零分配 SQ8 流式回退） ----
        val dbCount = embeddingDao.getCountInSpace(spaceId)
        val imageScanned = if (dbCount <= 0) {
            0
        } else {
            val imgBudget = effectiveImageBudgetBytes()
            val canCacheImages = dbCount <= maxCachedVectors && dbCount.toLong() * expectedDim.toLong() <= imgBudget
            val cached = if (canCacheImages) {
                getOrBuildMatrix(spaceId, dbCount, expectedVersion, expectedDim, imgBudget)
            } else {
                null
            }
            if (cached != null && cached.dimension == expectedDim) {
                val matrix = cached.matrix
                val scales = cached.scales
                val paths = cached.paths
                for (idx in 0 until cached.count) {
                    val path = paths[idx]
                    if (path in excludedPaths) continue
                    val scale = scales[idx]
                    if (scale == 0f || !scale.isFinite()) continue
                    val base = idx * expectedDim
                    var anyHit = false
                    for (pg in validGroups) {
                        var bestSim = Float.NEGATIVE_INFINITY
                        var bestQIdx = -1
                        for (qIdx in pg.unitQueries.indices) {
                            val q = pg.unitQueries[qIdx]
                            var dot = 0f
                            for (d in 0 until expectedDim) dot += q[d] * matrix[base + d].toInt()
                            val sim = dot * scale
                            if (sim.isFinite() && sim > bestSim) {
                                bestSim = sim
                                bestQIdx = qIdx
                            }
                        }
                        if (bestQIdx >= 0 && bestSim >= pg.minSim && bestSim <= pg.maxSim) {
                            pushHit(pg, path, bestSim, bestQIdx, null)
                            anyHit = true
                        }
                    }
                    if (anyHit && validNeg.isNotEmpty()) {
                        var maxNeg = Float.NEGATIVE_INFINITY
                        for (nq in validNeg) {
                            var dot = 0f
                            for (d in 0 until expectedDim) dot += nq[d] * matrix[base + d].toInt()
                            val sim = dot * scale
                            if (sim.isFinite() && sim > maxNeg) maxNeg = sim
                        }
                        if (maxNeg.isFinite() && maxNeg > negativeThreshold) {
                            negativeMaxSimByPath[path] = maxNeg
                        }
                    }
                }
                cached.dbRowCount
            } else {
                var afterPath: String? = null
                var scanned = 0
                while (true) {
                    val page = embeddingDao.getPagedAfterInSpace(spaceId, afterPath, pageSize)
                    if (page.isEmpty()) break
                    scanned += page.size
                    for (row in page) {
                        val path = row.filePath
                        if (path in excludedPaths) continue
                        val blob = row.embeddingBlob
                        if (blob == null) {
                            onInvalidEmbedding(path, null)
                            continue
                        }
                        val rowDim = EmbeddingCodec.dimensionOf(blob)
                        if (rowDim == null || rowDim != expectedDim) {
                            onInvalidEmbedding(path, null)
                            continue
                        }
                        val quantized = try {
                            EmbeddingCodec.decodeUnitQuantized(blob)
                        } catch (err: Throwable) {
                            onInvalidEmbedding(path, err)
                            continue
                        }
                        if (quantized.data.size != expectedDim || quantized.scale == 0f || !quantized.scale.isFinite()) {
                            continue
                        }
                        val data = quantized.data
                        val scale = quantized.scale
                        var anyHit = false
                        for (pg in validGroups) {
                            var bestSim = Float.NEGATIVE_INFINITY
                            var bestQIdx = -1
                            for (qIdx in pg.unitQueries.indices) {
                                val q = pg.unitQueries[qIdx]
                                var dot = 0f
                                for (d in 0 until expectedDim) dot += q[d] * data[d].toInt()
                                val sim = dot * scale
                                if (sim.isFinite() && sim > bestSim) {
                                    bestSim = sim
                                    bestQIdx = qIdx
                                }
                            }
                            if (bestQIdx >= 0 && bestSim >= pg.minSim && bestSim <= pg.maxSim) {
                                pushHit(pg, path, bestSim, bestQIdx, null)
                                anyHit = true
                            }
                        }
                        if (anyHit && validNeg.isNotEmpty()) {
                            var maxNeg = Float.NEGATIVE_INFINITY
                            for (nq in validNeg) {
                                var dot = 0f
                                for (d in 0 until expectedDim) dot += nq[d] * data[d].toInt()
                                val sim = dot * scale
                                if (sim.isFinite() && sim > maxNeg) maxNeg = sim
                            }
                            if (maxNeg.isFinite() && maxNeg > negativeThreshold) {
                                negativeMaxSimByPath[path] = maxNeg
                            }
                        }
                    }
                    if (page.size < pageSize) break
                    afterPath = page.last().filePath
                }
                scanned
            }
        }

        // ---- 视频分段矩阵单遍 max-pooling 扫描 ----
        val videoDao = videoSegmentEmbeddingDao
        val videoScanned = if (videoDao == null) {
            0
        } else {
            val videoDbCount = videoDao.getCountInSpace(spaceId)
            if (videoDbCount <= 0) {
                0
            } else {
                val vidBudget = effectiveVideoBudgetBytes()
                val canCacheVideos = videoDbCount <= maxCachedVideoSegments &&
                    videoDbCount.toLong() * expectedDim.toLong() <= vidBudget
                val cachedVid = if (canCacheVideos) {
                    getOrBuildVideoMatrix(videoDao, spaceId, videoDbCount, expectedVersion, expectedDim, vidBudget)
                } else {
                    null
                }

                val groupMaxSim = FloatArray(validGroups.size) { Float.NEGATIVE_INFINITY }
                val groupBestQ = IntArray(validGroups.size) { -1 }
                val groupBestStartMs = LongArray(validGroups.size)
                var currentNegMax = Float.NEGATIVE_INFINITY
                var currentPath: String? = null

                fun flushVideo() {
                    val path = currentPath ?: return
                    if (path !in excludedPaths) {
                        var anyHit = false
                        for (gi in validGroups.indices) {
                            val sim = groupMaxSim[gi]
                            val qIdx = groupBestQ[gi]
                            if (qIdx >= 0 && sim.isFinite() && sim >= validGroups[gi].minSim && sim <= validGroups[gi].maxSim) {
                                pushHit(validGroups[gi], path, sim, qIdx, groupBestStartMs[gi])
                                anyHit = true
                            }
                            groupMaxSim[gi] = Float.NEGATIVE_INFINITY
                            groupBestQ[gi] = -1
                            groupBestStartMs[gi] = 0L
                        }
                        if (anyHit && currentNegMax.isFinite() && currentNegMax > negativeThreshold) {
                            val prev = negativeMaxSimByPath[path]
                            if (prev == null || currentNegMax > prev) {
                                negativeMaxSimByPath[path] = currentNegMax
                            }
                        }
                    } else {
                        for (gi in validGroups.indices) {
                            groupMaxSim[gi] = Float.NEGATIVE_INFINITY
                            groupBestQ[gi] = -1
                            groupBestStartMs[gi] = 0L
                        }
                    }
                    currentNegMax = Float.NEGATIVE_INFINITY
                    currentPath = null
                }

                if (cachedVid != null && cachedVid.dimension == expectedDim) {
                    val vPaths = cachedVid.videoPaths
                    val vIndices = cachedVid.videoIndices
                    val startMs = cachedVid.startMs
                    val scales = cachedVid.scales
                    val matrix = cachedVid.matrix
                    for (segIdx in 0 until cachedVid.segmentCount) {
                        val path = vPaths[vIndices[segIdx]]
                        if (path != currentPath) {
                            flushVideo()
                            currentPath = path
                        }
                        if (path in excludedPaths) continue
                        val scale = scales[segIdx]
                        if (scale == 0f || !scale.isFinite()) continue
                        val base = segIdx * expectedDim
                        for (gi in validGroups.indices) {
                            val pg = validGroups[gi]
                            for (qIdx in pg.unitQueries.indices) {
                                val q = pg.unitQueries[qIdx]
                                var dot = 0f
                                for (d in 0 until expectedDim) dot += q[d] * matrix[base + d].toInt()
                                val sim = dot * scale
                                if (sim.isFinite() && sim > groupMaxSim[gi]) {
                                    groupMaxSim[gi] = sim
                                    groupBestQ[gi] = qIdx
                                    groupBestStartMs[gi] = startMs[segIdx]
                                }
                            }
                        }
                        for (nq in validNeg) {
                            var dot = 0f
                            for (d in 0 until expectedDim) dot += nq[d] * matrix[base + d].toInt()
                            val sim = dot * scale
                            if (sim.isFinite() && sim > currentNegMax) currentNegMax = sim
                        }
                    }
                    flushVideo()
                    cachedVid.dbRowCount
                } else {
                    var afterPath: String? = null
                    var afterSegment = -1
                    var scanned = 0
                    while (true) {
                        val page = videoDao.getSearchRowsPagedAfterInSpace(spaceId, afterPath, afterSegment, pageSize)
                        if (page.isEmpty()) break
                        scanned += page.size
                        for (seg in page) {
                            if (seg.filePath != currentPath) {
                                flushVideo()
                                currentPath = seg.filePath
                            }
                            if (seg.filePath in excludedPaths) continue
                            val quantized = try {
                                EmbeddingCodec.decodeUnitQuantized(seg.embeddingBlob)
                            } catch (err: Throwable) {
                                onInvalidEmbedding(seg.filePath, err)
                                continue
                            }
                            if (quantized.data.size != expectedDim || quantized.scale == 0f || !quantized.scale.isFinite()) {
                                continue
                            }
                            val data = quantized.data
                            val scale = quantized.scale
                            for (gi in validGroups.indices) {
                                val pg = validGroups[gi]
                                for (qIdx in pg.unitQueries.indices) {
                                    val q = pg.unitQueries[qIdx]
                                    var dot = 0f
                                    for (d in 0 until expectedDim) dot += q[d] * data[d].toInt()
                                    val sim = dot * scale
                                    if (sim.isFinite() && sim > groupMaxSim[gi]) {
                                        groupMaxSim[gi] = sim
                                        groupBestQ[gi] = qIdx
                                        groupBestStartMs[gi] = seg.startMs
                                    }
                                }
                            }
                            for (nq in validNeg) {
                                var dot = 0f
                                for (d in 0 until expectedDim) dot += nq[d] * data[d].toInt()
                                val sim = dot * scale
                                if (sim.isFinite() && sim > currentNegMax) currentNegMax = sim
                            }
                        }
                        if (page.size < pageSize) break
                        val last = page.last()
                        afterPath = last.filePath
                        afterSegment = last.segmentIndex
                    }
                    flushVideo()
                    scanned
                }
            }
        }

        val hitsByGroup = LinkedHashMap<String, List<VectorIndex.MultiQueryHit>>(validGroups.size)
        for (pg in validGroups) {
            hitsByGroup[pg.groupId] = pg.heap.toList().sortedByDescending { it.maxSimilarity }
        }
        // 仅保留确实进入某组 Top-K 的负向相似度记录
        val retainedPaths = hitsByGroup.values.asSequence().flatten().mapTo(HashSet()) { it.filePath }
        val filteredNeg = if (validNeg.isEmpty()) {
            emptyMap()
        } else {
            negativeMaxSimByPath.filterKeys { it in retainedPaths }
        }
        return VectorIndex.MultiQueryResult(
            hitsByGroup = hitsByGroup,
            negativeMaxSimByPath = filteredNeg,
            scannedCount = imageScanned + videoScanned,
            spaceId = spaceId,
        )
    }

    override suspend fun search(
        spaceId: String,
        queryVector: FloatArray,
        topK: Int,
        minSimilarity: Float,
        excludedPath: String?,
    ): VectorIndex.SearchResult {
        require(spaceId.isNotBlank()) { "向量查询必须指定 spaceId" }
        var qNormSq = 0.0
        for (v in queryVector) qNormSq += (v * v).toDouble()
        val qNorm = sqrt(qNormSq)
        if (!qNorm.isFinite() || qNorm <= 1e-12 || queryVector.isEmpty()) {
            return VectorIndex.SearchResult(emptyList(), 0, spaceId)
        }
        val safeTopK = topK.coerceAtLeast(1)
        val dim = queryVector.size
        val invQNorm = (1.0 / qNorm).toFloat()
        val qUnit = FloatArray(dim) { queryVector[it] * invQNorm }
        val expectedVersion = expectedVersionFor(spaceId)

        val dbCount = embeddingDao.getCountInSpace(spaceId)
        val (imageResults, imageScanned) = if (dbCount <= 0) {
            emptyList<VectorIndex.QueryResult>() to 0
        } else {
            val imgBudget = effectiveImageBudgetBytes()
            val canCacheImages = dbCount <= maxCachedVectors && dbCount.toLong() * dim.toLong() <= imgBudget
            val cached = if (canCacheImages) {
                getOrBuildMatrix(spaceId, dbCount, expectedVersion, dim, imgBudget)
            } else {
                null
            }
            if (cached != null && cached.dimension == dim) {
                searchCachedImageMatrix(cached, qUnit, safeTopK, minSimilarity, excludedPath) to cached.dbRowCount
            } else {
                searchImagesStreamingQuantized(spaceId, qUnit, safeTopK, minSimilarity, excludedPath)
            }
        }

        val (videoResults, videoScanned) = searchVideoSegmentsQuantized(
            spaceId = spaceId,
            qUnit = qUnit,
            expectedVersion = expectedVersion,
            safeTopK = safeTopK,
            minSimilarity = minSimilarity,
            excludedPath = excludedPath,
        )
        val merged = mergeImageAndVideoResults(imageResults, videoResults, safeTopK)
        return VectorIndex.SearchResult(
            results = merged,
            scannedCount = imageScanned + videoScanned,
            spaceId = spaceId,
        )
    }

    private fun searchCachedImageMatrix(
        cached: CachedSpaceMatrix,
        qUnit: FloatArray,
        safeTopK: Int,
        minSimilarity: Float,
        excludedPath: String?,
    ): List<VectorIndex.QueryResult> {
        val dim = cached.dimension
        val heap = PriorityQueue<VectorIndex.QueryResult>(compareBy { it.similarity })
        val matrix = cached.matrix
        val scales = cached.scales
        val paths = cached.paths

        for (idx in 0 until cached.count) {
            val path = paths[idx]
            if (path == excludedPath) continue
            val scale = scales[idx]
            if (scale == 0f) continue
            val base = idx * dim
            var dot = 0f
            for (d in 0 until dim) {
                dot += qUnit[d] * matrix[base + d].toInt()
            }
            val similarity = dot * scale
            if (similarity < minSimilarity) continue
            if (heap.size < safeTopK) {
                heap += VectorIndex.QueryResult(path, similarity)
            } else {
                val lowest = heap.peek()
                if (lowest != null && similarity > lowest.similarity) {
                    heap.poll()
                    heap += VectorIndex.QueryResult(path, similarity)
                }
            }
        }
        return heap.toList()
    }

    private suspend fun searchImagesStreamingQuantized(
        spaceId: String,
        qUnit: FloatArray,
        safeTopK: Int,
        minSimilarity: Float,
        excludedPath: String?,
    ): Pair<List<VectorIndex.QueryResult>, Int> {
        val heap = PriorityQueue<VectorIndex.QueryResult>(compareBy { it.similarity })
        var afterPath: String? = null
        var scannedCount = 0

        while (true) {
            val page = embeddingDao.getPagedAfterInSpace(spaceId, afterPath, pageSize)
            if (page.isEmpty()) break
            scannedCount += page.size
            for (embedding in page) {
                if (embedding.filePath == excludedPath) continue
                val blob = embedding.embeddingBlob
                if (blob == null) {
                    onInvalidEmbedding(embedding.filePath, null)
                    continue
                }
                val dim = EmbeddingCodec.dimensionOf(blob)
                if (dim == null || dim != qUnit.size) {
                    onInvalidEmbedding(embedding.filePath, null)
                    continue
                }
                val similarity = try {
                    EmbeddingCodec.cosineSimilarityWithUnitQuery(qUnit, blob)
                } catch (error: Throwable) {
                    onInvalidEmbedding(embedding.filePath, error)
                    continue
                }
                if (!similarity.isFinite() || similarity < minSimilarity) continue
                if (heap.size < safeTopK) {
                    heap += VectorIndex.QueryResult(embedding.filePath, similarity)
                } else {
                    val lowest = heap.peek()
                    if (lowest != null && similarity > lowest.similarity) {
                        heap.poll()
                        heap += VectorIndex.QueryResult(embedding.filePath, similarity)
                    }
                }
            }
            if (page.size < pageSize) break
            afterPath = page.last().filePath
        }
        return heap.toList() to scannedCount
    }

    private suspend fun searchVideoSegmentsQuantized(
        spaceId: String,
        qUnit: FloatArray,
        expectedVersion: Long,
        safeTopK: Int,
        minSimilarity: Float,
        excludedPath: String?,
    ): Pair<List<VectorIndex.QueryResult>, Int> {
        val dao = videoSegmentEmbeddingDao ?: return emptyList<VectorIndex.QueryResult>() to 0
        val videoDbCount = dao.getCountInSpace(spaceId)
        if (videoDbCount <= 0) return emptyList<VectorIndex.QueryResult>() to 0

        val vidBudget = effectiveVideoBudgetBytes()
        val dim = qUnit.size
        val canCacheVideos = videoDbCount <= maxCachedVideoSegments && videoDbCount.toLong() * dim.toLong() <= vidBudget
        val cached = if (canCacheVideos) {
            getOrBuildVideoMatrix(dao, spaceId, videoDbCount, expectedVersion, dim, vidBudget)
        } else {
            null
        }
        if (cached != null && cached.dimension == dim) {
            val heap = PriorityQueue<VectorIndex.QueryResult>(compareBy { it.similarity })
            val videoPaths = cached.videoPaths
            val videoIndices = cached.videoIndices
            val startMs = cached.startMs
            val scales = cached.scales
            val matrix = cached.matrix

            var currentVidIdx = -1
            var currentMaxSim = Float.NEGATIVE_INFINITY
            var currentBestStartMs: Long? = null

            fun flushCurrent() {
                if (currentVidIdx < 0) return
                val path = videoPaths[currentVidIdx]
                if (path != excludedPath && currentMaxSim.isFinite() && currentMaxSim >= minSimilarity) {
                    val cand = VectorIndex.QueryResult(
                        filePath = path,
                        similarity = currentMaxSim,
                        bestSegmentStartMs = currentBestStartMs,
                    )
                    if (heap.size < safeTopK) {
                        heap += cand
                    } else {
                        val lowest = heap.peek()
                        if (lowest != null && cand.similarity > lowest.similarity) {
                            heap.poll()
                            heap += cand
                        }
                    }
                }
                currentVidIdx = -1
                currentMaxSim = Float.NEGATIVE_INFINITY
                currentBestStartMs = null
            }

            for (segIdx in 0 until cached.segmentCount) {
                val vidIdx = videoIndices[segIdx]
                if (vidIdx != currentVidIdx) {
                    flushCurrent()
                    currentVidIdx = vidIdx
                }
                if (videoPaths[vidIdx] == excludedPath) continue
                val scale = scales[segIdx]
                if (scale == 0f) continue
                val base = segIdx * dim
                var dot = 0f
                for (d in 0 until dim) {
                    dot += qUnit[d] * matrix[base + d].toInt()
                }
                val similarity = dot * scale
                if (similarity.isFinite() && similarity > currentMaxSim) {
                    currentMaxSim = similarity
                    currentBestStartMs = startMs[segIdx]
                }
            }
            flushCurrent()
            return heap.toList().sortedByDescending { it.similarity } to cached.dbRowCount
        }

        return searchVideoSegmentMaxPoolingStreaming(
            videoSegmentEmbeddingDao = dao,
            spaceId = spaceId,
            qUnit = qUnit,
            topK = safeTopK,
            minSimilarity = minSimilarity,
            excludedPath = excludedPath,
            pageSize = pageSize,
            onInvalidEmbedding = onInvalidEmbedding,
        )
    }

    private suspend fun searchVideoSegmentMaxPoolingStreaming(
        videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao,
        spaceId: String,
        qUnit: FloatArray,
        topK: Int,
        minSimilarity: Float,
        excludedPath: String?,
        pageSize: Int,
        onInvalidEmbedding: (String, Throwable?) -> Unit,
    ): Pair<List<VectorIndex.QueryResult>, Int> {
        val safeTopK = topK.coerceAtLeast(1)
        val heap = PriorityQueue<VectorIndex.QueryResult>(compareBy { it.similarity })
        var afterPath: String? = null
        var afterSegment = -1
        var scannedSegments = 0

        var currentPath: String? = null
        var currentMaxSim = Float.NEGATIVE_INFINITY
        var currentBestStartMs: Long? = null

        fun flushCurrentVideo() {
            val path = currentPath ?: return
            if (path != excludedPath && currentMaxSim.isFinite() && currentMaxSim >= minSimilarity) {
                val candidate = VectorIndex.QueryResult(
                    filePath = path,
                    similarity = currentMaxSim,
                    bestSegmentStartMs = currentBestStartMs,
                )
                if (heap.size < safeTopK) {
                    heap += candidate
                } else {
                    val lowest = heap.peek()
                    if (lowest != null && candidate.similarity > lowest.similarity) {
                        heap.poll()
                        heap += candidate
                    }
                }
            }
            currentPath = null
            currentMaxSim = Float.NEGATIVE_INFINITY
            currentBestStartMs = null
        }

        while (true) {
            val page = videoSegmentEmbeddingDao.getSearchRowsPagedAfterInSpace(
                spaceId = spaceId,
                afterPath = afterPath,
                afterSegment = afterSegment,
                limit = pageSize,
            )
            if (page.isEmpty()) break
            scannedSegments += page.size
            for (seg in page) {
                if (seg.filePath != currentPath) {
                    flushCurrentVideo()
                    currentPath = seg.filePath
                }
                if (seg.filePath == excludedPath) continue
                val dim = EmbeddingCodec.dimensionOf(seg.embeddingBlob)
                if (dim == null || dim != qUnit.size) {
                    onInvalidEmbedding(seg.filePath, null)
                    continue
                }
                val sim = try {
                    EmbeddingCodec.cosineSimilarityWithUnitQuery(qUnit, seg.embeddingBlob)
                } catch (error: Throwable) {
                    onInvalidEmbedding(seg.filePath, error)
                    continue
                }
                if (sim.isFinite() && sim > currentMaxSim) {
                    currentMaxSim = sim
                    currentBestStartMs = seg.startMs
                }
            }
            if (page.size < pageSize) break
            val last = page.last()
            afterPath = last.filePath
            afterSegment = last.segmentIndex
        }
        flushCurrentVideo()
        return heap.toList().sortedByDescending { it.similarity } to scannedSegments
    }

    private suspend fun getOrBuildMatrix(
        spaceId: String,
        dbRowCount: Int,
        expectedVersion: Long,
        expectedDim: Int,
        budgetBytes: Long,
    ): CachedSpaceMatrix? {
        synchronized(cacheByDao) {
            val existing = cacheByDao[embeddingDao]?.get(spaceId)
            if (existing != null &&
                existing.spaceId == spaceId &&
                existing.dbRowCount == dbRowCount &&
                existing.version == expectedVersion &&
                existing.dimension == expectedDim
            ) {
                return existing
            }
        }
        return loadMutex.withLock {
            synchronized(cacheByDao) {
                val existing = cacheByDao[embeddingDao]?.get(spaceId)
                if (existing != null &&
                    existing.spaceId == spaceId &&
                    existing.dbRowCount == dbRowCount &&
                    existing.version == expectedVersion &&
                    existing.dimension == expectedDim
                ) {
                    return@withLock existing
                }
            }
            try {
                val paths = ArrayList<String>(dbRowCount)
                val scales = FloatArray(dbRowCount)
                val matrix = ByteArray(dbRowCount * expectedDim)
                var validCount = 0
                var scanned = 0
                var truncated = false
                var afterPath: String? = null

                while (true) {
                    val page = embeddingDao.getPagedAfterInSpace(spaceId, afterPath, pageSize)
                    if (page.isEmpty()) break
                    scanned += page.size
                    for (row in page) {
                        val blob = row.embeddingBlob
                        if (blob == null) {
                            onInvalidEmbedding(row.filePath, null)
                            continue
                        }
                        val quantized = try {
                            EmbeddingCodec.decodeUnitQuantized(blob)
                        } catch (error: Throwable) {
                            onInvalidEmbedding(row.filePath, error)
                            continue
                        }
                        if (quantized.data.size != expectedDim) {
                            onInvalidEmbedding(row.filePath, null)
                            continue
                        }
                        if (validCount >= dbRowCount) {
                            truncated = true
                            break
                        }
                        paths.add(row.filePath)
                        scales[validCount] = quantized.scale
                        System.arraycopy(quantized.data, 0, matrix, validCount * expectedDim, expectedDim)
                        validCount++
                    }
                    if (truncated || page.size < pageSize) break
                    afterPath = page.last().filePath
                }

                // 若构建期间有并发写入导致表行数超出预算或版本号已递增，不缓存半截矩阵，安全回退精确分页扫描。
                val currentVersion = expectedVersionFor(spaceId)
                if (truncated || currentVersion != expectedVersion) {
                    return@withLock null
                }

                val built = CachedSpaceMatrix(
                    spaceId = spaceId,
                    dbRowCount = dbRowCount,
                    version = expectedVersion,
                    dimension = expectedDim,
                    count = validCount,
                    paths = paths.toTypedArray(),
                    scales = if (validCount == scales.size) scales else scales.copyOf(validCount),
                    matrix = if (validCount * expectedDim == matrix.size) matrix else matrix.copyOf(validCount * expectedDim),
                )
                synchronized(cacheByDao) {
                    val lru = cacheByDao.getOrPut(embeddingDao) {
                        SpaceMatrixLruCache(
                            maxSpaces = DEFAULT_MAX_CACHED_SPACES_PER_DAO,
                            maxTotalVectors = maxCachedVectors * DEFAULT_MAX_CACHED_SPACES_PER_DAO,
                            maxTotalBytes = budgetBytes * DEFAULT_MAX_CACHED_SPACES_PER_DAO,
                        )
                    }
                    lru.put(spaceId, built)
                }
                built
            } catch (_: OutOfMemoryError) {
                synchronized(cacheByDao) { cacheByDao.remove(embeddingDao) }
                null
            }
        }
    }

    private suspend fun getOrBuildVideoMatrix(
        dao: VideoSegmentEmbeddingDao,
        spaceId: String,
        dbRowCount: Int,
        expectedVersion: Long,
        expectedDim: Int,
        budgetBytes: Long,
    ): CachedVideoSegmentMatrix? {
        synchronized(videoCacheByDao) {
            val existing = videoCacheByDao[dao]?.get(spaceId)
            if (existing != null &&
                existing.spaceId == spaceId &&
                existing.dbRowCount == dbRowCount &&
                existing.version == expectedVersion &&
                existing.dimension == expectedDim
            ) {
                return existing
            }
        }
        return videoLoadMutex.withLock {
            synchronized(videoCacheByDao) {
                val existing = videoCacheByDao[dao]?.get(spaceId)
                if (existing != null &&
                    existing.spaceId == spaceId &&
                    existing.dbRowCount == dbRowCount &&
                    existing.version == expectedVersion &&
                    existing.dimension == expectedDim
                ) {
                    return@withLock existing
                }
            }
            try {
                val videoPaths = ArrayList<String>()
                var lastPath: String? = null
                var lastVideoIdx = -1
                val videoIndices = IntArray(dbRowCount)
                val startMs = LongArray(dbRowCount)
                val scales = FloatArray(dbRowCount)
                val matrix = ByteArray(dbRowCount * expectedDim)
                var validCount = 0
                var truncated = false
                var afterPath: String? = null
                var afterSegment = -1

                while (true) {
                    val page = dao.getSearchRowsPagedAfterInSpace(
                        spaceId = spaceId,
                        afterPath = afterPath,
                        afterSegment = afterSegment,
                        limit = pageSize,
                    )
                    if (page.isEmpty()) break
                    for (row in page) {
                        val quantized = try {
                            EmbeddingCodec.decodeUnitQuantized(row.embeddingBlob)
                        } catch (error: Throwable) {
                            onInvalidEmbedding(row.filePath, error)
                            continue
                        }
                        if (quantized.data.size != expectedDim) {
                            onInvalidEmbedding(row.filePath, null)
                            continue
                        }
                        if (validCount >= dbRowCount) {
                            truncated = true
                            break
                        }
                        if (row.filePath != lastPath) {
                            lastPath = row.filePath
                            videoPaths.add(row.filePath)
                            lastVideoIdx = videoPaths.size - 1
                        }
                        videoIndices[validCount] = lastVideoIdx
                        startMs[validCount] = row.startMs
                        scales[validCount] = quantized.scale
                        System.arraycopy(quantized.data, 0, matrix, validCount * expectedDim, expectedDim)
                        validCount++
                    }
                    if (truncated || page.size < pageSize) break
                    val last = page.last()
                    afterPath = last.filePath
                    afterSegment = last.segmentIndex
                }

                val currentVersion = expectedVersionFor(spaceId)
                if (truncated || currentVersion != expectedVersion) {
                    return@withLock null
                }

                val built = CachedVideoSegmentMatrix(
                    spaceId = spaceId,
                    dbRowCount = dbRowCount,
                    version = expectedVersion,
                    dimension = expectedDim,
                    segmentCount = validCount,
                    videoPaths = videoPaths.toTypedArray(),
                    videoIndices = if (validCount == videoIndices.size) videoIndices else videoIndices.copyOf(validCount),
                    startMs = if (validCount == startMs.size) startMs else startMs.copyOf(validCount),
                    scales = if (validCount == scales.size) scales else scales.copyOf(validCount),
                    matrix = if (validCount * expectedDim == matrix.size) matrix else matrix.copyOf(validCount * expectedDim),
                )
                synchronized(videoCacheByDao) {
                    val lru = videoCacheByDao.getOrPut(dao) {
                        VideoMatrixLruCache(
                            maxSpaces = DEFAULT_MAX_CACHED_SPACES_PER_DAO,
                            maxTotalBytes = budgetBytes * DEFAULT_MAX_CACHED_SPACES_PER_DAO,
                        )
                    }
                    lru.put(spaceId, built)
                }
                built
            } catch (_: OutOfMemoryError) {
                synchronized(videoCacheByDao) { videoCacheByDao.remove(dao) }
                null
            }
        }
    }
}
