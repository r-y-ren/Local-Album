package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.model.MediaType
import kotlin.math.roundToInt

data class ScoredCandidate(
    val filePath: String,
    val parentPath: String,
    val mediaType: MediaType,
    val perceptualHash: Long,
    val sceneType: String?,
    val userTagIds: Set<Long>,
    val score: Double,
    val isExploration: Boolean,
    val sourceChannel: String,
)

/**
 * 精选探索流的多样性重排器：
 * 1. 同目录 pHash 汉明距离 `<= 6` 连拍折叠，仅保留最高分代表图；
 * 2. 滑动窗口（最近 12 条）贪心 MMR 重排；
 * 3. 执行象限探索配额 `exploreRatio`、同目录连续上限 `maxConsecutiveDir`、以及 `ALL` 模式下视频均匀穿插。
 */
class MmrDiversityRanker {

    fun collapseBursts(
        candidates: List<ScoredCandidate>,
        maxHamming: Int = DEFAULT_BURST_MAX_HAMMING,
    ): List<ScoredCandidate> {
        if (candidates.size <= 1) return candidates
        val sorted = candidates.sortedWith(
            compareByDescending<ScoredCandidate> { it.score }.thenBy { it.filePath },
        )
        val keptByDir = HashMap<String, MutableList<ScoredCandidate>>()
        val kept = ArrayList<ScoredCandidate>(sorted.size)
        for (cand in sorted) {
            if (cand.perceptualHash != 0L) {
                val peers = keptByDir[cand.parentPath]
                val isBurstDup = peers != null && peers.any { peer ->
                    peer.perceptualHash != 0L &&
                        java.lang.Long.bitCount(peer.perceptualHash xor cand.perceptualHash) <= maxHamming
                }
                if (isBurstDup) continue
            }
            kept += cand
            keptByDir.getOrPut(cand.parentPath) { mutableListOf() } += cand
        }
        return kept
    }

    fun rank(
        candidates: List<ScoredCandidate>,
        params: QuadrantParams,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        videoInterleaveRatio: Float = DEFAULT_VIDEO_INTERLEAVE_RATIO,
        mediaFilter: DiscoveryMediaFilter = DiscoveryMediaFilter.ALL,
        similarityFn: (ScoredCandidate, ScoredCandidate) -> Float,
    ): List<ScoredCandidate> {
        if (candidates.isEmpty() || pageSize <= 0) return emptyList()
        val deduped = collapseBursts(candidates)
        val remaining = deduped.toMutableList()
        val selected = ArrayList<ScoredCandidate>(minOf(pageSize, remaining.size))

        val targetCount = minOf(pageSize, remaining.size)
        val targetExplore = (targetCount * params.exploreRatio).roundToInt().coerceIn(0, targetCount)
        val targetVideos = if (mediaFilter == DiscoveryMediaFilter.ALL) {
            minOf(
                remaining.count { it.mediaType == MediaType.VIDEO },
                (targetCount * videoInterleaveRatio).roundToInt(),
            )
        } else {
            0
        }
        val videoStep = if (targetVideos > 0) (targetCount.toFloat() / targetVideos).coerceAtLeast(2f) else Float.MAX_VALUE
        var selectedExplore = 0
        var selectedVideos = 0
        var lastDir: String? = null
        var dirStreak = 0

        val lambda = params.mmrLambda.toDouble().coerceIn(0.0, 1.0)

        for (slot in 0 until targetCount) {
            if (remaining.isEmpty()) break
            val windowStart = (selected.size - MMR_WINDOW_SIZE).coerceAtLeast(0)

            val wantVideo = targetVideos > 0 &&
                selectedVideos < targetVideos &&
                (slot + 1) >= ((selectedVideos + 1) * videoStep - 0.5f)
            val remainingSlots = targetCount - slot
            val exploreNeeded = targetExplore - selectedExplore
            val wantExplore = exploreNeeded > 0 &&
                (exploreNeeded >= remainingSlots || (selectedExplore.toFloat() / (slot + 1).coerceAtLeast(1)) < params.exploreRatio)

            fun pickBest(
                requireVideo: Boolean,
                requireExplore: Boolean,
                enforceDirCap: Boolean,
            ): ScoredCandidate? {
                var best: ScoredCandidate? = null
                var bestMmr = Double.NEGATIVE_INFINITY
                for (cand in remaining) {
                    if (requireVideo && cand.mediaType != MediaType.VIDEO) continue
                    if (requireExplore && !cand.isExploration) continue
                    if (enforceDirCap && cand.parentPath == lastDir && dirStreak >= params.maxConsecutiveDir) continue

                    var maxSim = 0.0
                    for (i in windowStart until selected.size) {
                        val s = similarityFn(cand, selected[i]).toDouble().coerceIn(0.0, 1.0)
                        if (s > maxSim) maxSim = s
                    }
                    val mmr = lambda * cand.score - (1.0 - lambda) * maxSim
                    if (mmr > bestMmr) {
                        bestMmr = mmr
                        best = cand
                    }
                }
                return best
            }

            val picked =
                (if (wantVideo) pickBest(requireVideo = true, requireExplore = wantExplore, enforceDirCap = true) else null)
                    ?: (if (wantVideo) pickBest(requireVideo = true, requireExplore = false, enforceDirCap = true) else null)
                    ?: (if (wantExplore) pickBest(requireVideo = false, requireExplore = true, enforceDirCap = true) else null)
                    ?: pickBest(requireVideo = false, requireExplore = false, enforceDirCap = true)
                    ?: (if (wantVideo) pickBest(requireVideo = true, requireExplore = false, enforceDirCap = false) else null)
                    ?: pickBest(requireVideo = false, requireExplore = false, enforceDirCap = false)
                    ?: break

            remaining.remove(picked)
            selected += picked
            if (picked.isExploration) selectedExplore++
            if (picked.mediaType == MediaType.VIDEO) selectedVideos++
            if (picked.parentPath == lastDir) {
                dirStreak++
            } else {
                lastDir = picked.parentPath
                dirStreak = 1
            }
        }
        return selected
    }

    companion object {
        const val DEFAULT_BURST_MAX_HAMMING = 6
        const val DEFAULT_PAGE_SIZE = 36
        const val DEFAULT_VIDEO_INTERLEAVE_RATIO = 0.18f
        const val MMR_WINDOW_SIZE = 12

        fun structuralSimilarity(
            a: ScoredCandidate,
            b: ScoredCandidate,
            hasSemanticVectors: Boolean,
        ): Float {
            var sim = 0f
            val sharedTag = a.userTagIds.isNotEmpty() && b.userTagIds.isNotEmpty() && a.userTagIds.any { it in b.userTagIds }
            if (hasSemanticVectors) {
                if (a.parentPath == b.parentPath) sim += 0.60f
                if (!a.sceneType.isNullOrBlank() && a.sceneType.equals(b.sceneType, ignoreCase = true)) sim += 0.25f
                if (sharedTag) sim += 0.15f
            } else {
                if (a.parentPath == b.parentPath) sim += 0.65f
                if (sharedTag) sim += 0.25f
                if (a.mediaType == b.mediaType) sim += 0.10f
            }
            return sim.coerceIn(0f, 1f)
        }
    }
}
