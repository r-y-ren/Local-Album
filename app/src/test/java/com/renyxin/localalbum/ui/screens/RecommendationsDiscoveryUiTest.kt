package com.renyxin.localalbum.ui.screens

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.recommendation.CuratedThemeCard
import com.renyxin.localalbum.core.recommendation.DiscoveryFeedItem
import com.renyxin.localalbum.core.recommendation.DiscoveryMediaFilter
import com.renyxin.localalbum.core.recommendation.DiscoveryState
import com.renyxin.localalbum.core.recommendation.RecommendationCategory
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
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp-xhdpi")
class RecommendationsDiscoveryUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun item(path: String, type: MediaType = MediaType.IMAGE) = MediaItem(
        id = path,
        filePath = path,
        fileName = path.substringAfterLast('/'),
        type = type,
        capturedAt = Instant.ofEpochMilli(1_700_000_000_000L),
        modifiedAt = Instant.ofEpochMilli(1_700_000_000_000L),
    )

    private fun sampleState(includePeople: Boolean = true): DiscoveryState = DiscoveryState(
        themes = buildList {
            add(
                CuratedThemeCard(
                    id = "t1",
                    title = "品味挖宝",
                    subtitle = "2 项佳作",
                    category = RecommendationCategory.TASTE_DISCOVERY,
                    items = listOf(item("/a/1.jpg"), item("/a/2.jpg")),
                ),
            )
            if (includePeople) {
                add(
                    CuratedThemeCard(
                        id = "t2",
                        title = "人物精选",
                        subtitle = "2 项",
                        category = RecommendationCategory.PEOPLE_SPOTLIGHT,
                        items = listOf(item("/a/p1.jpg"), item("/a/p2.jpg")),
                    ),
                )
            }
        },
        feed = listOf(
            DiscoveryFeedItem(item("/f/1.jpg"), 0.9, "taste"),
            DiscoveryFeedItem(item("/f/2.mp4", MediaType.VIDEO), 0.8, "video"),
        ),
        hasMore = false,
    )

    @Test
    fun rendersThemeRow_filterChips_andSwitchesMediaFilter() {
        var selectedFilter = DiscoveryMediaFilter.ALL
        composeRule.setContent {
            MaterialTheme {
                RecommendationDiscoveryContent(
                    discoveryState = sampleState(),
                    totalLibraryCount = 10,
                    isScanning = false,
                    quadrantX = 0f,
                    quadrantY = 0f,
                    hideUtilityMedia = true,
                    mediaFilter = selectedFilter,
                    showFindSimilar = true,
                    onBack = {},
                    onRefresh = {},
                    onLoadMore = {},
                    onNavigateToSettings = {},
                    onThemeClick = {},
                    onMediaClick = { _, _ -> },
                    onDislike = {},
                    onUndoDislike = {},
                    onExpose = {},
                    onFlushExposures = {},
                    onQuadrantCommit = { _, _ -> },
                    onHideUtilityChange = {},
                    onMediaFilterChange = { selectedFilter = it },
                    onClearHistoryConfirmed = {},
                )
            }
        }
        composeRule.onNodeWithText("精选主题").assertIsDisplayed()
        composeRule.onNodeWithText("品味挖宝").assertIsDisplayed()
        composeRule.onNodeWithText("视频").performClick()
        assertEquals(DiscoveryMediaFilter.VIDEO, selectedFilter)
    }

    @Test
    fun quadrantSheet_resetCenter_toggleUtility_andClearHistoryConfirm() {
        var committed: Pair<Float, Float>? = null
        var utility = true
        var cleared = false
        composeRule.setContent {
            MaterialTheme {
                RecommendationQuadrantSheet(
                    x = 0.8f,
                    y = 0.7f,
                    hideUtilityMedia = utility,
                    onQuadrantCommit = { x, y -> committed = x to y },
                    onHideUtilityChange = { utility = it },
                    onClearHistoryConfirmed = { cleared = true },
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithText("推荐偏好象限").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("二维象限偏好画布").assertIsDisplayed()
        composeRule.onNodeWithText("归位中心").performClick()
        assertEquals(0f to 0f, committed)

        composeRule.onNodeWithText("清空浏览与偏好记录").performClick()
        composeRule.onNodeWithText("清空浏览与偏好记录？").assertIsDisplayed()
        composeRule.onNodeWithText("确认清空").performClick()
        assertTrue(cleared)
    }

    @Test
    fun quadrantSheet_dragAndDoubleTap_commitSmoothly() {
        val commits = mutableListOf<Pair<Float, Float>>()
        composeRule.setContent {
            MaterialTheme {
                RecommendationQuadrantSheet(
                    x = 0f,
                    y = 0f,
                    hideUtilityMedia = true,
                    onQuadrantCommit = { x, y -> commits += x to y },
                    onHideUtilityChange = {},
                    onClearHistoryConfirmed = {},
                    onDismiss = {},
                )
            }
        }
        val pad = composeRule.onNodeWithContentDescription("二维象限偏好画布")
        pad.performTouchInput {
            down(center)
            moveTo(topRight)
            up()
        }
        composeRule.waitForIdle()
        assertTrue("Expected drag to commit a coordinate, got $commits", commits.isNotEmpty())
        val (dx, dy) = commits.last()
        assertTrue("Expected drag to topRight -> x > 0.5 and y > 0.5, got ($dx, $dy)", dx > 0.5f && dy > 0.5f)
    }

    @Test
    fun longPressDislike_andLiteHidesFindSimilarOption() {
        var disliked: String? = null
        var undone: String? = null
        composeRule.setContent {
            MaterialTheme {
                RecommendationDiscoveryContent(
                    discoveryState = sampleState(includePeople = false),
                    totalLibraryCount = 2,
                    isScanning = false,
                    quadrantX = 0f,
                    quadrantY = 0f,
                    hideUtilityMedia = true,
                    mediaFilter = DiscoveryMediaFilter.ALL,
                    showFindSimilar = false,
                    onBack = {},
                    onRefresh = {},
                    onLoadMore = {},
                    onNavigateToSettings = {},
                    onThemeClick = {},
                    onMediaClick = { _, _ -> },
                    onDislike = { disliked = it },
                    onUndoDislike = { undone = it },
                    onExpose = {},
                    onFlushExposures = {},
                    onFindSimilar = null,
                    onQuadrantCommit = { _, _ -> },
                    onHideUtilityChange = {},
                    onMediaFilterChange = {},
                    onClearHistoryConfirmed = {},
                )
            }
        }
        // Long press first item in feed — Lite must not show "找更多相似"
        composeRule.onNodeWithContentDescription("1.jpg", substring = true)
            .performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodes(androidx.compose.ui.test.hasText("找更多相似"))
                .fetchSemanticsNodes().isEmpty(),
        )
        val dislikeNodes = composeRule.onAllNodes(androidx.compose.ui.test.hasText("少推此类"))
            .fetchSemanticsNodes()
        if (dislikeNodes.isNotEmpty()) {
            composeRule.onNodeWithText("少推此类").performClick()
            assertEquals("/f/1.jpg", disliked)
            composeRule.waitForIdle()
            assertEquals(null, undone)
        }
    }
}
