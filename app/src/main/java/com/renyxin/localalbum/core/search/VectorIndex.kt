package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.data.db.dao.EmbeddingDao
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
        return VectorIndex.SearchResult(heap.toList().sortedByDescending { it.similarity }, scannedCount, spaceId)
    }
}

/**
 * 有界内存 Int8 紧凑量化向量索引（包装 [ExactPagedVectorIndex] 精确回退基线）。
 *
 * - 首次按 `spaceId` 查询时通过 `getPagedAfterInSpace` 分页流式构建连续 `ByteArray(N * dim)` 矩阵，
 *   50,000 张 512 维向量仅占约 25MB 连续堆内存，余弦相似度检索从秒级 I/O 降至 ~10ms；
 * - 超过 [maxCachedVectors] 或内存不足时自动优雅退回 [fallback] 分页流式扫描；
 * - 每次搜索校验 `(spaceId, rowCount, invalidationVersion)`，在语义阶段写入/删除/空间切换时即时失效。
 */
class CompactQuantizedVectorIndex(
    private val embeddingDao: EmbeddingDao,
    private val fallback: VectorIndex,
    private val pageSize: Int = ExactPagedVectorIndex.DEFAULT_PAGE_SIZE,
    private val maxCachedVectors: Int = DEFAULT_MAX_CACHED_VECTORS,
    private val onInvalidEmbedding: (String, Throwable?) -> Unit = { _, _ -> },
) : VectorIndex {

    companion object {
        const val DEFAULT_MAX_CACHED_VECTORS = 50_000

        private val globalVersion = java.util.concurrent.atomic.AtomicLong(0L)
        private val spaceVersions = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private val cacheByDao = java.util.Collections.synchronizedMap(
            java.util.WeakHashMap<EmbeddingDao, CachedSpaceMatrix>(),
        )

        /** 语义向量发生写入、删除或回填后调用，确保下一次查询立即重建紧凑矩阵。 */
        fun invalidate(spaceId: String? = null) {
            val next = globalVersion.incrementAndGet()
            if (spaceId != null) {
                spaceVersions[spaceId] = next
            } else {
                spaceVersions.clear()
                synchronized(cacheByDao) { cacheByDao.clear() }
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
        val dbCount = embeddingDao.getCountInSpace(spaceId)
        if (dbCount <= 0) {
            return VectorIndex.SearchResult(emptyList(), 0, spaceId)
        }
        if (dbCount > maxCachedVectors) {
            return fallback.search(spaceId, queryVector, topK, minSimilarity, excludedPath)
        }

        val expectedVersion = spaceVersions[spaceId] ?: globalVersion.get()
        val cached = getOrBuildMatrix(spaceId, dbCount, expectedVersion, queryVector.size)
            ?: return fallback.search(spaceId, queryVector, topK, minSimilarity, excludedPath)

        // 归一化查询向量，内层循环直接做 Float × Byte 点积（无额外分配，误差 < 0.002）
        val dim = cached.dimension
        if (dim != queryVector.size) {
            return fallback.search(spaceId, queryVector, topK, minSimilarity, excludedPath)
        }
        var qNormSq = 0.0
        for (v in queryVector) qNormSq += (v * v).toDouble()
        val qNorm = kotlin.math.sqrt(qNormSq)
        if (qNorm <= 1e-12) {
            return VectorIndex.SearchResult(emptyList(), cached.dbRowCount, spaceId)
        }
        val invQNorm = (1.0 / qNorm).toFloat()
        val qUnit = FloatArray(dim) { queryVector[it] * invQNorm }

        val heap = PriorityQueue<VectorIndex.QueryResult>(compareBy { it.similarity })
        val safeTopK = topK.coerceAtLeast(1)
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
        return VectorIndex.SearchResult(
            results = heap.toList().sortedByDescending { it.similarity },
            scannedCount = cached.dbRowCount,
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
            val existing = cacheByDao[embeddingDao]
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
                val existing = cacheByDao[embeddingDao]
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
                val currentVersion = spaceVersions[spaceId] ?: globalVersion.get()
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
                    cacheByDao[embeddingDao] = built
                }
                built
            } catch (_: OutOfMemoryError) {
                synchronized(cacheByDao) { cacheByDao.remove(embeddingDao) }
                null
            }
        }
    }
}
