package com.renyxin.localalbum.core.search

import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionLookup
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.SemanticDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.sqrt

/**
 * 语义搜索引擎（Phase 4.1 语义搜索 / 重构为 Provider 驱动，支持多空间与视频分段 Max-Pooling）。
 */
class SemanticSearcher(
    private val provider: SemanticEmbedProvider,
    private val embeddingDao: EmbeddingDao,
    private val semanticDao: SemanticDao? = null,
    private val requestedSpace: SemanticVectorSpace = SemanticVectorSpace.from(provider),
    private val modelVersion: Int = provider.modelVersion,
    private val embeddingDim: Int = provider.embeddingDim,
    private val videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao? = null,
    private val textCompanionLookup: TextCompanionLookup? = null,
) {
    companion object {
        private const val TAG = "SemanticSearcher"
        /** 默认返回的 Top-K 结果数 */
        const val DEFAULT_TOP_K = 50
        /** 最低相似度阈值，低于此值不返回。
         *  CLIP 跨模态（文本→图像）余弦相似度通常较低（0.10~0.35），
         *  降至 0.10 以保留更多有效匹配。 */
        const val MIN_SIMILARITY = 0.10f
        private const val EMBEDDING_PAGE_SIZE = 500

        /** 仅供 legacy maintenance/import 验证使用；运行时搜索禁止 CSV fallback。 */
        fun deserializeLegacyCsv(str: String): FloatArray {
            require(str.isNotBlank()) { "语义向量为空" }
            return str.split(",").mapIndexed { index, raw ->
                val value = raw.trim().toFloatOrNull()
                    ?: throw IllegalArgumentException("语义向量第 $index 项不是有效浮点数")
                require(value.isFinite()) { "语义向量第 $index 项不是有限数值" }
                value
            }.toFloatArray()
        }

        /**
         * 从视频分段向量表提取代表向量（免加载 AI 模型）：
         * - 段数 ≤ [maxRepresentatives] 时返回 L2 归一化的均值向量；
         * - 否则取首/中/尾最多 [maxRepresentatives] 个代表分段，避免长视频风格被均值过度稀释。
         */
        suspend fun extractRepresentativeVideoVectors(
            videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao,
            filePath: String,
            spaceId: String,
            maxRepresentatives: Int = 3,
        ): List<FloatArray> {
            val safeMax = maxRepresentatives.coerceAtLeast(1)
            val segments = videoSegmentEmbeddingDao.getByFilePathInSpace(filePath, spaceId)
            if (segments.isEmpty()) return emptyList()
            val decoded = segments.mapNotNull { seg ->
                runCatching { EmbeddingCodec.decode(seg.embeddingBlob) }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() && it.all(Float::isFinite) }
                    ?.let(::l2NormalizeOrNull)
            }
            if (decoded.isEmpty()) return emptyList()
            if (decoded.size <= safeMax) {
                val dim = decoded.first().size
                val acc = FloatArray(dim)
                var valid = 0
                for (vec in decoded) {
                    if (vec.size != dim) continue
                    for (i in 0 until dim) acc[i] += vec[i]
                    valid++
                }
                return if (valid > 0) listOfNotNull(l2NormalizeOrNull(acc)) else emptyList()
            }
            val selectedIndices = linkedSetOf(0, decoded.size / 2, decoded.lastIndex)
            return selectedIndices.take(safeMax).map { decoded[it] }
        }

        /**
         * 解耦 `SemanticEmbedProvider` 的持久化向量以图/以视频搜相似：
         * 图片优先读 `media_embeddings`，若缺失且存在 `videoSegmentEmbeddingDao` 则回退提取视频分段代表向量。
         */
        suspend fun findSimilarFromPersistedVectors(
            embeddingDao: EmbeddingDao,
            videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao?,
            filePath: String,
            topK: Int = DEFAULT_TOP_K,
            excludeSelf: Boolean = true,
            requestedSpaceId: String? = null,
            vectorIndex: CompactQuantizedVectorIndex? = null,
        ): List<SearchResult> = withContext(Dispatchers.IO) {
            val candidateSpaces = buildList {
                if (!requestedSpaceId.isNullOrBlank() &&
                    requestedSpaceId != SemanticVectorSpace.LEGACY_SPACE_ID
                ) {
                    add(requestedSpaceId)
                }
                for (spaceId in embeddingDao.getDistinctSpaces()) {
                    if (spaceId.isNotBlank() &&
                        spaceId != SemanticVectorSpace.LEGACY_SPACE_ID &&
                        spaceId !in this
                    ) {
                        add(spaceId)
                    }
                }
                if (videoSegmentEmbeddingDao != null) {
                    for (spaceId in videoSegmentEmbeddingDao.getDistinctSpaces()) {
                        if (spaceId.isNotBlank() &&
                            spaceId != SemanticVectorSpace.LEGACY_SPACE_ID &&
                            spaceId !in this
                        ) {
                            add(spaceId)
                        }
                    }
                }
            }
            if (candidateSpaces.isEmpty()) return@withContext emptyList()

            val refsBySpace = LinkedHashMap<String, List<FloatArray>>()
            for (spaceId in candidateSpaces) {
                val imgRow = embeddingDao.getByFilePathInSpace(filePath, spaceId)
                val imgVec = imgRow?.embeddingBlob?.let { blob ->
                    runCatching { EmbeddingCodec.decode(blob) }.getOrNull()?.let(::l2NormalizeOrNull)
                }
                if (imgVec != null) {
                    refsBySpace[spaceId] = listOf(imgVec)
                } else if (videoSegmentEmbeddingDao != null) {
                    val vidReps = extractRepresentativeVideoVectors(videoSegmentEmbeddingDao, filePath, spaceId)
                    if (vidReps.isNotEmpty()) {
                        refsBySpace[spaceId] = vidReps
                    }
                }
            }
            if (refsBySpace.isEmpty()) return@withContext emptyList()

            val index = vectorIndex ?: CompactQuantizedVectorIndex(
                embeddingDao = embeddingDao,
                fallback = ExactPagedVectorIndex(
                    embeddingDao = embeddingDao,
                    pageSize = EMBEDDING_PAGE_SIZE,
                    decode = { emb -> EmbeddingCodec.decode(requireNotNull(emb.embeddingBlob)) },
                    cosineSimilarity = ::cosineSimilarityUnitSafe,
                    videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
                ),
                pageSize = EMBEDDING_PAGE_SIZE,
                videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
            )
            val excluded = if (excludeSelf) setOf(filePath) else emptySet()
            val safeTopK = topK.coerceAtLeast(1)

            if (refsBySpace.size == 1) {
                val (spaceId, queries) = refsBySpace.entries.first()
                val multi = index.searchMultiQuery(
                    spaceId = spaceId,
                    groups = listOf(
                        VectorIndex.MultiQueryGroup(
                            groupId = "similar",
                            queries = queries,
                            topK = safeTopK,
                            minSimilarity = MIN_SIMILARITY,
                            maxSimilarity = 1.0f,
                        ),
                    ),
                    excludedPaths = excluded,
                )
                return@withContext multi.hitsByGroup["similar"].orEmpty().map { hit ->
                    SearchResult(hit.filePath, hit.maxSimilarity, hit.bestSegmentStartMs)
                }
            }

            val perSpaceLists = refsBySpace.map { (spaceId, queries) ->
                val multi = index.searchMultiQuery(
                    spaceId = spaceId,
                    groups = listOf(
                        VectorIndex.MultiQueryGroup(
                            groupId = "similar",
                            queries = queries,
                            topK = safeTopK,
                            minSimilarity = MIN_SIMILARITY,
                            maxSimilarity = 1.0f,
                        ),
                    ),
                    excludedPaths = excluded,
                )
                multi.hitsByGroup["similar"].orEmpty().map { hit ->
                    SearchResult(hit.filePath, hit.maxSimilarity, hit.bestSegmentStartMs)
                }
            }
            HybridSearchRanker.fuseMultiSpaceResults(
                semanticLists = perSpaceLists,
                keywordPaths = emptyList(),
                limit = safeTopK,
            ).map { hit ->
                SearchResult(
                    filePath = hit.filePath,
                    similarity = hit.displayScore,
                    matchedTimestampMs = hit.bestTimestampMs,
                )
            }
        }

        private fun l2NormalizeOrNull(vector: FloatArray): FloatArray? {
            if (vector.isEmpty()) return null
            var sumSq = 0.0
            for (v in vector) {
                if (!v.isFinite()) return null
                sumSq += (v * v).toDouble()
            }
            val norm = sqrt(sumSq)
            if (!norm.isFinite() || norm <= 1e-12) return null
            val inv = (1.0 / norm).toFloat()
            return FloatArray(vector.size) { vector[it] * inv }
        }
    }

    /**
     * 安全日志输出，避免在单元测试中因 android.util.Log 未 mock 而崩溃。
     */
    private fun safeLog(level: String, msg: String, throwable: Throwable? = null) {
        try {
            val clz = Class.forName("android.util.Log")
            val method = clz.getMethod(level, String::class.java, String::class.java)
            method.invoke(null, TAG, msg)
            if (throwable != null) {
                val methodWithThrowable = clz.getMethod(
                    level, String::class.java, String::class.java, Throwable::class.java,
                )
                methodWithThrowable.invoke(null, TAG, msg, throwable)
            }
        } catch (_: Throwable) {
            // 在非 Android 环境（单元测试）中静默忽略日志
        }
    }

    /**
     * 单条语义搜索结果。
     *
     * @param filePath 媒体文件路径
     * @param similarity 与查询的余弦相似度（0~1）
     */
    data class SearchResult(
        val filePath: String,
        val similarity: Float,
        val matchedTimestampMs: Long? = null,
    )

    data class MultiSpaceSearchResult(
        val resultsBySpace: Map<String, List<SearchResult>>,
        val primaryDiagnostics: SearchDiagnostics,
        val anySpaceSucceeded: Boolean,
        val anyCompanionEncodeFailed: Boolean = false,
    )

    /**
     * 搜索诊断信息，用于区分"无匹配"与"搜索失败"。
     *
     * @param results 搜索结果列表
     * @param queryEncoded 查询文本是否成功编码为有效向量（false 表示模型加载失败）
     * @param indexSize 索引中的嵌入总数（0 表示尚未完成分析）
     */
    data class SearchDiagnostics(
        val results: List<SearchResult>,
        val queryEncoded: Boolean,
        val indexSize: Int,
        val indexState: IndexState = IndexState.READY,
        val spaceId: String = "",
    )

    enum class IndexState { READY, NOT_BUILT, SPACE_MISMATCH }

    /**
     * 执行语义搜索。
     *
     * @param query 自然语言查询（中文或英文）
     * @param topK 返回的最大结果数
     * @param minSimilarity 最低相似度阈值
     * @return 按相似度降序排列的结果列表
     */
    suspend fun search(
        query: String,
        topK: Int = DEFAULT_TOP_K,
        minSimilarity: Float = MIN_SIMILARITY,
    ): List<SearchResult> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()

        // 1. 编码查询
        val queryVec = provider.embedText(query)
        if (queryVec.all { it == 0f }) {
            safeLog("i", "查询 \"$query\" 无法编码为有效语义向量")
            return@withContext emptyList()
        }

        // 2. 分页读取嵌入并以固定容量最小堆维护 Top-K。不得一次性将全库向量
        // （以及 CSV 反序列化得到的 FloatArray）同时留在堆内存。
        val scan = vectorIndex.search(requestedSpace.spaceId, queryVec, topK, minSimilarity)
        if (scan.scannedCount == 0) {
            safeLog("i", "无已索引的语义嵌入，跳过搜索")
            return@withContext emptyList()
        }

        safeLog("i", "语义搜索 \"$query\": ${scan.scannedCount} 条嵌入, 命中 ${scan.results.size} 条, " +
                "最高相似度 ${scan.results.firstOrNull()?.similarity ?: 0f}")
        scan.results.map { SearchResult(it.filePath, it.similarity, it.bestSegmentStartMs) }
    }

    /**
     * 执行语义搜索并返回诊断信息。
     *
     * 与 [search] 的区别：返回 [SearchDiagnostics]，使调用方能区分
     * "无匹配结果"与"模型未就绪/索引为空"等失败场景，便于 UI 给出准确反馈。
     */
    suspend fun searchDetailed(
        query: String,
        topK: Int = DEFAULT_TOP_K,
        minSimilarity: Float = MIN_SIMILARITY,
    ): SearchDiagnostics = withContext(Dispatchers.IO) {
        if (query.isBlank()) {
            return@withContext SearchDiagnostics(emptyList(), queryEncoded = false, indexSize = 0, indexState = IndexState.NOT_BUILT, spaceId = requestedSpace.spaceId)
        }

        // 1. 编码查询
        val queryVec = provider.embedText(query)
        val queryEncoded = !queryVec.all { it == 0f }
        if (!queryEncoded) {
            safeLog("w", "查询 \"$query\" 无法编码为有效语义向量（模型可能未加载）")
            val indexSize = embeddingDao.getCountInSpace(requestedSpace.spaceId)
            return@withContext SearchDiagnostics(emptyList(), queryEncoded = false, indexSize = indexSize, spaceId = requestedSpace.spaceId)
        }

        val active = semanticDao?.getActiveIndexMeta()
        val requestedCount = embeddingDao.getCountInSpace(requestedSpace.spaceId)
        val hasVideoSegmentsInRequested = videoSegmentEmbeddingDao != null &&
            requestedSpace.spaceId in videoSegmentEmbeddingDao.getDistinctSpaces()
        if (requestedCount == 0 && !hasVideoSegmentsInRequested) {
            val anyVideoSpaces = videoSegmentEmbeddingDao?.getDistinctSpaces()?.isNotEmpty() == true
            val state = if (embeddingDao.getCount() > 0 || anyVideoSpaces || (active != null && active.spaceId != requestedSpace.spaceId)) {
                IndexState.SPACE_MISMATCH
            } else IndexState.NOT_BUILT
            safeLog("i", "语义空间不可查询: $state, requested=${requestedSpace.spaceId}")
            return@withContext SearchDiagnostics(emptyList(), true, 0, state, requestedSpace.spaceId)
        }
        val scan = vectorIndex.search(requestedSpace.spaceId, queryVec, topK, minSimilarity)

        safeLog("i", "语义搜索 \"$query\": ${scan.scannedCount} 条嵌入, 命中 ${scan.results.size} 条, " +
                "最高相似度 ${scan.results.firstOrNull()?.similarity ?: 0f}")
        SearchDiagnostics(
            results = scan.results.map { SearchResult(it.filePath, it.similarity, it.bestSegmentStartMs) },
            queryEncoded = true,
            indexSize = scan.scannedCount,
            indexState = IndexState.READY,
            spaceId = requestedSpace.spaceId,
        )
    }

    /**
     * 多空间语义检索（Strategy A）：
     * 对每个活跃空间独立编码（遵循各自 `skipEnglishTranslation` 配置）并在独立向量空间检索 Top-K，
     * 严禁跨空间直接比较原始余弦相似度。
     */
    suspend fun searchMultiSpace(
        query: String,
        activeSpaces: List<String>? = null,
        topK: Int = DEFAULT_TOP_K,
        minSimilarity: Float = MIN_SIMILARITY,
    ): Map<String, List<SearchResult>> = searchMultiSpaceDetailed(
        query = query,
        activeSpaces = activeSpaces,
        topK = topK,
        minSimilarity = minSimilarity,
    ).resultsBySpace

    suspend fun searchMultiSpaceDetailed(
        query: String,
        activeSpaces: List<String>? = null,
        topK: Int = DEFAULT_TOP_K,
        minSimilarity: Float = MIN_SIMILARITY,
    ): MultiSpaceSearchResult = withContext(Dispatchers.IO) {
        if (query.isBlank()) {
            return@withContext MultiSpaceSearchResult(
                resultsBySpace = emptyMap(),
                primaryDiagnostics = SearchDiagnostics(
                    results = emptyList(),
                    queryEncoded = false,
                    indexSize = 0,
                    indexState = IndexState.NOT_BUILT,
                    spaceId = requestedSpace.spaceId,
                ),
                anySpaceSucceeded = false,
            )
        }

        val companionBySpace = textCompanionLookup?.activeCompanionSpaces()
            .orEmpty()
            .associateBy { it.spaceId }

        val dbSpaces = (embeddingDao.getDistinctSpaces() +
            videoSegmentEmbeddingDao?.getDistinctSpaces().orEmpty())
            .filter { it.isNotBlank() && it != SemanticVectorSpace.LEGACY_SPACE_ID }
            .toSet()

        val targetSpaces = if (activeSpaces != null) {
            activeSpaces.distinct().filter {
                it.isNotBlank() && it != SemanticVectorSpace.LEGACY_SPACE_ID
            }
        } else {
            val matchingCompanionSpaces = companionBySpace.keys.filter {
                it != requestedSpace.spaceId && it in dbSpaces
            }
            buildList {
                if (requestedSpace.spaceId in dbSpaces || matchingCompanionSpaces.isEmpty()) {
                    add(requestedSpace.spaceId)
                }
                addAll(matchingCompanionSpaces)
            }
        }

        val resultsBySpace = LinkedHashMap<String, List<SearchResult>>(targetSpaces.size)
        var primaryDiag: SearchDiagnostics? = null
        var anySpaceSucceeded = false
        var anyCompanionEncodeFailed = false
        var totalCompanionScanned = 0
        var firstSucceededSpaceId: String? = null

        if (requestedSpace.spaceId in targetSpaces) {
            val diag = searchDetailed(query, topK, minSimilarity)
            primaryDiag = diag
            if (diag.queryEncoded && diag.indexState == IndexState.READY) {
                anySpaceSucceeded = true
                resultsBySpace[requestedSpace.spaceId] = diag.results
            }
        }

        for (spaceId in targetSpaces) {
            if (spaceId == requestedSpace.spaceId) continue
            val info = companionBySpace[spaceId] ?: continue
            val effectiveQuery = if (info.skipEnglishTranslation) {
                query.trim()
            } else {
                BilingualQueryBridge.toClipPrompt(query)
            }
            var queryVec = textCompanionLookup?.embedQuery(spaceId, effectiveQuery)
            if (queryVec == null || queryVec.all { it == 0f }) {
                queryVec = textCompanionLookup?.embedQuery(spaceId, effectiveQuery)
            }
            if (queryVec == null || queryVec.all { it == 0f }) {
                anyCompanionEncodeFailed = true
                continue
            }
            val scan = vectorIndex.search(spaceId, queryVec, topK, minSimilarity)
            if (scan.scannedCount > 0) {
                anySpaceSucceeded = true
                totalCompanionScanned += scan.scannedCount
                if (firstSucceededSpaceId == null) {
                    firstSucceededSpaceId = spaceId
                }
            }
            resultsBySpace[spaceId] = scan.results.map {
                SearchResult(it.filePath, it.similarity, it.bestSegmentStartMs)
            }
        }

        val resolvedPrimaryDiag = primaryDiag?.let { diag ->
            if (diag.indexState == IndexState.SPACE_MISMATCH && dbSpaces.isEmpty()) {
                val active = semanticDao?.getActiveIndexMeta()
                if (active != null && active.spaceId in companionBySpace) {
                    diag.copy(indexState = IndexState.NOT_BUILT)
                } else {
                    diag
                }
            } else {
                diag
            }
        }

        val finalPrimaryDiag = when {
            resolvedPrimaryDiag != null -> resolvedPrimaryDiag
            anySpaceSucceeded -> SearchDiagnostics(
                results = emptyList(),
                queryEncoded = true,
                indexSize = totalCompanionScanned,
                indexState = IndexState.READY,
                spaceId = firstSucceededSpaceId ?: requestedSpace.spaceId,
            )
            anyCompanionEncodeFailed -> SearchDiagnostics(
                results = emptyList(),
                queryEncoded = false,
                indexSize = embeddingDao.getCount(),
                indexState = IndexState.READY,
                spaceId = requestedSpace.spaceId,
            )
            else -> {
                val diag = searchDetailed(query, topK, minSimilarity)
                if (diag.indexState == IndexState.SPACE_MISMATCH && dbSpaces.isEmpty()) {
                    val active = semanticDao?.getActiveIndexMeta()
                    if (active != null && active.spaceId in companionBySpace) {
                        diag.copy(indexState = IndexState.NOT_BUILT)
                    } else {
                        diag
                    }
                } else {
                    diag
                }
            }
        }
        MultiSpaceSearchResult(
            resultsBySpace = resultsBySpace,
            primaryDiagnostics = finalPrimaryDiag,
            anySpaceSucceeded = anySpaceSucceeded,
            anyCompanionEncodeFailed = anyCompanionEncodeFailed,
        )
    }

    /**
     * 查找与指定媒体文件语义最相似的其他文件（以图搜图）。
     *
     * @param filePath 参考媒体文件路径
     * @param topK 返回的最大结果数
     * @param excludeSelf 是否排除参考文件本身
     * @return 按相似度降序排列的结果列表
     */
    suspend fun findSimilar(
        filePath: String,
        topK: Int = DEFAULT_TOP_K,
        excludeSelf: Boolean = true,
    ): List<SearchResult> = findSimilarFromPersistedVectors(
        embeddingDao = embeddingDao,
        videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
        filePath = filePath,
        topK = topK,
        excludeSelf = excludeSelf,
        requestedSpaceId = requestedSpace.spaceId,
        vectorIndex = vectorIndex as? CompactQuantizedVectorIndex,
    )

    /**
     * 获取语义嵌入索引统计信息。
     */
    suspend fun getStats(): SemanticSearchStats = withContext(Dispatchers.IO) {
        SemanticSearchStats(
            totalEmbeddings = embeddingDao.getCountInSpace(requestedSpace.spaceId),
            modelVersion = modelVersion,
            embeddingDim = embeddingDim,
        )
    }

    /** 有界内存 SQ8 紧凑量化索引（5 万条向量内 <15ms），超界或 OOM 自动回退精确分页扫描。 */
    private val exactVectorIndex: VectorIndex = ExactPagedVectorIndex(
        embeddingDao = embeddingDao,
        pageSize = EMBEDDING_PAGE_SIZE,
        decode = ::deserialize,
        cosineSimilarity = ::cosineSimilarity,
        onInvalidEmbedding = { path, error ->
            safeLog("w", "嵌入不可用: $path", error)
        },
        videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
    )

    private val vectorIndex: VectorIndex = CompactQuantizedVectorIndex(
        embeddingDao = embeddingDao,
        fallback = exactVectorIndex,
        pageSize = EMBEDDING_PAGE_SIZE,
        onInvalidEmbedding = { path, error ->
            safeLog("w", "嵌入不可用: $path", error)
        },
        videoSegmentEmbeddingDao = videoSegmentEmbeddingDao,
    )

    /** 运行时只读取已物化 BLOB；legacy CSV 仅由维护 Worker 解码，避免静默混扫。 */
    private fun deserialize(embedding: com.renyxin.localalbum.data.db.entity.MediaEmbedding): FloatArray =
        EmbeddingCodec.decode(requireNotNull(embedding.embeddingBlob) { "向量 BLOB 尚未建立" })

    // ---- 通用向量编解码（与 Provider 无关，逗号分隔 Float 字符串） ----

    /**
     * 将向量序列化为逗号分隔的字符串（用于数据库存储）。
     */
    fun serialize(vec: FloatArray): String {
        require(vec.all { it.isFinite() }) { "语义向量包含非有限数值" }
        // 持久化格式必须与设备语言无关：部分 Locale 使用逗号作小数分隔符，
        // 会与本格式的元素分隔符冲突，导致之后出现维度错误或静默丢失结果。
        return vec.joinToString(",") { "%.6f".format(Locale.US, it) }
    }

    /**
     * 从逗号分隔的字符串反序列化为向量。
     *
     * 损坏数据不应被 mapNotNull 静默缩短，否则调用方只会看到难以定位的维度不匹配；
     * 遇到空值、非法数值或非有限数值时明确抛出异常，由搜索调用点隔离该条记录。
     */
    fun deserialize(str: String): FloatArray {
        return deserializeLegacyCsv(str)
    }

    /**
     * 计算两个向量的余弦相似度。
     */
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += (a[i] * b[i]).toDouble()
            normA += (a[i] * a[i]).toDouble()
            normB += (b[i] * b[i]).toDouble()
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 0) (dot / denom).toFloat() else 0f
    }
}

/**
 * 语义搜索索引统计信息。
 */
data class SemanticSearchStats(
    val totalEmbeddings: Int = 0,
    val modelVersion: Int = 0,
    val embeddingDim: Int = 0,
)
