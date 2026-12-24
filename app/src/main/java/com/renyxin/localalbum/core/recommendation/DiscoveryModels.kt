package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.model.MediaItem
import java.time.Instant

/**
 * 顶部横向精选主题卡片模型，可一键转为 [Recommendation] 复用既有详情页。
 */
data class CuratedThemeCard(
    val id: String,
    val title: String,
    val subtitle: String,
    val category: RecommendationCategory,
    val items: List<MediaItem>,
    val badgeLabel: String? = null,
) {
    fun toRecommendation(): Recommendation {
        val start = items.minOfOrNull { it.capturedAt } ?: Instant.EPOCH
        val end = items.maxOfOrNull { it.capturedAt } ?: start
        return Recommendation(
            albumId = id,
            albumName = title,
            directoryPath = badgeLabel ?: category.displayName,
            windowStart = start,
            windowEnd = end,
            mediaItems = items,
            reason = subtitle,
            score = 1.0,
            category = category,
        )
    }
}

/**
 * 下方无限探索网格的单条媒体推荐项。
 */
data class DiscoveryFeedItem(
    val item: MediaItem,
    val score: Double,
    val sourceChannel: String,
    val isOfflineCached: Boolean = false,
)

/**
 * 精选推荐双区聚合 UI 状态。
 */
data class DiscoveryState(
    val themes: List<CuratedThemeCard> = emptyList(),
    val feed: List<DiscoveryFeedItem> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasMore: Boolean = true,
    val generation: Long = 0L,
    val refreshEpoch: Int = 0,
    val moodParams: QuadrantParams = RecommendationQuadrantPolicy.resolve(0f, 0f),
)

/**
 * 单次发现计算的输入配置快照。
 */
data class DiscoveryConfig(
    val x: Float = 0f,
    val y: Float = 0f,
    val hideUtilityMedia: Boolean = true,
    val mediaFilter: DiscoveryMediaFilter = DiscoveryMediaFilter.ALL,
    val allowOfflineCachedBrowse: Boolean = false,
    val hasOfflineExternalVolumes: Boolean = false,
    val enableSemanticSearch: Boolean = true,
    val showPeopleAlbums: Boolean = true,
)

/**
 * `RecommendationSnapshotStore` v2 持久化快照载荷（仅存路径与元数据）。
 */
data class DiscoverySnapshotV2(
    val x: Float,
    val y: Float,
    val mediaFilter: DiscoveryMediaFilter,
    val hideUtilityMedia: Boolean,
    val refreshEpoch: Int,
    val savedAtMs: Long,
    val themes: List<ThemeSnapshotEntry>,
    val feedPaths: List<String>,
) {
    data class ThemeSnapshotEntry(
        val id: String,
        val title: String,
        val subtitle: String,
        val category: RecommendationCategory,
        val badgeLabel: String?,
        val paths: List<String>,
    )
}
