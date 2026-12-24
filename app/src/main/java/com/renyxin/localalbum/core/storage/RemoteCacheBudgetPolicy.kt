package com.renyxin.localalbum.core.storage

import kotlin.math.roundToInt

enum class RemoteCacheWay {
    THUMBS,
    ORIGINALS,
    VIDEO,
}

/**
 * Three-way percentage split for remote L2 cache (`thumbs / originals / video`).
 * All public operations guarantee individual bounds and an exact sum of `100`.
 */
data class RemoteCacheRatios(
    val thumbPercent: Int = DEFAULT_THUMB_PERCENT,
    val originalPercent: Int = DEFAULT_ORIGINAL_PERCENT,
    val videoPercent: Int = DEFAULT_VIDEO_PERCENT,
) {
    fun normalized(): RemoteCacheRatios {
        val t0 = thumbPercent.coerceIn(THUMB_MIN, THUMB_MAX)
        val o0 = originalPercent.coerceIn(ORIGINAL_MIN, ORIGINAL_MAX)
        val v0 = videoPercent.coerceIn(VIDEO_MIN, VIDEO_MAX)
        if (t0 + o0 + v0 == 100) {
            return RemoteCacheRatios(t0, o0, v0)
        }
        val arr = intArrayOf(t0, o0, v0)
        val mins = intArrayOf(THUMB_MIN, ORIGINAL_MIN, VIDEO_MIN)
        val maxs = intArrayOf(THUMB_MAX, ORIGINAL_MAX, VIDEO_MAX)
        rebalanceToSum100(arr, mins, maxs, fixedIndex = -1)
        return RemoteCacheRatios(arr[0], arr[1], arr[2])
    }

    /**
     * Moves [way] to [newPercent] (clamped to its bounds) and proportionally redistributes
     * the remaining percentage across the other two ways inside their bounds so the sum is 100.
     */
    fun adjust(way: RemoteCacheWay, newPercent: Int): RemoteCacheRatios {
        val base = normalized()
        val arr = intArrayOf(base.thumbPercent, base.originalPercent, base.videoPercent)
        val mins = intArrayOf(THUMB_MIN, ORIGINAL_MIN, VIDEO_MIN)
        val maxs = intArrayOf(THUMB_MAX, ORIGINAL_MAX, VIDEO_MAX)
        val fixedIdx = when (way) {
            RemoteCacheWay.THUMBS -> 0
            RemoteCacheWay.ORIGINALS -> 1
            RemoteCacheWay.VIDEO -> 2
        }
        val target = newPercent.coerceIn(mins[fixedIdx], maxs[fixedIdx])
        val others = (0..2).filter { it != fixedIdx }
        val otherMinSum = others.sumOf { mins[it] }
        val otherMaxSum = others.sumOf { maxs[it] }
        val effectiveFixed = target.coerceIn(100 - otherMaxSum, 100 - otherMinSum)
        arr[fixedIdx] = effectiveFixed

        val targetOtherSum = 100 - effectiveFixed
        val currentOtherSum = others.sumOf { arr[it] }
        if (currentOtherSum > 0) {
            val first = others[0]
            val second = others[1]
            val rawFirst = ((arr[first].toDouble() / currentOtherSum.toDouble()) * targetOtherSum).roundToInt()
            val minFirst = maxOf(mins[first], targetOtherSum - maxs[second])
            val maxFirst = minOf(maxs[first], targetOtherSum - mins[second])
            arr[first] = rawFirst.coerceIn(minFirst, maxFirst)
            arr[second] = targetOtherSum - arr[first]
        } else {
            val first = others[0]
            val second = others[1]
            val minFirst = maxOf(mins[first], targetOtherSum - maxs[second])
            val maxFirst = minOf(maxs[first], targetOtherSum - mins[second])
            arr[first] = (targetOtherSum / 2).coerceIn(minFirst, maxFirst)
            arr[second] = targetOtherSum - arr[first]
        }
        return RemoteCacheRatios(arr[0], arr[1], arr[2])
    }

    private fun rebalanceToSum100(
        arr: IntArray,
        mins: IntArray,
        maxs: IntArray,
        fixedIndex: Int,
    ) {
        var diff = 100 - (arr[0] + arr[1] + arr[2])
        if (diff == 0) return
        val order = (0..2).filter { it != fixedIndex }
        // First pass: scale proportionally relative to available headroom.
        if (diff > 0) {
            while (diff > 0) {
                var moved = false
                for (idx in order) {
                    if (diff == 0) break
                    if (arr[idx] < maxs[idx]) {
                        arr[idx]++
                        diff--
                        moved = true
                    }
                }
                if (!moved) break
            }
        } else {
            while (diff < 0) {
                var moved = false
                // Trim from the largest element first to preserve balance.
                val desc = order.sortedByDescending { arr[it] }
                for (idx in desc) {
                    if (diff == 0) break
                    if (arr[idx] > mins[idx]) {
                        arr[idx]--
                        diff++
                        moved = true
                    }
                }
                if (!moved) break
            }
        }
    }

    companion object {
        const val DEFAULT_THUMB_PERCENT = 15
        const val DEFAULT_ORIGINAL_PERCENT = 40
        const val DEFAULT_VIDEO_PERCENT = 45

        const val THUMB_MIN = 5
        const val THUMB_MAX = 50
        const val ORIGINAL_MIN = 10
        const val ORIGINAL_MAX = 80
        const val VIDEO_MIN = 10
        const val VIDEO_MAX = 80

        val DEFAULT = RemoteCacheRatios(
            thumbPercent = DEFAULT_THUMB_PERCENT,
            originalPercent = DEFAULT_ORIGINAL_PERCENT,
            videoPercent = DEFAULT_VIDEO_PERCENT,
        )
    }
}

data class RemoteCacheBudgetSnapshot(
    val userMaxBytes: Long,
    val userThumbCapBytes: Long,
    val reserveFreeBytes: Long,
    val effectiveTotalBytes: Long,
    val way1ThumbBytes: Long,
    val way2OriginalBytes: Long,
    val way3VideoBytes: Long,
    val isDiskClamped: Boolean,
    val isThumbCapReached: Boolean,
    val ratios: RemoteCacheRatios,
) {
    fun ceilingFor(way: RemoteCacheWay): Long = when (way) {
        RemoteCacheWay.THUMBS -> way1ThumbBytes
        RemoteCacheWay.ORIGINALS -> way2OriginalBytes
        RemoteCacheWay.VIDEO -> way3VideoBytes
    }
}

/**
 * Pure policy computing per-way remote L2 cache ceilings under a user-defined total cap,
 * user-defined thumbnail hard cap, adjustable 3-way ratios, and `StatFs` free-space margin.
 */
object RemoteCacheBudgetPolicy {
    const val DEFAULT_MAX_BYTES: Long = 8L * 1024L * 1024L * 1024L // 8 GiB
    const val MIN_MAX_BYTES: Long = 1L * 1024L * 1024L * 1024L // 1 GiB
    const val DEFAULT_THUMB_CAP_BYTES: Long = 6L * 1024L * 1024L * 1024L // 6 GiB
    const val MIN_THUMB_CAP_BYTES: Long = 256L * 1024L * 1024L // 256 MiB
    const val MIN_RESERVE_FREE_BYTES: Long = 2L * 1024L * 1024L * 1024L // 2 GiB
    const val RESERVE_FREE_FRACTION: Double = 0.10
    const val MAX_INTERACTIVE_ORIGINAL_BYTES: Long = 512L * 1024L * 1024L // 512 MiB
    const val MAX_PROMOTE_ORIGINAL_BYTES: Long = 64L * 1024L * 1024L // 64 MiB

    fun compute(
        userMaxBytes: Long,
        userThumbCapBytes: Long,
        ratios: RemoteCacheRatios,
        currentCacheUsedBytes: Long,
        totalStorageBytes: Long,
        availableStorageBytes: Long,
    ): RemoteCacheBudgetSnapshot {
        val safeUserMax = userMaxBytes.coerceAtLeast(MIN_MAX_BYTES)
        val safeThumbCap = userThumbCapBytes.coerceAtLeast(MIN_THUMB_CAP_BYTES)
        val norm = ratios.normalized()
        val safeTotalStorage = totalStorageBytes.coerceAtLeast(0L)
        val safeAvail = availableStorageBytes.coerceAtLeast(0L)
        val safeUsed = currentCacheUsedBytes.coerceAtLeast(0L)

        val reserveFreeBytes = maxOf(
            MIN_RESERVE_FREE_BYTES,
            (safeTotalStorage * RESERVE_FREE_FRACTION).toLong(),
        )
        val diskAllowed = (safeUsed + safeAvail - reserveFreeBytes).coerceAtLeast(0L)
        val effectiveTotal = minOf(safeUserMax, diskAllowed)

        val rawWay1 = (effectiveTotal * norm.thumbPercent) / 100L
        val lowerWay1 = minOf(MIN_THUMB_CAP_BYTES, effectiveTotal)
        val upperWay1 = minOf(safeThumbCap, effectiveTotal)
        val way1 = rawWay1.coerceIn(lowerWay1, upperWay1)
        val remaining = (effectiveTotal - way1).coerceAtLeast(0L)
        val origPlusVid = (norm.originalPercent + norm.videoPercent).coerceAtLeast(1)
        val way2 = (remaining * norm.originalPercent) / origPlusVid
        val way3 = (remaining - way2).coerceAtLeast(0L)

        return RemoteCacheBudgetSnapshot(
            userMaxBytes = safeUserMax,
            userThumbCapBytes = safeThumbCap,
            reserveFreeBytes = reserveFreeBytes,
            effectiveTotalBytes = effectiveTotal,
            way1ThumbBytes = way1,
            way2OriginalBytes = way2,
            way3VideoBytes = way3,
            isDiskClamped = diskAllowed < safeUserMax,
            isThumbCapReached = rawWay1 > safeThumbCap && safeThumbCap <= effectiveTotal,
            ratios = norm,
        )
    }

    fun interactiveOriginalAdmissionCap(way2Ceiling: Long): Long =
        minOf(MAX_INTERACTIVE_ORIGINAL_BYTES, (way2Ceiling / 2L).coerceAtLeast(0L))

    fun backgroundPromoteOriginalCap(way2Ceiling: Long): Long =
        minOf(MAX_PROMOTE_ORIGINAL_BYTES, (way2Ceiling / 4L).coerceAtLeast(0L))
}
