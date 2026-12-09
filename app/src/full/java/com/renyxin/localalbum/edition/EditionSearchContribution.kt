package com.renyxin.localalbum.edition

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.renyxin.localalbum.data.repo.SemanticSearchState
import com.renyxin.localalbum.ui.screens.OptionalSearchCopy
import com.renyxin.localalbum.ui.screens.OptionalSearchModeState
import com.renyxin.localalbum.ui.screens.OptionalSearchResult
import com.renyxin.localalbum.ui.screens.OptionalSearchStatus
import com.renyxin.localalbum.ui.vm.AlbumViewModel

/** Full-only adapter from semantic search state to the edition-neutral search UI contract. */
object EditionSearchContribution {
    const val quickAccessSubtitle = "关键词/语义"

    @Composable
    fun state(albumViewModel: AlbumViewModel): OptionalSearchModeState {
        val results by albumViewModel.semanticSearchResults.collectAsStateWithLifecycle()
        val active by albumViewModel.isSemanticMode.collectAsStateWithLifecycle()
        val status by albumViewModel.semanticSearchState.collectAsStateWithLifecycle()
        val lastQuery by albumViewModel.lastSemanticQuery.collectAsStateWithLifecycle()
        return OptionalSearchModeState(
            enabled = true,
            active = active,
            status = status.toOptionalStatus(),
            results = results.map { result ->
                OptionalSearchResult(
                    mediaItem = result.mediaItem,
                    relevance = result.similarity,
                    initialSeekMs = result.initialSeekMs,
                )
            },
            copy = copy,
            lastQuery = lastQuery,
            onActiveChange = albumViewModel::setSemanticMode,
            onSearch = albumViewModel::semanticSearch,
            onClear = albumViewModel::clearSemanticSearch,
        )
    }

    private fun SemanticSearchState.toOptionalStatus(): OptionalSearchStatus = when (this) {
        SemanticSearchState.IDLE -> OptionalSearchStatus.IDLE
        SemanticSearchState.SEARCHING -> OptionalSearchStatus.SEARCHING
        SemanticSearchState.SUCCESS -> OptionalSearchStatus.SUCCESS
        SemanticSearchState.NO_RESULTS -> OptionalSearchStatus.NO_RESULTS
        SemanticSearchState.MODEL_NOT_READY -> OptionalSearchStatus.UNAVAILABLE
        SemanticSearchState.NO_INDEX -> OptionalSearchStatus.NO_INDEX
        SemanticSearchState.SPACE_MISMATCH -> OptionalSearchStatus.SPACE_MISMATCH
    }

    private val copy = OptionalSearchCopy(
        modeLabel = "语义搜索",
        activeModeDescription = "（中/英文语义 + 人物/OCR/AIGC 混合检索）",
        inactiveModeDescription = "（关键词匹配）",
        activePlaceholder = "输入描述语义搜索",
        emptyTitle = "输入中文或英文描述搜索相册内容",
        emptyDescription = "融合视觉语义与 OCR 文字、人物姓名、AI 标签及 ComfyUI/SD 提示词，支持实拍照片与二次元插画双域检索",
        suggestionsTitle = "试试搜索",
        suggestions = listOf(
            "海边日落",
            "二次元插画",
            "Cosplay",
            "猫咪",
            "美食",
            "夜景",
            "截图",
            "文档",
        ),
        loadingTitle = "正在智能混合搜索…",
        unavailableTitle = "语义搜索模型加载失败",
        unavailableDescription = "CLIP 文本模型加载未成功，请稍后重试。如持续失败请检查设备可用内存",
        noIndexTitle = "尚未建立语义索引",
        noIndexDescription = "请先在设置中扫描并分析图片，完成后即可使用视觉语义搜索",
        spaceMismatchTitle = "语义模型已切换，需重建索引",
        spaceMismatchDescription = "当前激活的视觉模型与旧索引空间不同，请前往「设置 → 分析重建（按阶段重跑）」重建语义索引",
        noResultsTitleTemplate = "未找到与 \"{query}\" 匹配的媒体",
        noResultsDescription = "可尝试换用更简洁的中文或英文描述，如 海边日落、二次元、美食、夜景",
        fallbackNoResultsTitleTemplate = "未找到与 \"{query}\" 匹配的媒体",
        fallbackNoResultsDescription = "语义搜索需要先完成媒体分析，请确保已扫描并分析图片",
    )
}
