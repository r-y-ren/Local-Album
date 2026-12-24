package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.analysis.RecommendationPreference
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 探索发现流媒体类型筛选。
 */
enum class DiscoveryMediaFilter(val persistedValue: Int) {
    ALL(0),
    PHOTO(1),
    VIDEO(2),
    ;

    companion object {
        fun fromPersistedValue(value: Int): DiscoveryMediaFilter =
            entries.firstOrNull { it.persistedValue == value } ?: ALL
    }
}

/**
 * 二维象限图对应的人类可读推荐心境状态。
 */
enum class QuadrantMood(
    val labelZh: String,
    val descriptionZh: String,
) {
    BALANCED("均衡探索", "兼顾你的兴趣与冷门发现"),
    DEEP_IMMERSION("深度沉浸", "锁定少数偏爱风格深入挖掘"),
    TASTE_MIX("品味拼盘", "多种偏爱风格穿插轮播"),
    THEME_BLINDBOX("主题盲盒", "随机抽 1~2 个冷门目录或主题集中看"),
    LIBRARY_ROAM("全库漫游", "跨目录跨风格大范围打捞未常看内容"),
}

/**
 * 由象限坐标 `(x, y)` 连续映射出的推荐算法超参数。
 *
 * - `x`: `-1f`（贴合品味）.. `+1f`（探索冷门）
 * - `y`: `-1f`（多元混搭）.. `+1f`（风格聚焦）
 */
data class QuadrantParams(
    val x: Float,
    val y: Float,
    val exploreRatio: Float,
    val wTaste: Float,
    val wExplore: Float,
    val wQuality: Float,
    val mmrLambda: Float,
    val maxFocusClusters: Int,
    val maxConsecutiveDir: Int,
    val ucbExplorationC: Float,
    val mood: QuadrantMood,
)

/**
 * 二维象限推荐偏好映射策略（零时间依赖，全本地确定性计算）。
 */
object RecommendationQuadrantPolicy {

    const val BALANCED_RADIUS = 0.22f
    const val BASE_QUALITY_WEIGHT = 0.20f

    fun resolve(x: Float, y: Float): QuadrantParams {
        val cx = if (x.isFinite()) x.coerceIn(-1f, 1f) else 0f
        val cy = if (y.isFinite()) y.coerceIn(-1f, 1f) else 0f
        val e = (cx + 1f) / 2f
        val f = (cy + 1f) / 2f

        val exploreRatio = 0.10f + 0.55f * e
        val wTaste = 0.60f * (1f - 0.65f * e)
        val wExplore = 0.12f + 0.43f * e
        val mmrLambda = 0.52f + 0.36f * f
        val maxFocusClusters = if (f >= 0.65f) {
            1 + ((1f - f) / 0.35f).toInt().coerceIn(0, 1)
        } else {
            6
        }
        val maxConsecutiveDir = when {
            f < 0.33f -> 1
            f < 0.67f -> 2
            else -> 4
        }
        val ucbExplorationC = 0.6f + 1.8f * e
        val mood = when {
            hypot(cx.toDouble(), cy.toDouble()).toFloat() < BALANCED_RADIUS -> QuadrantMood.BALANCED
            cx < 0f && cy >= 0f -> QuadrantMood.DEEP_IMMERSION
            cx < 0f && cy < 0f -> QuadrantMood.TASTE_MIX
            cx >= 0f && cy >= 0f -> QuadrantMood.THEME_BLINDBOX
            else -> QuadrantMood.LIBRARY_ROAM
        }
        return QuadrantParams(
            x = cx,
            y = cy,
            exploreRatio = exploreRatio,
            wTaste = wTaste,
            wExplore = wExplore,
            wQuality = BASE_QUALITY_WEIGHT,
            mmrLambda = mmrLambda,
            maxFocusClusters = maxFocusClusters,
            maxConsecutiveDir = maxConsecutiveDir,
            ucbExplorationC = ucbExplorationC,
            mood = mood,
        )
    }

    /** 旧版 5 档枚举偏好的一次性默认坐标映射。 */
    fun fromLegacyPreference(pref: RecommendationPreference): Pair<Float, Float> = when (pref) {
        RecommendationPreference.BALANCED -> 0f to 0f
        RecommendationPreference.QUALITY -> -0.3f to 0.2f
        RecommendationPreference.FAVORITES -> -0.8f to -0.2f
        RecommendationPreference.MEMORIES -> 0.4f to -0.3f
        RecommendationPreference.RECENT -> -0.2f to 0.4f
    }

    /** 用于 UI 状态条与象限面板的简洁中文比例文案。 */
    fun moodSummary(params: QuadrantParams): String {
        val explorePct = (params.exploreRatio * 100f).roundToInt().coerceIn(0, 100)
        val tastePct = (100 - explorePct).coerceIn(0, 100)
        return "${params.mood.labelZh} · ${tastePct}/${explorePct}"
    }

    fun moodDetail(params: QuadrantParams): String {
        val explorePct = (params.exploreRatio * 100f).roundToInt().coerceIn(0, 100)
        val tastePct = (100 - explorePct).coerceIn(0, 100)
        return "${params.mood.labelZh} · 约 ${tastePct}% 兴趣匹配 / ${explorePct}% 冷门挖掘"
    }
}
