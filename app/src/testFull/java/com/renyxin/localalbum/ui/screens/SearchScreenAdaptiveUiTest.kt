package com.renyxin.localalbum.ui.screens

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.paging.PagingData
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.ThemeMode
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xhdpi")
class SearchScreenAdaptiveUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleCopy() = OptionalSearchCopy(
        modeLabel = "智能检索",
        activeModeDescription = "（视觉 + 关键词）",
        inactiveModeDescription = "（关键词）",
        activePlaceholder = "输入描述搜索",
        emptyTitle = "输入描述",
        emptyDescription = "支持双域检索",
        suggestionsTitle = "试试搜索",
        suggestions = emptyList(),
        loadingTitle = "正在检索…",
        unavailableTitle = "不可用",
        unavailableDescription = "",
        noIndexTitle = "未建索引",
        noIndexDescription = "",
        noResultsTitleTemplate = "未找到「{query}」",
        noResultsDescription = "请重试",
        fallbackNoResultsTitleTemplate = "无结果「{query}」",
        fallbackNoResultsDescription = "",
    )

    private fun mediaItem(
        id: Long,
        name: String,
        capturedEpochSec: Long,
        type: MediaType = MediaType.IMAGE,
        durationMs: Long = 0L,
    ) = MediaItem(
        id = id.toString(),
        filePath = "/storage/emulated/0/DCIM/$name",
        fileName = name,
        type = type,
        capturedAt = Instant.ofEpochSecond(capturedEpochSec),
        modifiedAt = Instant.ofEpochSecond(capturedEpochSec),
        fileSize = 2048L,
        durationMs = durationMs,
    )

    private fun hasVerticalScroll(): SemanticsMatcher =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)

    @Test
    fun adaptiveTiers_loadMore_sortAndStrategyToggle_andNonPercentageBadges() {
        val highItems = listOf(
            OptionalSearchResult(
                mediaItem = mediaItem(1L, "sunset_video.mp4", 1_700_000_100L, MediaType.VIDEO, 90_000L),
                relevance = 0.34f,
                initialSeekMs = 84_000L,
                tier = OptionalSearchMatchTier.HIGH,
                badgeLabel = "@1:24",
            ),
            OptionalSearchResult(
                mediaItem = mediaItem(2L, "sunset_pure.jpg", 1_700_000_200L),
                relevance = 0.32f,
                tier = OptionalSearchMatchTier.HIGH,
                badgeLabel = null,
            ),
        )
        val relatedItems = (3..24).map { idx ->
            OptionalSearchResult(
                mediaItem = mediaItem(idx.toLong(), "related_$idx.jpg", 1_700_000_000L + idx * 1000L),
                relevance = 0.25f,
                tier = OptionalSearchMatchTier.RELATED,
                badgeLabel = if (idx == 3) "文字" else null,
                isTextMatched = (idx == 3),
            )
        }
        val extendedItems = listOf(
            OptionalSearchResult(
                mediaItem = mediaItem(99L, "tail_noise.jpg", 1_700_000_050L),
                relevance = 0.14f,
                tier = OptionalSearchMatchTier.EXTENDED,
                badgeLabel = null,
            ),
        )

        var strategyState by mutableStateOf(OptionalSearchQueryStrategy.HYBRID)
        var statusState by mutableStateOf(OptionalSearchStatus.SUCCESS)
        var lastClickedPaths: List<String>? = null

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                SearchScreen(
                    pagedSearch = { flowOf(PagingData.empty()) },
                    cameraModels = emptyList(),
                    optionalSearchMode = OptionalSearchModeState(
                        enabled = true,
                        active = true,
                        status = statusState,
                        results = highItems + relatedItems + extendedItems,
                        copy = sampleCopy(),
                        lastQuery = "日落",
                        onActiveChange = {},
                        onSearch = {},
                        onClear = {},
                        queryStrategy = strategyState,
                        onQueryStrategyChange = { strategyState = it },
                        initialPageSize = 20,
                        showRawRelevancePercent = false,
                    ),
                    onBack = {},
                    onMediaClick = { _, _, paths, _ -> lastClickedPaths = paths },
                )
            }
        }

        composeRule.onNode(hasSetTextAction()).performTextInput("日落")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 400L, cycles = 2)

        // 1. Dynamic summary, text-matched chip count, tiered headers, and non-percentage badges
        ComposeE2eUtils.waitUntilText(composeRule, "高度匹配 2 · 相关 22（+1 扩展）").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "智能混合（含文字 1）").assertIsDisplayed()
        composeRule.onNodeWithTag("section_header_high").assertIsDisplayed()
        composeRule.onNodeWithTag("section_header_related").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "@1:24", useUnmergedTree = true).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "文字", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(
            "Raw cosine percentage 32% must be suppressed when showRawRelevancePercent=false",
            composeRule.onAllNodesWithText("32%", useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )

        // 2. Refresh indicator shows over existing results during SEARCHING state
        statusState = OptionalSearchStatus.SEARCHING
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithTag("search_refreshing_indicator").assertIsDisplayed()
        statusState = OptionalSearchStatus.SUCCESS
        ComposeE2eUtils.pumpAndSettle(composeRule)

        // 3. Strategy switch HYBRID -> VISUAL_ONLY
        composeRule.onNodeWithTag("search_strategy_visual_only").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals(OptionalSearchQueryStrategy.VISUAL_ONLY, strategyState)

        // 4. Strictly single bottom button: while primary Load More is visible, extended toggle is hidden
        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasTestTag("search_load_more_primary"))
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithTag("search_load_more_primary").assertIsDisplayed()
        assertTrue(
            "Extended toggle button must not coexist alongside primary Load More button",
            composeRule.onAllNodes(hasTestTag("search_toggle_extended"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        composeRule.onNodeWithTag("search_load_more_primary").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue(
            "Load more button should disappear once all 24 primary items are visible",
            composeRule.onAllNodes(hasTestTag("search_load_more_primary"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )

        // 5. Extended section now surfaces as the sole bottom action and reveals tail item + inline collapse
        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasTestTag("search_toggle_extended"))
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue(
            "Extended tail must stay hidden until user expands",
            composeRule.onAllNodesWithText("tail_noise.jpg", useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        composeRule.onNodeWithTag("search_toggle_extended").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithTag("section_header_extended").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "收起").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "tail_noise.jpg").assertIsDisplayed()

        // 5. Sort toggle to 时间最新 reorders navigation paths by newest capturedAt first
        composeRule.onNode(hasVerticalScroll()).performScrollToNode(hasTestTag("search_sort_toggle"))
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithTag("search_sort_toggle").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "时间最新").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "related_24.jpg").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals("/storage/emulated/0/DCIM/related_24.jpg", lastClickedPaths?.firstOrNull())
    }
}
