package com.renyxin.localalbum.ui.screens

import android.app.Application
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.paging.PagingData
import com.renyxin.localalbum.PermissionGate
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.FileProcessingStatus
import com.renyxin.localalbum.core.pipeline.FileProgress
import com.renyxin.localalbum.core.pipeline.StageFileProgress
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.ui.components.AnalysisProgressGrid
import com.renyxin.localalbum.ui.components.MediaGridCellTestTags
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.ThemeMode
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

/**
 * Shared cross-flavor (`fullDebug` & `liteDebug`) M4 verification suite covering:
 * - MediaViewerScreen trash dialog copy ("移入回收站" / 30-day recovery + preserved "删除" confirm),
 *   >= 48dp bottom action touch targets, "媒体信息" dialog, and 360dp narrow-screen top/bottom bar bounds
 * - TrashScreen & FailedTasksScreen unified MediaSelectionTopBar ("已选 1 项") + MediaSelectionBottomBar,
 *   plus preserved "全选" action on FailedTasksScreen normal TopBar
 * - FaceSwapScreen ArrowBack IconButton ("返回" contentDescription, zero Text("返回"))
 * - DuplicatePhotosScreen refresh icon action ("刷新")
 * - AlbumDetailScreen & CustomAlbumDetailScreen MediaGridCell BottomStart video badge,
 *   AlbumDetailScreen "移入回收站" trash copy, and CustomAlbumDetailScreen EmptyStateView
 * - PermissionGate & AnalysisProgressGrid dark-theme rendering without hardcoded color crashes
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class M4DetailScreensPolishTest {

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
    fun mediaViewer_trashCopy_bottomBarMin48dpTargets_and_infoDialog() {
        val h = createHarness()
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/m4_viewer.png", color = Color.CYAN)
            h.seeder.commitAndPublish()
            p
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).performClick()

        val density = composeRule.density.density
        val minTouchPx = with(composeRule.density) { 48.dp.toPx() }
        listOf("编辑标签", "加入自定义分类", "详细信息", "删除").forEach { desc ->
            val bounds = ComposeE2eUtils.waitUntilContentDescription(composeRule, desc)
                .fetchSemanticsNode().boundsInRoot
            assertTrue(
                "Bottom bar action '$desc' width (${bounds.width / density}dp) must be >= 48dp",
                bounds.width >= minTouchPx - 1f,
            )
            assertTrue(
                "Bottom bar action '$desc' height (${bounds.height / density}dp) must be >= 48dp",
                bounds.height >= minTouchPx - 1f,
            )
        }

        // Info dialog preserves "媒体信息" + "关闭"
        composeRule.onNodeWithContentDescription("详细信息").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "媒体信息").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "基本信息").assertIsDisplayed()
        composeRule.onNodeWithText("关闭").performClick()

        // Trash dialog updates title/body while keeping "删除" confirm button
        composeRule.onNodeWithContentDescription("删除").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "移入回收站", substring = true).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "30 天内可在回收站恢复", substring = true).assertIsDisplayed()
        assertTrue(
            "MediaViewer trash dialog must not contain '此操作不可撤销'",
            composeRule.onAllNodesWithText("此操作不可撤销", substring = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除") and hasClickAction() and hasAnyAncestor(isDialog()),
        ).assertIsDisplayed()
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun mediaViewer_360dpNarrowViewport_topAndBottomBarsFitWithoutOverflow() {
        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val photo = MediaItem(
            id = "m4-narrow-1",
            filePath = "/tmp/fake/very_long_directory_name_for_narrow_check/narrow_360dp_photo.png",
            fileName = "narrow_360dp_photo.png",
            type = MediaType.IMAGE,
            capturedAt = now,
            modifiedAt = now,
        )
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                Box(modifier = Modifier.width(360.dp)) {
                    MediaViewerScreen(
                        mediaPaging = flowOf(PagingData.from(listOf(photo))),
                        initialPath = photo.filePath,
                        onBack = {},
                        onRecognizeOcr = { "sample" },
                        onFindSimilar = { emptyList() },
                        onEditTags = {},
                        onAddToCustomAlbum = {},
                    )
                }
            }
        }

        val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        listOf("返回", "提取文字", "找相似", "分享", "收藏", "编辑标签", "加入自定义分类", "详细信息", "删除").forEach { desc ->
            val node = ComposeE2eUtils.waitUntilContentDescription(composeRule, desc)
            node.assertIsDisplayed()
            val b = node.fetchSemanticsNode().boundsInRoot
            assertTrue("'$desc' left=${b.left} must be >= root.left=${rootBounds.left}", b.left >= rootBounds.left - 1f)
            assertTrue("'$desc' right=${b.right} must be <= root.right=${rootBounds.right}", b.right <= rootBounds.right + 1f)
        }
        val counterBounds = ComposeE2eUtils.waitUntilText(composeRule, "1 / 1")
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Counter right=${counterBounds.right} must fit within root.right=${rootBounds.right}",
            counterBounds.right <= rootBounds.right + 1f,
        )
    }

    @Test
    fun trashAndFailedTasks_useUnifiedSelectionBars_and_failedTasksKeepsSelectAll() {
        val h = createHarness()
        val (trashed, broken) = runBlocking {
            val t = h.seeder.seedTrashedMedia("DCIM/Trash/m4_trash_item.png")
            val b = h.seeder.seedPhoto("DCIM/Broken/m4_broken_item.png", corruptedBytesOnDisk = true)
            h.seeder.seedFailedAnalysisTask(b.filePath, lastError = "decode_failed")
            h.seeder.commitAndPublish()
            t to b
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")

        // TrashScreen
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "回收站").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, trashed.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "恢复").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "永久删除").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "取消选择").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()

        // FailedTasksScreen (inside 本地目录与扫描)
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "查看失败任务", substring = true).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "全选").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, broken.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "忽略").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "移入回收站").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "取消选择").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()
    }

    @Test
    fun faceSwap_usesArrowBackIcon_and_duplicatePhotos_usesRefreshIcon() {
        val h = createHarness()
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/m4_home_seed.png", color = Color.GRAY)
            h.seeder.commitAndPublish()
        }
        h.mountPhoneApp(composeRule)

        // DuplicatePhotosScreen refresh action (from Photos tab QuickAccessRow)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "duplicate")
        ComposeE2eUtils.waitUntilText(composeRule, "重复照片").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "刷新").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()

        // FaceSwapScreen ArrowBack IconButton (from Settings)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        if (!h.isFullEdition) {
            ComposeE2eUtils.scrollVerticalListToText(composeRule, "换脸").performClick()
        } else {
            ComposeE2eUtils.scrollVerticalListToText(composeRule, "AI 插件管理").performClick()
            ComposeE2eUtils.scrollVerticalListToText(composeRule, "进入换脸").performClick()
        }
        ComposeE2eUtils.waitUntilText(composeRule, "源人脸图").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").assertIsDisplayed()
        assertTrue(
            "FaceSwapScreen must use ArrowBack IconButton instead of Text('返回')",
            composeRule.onAllNodesWithText("返回").fetchSemanticsNodes(false).isEmpty(),
        )
        composeRule.onNodeWithContentDescription("返回").performClick()
    }

    @Test
    fun albumDetail_and_customAlbumDetail_adoptMediaGridCell_and_trashCopy() {
        val h = createHarness()
        val video = runBlocking {
            val v = h.seeder.seedVideo("DCIM/Clips/m4_clip_25s.mp4", durationMs = 25_000L)
            val albumId = h.seeder.seedCustomAlbum("精选片段")
            h.seeder.seedCustomAlbumMedia(albumId, listOf(v.filePath))
            h.seeder.commitAndPublish()
            v
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "相册")

        // Folder AlbumDetailScreen
        ComposeE2eUtils.waitUntilText(composeRule, "Clips").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "0:25", substring = true, useUnmergedTree = true).assertIsDisplayed()
        assertTrue(
            "AlbumDetailScreen must render MediaGridCell VIDEO_BADGE at BottomStart",
            composeRule.onAllNodesWithTag(MediaGridCellTestTags.VIDEO_BADGE, useUnmergedTree = true)
                .fetchSemanticsNodes(false)
                .isNotEmpty(),
        )
        ComposeE2eUtils.waitUntilContentDescription(composeRule, video.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "删除").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "移入回收站", substring = true).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "30 天内可在回收站恢复", substring = true).assertIsDisplayed()
        assertTrue(
            "AlbumDetailScreen trash dialog must not contain '此操作不可撤销'",
            composeRule.onAllNodesWithText("此操作不可撤销", substring = true)
                .fetchSemanticsNodes(false)
                .isEmpty(),
        )
        composeRule.onNodeWithText("取消").performClick()
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()

        // CustomAlbumDetailScreen
        ComposeE2eUtils.waitUntilText(composeRule, "分类").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "精选片段").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "0:25", substring = true, useUnmergedTree = true).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, video.fileName).performTouchInput { longClick() }
        assertTrue(
            "CustomAlbumDetailScreen must render MediaGridCell SELECTION_BADGE",
            composeRule.onAllNodesWithTag(MediaGridCellTestTags.SELECTION_BADGE, useUnmergedTree = true)
                .fetchSemanticsNodes(false)
                .isNotEmpty(),
        )
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "移出当前分类").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "该分类下暂无媒体").assertIsDisplayed()
    }

    @Test
    fun analysisProgressGrid_rendersInDarkThemeWithoutCrash() {
        val progress = StageFileProgress(
            stageId = "core:face",
            displayName = "人脸识别",
            completedCount = 1,
            totalCount = 4,
            files = listOf(
                FileProgress("/tmp/a.jpg", FileProcessingStatus.COMPLETED),
                FileProgress("/tmp/b.jpg", FileProcessingStatus.PROCESSING),
                FileProgress("/tmp/c.jpg", FileProcessingStatus.PENDING),
                FileProgress("/tmp/d.jpg", FileProcessingStatus.FAILED),
            ),
        )
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AnalysisProgressGrid(stageProgress = progress)
                }
            }
        }
        ComposeE2eUtils.waitUntilText(composeRule, "人脸识别").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "25%").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "已完成 1 / 4 张照片").assertIsDisplayed()
    }

    @Test
    fun permissionGate_cardLayoutAndActionCallback() {
        var requested = false
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                PermissionGate(onRequest = { requested = true })
            }
        }
        ComposeE2eUtils.waitUntilText(composeRule, "需要存储权限").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "去授权").performClick()
        assertTrue("PermissionGate button must invoke onRequest", requested)
    }

    @Test
    fun faceSwap_initialViewport360dp_ctaButtonFullyVisibleAndUnclipped() {
        val h = createHarness()
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                Box(modifier = Modifier.width(360.dp).height(780.dp)) {
                    FaceSwapScreen(
                        viewModel = h.faceSwapViewModel,
                        onBack = {},
                    )
                }
            }
        }

        ComposeE2eUtils.waitUntilText(composeRule, "源人脸图").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "目标图").assertIsDisplayed()

        val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val ctaNode = ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("开始换脸") and hasClickAction(),
        )
        ctaNode.assertIsDisplayed()
        val ctaBounds = ctaNode.fetchSemanticsNode().boundsInRoot
        val minTouchPx = with(composeRule.density) { 48.dp.toPx() }

        assertTrue(
            "FaceSwap CTA top (${ctaBounds.top}) must be >= root.top (${rootBounds.top})",
            ctaBounds.top >= rootBounds.top - 1f,
        )
        assertTrue(
            "FaceSwap CTA bottom (${ctaBounds.bottom}) must be completely visible above root.bottom (${rootBounds.bottom})",
            ctaBounds.bottom <= rootBounds.bottom + 1f,
        )
        assertTrue(
            "FaceSwap CTA height (${ctaBounds.height}) must be >= 48dp ($minTouchPx px)",
            ctaBounds.height >= minTouchPx - 1f,
        )
    }
}
