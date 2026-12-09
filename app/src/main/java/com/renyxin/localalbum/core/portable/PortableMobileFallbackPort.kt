package com.renyxin.localalbum.core.portable

/**
 * Edition-neutral contract in `main` for triggering manual mobile fallback analysis on
 * external volumes. Concrete AI implementation lives strictly in `app/src/full/java/`.
 */
data class MobileFallbackOutcome(
    val success: Boolean,
    val processedCount: Int = 0,
    val patchRelPath: String? = null,
    val skippedActiveLease: Boolean = false,
    val deniedReadOnly: Boolean = false,
    val errorMessage: String? = null,
)

fun interface PortableMobileFallbackRunner {
    suspend fun runManualFallback(libraryId: String): MobileFallbackOutcome
}
