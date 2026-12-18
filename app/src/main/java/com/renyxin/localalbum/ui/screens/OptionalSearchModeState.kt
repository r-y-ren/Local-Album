package com.renyxin.localalbum.ui.screens

import com.renyxin.localalbum.core.model.MediaItem

enum class OptionalSearchMatchTier {
    HIGH,
    RELATED,
    EXTENDED,
}

enum class OptionalSearchQueryStrategy {
    HYBRID,
    VISUAL_ONLY,
}

data class OptionalSearchResult(
    val mediaItem: MediaItem,
    val relevance: Float,
    val initialSeekMs: Long? = null,
    val tier: OptionalSearchMatchTier = OptionalSearchMatchTier.HIGH,
    val badgeLabel: String? = null,
    val isTextMatched: Boolean = false,
)

enum class OptionalSearchStatus {
    IDLE,
    SEARCHING,
    UNAVAILABLE,
    NO_INDEX,
    SPACE_MISMATCH,
    NO_RESULTS,
    SUCCESS,
}

data class OptionalSearchCopy(
    val modeLabel: String,
    val activeModeDescription: String,
    val inactiveModeDescription: String,
    val activePlaceholder: String,
    val emptyTitle: String,
    val emptyDescription: String,
    val suggestionsTitle: String,
    val suggestions: List<String>,
    val loadingTitle: String,
    val unavailableTitle: String,
    val unavailableDescription: String,
    val noIndexTitle: String,
    val noIndexDescription: String,
    val spaceMismatchTitle: String = "",
    val spaceMismatchDescription: String = "",
    val noResultsTitleTemplate: String,
    val noResultsDescription: String,
    val fallbackNoResultsTitleTemplate: String,
    val fallbackNoResultsDescription: String,
    val hybridStrategyLabel: String = "智能混合",
    val visualOnlyStrategyLabel: String = "纯视觉",
)

data class OptionalSearchModeState(
    val enabled: Boolean,
    val active: Boolean,
    val status: OptionalSearchStatus,
    val results: List<OptionalSearchResult>,
    val copy: OptionalSearchCopy?,
    val lastQuery: String = "",
    val onActiveChange: (Boolean) -> Unit,
    val onSearch: (String) -> Unit,
    val onClear: () -> Unit,
    val queryStrategy: OptionalSearchQueryStrategy = OptionalSearchQueryStrategy.HYBRID,
    val onQueryStrategyChange: ((OptionalSearchQueryStrategy) -> Unit)? = null,
    val initialPageSize: Int = 50,
    val showRawRelevancePercent: Boolean = true,
) {
    companion object {
        val DISABLED = OptionalSearchModeState(
            enabled = false,
            active = false,
            status = OptionalSearchStatus.IDLE,
            results = emptyList(),
            copy = null,
            lastQuery = "",
            onActiveChange = {},
            onSearch = {},
            onClear = {},
        )
    }
}
