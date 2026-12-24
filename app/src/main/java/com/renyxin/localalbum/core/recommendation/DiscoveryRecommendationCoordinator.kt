package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.search.cosineSimilarityUnitSafe
import com.renyxin.localalbum.data.db.dao.CustomAlbumDao
import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.MediaEngagementDao
import com.renyxin.localalbum.data.db.dao.SemanticDao
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.db.entity.MediaEngagementSignalEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 四阶段精选发现引擎协调器（替代主路径全表 `rebuildRecommendationPool` 与 `RecommendationFileRotator`）：
 * 1. 五路有界召回（短期会话相似 / 长期多兴趣中心 / 人物标签与视频专属路 / UCB1 冷门探索 / 离线已缓存缩略图桥接）
 * 2. 卫生过滤（回收站 / 损坏 / 180天不感兴趣 / 离线未缓存 / 可选实用图屏蔽 / 媒体类型筛选）
 * 3. 多信号精排（单空间标定余弦 or 多空间归一化 RRF + 新颖度与曝光冷却 + 中性画质 + 跨目录惊喜 + 负向排斥）
 * 4. pHash 连拍折叠 + 滑动窗口贪心 MMR 多样性重排 + 顶部 4~6 张主题卡组装
 *
 * 严格使用单调递增加 `generation` 保护并发象限拖拽与 `loadMore` 竞态，绝不让旧代次覆盖新状态。
 */
class DiscoveryRecommendationCoordinator(
    private val mediaDao: MediaDao,
    private val engagementDao: MediaEngagementDao,
    private val vectorTasteRetriever: VectorTasteRetriever = NoOpVectorTasteRetriever,
    private val semanticDao: SemanticDao? = null,
    private val userTagDao: UserTagDao? = null,
    private val customAlbumDao: CustomAlbumDao? = null,
    private val faceClusterDao: FaceClusterDao? = null,
    private val snapshotStore: RecommendationSnapshotStore? = null,
    private val ranker: MmrDiversityRanker = MmrDiversityRanker(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    private val stateMutex = Mutex()
    private val generationCounter = AtomicLong(0L)
    private val refreshEpochCounter = AtomicInteger(0)

    @Volatile
    private var currentState: DiscoveryState = DiscoveryState()
    private var sessionSeenPaths = LinkedHashSet<String>()
    private var cachedRankedRemainder = mutableListOf<DiscoveryFeedItem>()
    private var lastDislikedBackup: Pair<String, Pair<Int, DiscoveryFeedItem>>? = null

    fun snapshotState(): DiscoveryState = currentState

    fun invalidateAll() {
        generationCounter.incrementAndGet()
        vectorTasteRetriever.invalidate()
        synchronized(this) {
            sessionSeenPaths.clear()
            cachedRankedRemainder.clear()
            lastDislikedBackup = null
        }
        currentState = DiscoveryState(generation = generationCounter.get())
        snapshotStore?.clear()
    }

    fun removeDislikedFromCurrentState(filePath: String) {
        val state = currentState
        val idx = state.feed.indexOfFirst { it.item.filePath == filePath }
        if (idx >= 0) {
            lastDislikedBackup = filePath to (idx to state.feed[idx])
            val updated = state.feed.toMutableList().apply { removeAt(idx) }
            currentState = state.copy(feed = updated)
        }
        synchronized(this) {
            cachedRankedRemainder.removeAll { it.item.filePath == filePath }
        }
    }

    fun restoreUndislikedState(filePath: String) {
        val backup = lastDislikedBackup ?: return
        if (backup.first != filePath) return
        lastDislikedBackup = null
        val (idx, item) = backup.second
        val state = currentState
        if (state.feed.none { it.item.filePath == filePath }) {
            val updated = state.feed.toMutableList()
            updated.add(idx.coerceIn(0, updated.size), item)
            currentState = state.copy(feed = updated)
        }
    }

    suspend fun restoreSnapshot(config: DiscoveryConfig): DiscoveryState? = withContext(Dispatchers.IO) {
        val snap = snapshotStore?.loadDiscovery() ?: return@withContext null
        val allPaths = LinkedHashSet<String>(snap.feedPaths.size + snap.themes.sumOf { it.paths.size })
        allPaths += snap.feedPaths
        snap.themes.forEach { allPaths += it.paths }
        if (allPaths.isEmpty()) return@withContext null

        val entitiesByPath = loadLiveEntitiesChunked(allPaths)
        val eligibleOffline = if (config.allowOfflineCachedBrowse) {
            filterEligibleOfflineChunked(entitiesByPath.values.filter { !it.isOnline }.map { it.filePath })
        } else {
            emptySet()
        }
        val params = RecommendationQuadrantPolicy.resolve(config.x, config.y)
        val restoredFeed = snap.feedPaths.mapNotNull { path ->
            val entity = entitiesByPath[path] ?: return@mapNotNull null
            if (!entity.isOnline && path !in eligibleOffline) return@mapNotNull null
            DiscoveryFeedItem(
                item = entity.toMediaItem(),
                score = 0.5,
                sourceChannel = "snapshot",
                isOfflineCached = !entity.isOnline,
            )
        }
        val restoredThemes = snap.themes.mapNotNull { entry ->
            val items = entry.paths.mapNotNull { path ->
                val entity = entitiesByPath[path] ?: return@mapNotNull null
                if (!entity.isOnline && path !in eligibleOffline) return@mapNotNull null
                entity.toMediaItem()
            }
            if (items.isEmpty()) return@mapNotNull null
            CuratedThemeCard(
                id = entry.id,
                title = entry.title,
                subtitle = entry.subtitle,
                category = entry.category,
                items = items,
                badgeLabel = entry.badgeLabel,
            )
        }
        if (restoredFeed.isEmpty() && restoredThemes.isEmpty()) return@withContext null

        val gen = generationCounter.incrementAndGet()
        refreshEpochCounter.set(snap.refreshEpoch)
        val next = DiscoveryState(
            themes = restoredThemes,
            feed = restoredFeed,
            isLoading = false,
            isLoadingMore = false,
            hasMore = true,
            generation = gen,
            refreshEpoch = snap.refreshEpoch,
            moodParams = params,
        )
        stateMutex.withLock {
            if (generationCounter.get() != gen) return@withContext currentState
            synchronized(this@DiscoveryRecommendationCoordinator) {
                sessionSeenPaths.clear()
                restoredFeed.forEach { sessionSeenPaths += it.item.filePath }
                cachedRankedRemainder.clear()
            }
            currentState = next
        }
        next
    }

    suspend fun refresh(
        config: DiscoveryConfig,
        incrementEpoch: Boolean = false,
    ): DiscoveryState = withContext(Dispatchers.IO) {
        val gen = generationCounter.incrementAndGet()
        val epoch = if (incrementEpoch) refreshEpochCounter.incrementAndGet() else refreshEpochCounter.get()
        val params = RecommendationQuadrantPolicy.resolve(config.x, config.y)

        val built = buildDiscoveryBatch(
            config = config,
            params = params,
            epoch = epoch,
            excludePaths = emptySet(),
            includeThemes = true,
        )

        stateMutex.withLock {
            if (generationCounter.get() != gen) {
                return@withContext currentState
            }
            val firstPage = built.rankedFeed.take(PAGE_SIZE)
            val remainder = built.rankedFeed.drop(PAGE_SIZE)
            synchronized(this@DiscoveryRecommendationCoordinator) {
                sessionSeenPaths.clear()
                firstPage.forEach { sessionSeenPaths += it.item.filePath }
                cachedRankedRemainder.clear()
                cachedRankedRemainder.addAll(remainder)
            }
            val next = DiscoveryState(
                themes = built.themes,
                feed = firstPage,
                isLoading = false,
                isLoadingMore = false,
                hasMore = remainder.isNotEmpty() || firstPage.size >= PAGE_SIZE,
                generation = gen,
                refreshEpoch = epoch,
                moodParams = params,
            )
            currentState = next
            persistSnapshot(config, epoch, next)
            next
        }
    }

    suspend fun loadMore(config: DiscoveryConfig): DiscoveryState = withContext(Dispatchers.IO) {
        val startGen = generationCounter.get()
        val existingState = currentState
        val fromRemainder: List<DiscoveryFeedItem>
        val seenSnapshot: Set<String>
        synchronized(this@DiscoveryRecommendationCoordinator) {
            if (cachedRankedRemainder.size >= PAGE_SIZE) {
                fromRemainder = cachedRankedRemainder.take(PAGE_SIZE)
                cachedRankedRemainder.subList(0, fromRemainder.size).clear()
                fromRemainder.forEach { sessionSeenPaths += it.item.filePath }
                seenSnapshot = emptySet()
            } else {
                fromRemainder = emptyList()
                seenSnapshot = sessionSeenPaths.toSet()
            }
        }
        if (fromRemainder.isNotEmpty()) {
            return@withContext stateMutex.withLock {
                if (generationCounter.get() != startGen) return@withLock currentState
                val merged = existingState.feed + fromRemainder
                val next = existingState.copy(
                    feed = merged,
                    isLoadingMore = false,
                    hasMore = true,
                )
                currentState = next
                next
            }
        }

        val epoch = refreshEpochCounter.incrementAndGet()
        val params = RecommendationQuadrantPolicy.resolve(config.x, config.y)
        val built = buildDiscoveryBatch(
            config = config,
            params = params,
            epoch = epoch,
            excludePaths = seenSnapshot,
            includeThemes = false,
        )

        stateMutex.withLock {
            if (generationCounter.get() != startGen) {
                return@withLock currentState
            }
            val added = built.rankedFeed.filterNot { it.item.filePath in seenSnapshot }
            val pageItems = added.take(PAGE_SIZE)
            val remainder = added.drop(PAGE_SIZE)
            synchronized(this@DiscoveryRecommendationCoordinator) {
                pageItems.forEach { sessionSeenPaths += it.item.filePath }
                cachedRankedRemainder.clear()
                cachedRankedRemainder.addAll(remainder)
            }
            val next = currentState.copy(
                feed = currentState.feed + pageItems,
                isLoadingMore = false,
                hasMore = pageItems.isNotEmpty(),
                refreshEpoch = epoch,
                moodParams = params,
            )
            currentState = next
            next
        }
    }

    private data class BuiltBatch(
        val themes: List<CuratedThemeCard>,
        val rankedFeed: List<DiscoveryFeedItem>,
    )

    private suspend fun buildDiscoveryBatch(
        config: DiscoveryConfig,
        params: QuadrantParams,
        epoch: Int,
        excludePaths: Set<String>,
        includeThemes: Boolean,
    ): BuiltBatch {
        val now = clockMs()
        val mediaTypeSql = when (config.mediaFilter) {
            DiscoveryMediaFilter.ALL -> null
            DiscoveryMediaFilter.PHOTO -> MediaType.IMAGE.name
            DiscoveryMediaFilter.VIDEO -> MediaType.VIDEO.name
        }
        val dislikeCutoff = now - DISLIKE_TTL_MS
        val dislikedRows = engagementDao.getDislikedSince(dislikeCutoff, 256)
        val dislikedPaths = dislikedRows.mapTo(HashSet()) { it.filePath }

        val recentOpened = engagementDao.getRecentOpened(12)
        val strongImplicit = engagementDao.getStrongPositive(128)
        val favorites = mediaDao.getOnlineFavoritesForDiscovery(128)
        val customAlbumSeeds = mediaDao.getOnlineCustomAlbumSeeds(64)
        val taggedSeeds = mediaDao.getOnlineTaggedSeeds(64)

        val favoritePaths = favorites.mapTo(HashSet()) { it.filePath }
        val customAlbumSeedPaths = customAlbumSeeds.mapTo(HashSet()) { it.filePath }
        val taggedSeedPaths = taggedSeeds.mapTo(HashSet()) { it.filePath }

        val engagementByPath = HashMap<String, MediaEngagementSignalEntity>()
        recentOpened.forEach { engagementByPath[it.filePath] = it }
        strongImplicit.forEach { engagementByPath.putIfAbsent(it.filePath, it) }

        // 计算会话短期种子（24h 半衰期）与长期多兴趣种子（14d 半衰期 + 显式不衰减）
        val sessionSeeds = recentOpened
            .map { row ->
                val ageHours = ((now - row.lastOpenedAtMs).coerceAtLeast(0L)) / 3_600_000.0
                val raw = computeImplicitPositive(row)
                WeightedSeed(row.filePath, raw * exp(-LN2 * ageHours / 24.0))
            }
            .filter { it.weight > 0.05 }
            .sortedByDescending { it.weight }
            .take(if (params.y >= 0.30f) 1 else 3)

        val longTermWeights = LinkedHashMap<String, Double>()
        favoritePaths.forEach { longTermWeights[it] = (longTermWeights[it] ?: 0.0) + 3.0 }
        customAlbumSeedPaths.forEach { longTermWeights[it] = (longTermWeights[it] ?: 0.0) + 2.0 }
        taggedSeedPaths.forEach { longTermWeights[it] = (longTermWeights[it] ?: 0.0) + 1.5 }
        for (row in strongImplicit) {
            val ageDays = ((now - row.lastOpenedAtMs).coerceAtLeast(0L)) / 86_400_000.0
            val decayed = computeImplicitPositive(row) * exp(-LN2 * ageDays / 14.0)
            if (decayed > 0.05) {
                longTermWeights[row.filePath] = (longTermWeights[row.filePath] ?: 0.0) + decayed
            }
        }
        val longTermSeeds = longTermWeights.entries
            .map { WeightedSeed(it.key, min(it.value, 10.0)) }
            .sortedByDescending { it.weight }
            .take(128)

        val seedExclude = HashSet<String>(excludePaths.size + dislikedPaths.size + sessionSeeds.size)
        seedExclude += excludePaths
        seedExclude += dislikedPaths
        sessionSeeds.forEach { seedExclude += it.filePath }

        // ---- 路 1 & 路 2: 多兴趣向量召回（仅 full / enableSemanticSearch） ----
        val vectorResp = if (config.enableSemanticSearch) {
            vectorTasteRetriever.retrieve(
                VectorTasteRequest(
                    sessionSeeds = sessionSeeds,
                    longTermSeeds = longTermSeeds,
                    dislikedPaths = dislikedRows.map { it.filePath }.take(16),
                    maxFocusClusters = params.maxFocusClusters,
                    sessionTopK = 80,
                    interestTopK = 120,
                    excludedPaths = seedExclude,
                ),
            )
        } else {
            VectorTasteResponse()
        }

        // 候选池：path -> (entity, sourceChannel, isExploration)
        data class RawCandidate(
            val entity: MediaEntity,
            val channel: String,
            val isExploration: Boolean,
        )
        val candidateMap = LinkedHashMap<String, RawCandidate>(450)

        fun addCandidate(entity: MediaEntity, channel: String, isExploration: Boolean) {
            val p = entity.filePath
            if (p in excludePaths || p in dislikedPaths) return
            if (entity.isTrashed || entity.isCorrupted) return
            val existing = candidateMap[p]
            if (existing == null) {
                candidateMap[p] = RawCandidate(entity, channel, isExploration)
            } else if (existing.isExploration && !isExploration) {
                // 兴趣命中优先级高于纯探索标记
                candidateMap[p] = RawCandidate(entity, channel, false)
            }
        }

        // 回查向量召回实体
        val vectorHitPaths = (vectorResp.sessionSimByPath.keys + vectorResp.interestSimByPath.keys).distinct()
        if (vectorHitPaths.isNotEmpty()) {
            val entities = loadLiveEntitiesChunked(vectorHitPaths)
            for (path in vectorResp.sessionSimByPath.keys) {
                val e = entities[path] ?: continue
                if (e.isOnline) addCandidate(e, CHANNEL_SESSION, false)
            }
            for (path in vectorResp.interestSimByPath.keys) {
                val e = entities[path] ?: continue
                if (e.isOnline) addCandidate(e, CHANNEL_INTEREST, false)
            }
        }

        // ---- 路 3: 实体/标签/人物与视频专属路 ----
        val videoCandidates = if (config.mediaFilter != DiscoveryMediaFilter.PHOTO) {
            mediaDao.getTopQualityOnlineCandidates(MediaType.VIDEO.name, 40)
        } else {
            emptyList()
        }
        videoCandidates.forEach { addCandidate(it, CHANNEL_VIDEO, false) }

        val seedTagIds = if (userTagDao != null && (favoritePaths.isNotEmpty() || taggedSeedPaths.isNotEmpty())) {
            val seedPaths = (favoritePaths + taggedSeedPaths).take(100)
            userTagDao.getTagPairsForFiles(seedPaths).map { it.tagId }.distinct().take(20)
        } else {
            emptyList()
        }
        if (seedTagIds.isNotEmpty()) {
            mediaDao.getOnlineCandidatesByTagIds(seedTagIds, mediaTypeSql, 40)
                .forEach { addCandidate(it, CHANNEL_TAG, false) }
        }

        val topFaceClusterIds = if (config.showPeopleAlbums) {
            (favorites + recentOpened.mapNotNull { candidateMap[it.filePath]?.entity })
                .mapNotNull { it.faceClusterId?.takeIf(String::isNotBlank) }
                .groupingBy { it }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
                .take(3)
                .map { it.key }
        } else {
            emptyList()
        }
        if (topFaceClusterIds.isNotEmpty()) {
            mediaDao.getOnlineCandidatesByFaceClusters(topFaceClusterIds, mediaTypeSql, 40)
                .forEach { addCandidate(it, CHANNEL_PEOPLE, false) }
        }

        // ---- 路 4: UCB1 冷门目录探索与无向量新文件补齐 ----
        val dirSummaries = engagementDao.getDirectoryEngagementSummaries()
            .filter { !it.directoryPath.startsWith("ext://") || !config.hasOfflineExternalVolumes || it.mediaCount > 0 }
        val totalDirExposures = dirSummaries.sumOf { it.totalExposures }.coerceAtLeast(1L).toDouble()
        val ucbRankedDirs = dirSummaries
            .map { d ->
                val expCount = d.totalExposures.toDouble()
                val opens = d.totalOpens.toDouble()
                val exploit = (opens + 0.5) / (expCount + 2.0)
                val exploreBonus = params.ucbExplorationC * sqrt(ln(totalDirExposures + 2.0) / (expCount + 1.0))
                val tie = deterministicHash01(d.directoryPath, epoch) * 0.05
                d to (exploit + exploreBonus + tie)
            }
            .sortedByDescending { it.second }

        val blindBoxMode = params.mood == QuadrantMood.THEME_BLINDBOX
        val pickedDirs = if (blindBoxMode) {
            ucbRankedDirs.take(2).map { it.first.directoryPath }
        } else {
            val pool = ucbRankedDirs.take(20).map { it.first.directoryPath }
            if (pool.size <= 6) {
                pool
            } else {
                val start = ((epoch * 3) % pool.size + pool.size) % pool.size
                (0 until 8).map { pool[(start + it) % pool.size] }
            }
        }
        if (pickedDirs.isNotEmpty()) {
            val dirOffset = if (blindBoxMode) 0 else (epoch % 3) * 10
            val dirLimit = if (blindBoxMode) 100 else 90
            mediaDao.getOnlineCandidatesForDirectories(pickedDirs, mediaTypeSql, dirOffset, dirLimit)
                .forEach { addCandidate(it, CHANNEL_EXPLORE, true) }
            if (dirOffset > 0 && candidateMap.size < 120) {
                mediaDao.getOnlineCandidatesForDirectories(pickedDirs, mediaTypeSql, 0, dirLimit)
                    .forEach { addCandidate(it, CHANNEL_EXPLORE, true) }
            }
        }

        // 高画质冷启动兜底（保证新库/空偏好也有丰富内容）
        if (candidateMap.size < 160) {
            mediaDao.getTopQualityOnlineCandidates(mediaTypeSql, 160)
                .forEach { addCandidate(it, CHANNEL_QUALITY, true) }
        }

        // 未建语义向量的新文件长尾覆盖
        val activeSpaceId = vectorResp.activeSpaceIds.firstOrNull()
        if (config.enableSemanticSearch && activeSpaceId != null) {
            mediaDao.getOnlineCandidatesMissingEmbeddings(activeSpaceId, mediaTypeSql, 30)
                .forEach { addCandidate(it, CHANNEL_UNINDEXED, true) }
        }

        // ---- 路 5: 离线已缓存缩略图桥接（仅开启离线外部浏览时激活） ----
        val offlineCachedEntities = if (config.allowOfflineCachedBrowse && config.hasOfflineExternalVolumes) {
            mediaDao.getOfflineCachedThumbCandidates(mediaTypeSql, 120)
        } else {
            emptyList()
        }
        val offlineCachedPaths = offlineCachedEntities.mapTo(HashSet()) { it.filePath }
        offlineCachedEntities.forEach { addCandidate(it, CHANNEL_OFFLINE_CACHED, true) }

        // ---- 批量读取候选的互动记录与显式保护集 ----
        val allCandPaths = candidateMap.keys.toList()
        if (allCandPaths.isNotEmpty()) {
            allCandPaths.chunked(500).forEach { chunk ->
                engagementDao.getByFilePaths(chunk).forEach { row ->
                    engagementByPath[row.filePath] = row
                }
            }
        }
        val candTagIdsByPath = HashMap<String, MutableSet<Long>>()
        if (userTagDao != null && allCandPaths.isNotEmpty()) {
            allCandPaths.chunked(500).forEach { chunk ->
                userTagDao.getTagPairsForFiles(chunk).forEach { pair ->
                    candTagIdsByPath.getOrPut(pair.filePath) { mutableSetOf() } += pair.tagId
                }
            }
        }
        val protectedUtilityPaths = HashSet<String>()
        protectedUtilityPaths += favoritePaths
        protectedUtilityPaths += candTagIdsByPath.keys
        if (customAlbumDao != null && allCandPaths.isNotEmpty()) {
            allCandPaths.chunked(500).forEach { chunk ->
                customAlbumDao.getMembershipsForFiles(chunk).forEach { m ->
                    protectedUtilityPaths += m.filePath
                }
            }
        }

        // ---- 阶段 2: 卫生过滤 ----
        val eligible = candidateMap.values.filter { rc ->
            val e = rc.entity
            if (e.isTrashed || e.isCorrupted || e.filePath in dislikedPaths) return@filter false
            if (!e.isOnline && e.filePath !in offlineCachedPaths) return@filter false
            if (config.mediaFilter == DiscoveryMediaFilter.PHOTO && e.mediaType != MediaType.IMAGE) return@filter false
            if (config.mediaFilter == DiscoveryMediaFilter.VIDEO && e.mediaType != MediaType.VIDEO) return@filter false
            if (config.hideUtilityMedia && isUtilityMedia(e) && e.filePath !in protectedUtilityPaths) return@filter false
            true
        }

        // ---- 阶段 3: 多信号精排（含 <18 条时自动放宽曝光冷却） ----
        val relaxCooldown = eligible.size < MIN_ELIGIBLE_BEFORE_RELAX ||
            eligible.count { (engagementByPath[it.entity.filePath]?.exposureCount ?: 0) == 0 } < MIN_ELIGIBLE_BEFORE_RELAX

        val favDirs = favorites.mapTo(HashSet()) { it.parentPath }
        val scoredList = eligible.map { rc ->
            val e = rc.entity
            val eng = engagementByPath[e.filePath]
            val tagIds = candTagIdsByPath[e.filePath].orEmpty()

            val tasteScore = if (config.enableSemanticSearch && vectorResp.activeSpaceIds.isNotEmpty()) {
                val s = vectorResp.sessionSimByPath[e.filePath] ?: 0f
                val i = vectorResp.interestSimByPath[e.filePath] ?: 0f
                val base = maxOf(s, i * 0.95f).toDouble()
                val boost = if (e.isFavorite || tagIds.isNotEmpty() || e.faceClusterId in topFaceClusterIds) 0.08 else 0.0
                (base + boost).coerceIn(0.0, 1.0)
            } else {
                // Lite 无语义向量降级启发式
                when {
                    tagIds.any { it in seedTagIds } -> 0.85
                    e.parentPath in favDirs -> 0.72
                    e.isFavorite -> 0.90
                    rc.channel == CHANNEL_VIDEO -> 0.60
                    else -> 0.25
                }
            }

            val noveltyScore = computeNoveltyScore(eng, now, rc.isExploration, relaxCooldown)
            val qualityNorm = if (e.qualityScore > 0f) e.qualityScore.toDouble().coerceIn(0.0, 1.0) else NEUTRAL_QUALITY
            val negPenalty = (vectorResp.negativePenaltyByPath[e.filePath] ?: 0f).toDouble()
            val seedDir = vectorResp.sessionSeedDirByPath[e.filePath]
            val serendipityBonus = if (seedDir != null && seedDir != e.parentPath) 0.06 else 0.0
            val tieBreaker = deterministicHash01(e.filePath, epoch) * 0.03

            val total = (params.wTaste * tasteScore) +
                (params.wExplore * noveltyScore) +
                (params.wQuality * qualityNorm) +
                serendipityBonus +
                tieBreaker -
                negPenalty

            val sc = ScoredCandidate(
                filePath = e.filePath,
                parentPath = e.parentPath,
                mediaType = e.mediaType,
                perceptualHash = e.perceptualHash,
                sceneType = e.sceneType,
                userTagIds = tagIds,
                score = total,
                isExploration = rc.isExploration,
                sourceChannel = rc.channel,
            )
            sc to e
        }.sortedByDescending { it.first.score }

        val entityByPath = scoredList.associate { it.first.filePath to it.second }
        val scoredOnly = scoredList.map { it.first }
        val scoreByPath = scoredOnly.associateBy { it.filePath }

        // ---- 阶段 4: MMR 多样性重排 ----
        val mmrVectors = vectorResp.candidateVectorsBySpace
        val rankedScored = ranker.rank(
            candidates = scoredOnly,
            params = params,
            pageSize = MAX_POOL_RETURN,
            mediaFilter = config.mediaFilter,
        ) { a, b ->
            var bestVecSim: Float? = null
            if (mmrVectors.isNotEmpty()) {
                for (spaceMap in mmrVectors.values) {
                    val va = spaceMap[a.filePath] ?: continue
                    val vb = spaceMap[b.filePath] ?: continue
                    if (va.size == vb.size) {
                        val s = cosineSimilarityUnitSafe(va, vb).coerceIn(0f, 1f)
                        if (bestVecSim == null || s > bestVecSim) bestVecSim = s
                    }
                }
            }
            bestVecSim ?: MmrDiversityRanker.structuralSimilarity(
                a = a,
                b = b,
                hasSemanticVectors = config.enableSemanticSearch && mmrVectors.isNotEmpty(),
            )
        }

        val feedItems = rankedScored.mapNotNull { sc ->
            val entity = entityByPath[sc.filePath] ?: return@mapNotNull null
            DiscoveryFeedItem(
                item = entity.toMediaItem(),
                score = sc.score,
                sourceChannel = sc.sourceChannel,
                isOfflineCached = !entity.isOnline,
            )
        }

        val themes = if (includeThemes) {
            buildThemeCards(
                config = config,
                params = params,
                vectorResp = vectorResp,
                sessionSeeds = sessionSeeds,
                scoreByPath = scoreByPath,
                entityByPath = entityByPath,
                favoritePaths = favoritePaths,
                dislikedPaths = dislikedPaths,
                protectedUtilityPaths = protectedUtilityPaths,
                videoCandidates = videoCandidates,
                topFaceClusterIds = topFaceClusterIds,
                pickedDirs = pickedDirs,
                offlineCachedPaths = offlineCachedPaths,
                now = now,
            )
        } else {
            emptyList()
        }

        return BuiltBatch(themes = themes, rankedFeed = feedItems)
    }

    private suspend fun buildThemeCards(
        config: DiscoveryConfig,
        params: QuadrantParams,
        vectorResp: VectorTasteResponse,
        sessionSeeds: List<WeightedSeed>,
        scoreByPath: Map<String, ScoredCandidate>,
        entityByPath: Map<String, MediaEntity>,
        favoritePaths: Set<String>,
        dislikedPaths: Set<String>,
        protectedUtilityPaths: Set<String>,
        videoCandidates: List<MediaEntity>,
        topFaceClusterIds: List<String>,
        pickedDirs: List<String>,
        offlineCachedPaths: Set<String>,
        now: Long,
    ): List<CuratedThemeCard> {
        val cards = mutableListOf<CuratedThemeCard>()

        fun eligibleItems(entities: List<MediaEntity>): List<MediaItem> = entities
            .distinctBy { it.filePath }
            .filter { e ->
                !e.isTrashed && !e.isCorrupted && e.filePath !in dislikedPaths &&
                    (e.isOnline || e.filePath in offlineCachedPaths) &&
                    (!config.hideUtilityMedia || !isUtilityMedia(e) || e.filePath in protectedUtilityPaths)
            }
            .take(THEME_ITEM_LIMIT)
            .map { it.toMediaItem() }

        // 1. 品味挖宝 (Full)
        if (config.enableSemanticSearch && vectorResp.interestSimByPath.isNotEmpty()) {
            val tasteEntities = vectorResp.interestSimByPath.entries
                .sortedByDescending { it.value }
                .mapNotNull { entityByPath[it.key] }
                .filterNot { it.filePath in favoritePaths }
            val items = eligibleItems(tasteEntities)
            if (items.size >= MIN_THEME_SIZE) {
                cards += CuratedThemeCard(
                    id = "theme-taste-discovery",
                    title = "品味挖宝",
                    subtitle = "基于你的收藏与偏好挖掘 ${items.size} 项佳作",
                    category = RecommendationCategory.TASTE_DISCOVERY,
                    items = items,
                    badgeLabel = "品味挖宝",
                )
            }
        }

        // 2. 相似延展 (Full)
        if (config.enableSemanticSearch && vectorResp.sessionSimByPath.isNotEmpty() && sessionSeeds.isNotEmpty()) {
            val seedName = sessionSeeds.first().filePath.substringAfterLast('/').substringBeforeLast('.').take(12)
            val simEntities = vectorResp.sessionSimByPath.entries
                .sortedByDescending { it.value }
                .mapNotNull { entityByPath[it.key] }
            val items = eligibleItems(simEntities)
            if (items.size >= MIN_THEME_SIZE) {
                cards += CuratedThemeCard(
                    id = "theme-session-similar",
                    title = "与「$seedName」相近",
                    subtitle = "跨目录风格延展 · ${items.size} 项",
                    category = RecommendationCategory.SESSION_SIMILAR,
                    items = items,
                    badgeLabel = "相似延展",
                )
            }
        }

        // 3. 视频遗珠 (Full & Lite)
        val vidItems = eligibleItems(videoCandidates)
        if (vidItems.size >= MIN_VIDEO_THEME_SIZE) {
            cards += CuratedThemeCard(
                id = "theme-video-discovery",
                title = "视频遗珠",
                subtitle = "${vidItems.size} 段待重温高质视频",
                category = RecommendationCategory.VIDEO_DISCOVERY,
                items = vidItems,
                badgeLabel = "视频遗珠",
            )
        }

        // 4. 人物精选 (Full only)
        if (config.showPeopleAlbums && topFaceClusterIds.isNotEmpty()) {
            val cid = topFaceClusterIds.first()
            val personName = faceClusterDao?.latestPersonName(cid)?.takeIf { it.isNotBlank() } ?: "人物"
            val personEntities = mediaDao.getOnlineCandidatesByFaceClusters(listOf(cid), null, 30)
            val items = eligibleItems(personEntities)
            if (items.size >= MIN_THEME_SIZE) {
                cards += CuratedThemeCard(
                    id = "theme-people-$cid",
                    title = "${personName}精选",
                    subtitle = "低曝光优质照片 · ${items.size} 项",
                    category = RecommendationCategory.PEOPLE_SPOTLIGHT,
                    items = items,
                    badgeLabel = "人物精选",
                )
            }
        }

        // 5. 语义微主题 / 主题盲盒
        var clusterAdded = false
        if (config.enableSemanticSearch && semanticDao != null) {
            val activeMeta = semanticDao.getActiveIndexMeta()
            val gen = activeMeta?.let { semanticDao.getActiveClusterGeneration(it.spaceId) }
            if (activeMeta != null && gen != null) {
                val clusters = semanticDao.getClusters(activeMeta.spaceId, gen.generation)
                val targetCluster = if (params.mood == QuadrantMood.THEME_BLINDBOX) clusters.lastOrNull() else clusters.firstOrNull()
                if (targetCluster != null) {
                    val paths = semanticDao.getClusterMembers(activeMeta.spaceId, gen.generation, targetCluster.clusterId, 24)
                        .map { it.filePath }
                    val entities = loadLiveEntitiesChunked(paths).values.toList()
                    val items = eligibleItems(entities)
                    if (items.size >= MIN_THEME_SIZE) {
                        cards += CuratedThemeCard(
                            id = "theme-cluster-${targetCluster.clusterId}",
                            title = targetCluster.title,
                            subtitle = "语义聚合 · ${targetCluster.memberCount} 项",
                            category = if (params.mood == QuadrantMood.THEME_BLINDBOX) {
                                RecommendationCategory.COLD_EXPLORE
                            } else {
                                RecommendationCategory.SEMANTIC_CLUSTER
                            },
                            items = items,
                            badgeLabel = if (params.mood == QuadrantMood.THEME_BLINDBOX) "主题盲盒" else "主题精选",
                        )
                        clusterAdded = true
                    }
                }
            }
        }
        if (!clusterAdded && pickedDirs.isNotEmpty()) {
            val coldDir = pickedDirs.first()
            val dirName = coldDir.substringAfterLast('/').ifBlank { "冷门角落" }
            val dirEntities = mediaDao.getOnlineCandidatesForDirectories(listOf(coldDir), null, 0, 24)
            val items = eligibleItems(dirEntities)
            if (items.size >= MIN_THEME_SIZE) {
                cards += CuratedThemeCard(
                    id = "theme-cold-${coldDir.hashCode()}",
                    title = "冷门角落 · $dirName",
                    subtitle = "好久没逛的目录 · ${items.size} 项",
                    category = RecommendationCategory.COLD_EXPLORE,
                    items = items,
                    badgeLabel = "主题盲盒",
                )
            }
        }

        // 6. 往日切片（可选，仅在存在往年同月有效照片且 >=5 张时出现，绝不绑定 Y 轴）
        val today = Instant.ofEpochMilli(now).atZone(zoneId).toLocalDate()
        val lastYearMonthStart = LocalDate.of(today.year - 1, today.monthValue, 1)
            .atStartOfDay(zoneId).toInstant().toEpochMilli()
        val lastYearMonthEnd = LocalDate.of(today.year - 1, today.monthValue, 1)
            .plusMonths(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
        val memories = mediaDao.getOnlineCandidatesInTimeRange(lastYearMonthStart, lastYearMonthEnd, 24)
        val memItems = eligibleItems(memories)
        if (memItems.size >= MIN_THEME_SIZE) {
            cards += CuratedThemeCard(
                id = "theme-memories-${today.year - 1}-${today.monthValue}",
                title = "去年今日",
                subtitle = "${today.year - 1} 年 ${today.monthValue} 月 · ${memItems.size} 项",
                category = RecommendationCategory.MEMORIES_SLICE,
                items = memItems,
                badgeLabel = "往日切片",
            )
        }

        return cards.take(MAX_THEMES)
    }

    private fun computeImplicitPositive(row: MediaEngagementSignalEntity): Double {
        var score = 0.0
        if (row.openCount > 0) score += 0.4 * min(row.openCount, 3)
        if (row.totalDwellMs >= 3_000L) score += 1.5 * min(row.totalDwellMs / 15_000.0, 2.0)
        if (row.zoomCount > 0) score += 0.8
        if (row.maxVideoWatchRatio >= 0.30f) score += 1.8 * row.maxVideoWatchRatio.coerceIn(0.30f, 1.0f)
        if (row.findSimilarCount > 0) score += 1.6
        return score
    }

    private fun computeNoveltyScore(
        eng: MediaEngagementSignalEntity?,
        now: Long,
        isExploration: Boolean,
        relaxCooldown: Boolean,
    ): Double {
        if (eng == null || eng.exposureCount == 0) {
            return if (isExploration) 0.90 else 0.78
        }
        var novelty = exp(-0.35 * eng.exposureCount)
        if (!relaxCooldown) {
            val expAgeMs = (now - eng.lastExposedAtMs).coerceAtLeast(0L)
            novelty *= when {
                expAgeMs < 86_400_000L -> 0.20
                expAgeMs < 7L * 86_400_000L -> 0.55
                expAgeMs < 14L * 86_400_000L -> 0.80
                else -> 1.0
            }
            if (eng.lastOpenedAtMs > 0L && (now - eng.lastOpenedAtMs) < 72L * 3_600_000L) {
                novelty *= 0.40
            }
        }
        if (isExploration && eng.exposureCount == 0) {
            novelty = maxOf(novelty, 0.85)
        }
        return novelty.coerceIn(0.0, 1.0)
    }

    private fun isUtilityMedia(entity: MediaEntity): Boolean {
        val s = entity.sceneType?.lowercase()
        val d = entity.mediaDomain?.lowercase()
        if (s in UTILITY_SCENES || d in UTILITY_SCENES) return true
        val dir = entity.parentPath.lowercase()
        return dir.endsWith("/screenshots") || dir.contains("/screenshots/") || dir.endsWith("/screenshot")
    }

    private suspend fun loadLiveEntitiesChunked(paths: Collection<String>): Map<String, MediaEntity> {
        val unique = paths.distinct()
        val map = HashMap<String, MediaEntity>(unique.size)
        unique.chunked(500).forEach { chunk ->
            mediaDao.getLiveEntitiesForDiscovery(chunk).forEach { map[it.filePath] = it }
        }
        return map
    }

    private suspend fun filterEligibleOfflineChunked(paths: Collection<String>): Set<String> {
        if (paths.isEmpty()) return emptySet()
        val result = HashSet<String>()
        paths.distinct().chunked(500).forEach { chunk ->
            result += mediaDao.filterEligibleOfflineCachedPaths(chunk)
        }
        return result
    }

    private fun persistSnapshot(config: DiscoveryConfig, epoch: Int, state: DiscoveryState) {
        val store = snapshotStore ?: return
        store.saveDiscovery(
            DiscoverySnapshotV2(
                x = config.x,
                y = config.y,
                mediaFilter = config.mediaFilter,
                hideUtilityMedia = config.hideUtilityMedia,
                refreshEpoch = epoch,
                savedAtMs = clockMs(),
                themes = state.themes.map { card ->
                    DiscoverySnapshotV2.ThemeSnapshotEntry(
                        id = card.id,
                        title = card.title,
                        subtitle = card.subtitle,
                        category = card.category,
                        badgeLabel = card.badgeLabel,
                        paths = card.items.map { it.filePath },
                    )
                },
                feedPaths = state.feed.take(108).map { it.item.filePath },
            ),
        )
    }

    private fun deterministicHash01(path: String, epoch: Int): Double {
        var h = -0x340d631b7bdddcdbL xor epoch.toLong()
        for (b in path.toByteArray(Charsets.UTF_8)) {
            h = (h xor (b.toLong() and 0xFFL)) * 0x100000001b3L
        }
        return ((h xor (h ushr 32)) and 0xFFFFL).toDouble() / 65535.0
    }

    private fun MediaEntity.toMediaItem(): MediaItem = MediaItem(
        id = UUID.nameUUIDFromBytes(filePath.toByteArray(Charsets.UTF_8)).toString(),
        filePath = filePath,
        fileName = fileName,
        type = mediaType,
        capturedAt = Instant.ofEpochMilli(capturedAtMs),
        modifiedAt = Instant.ofEpochMilli(modifiedAtMs),
        fileSize = fileSize,
        width = width,
        height = height,
        durationMs = durationMs,
        latitude = latitude,
        longitude = longitude,
        isFavorite = isFavorite,
        sceneType = sceneType,
        qualityScore = qualityScore,
        thumbnailPath = thumbnailPath,
        mediaDomain = mediaDomain,
        aiLabels = aiLabels?.split(',')?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty(),
        isOnline = isOnline,
    )

    companion object {
        const val PAGE_SIZE = 36
        const val MAX_POOL_RETURN = 144
        const val MAX_THEMES = 6
        const val THEME_ITEM_LIMIT = 20
        const val MIN_THEME_SIZE = 3
        const val MIN_VIDEO_THEME_SIZE = 2
        const val MIN_ELIGIBLE_BEFORE_RELAX = 18
        const val NEUTRAL_QUALITY = 0.5
        const val DISLIKE_TTL_MS = 180L * 86_400_000L
        private const val LN2 = 0.6931471805599453
        private val UTILITY_SCENES = setOf("screenshot", "document", "whiteboard")

        const val CHANNEL_SESSION = "session"
        const val CHANNEL_INTEREST = "interest"
        const val CHANNEL_VIDEO = "video"
        const val CHANNEL_TAG = "tag"
        const val CHANNEL_PEOPLE = "people"
        const val CHANNEL_EXPLORE = "explore"
        const val CHANNEL_QUALITY = "quality"
        const val CHANNEL_UNINDEXED = "unindexed"
        const val CHANNEL_OFFLINE_CACHED = "offline_cached"
    }
}
