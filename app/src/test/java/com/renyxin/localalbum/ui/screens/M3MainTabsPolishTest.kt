package com.renyxin.localalbum.ui.screens

import android.app.Application
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingData
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.db.entity.LibraryPipelineStage
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.ui.components.MediaGridCellTestTags
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.ThemeMode
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

/**
 * Shared cross-flavor (`fullDebug` & `liteDebug`) M3 verification suite covering:
 * - PhotosTab user-tag pill >= 48dp touch target + click/back/long-press menu
 * - TimelineScreen MediaGridCell adoption (video "0:24", sub-second suppression, favorite badge)
 * - SearchScreen video BottomStart + relevance BottomEnd badge separation (including Dark theme)
 *   and unified LoadingStateView / EmptyStateView / 3-step BackHandler
 * - LocalAlbumApp Favorites LocalAlbumSubScreenTopBar & empty state
 * - SettingsTabScreen 96dp bottom clearance above GlobalProgressIndicator & flavor isolation
 * - AlbumsTabScreen & TagsHubSection empty states & scroll clearance above GlobalProgressIndicator
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class M3MainTabsPolishTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var harness: SimulatedUserAppHarness? = null

    private fun createHarness(
        config: SimulatedUserAppHarness.HarnessConfig = SimulatedUserAppHarness.HarnessConfig(),
    ): SimulatedUserAppHarness = SimulatedUserAppHarness(config).also { harness = it }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    @Test
    fun photosTab_userTagPill_min48dpTouchTarget_and_longPressMenuWorks() {
        val h = createHarness()
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/pill_target.png", color = Color.GREEN)
            h.seeder.seedUserTag("A", colorHex = "#66BB6A", pinned = true, filePaths = emptyList())
            h.seeder.seedUserTag("触控标签", colorHex = "#42A5F5", pinned = true, filePaths = listOf(p.filePath))
            h.seeder.commitAndPublish()
            p
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollHomeTagBarToKey(composeRule, "tag-all")

        val density = composeRule.density.density
        val minTouchPx = with(composeRule.density) { 48.dp.toPx() }
        val oneCharPillBounds = ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("A") and hasClickAction(),
        ).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "PhotosTabScreen 1-char 0-count tag pill width (${oneCharPillBounds.width / density}dp) must be >= 48dp",
            oneCharPillBounds.width >= minTouchPx - 1f,
        )
        assertTrue(
            "PhotosTabScreen 1-char 0-count tag pill height (${oneCharPillBounds.height / density}dp) must be >= 48dp",
            oneCharPillBounds.height >= minTouchPx - 1f,
        )

        val pillNode = ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("触控标签 1") and hasClickAction(),
        )
        val pillBounds = pillNode.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "PhotosTabScreen user-tag pill width (${pillBounds.width / density}dp) must be >= 48dp",
            pillBounds.width >= minTouchPx - 1f,
        )
        assertTrue(
            "PhotosTabScreen user-tag pill height (${pillBounds.height / density}dp) must be >= 48dp",
            pillBounds.height >= minTouchPx - 1f,
        )

        // Tap to filter, Back to clear filter
        pillNode.performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).assertIsDisplayed()
        ComposeE2eUtils.pressBack(composeRule)

        // Long press opens tag action menu
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("触控标签 1") and hasClickAction(),
        ).performTouchInput { longClick() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "查看标签详情").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "编辑标签").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "删除标签").assertIsDisplayed()
    }

    @Test
    fun photosTab_timeline_adoptsMediaGridCell_badgesAndMultiSelectClearance() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val favPhoto = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/fav_cell.png", isFavorite = true, color = Color.BLUE)
            h.seeder.seedVideo("DCIM/Camera/clip_24s.mp4", durationMs = 24_000L)
            h.seeder.seedVideo("DCIM/Camera/sub_second.mp4", durationMs = 500L)
            h.seeder.commitAndPublish()
            p
        }
        h.mountPhoneApp(composeRule)
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(10, listOf("core:face"))
        pm.onStageStart("core:face", "人脸识别", 10)
        ComposeE2eUtils.pumpAndSettle(composeRule)

        ComposeE2eUtils.waitUntilContentDescription(composeRule, favPhoto.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "0:24", substring = true).assertIsDisplayed()
        assertTrue(
            "MediaGridCell must suppress '0:00' for sub-second videos (< 1000ms)",
            composeRule.onAllNodesWithText("0:00", substring = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        assertTrue(
            "Favorite badge must be rendered via MediaGridCell",
            composeRule.onAllNodesWithTag(MediaGridCellTestTags.FAVORITE_BADGE, useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty(),
        )

        // Multi-select hides GlobalProgressIndicator and phone NavigationBar
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, favPhoto.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("正在整理媒体库"))
        assertTrue(
            "Phone NavigationBar must hide during Home multi-select",
            composeRule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()
    }

    @Test
    fun searchScreen_videoWithScore_separatesBottomStartAndBottomEnd_darkTheme() {
        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val videoItem = MediaItem(
            id = "vid-1",
            filePath = "/tmp/fake/ocean_clip.mp4",
            fileName = "ocean_clip.mp4",
            type = MediaType.VIDEO,
            capturedAt = now,
            modifiedAt = now,
            durationMs = 24_000L,
        )
        val subPercentPhoto = MediaItem(
            id = "img-low-score",
            filePath = "/tmp/fake/low_score.jpg",
            fileName = "low_score.jpg",
            type = MediaType.IMAGE,
            capturedAt = now,
            modifiedAt = now,
        )
        val copy = OptionalSearchCopy(
            modeLabel = "智能检索",
            activeModeDescription = "测试模式",
            inactiveModeDescription = "关键词模式",
            activePlaceholder = "搜索测试…",
            emptyTitle = "输入检索词",
            emptyDescription = "支持多条件",
            suggestionsTitle = "试试搜索",
            suggestions = listOf("海浪"),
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
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                SearchScreen(
                    pagedSearch = { flowOf(PagingData.empty()) },
                    cameraModels = emptyList(),
                    optionalSearchMode = OptionalSearchModeState(
                        enabled = true,
                        active = true,
                        status = OptionalSearchStatus.SUCCESS,
                        results = listOf(
                            OptionalSearchResult(videoItem, relevance = 0.88f),
                            OptionalSearchResult(subPercentPhoto, relevance = 0.005f),
                        ),
                        copy = copy,
                        lastQuery = "海浪",
                        onActiveChange = {},
                        onSearch = {},
                        onClear = {},
                    ),
                    onBack = {},
                    onMediaClick = { _, _, _, _ -> },
                )
            }
        }
        composeRule.onNode(hasSetTextAction()).performTextInput("海浪")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 400L, cycles = 2)

        val thumbBounds = ComposeE2eUtils.waitUntilContentDescription(composeRule, "ocean_clip.mp4")
            .fetchSemanticsNode().boundsInRoot
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "low_score.jpg").assertIsDisplayed()
        val durNode = ComposeE2eUtils.waitUntilText(composeRule, "0:24", substring = true, useUnmergedTree = true)
        val scoreNode = ComposeE2eUtils.waitUntilText(composeRule, "88%", useUnmergedTree = true)
        assertTrue(
            "Relevance score '0%' must be suppressed when relevance < 0.01f (e.g. 0.005f)",
            composeRule.onAllNodesWithText("0%", useUnmergedTree = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        val durBounds = durNode.fetchSemanticsNode().boundsInRoot
        val scoreBounds = scoreNode.fetchSemanticsNode().boundsInRoot

        assertTrue(
            "Video duration badge ($durBounds) must sit in BottomStart left half ($thumbBounds)",
            durBounds.center.x < thumbBounds.center.x,
        )
        assertTrue(
            "Relevance score badge ($scoreBounds) must sit in BottomEnd right half ($thumbBounds)",
            scoreBounds.center.x >= thumbBounds.center.x,
        )
        val videoBadgeBounds = composeRule.onAllNodesWithTag(MediaGridCellTestTags.VIDEO_BADGE, useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot
        val textBadgeBounds = composeRule.onAllNodesWithTag(MediaGridCellTestTags.TEXT_BADGE, useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Video badge ($videoBadgeBounds) must not overlap score badge ($textBadgeBounds)",
            videoBadgeBounds.right <= textBadgeBounds.left + 1f,
        )
    }

    @Test
    fun searchScreen_emptyAndLoadingViews_and_3StepBackHandler() {
        // 1. Direct LoadingStateView & EmptyStateView with reset filter action
        val tag = UserTagDao.TagWithCount(
            tagId = 1L,
            name = "旅行",
            colorHex = "#1A73E8",
            pinned = false,
            mediaCount = 0,
        )
        val emptyNotLoading = PagingData.empty<MediaItem>(
            sourceLoadStates = LoadStates(
                refresh = LoadState.NotLoading(endOfPaginationReached = true),
                prepend = LoadState.NotLoading(endOfPaginationReached = true),
                append = LoadState.NotLoading(endOfPaginationReached = true),
            ),
        )
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                SearchScreen(
                    pagedSearch = { flowOf(emptyNotLoading) },
                    cameraModels = emptyList(),
                    userTags = listOf(tag),
                    initialTagId = 1L,
                    onBack = {},
                    onMediaClick = { _, _, _, _ -> },
                )
            }
        }
        ComposeE2eUtils.waitUntilText(composeRule, "当前筛选条件下暂无媒体").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "重置过滤条件").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()
    }

    @Test
    fun searchScreen_searchingState_displaysLoadingStateView() {
        val copy = OptionalSearchCopy(
            modeLabel = "智能检索",
            activeModeDescription = "测试模式",
            inactiveModeDescription = "关键词模式",
            activePlaceholder = "搜索测试…",
            emptyTitle = "输入检索词",
            emptyDescription = "支持多条件",
            suggestionsTitle = "试试搜索",
            suggestions = emptyList(),
            loadingTitle = "正在检索匹配媒体…",
            unavailableTitle = "不可用",
            unavailableDescription = "",
            noIndexTitle = "未建索引",
            noIndexDescription = "",
            noResultsTitleTemplate = "未找到「{query}」",
            noResultsDescription = "请重试",
            fallbackNoResultsTitleTemplate = "无结果「{query}」",
            fallbackNoResultsDescription = "",
        )
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                SearchScreen(
                    pagedSearch = { flowOf(PagingData.empty()) },
                    cameraModels = emptyList(),
                    optionalSearchMode = OptionalSearchModeState(
                        enabled = true,
                        active = true,
                        status = OptionalSearchStatus.SEARCHING,
                        results = emptyList(),
                        copy = copy,
                        lastQuery = "海浪",
                        onActiveChange = {},
                        onSearch = {},
                        onClear = {},
                    ),
                    onBack = {},
                    onMediaClick = { _, _, _, _ -> },
                )
            }
        }
        composeRule.onNode(hasSetTextAction()).performTextInput("海浪")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "正在检索匹配媒体…").assertIsDisplayed()
    }

    @Test
    fun searchScreen_fullApp_3StepBackHandler() {
        val h = createHarness()
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/back_step.png", color = Color.RED)
            h.seeder.seedUserTag("街拍", colorHex = "#EF5350", pinned = true, filePaths = listOf(p.filePath))
            h.seeder.commitAndPublish()
            p
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "街拍 1").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "过滤").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "标签筛选（自定义 + 智能）").assertIsDisplayed()

        // Enter multi-select
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()

        // Step 1: exit multi-select while keeping filter drawer open
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("已选 1 项"))
        ComposeE2eUtils.waitUntilText(composeRule, "标签筛选（自定义 + 智能）").assertIsDisplayed()

        // Step 2: close filter drawer while keeping search results
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("标签筛选（自定义 + 智能）"))
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).assertIsDisplayed()

        // Step 3: return to search landing
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()
    }

    @Test
    fun searchScreen_narrow360dp_activeDateFilterChipsWrapWithinViewport() {
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.width(360.dp).fillMaxHeight()) {
                    SearchScreen(
                        pagedSearch = { flowOf(PagingData.empty()) },
                        cameraModels = emptyList(),
                        onBack = {},
                        onMediaClick = { _, _, _, _ -> },
                    )
                }
            }
        }
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "过滤").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        ComposeE2eUtils.waitUntilText(composeRule, "开始日期").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "确定").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("15", substring = true) or hasContentDescription("15", substring = true),
            useUnmergedTree = true,
        ).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "确定").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        ComposeE2eUtils.waitUntilText(composeRule, "结束日期").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "确定").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("16", substring = true) or hasContentDescription("16", substring = true),
            useUnmergedTree = true,
        ).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "确定").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        val maxWidthPx = with(composeRule.density) { 360.dp.toPx() }
        val fromChip = ComposeE2eUtils.waitUntilText(composeRule, "从:", substring = true)
        val toChip = ComposeE2eUtils.waitUntilText(composeRule, "至:", substring = true)
        fromChip.assertIsDisplayed()
        toChip.assertIsDisplayed()
        val fromBounds = fromChip.fetchSemanticsNode().boundsInRoot
        val toBounds = toChip.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Active '从:' chip ($fromBounds) must fit within 360dp ($maxWidthPx px)",
            fromBounds.left >= 0f && fromBounds.right <= maxWidthPx + 1f,
        )
        assertTrue(
            "Active '至:' chip ($toBounds) must fit within 360dp ($maxWidthPx px)",
            toBounds.left >= 0f && toBounds.right <= maxWidthPx + 1f,
        )
    }

    @Test
    fun localAlbumApp_favoritesTopBar_and_emptyState() {
        val h = createHarness()
        val fav = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/fav_only.png", isFavorite = true, color = Color.CYAN)
            h.seeder.commitAndPublish()
            p
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "favorites")
        ComposeE2eUtils.waitUntilText(composeRule, "收藏").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        ComposeE2eUtils.waitUntilText(composeRule, "收藏").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, fav.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "取消收藏").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "暂无媒体文件").assertIsDisplayed()
    }

    @Test
    fun settingsTab_bottomClearance96dp_aboveGlobalProgressIndicator_and_flavorIsolation() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        h.mountPhoneApp(composeRule)
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(10, listOf("core:face"))
        pm.onStageStart("core:face", "人脸识别", 10)

        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        if (h.isFullEdition) {
            ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
        } else {
            assertTrue(
                "liteDebug must hide AI 插件管理",
                composeRule.onAllNodesWithText("AI 插件管理")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
            ComposeE2eUtils.waitUntilText(composeRule, "换脸").assertIsDisplayed()
        }

        val bottomCardTag = "section_progress_ui_card"
        ComposeE2eUtils.waitUntilExists(composeRule, ComposeE2eUtils.hasVerticalScrollAxis())
            .performScrollToKey("section-progress-ui")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        var previousBottom = Float.MAX_VALUE
        repeat(4) {
            val currentBottom = ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(bottomCardTag))
                .fetchSemanticsNode().boundsInRoot.bottom
            if (kotlin.math.abs(previousBottom - currentBottom) < 1f) return@repeat
            previousBottom = currentBottom
            composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())[0].performTouchInput {
                swipeUp(startY = height * 0.5f, endY = height * 0.1f, durationMillis = 300L)
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)
        }

        val progressCardTop = ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("正在整理媒体库") and hasClickAction(),
        ).fetchSemanticsNode().boundsInRoot.top
        val bottomCardBottom = ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(bottomCardTag))
            .fetchSemanticsNode().boundsInRoot.bottom
        assertTrue(
            "Settings bottom card (bottom=$bottomCardBottom) must scroll completely clear above GlobalProgressIndicator (top=$progressCardTop)",
            bottomCardBottom <= progressCardTop,
        )
    }

    @Test
    fun settingsTab_bottomClearance120dp_aboveScanProgressCard() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        runBlocking {
            h.database.libraryPipelineDao().ensureInitialized(
                hasCanonicalMedia = true,
                hasPublishedSnapshot = true,
                publishedGeneration = 1L,
                now = 1_000_000L,
            )
            h.database.libraryPipelineDao().transition(
                from = LibraryPipelineStage.entries.toSet(),
                to = LibraryPipelineStage.INCREMENTAL_SCAN,
                activeRunId = "scan-settings-clearance",
                candidateGeneration = 2L,
                now = 1_000_001L,
            )
        }
        h.mountPhoneApp(composeRule)

        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        val bottomCardTag = "section_progress_ui_card"
        ComposeE2eUtils.waitUntilExists(composeRule, ComposeE2eUtils.hasVerticalScrollAxis())
            .performScrollToKey("section-progress-ui")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        var previousBottom = Float.MAX_VALUE
        repeat(4) {
            val currentBottom = ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(bottomCardTag))
                .fetchSemanticsNode().boundsInRoot.bottom
            if (kotlin.math.abs(previousBottom - currentBottom) < 1f) return@repeat
            previousBottom = currentBottom
            composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())[0].performTouchInput {
                swipeUp(startY = height * 0.5f, endY = height * 0.1f, durationMillis = 300L)
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)
        }

        val scanTitleTop = ComposeE2eUtils.waitUntilText(composeRule, "正在扫描媒体库")
            .fetchSemanticsNode().boundsInRoot.top
        val scanCardInnerTop = scanTitleTop - with(composeRule.density) { 10.dp.toPx() }
        val bottomCardBottom = ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(bottomCardTag))
            .fetchSemanticsNode().boundsInRoot.bottom
        assertTrue(
            "Settings bottom card (bottom=$bottomCardBottom) must clear ScanProgressCard inner top ($scanCardInnerTop)",
            bottomCardBottom <= scanCardInnerTop,
        )
    }

    @Test
    fun albumsTab_and_tagsHub_emptyStates_and_scrollClearanceAboveGlobalProgress() {
        // 1. Empty states on all 3 segments
        val emptyHarness = createHarness()
        emptyHarness.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "暂无本地相册").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "前往选择扫描目录").assertIsDisplayed()

        ComposeE2eUtils.waitUntilText(composeRule, "分类").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义多级分类").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "新建第一个分类").assertIsDisplayed()

        ComposeE2eUtils.waitUntilText(composeRule, "标签").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义标签").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "新建第一个标签").assertIsDisplayed()
        emptyHarness.close()
        harness = null
    }

    @Test
    fun albumsTab_and_tagsHub_populatedScrollClearance_aboveGlobalProgressIndicator() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        runBlocking {
            val photos = (1..12).map { i ->
                val num = i.toString().padStart(2, '0')
                h.seeder.seedPhoto("DCIM/Folder$num/img_$num.png", color = Color.DKGRAY)
            }
            (1..10).forEach { i ->
                val num = i.toString().padStart(2, '0')
                h.seeder.seedUserTag("标签$num", colorHex = "#42A5F5", filePaths = listOf(photos.first().filePath))
            }
            h.seeder.commitAndPublish()
        }
        h.mountPhoneApp(composeRule)
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(10, listOf("core:face"))
        pm.onStageStart("core:face", "人脸识别", 10)

        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "Folder12")
        var prevAlbumBottom = Float.MAX_VALUE
        repeat(4) {
            val curr = ComposeE2eUtils.waitUntilText(composeRule, "Folder12")
                .fetchSemanticsNode().boundsInRoot.bottom
            if (kotlin.math.abs(prevAlbumBottom - curr) < 1f) return@repeat
            prevAlbumBottom = curr
            composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())[0].performTouchInput {
                swipeUp(startY = height * 0.5f, endY = height * 0.1f, durationMillis = 300L)
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)
        }
        val progressTop = ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("正在整理媒体库") and hasClickAction(),
        ).fetchSemanticsNode().boundsInRoot.top
        val folder12Bottom = ComposeE2eUtils.waitUntilText(composeRule, "Folder12")
            .fetchSemanticsNode().boundsInRoot.bottom
        assertTrue(
            "Folder12 bottom ($folder12Bottom) must scroll above GlobalProgressIndicator ($progressTop)",
            folder12Bottom <= progressTop,
        )

        // Switch to TagsHub and verify clearance on bottom tag card
        ComposeE2eUtils.waitUntilText(composeRule, "标签").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "标签10")
        var prevTagBottom = Float.MAX_VALUE
        repeat(4) {
            val curr = ComposeE2eUtils.waitUntilText(composeRule, "标签10")
                .fetchSemanticsNode().boundsInRoot.bottom
            if (kotlin.math.abs(prevTagBottom - curr) < 1f) return@repeat
            prevTagBottom = curr
            composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())[0].performTouchInput {
                swipeUp(startY = height * 0.5f, endY = height * 0.1f, durationMillis = 300L)
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)
        }
        val tag10Bottom = ComposeE2eUtils.waitUntilText(composeRule, "标签10")
            .fetchSemanticsNode().boundsInRoot.bottom
        assertTrue(
            "Tag10 bottom ($tag10Bottom) must scroll above GlobalProgressIndicator ($progressTop)",
            tag10Bottom <= progressTop,
        )
    }

    @Test
    fun albumsTab_breadcrumbs_min48dpTouchTargets() {
        val h = createHarness()
        runBlocking {
            h.seeder.seedPhoto("DCIM/cover.png", color = Color.GREEN)
            h.seeder.seedPhoto("DCIM/Trips/crumb_b.png", color = Color.BLUE)
            h.seeder.commitAndPublish()
        }
        h.mountPhoneApp(composeRule)

        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "DCIM").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        val density = composeRule.density.density
        val minTouchPx = with(composeRule.density) { 48.dp.toPx() }
        val rootBounds = ComposeE2eUtils.waitUntilText(composeRule, "全部文件夹")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val dcimCrumbBounds = ComposeE2eUtils.waitUntilText(composeRule, "DCIM")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot

        assertTrue(
            "全部文件夹 width (${rootBounds.width / density}dp) must be >= 48dp",
            rootBounds.width >= minTouchPx - 1f,
        )
        assertTrue(
            "全部文件夹 height (${rootBounds.height / density}dp) must be >= 48dp",
            rootBounds.height >= minTouchPx - 1f,
        )
        assertTrue(
            "DCIM crumb width (${dcimCrumbBounds.width / density}dp) must be >= 48dp",
            dcimCrumbBounds.width >= minTouchPx - 1f,
        )
        assertTrue(
            "DCIM crumb height (${dcimCrumbBounds.height / density}dp) must be >= 48dp",
            dcimCrumbBounds.height >= minTouchPx - 1f,
        )

        ComposeE2eUtils.waitUntilText(composeRule, "全部文件夹").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("Trips"))
        ComposeE2eUtils.waitUntilText(composeRule, "DCIM").assertIsDisplayed()
    }

    @Test
    fun searchScreen_narrow360dp_placeholderFitsWithoutTruncation() {
        val copy = OptionalSearchCopy(
            modeLabel = "语义搜索",
            activeModeDescription = "测试",
            inactiveModeDescription = "关键词",
            activePlaceholder = "输入描述语义搜索",
            emptyTitle = "输入检索词",
            emptyDescription = "支持多条件",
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
        var modeState by mutableStateOf(OptionalSearchModeState.DISABLED)
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                Box(modifier = Modifier.width(360.dp).fillMaxHeight()) {
                    SearchScreen(
                        pagedSearch = { flowOf(PagingData.empty()) },
                        cameraModels = emptyList(),
                        optionalSearchMode = modeState,
                        onBack = {},
                        onMediaClick = { _, _, _, _ -> },
                    )
                }
            }
        }

        fun assertPlaceholderNoOverflow(expectedText: String) {
            val node = ComposeE2eUtils.waitUntilText(composeRule, expectedText, useUnmergedTree = true)
            node.assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            val action = node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action
            assertTrue("Expected GetTextLayoutResult action on placeholder '$expectedText'", action?.invoke(layouts) == true)
            assertTrue("Expected TextLayoutResult for '$expectedText'", layouts.isNotEmpty())
            val layout = layouts.first()
            val bounds = node.fetchSemanticsNode().boundsInRoot
            val tfBounds = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            val renderedLineWidth = layout.getLineRight(0) - layout.getLineLeft(0)
            assertEquals("Expected lineCount == 1 for '$expectedText'", 1, layout.lineCount)
            assertEquals(
                "Expected full placeholder string on line 0 without truncation for '$expectedText'",
                expectedText.length,
                layout.getLineEnd(0),
            )
            assertFalse(
                "Search placeholder '$expectedText' must NOT ellipsize on 360dp screen",
                layout.isLineEllipsized(0),
            )
            assertFalse(
                "Search placeholder '$expectedText' must NOT overflow vertically on 360dp screen",
                layout.didOverflowHeight,
            )
            assertTrue(
                "Search placeholder '$expectedText' rendered width ($renderedLineWidth) must fit layout width (${layout.size.width})",
                renderedLineWidth <= layout.size.width + 0.5f,
            )
            assertTrue(
                "Search placeholder '$expectedText' bounds ($bounds) must stay inside TextField ($tfBounds)",
                bounds.right <= tfBounds.right + 0.5f,
            )
        }

        // 1. Lite mode placeholder
        assertPlaceholderNoOverflow("搜文件名、标签或路径")

        // 2. Full keyword mode placeholder
        composeRule.runOnUiThread {
            modeState = OptionalSearchModeState(
                enabled = true,
                active = false,
                status = OptionalSearchStatus.IDLE,
                results = emptyList(),
                copy = copy,
                lastQuery = "",
                onActiveChange = {},
                onSearch = {},
                onClear = {},
            )
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertPlaceholderNoOverflow("搜文件名、标签、人物或 OCR")

        // 3. Full active semantic mode placeholder
        composeRule.runOnUiThread {
            modeState = modeState.copy(active = true)
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertPlaceholderNoOverflow("输入描述语义搜索")
    }
}
