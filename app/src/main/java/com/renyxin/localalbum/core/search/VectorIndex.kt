package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import kotlinx.coroutines.sync.withLock
import java.util.PriorityQueue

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
 * 有界内存 Int8 紧凑量化向量索引（包装 [ExactPagedVectorIndex] 精确回退基线）。
 *
 * - 首次按 `spaceId` 查询时通过 `getPagedAfterInSpace` 分页流式构建连续 `ByteArray(N * dim)` 矩阵，
 *   每个 DAO 最多 LRU 缓存 3 个空间（[DEFAULT_MAX_CACHED_SPACES_PER_DAO]），避免多空间 RRF 颠簸；
 * - 超过 [maxCachedVectors] 或内存不足时自动优雅退回 [fallback] 分页流式扫描；
 * - 每次搜索校验 `(spaceId, rowCount, invalidationVersion)`，在语义阶段写入/删除/空间切换时即时失效。
 */
class CompactQuantizedVectorIndex(
    private val embeddingDao: EmbeddingDao,
    private val fallback: VectorIndex,
    private val pageSize: Int = ExactPagedVectorIndex.DEFAULT_PAGE_SIZE,
    private val maxCachedVectors: Int = DEFAULT_MAX_CACHED_VECTORS,
    private val onInvalidEmbedding: (String, Throwable?) -> Unit = { _, _ -> },
    private val videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao? = null,
) : VectorIndex {

    companion object {
        const val DEFAULT_MAX_CACHED_VECTORS = 50_000
        const val DEFAULT_MAX_CACHED_SPACES_PER_DAO = 3

        private val globalVersion = java.util.concurrent.atomic.AtomicLong(0L)
        private val globalResetVersion = java.util.concurrent.atomic.AtomicLong(0L)
        private val spaceVersions = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private val cacheByDao = java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<EmbeddingDao, SpaceMatrixLruCache>(),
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
            } else {
                globalResetVersion.set(next)
                spaceVersions.clear()
                synchronized(cacheByDao) { cacheByDao.clear() }
            }
        }
    }

    private class SpaceMatrixLruCache(
        private val maxSpaces: Int,
        private val maxTotalVectors: Int,
    ) {
        private val entries = LinkedHashMap<String, CachedSpaceMatrix>(maxSpaces + 1, 0.75f, true)
        private var totalVectors = 0

        fun get(spaceId: String): CachedSpaceMatrix? = entries[spaceId]

        fun put(spaceId: String, matrix: CachedSpaceMatrix) {
            entries.remove(spaceId)?.let { old ->
                totalVectors = (totalVectors - old.count).coerceAtLeast(0)
            }
            while (entries.size >= maxSpaces || (entries.isNotEmpty() && totalVectors + matrix.count > maxTotalVectors)) {
                val eldest = entries.entries.iterator().next()
                totalVectors = (totalVectors - eldest.value.count).coerceAtLeast(0)
                entries.remove(eldest.key)
            }
            entries[spaceId] = matrix
            totalVectors += matrix.count
        }

        fun remove(spaceId: String) {
            entries.remove(spaceId)?.let { old ->
                totalVectors = (totalVectors - old.count).coerceAtLeast(0)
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

    private val loadMutex = kotlinx.coroutines.sync.Mutex()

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
        val qNorm = kotlin.math.sqrt(qNormSq)
        if (!qNorm.isFinite() || qNorm <= 1e-12) {
            return VectorIndex.SearchResult(emptyList(), 0, spaceId)
        }
        val safeTopK = topK.coerceAtLeast(1)
        val dbCount = embeddingDao.getCountInSpace(spaceId)
        if (dbCount <= 0) {
            if (videoSegmentEmbeddingDao == null) {
                return VectorIndex.SearchResult(emptyList(), 0, spaceId)
            }
            val (videoResults, videoScanned) = searchVideoSegmentMaxPooling(
                videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
                spaceId = spaceId,
                queryVector = queryVector,
                topK = safeTopK,
                minSimilarity = minSimilarity,
                excludedPath = excludedPath,
                pageSize = pageSize,
                cosineSimilarity = ::cosineSimilarityUnitSafe,
                onInvalidEmbedding = onInvalidEmbedding,
            )
            return VectorIndex.SearchResult(videoResults, videoScanned, spaceId)
        }
        if (dbCount > maxCachedVectors) {
            return fallback.search(spaceId, queryVector, topK, minSimilarity, excludedPath)
        }

        val expectedVersion = expectedVersionFor(spaceId)
        val cached = getOrBuildMatrix(spaceId, dbCount, expectedVersion, queryVector.size)
            ?: return fallback.search(spaceId, queryVector, topK, minSimilarity, excludedPath)

        // 归一化查询向量，内层循环直接做 Float × Byte 点积（无额外分配，误差 < 0.002）
        val dim = cached.dimension
        if (dim != queryVector.size) {
            return fallback.search(spaceId, queryVector, topK, minSimilarity, excludedPath)
        }
        val invQNorm = (1.0 / qNorm).toFloat()
        val qUnit = FloatArray(dim) { queryVector[it] * invQNorm }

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

        val (videoResults, videoScanned) = searchVideoSegmentMaxPooling(
            videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
            spaceId = spaceId,
            queryVector = queryVector,
            topK = safeTopK,
            minSimilarity = minSimilarity,
            excludedPath = excludedPath,
            pageSize = pageSize,
            cosineSimilarity = ::cosineSimilarityUnitSafe,
            onInvalidEmbedding = onInvalidEmbedding,
        )
        val merged = mergeImageAndVideoResults(heap.toList(), videoResults, safeTopK)
        return VectorIndex.SearchResult(
            results = merged,
            scannedCount = cached.dbRowCount + videoScanned,
            spaceId = spaceId,
        )
    }

    private suspend fun getOrBuildMatrix(
        spaceId: String,
        dbRowCount: Int,
        expectedVersion: Long,
        expectedDim: Int,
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
}
