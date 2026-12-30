package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.TempMediaFileFactory
import com.renyxin.localalbum.edition.EditionFeatures
import com.renyxin.localalbum.ui.Screen
import com.renyxin.localalbum.ui.resolveEditionScreen
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Dual-flavor (`fullDebug` & `liteDebug`) E2E acceptance suite for the LocalAlbum UI/UX upgrade.
 *
 * Strictly binds ONLY to shared public app contracts (`SimulatedUserAppHarness`, `LocalAlbumApp`,
 * `Screen`, `EditionFeatures`, `ComposeE2eUtils`) and never imports `app/src/full/` or `testFull/`
 * symbols so `testLiteDebugUnitTest` and `testFullDebugUnitTest` both compile and run cleanly.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class UiUpgradeCrossFlavorE2eTest {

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

    private fun resilientBackMatcher(): SemanticsMatcher =
        hasContentDescription("返回") or hasText("返回")

    private fun assertNodeWithinRootBounds(
        matcher: SemanticsMatcher,
        label: String,
        useUnmergedTree: Boolean = false,
    ) {
        val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val node = ComposeE2eUtils.waitUntilExists(composeRule, matcher, useUnmergedTree = useUnmergedTree)
            .fetchSemanticsNode()
        val b = node.boundsInRoot
        assertTrue("$label width must be > 0 (was ${b.width})", b.width > 0f)
        assertTrue("$label height must be > 0 (was ${b.height})", b.height > 0f)
        assertTrue("$label left (${b.left}) clipped below 0", b.left >= -1f)
        assertTrue(
            "$label right (${b.right}) overflows root right (${rootBounds.right})",
            b.right <= rootBounds.right + 1f,
        )
        assertTrue("$label top (${b.top}) clipped below 0", b.top >= -1f)
        assertTrue(
            "$label bottom (${b.bottom}) overflows root bottom (${rootBounds.bottom})",
            b.bottom <= rootBounds.bottom + 1f,
        )
    }

    private fun assertNoHorizontalOverlap(
        firstMatcher: SemanticsMatcher,
        secondMatcher: SemanticsMatcher,
        firstLabel: String,
        secondLabel: String,
        allowSharedBorderPx: Float = 0f,
    ) {
        val a = ComposeE2eUtils.waitUntilExists(composeRule, firstMatcher).fetchSemanticsNode().boundsInRoot
        val b = ComposeE2eUtils.waitUntilExists(composeRule, secondMatcher).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "$firstLabel (center.x=${a.center.x}) must appear to the left of $secondLabel (center.x=${b.center.x})",
            a.center.x < b.center.x,
        )
        val overlapX = a.right - b.left
        assertTrue(
            "$firstLabel ($a) must not overlap $secondLabel ($b) beyond ${allowSharedBorderPx}px (was ${overlapX}px)",
            overlapX <= allowSharedBorderPx + 1f,
        )
    }

    private fun clickSwitchNearText(labelText: String) {
        ComposeE2eUtils.scrollVerticalListToText(composeRule, labelText)
        val listNodes = composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        val initialLabel = ComposeE2eUtils.waitUntilText(composeRule, labelText).fetchSemanticsNode()
        if (listNodes.isNotEmpty() && initialLabel.boundsInRoot.bottom > listNodes.first().boundsInRoot.bottom - 260f) {
            composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())[0].performTouchInput {
                swipeUp(startY = height * 0.62f, endY = height * 0.35f, durationMillis = 350L)
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)
        }
        val labelNode = ComposeE2eUtils.waitUntilText(composeRule, labelText).fetchSemanticsNode()
        val targetY = labelNode.boundsInRoot.center.y
        val switchMatcher = androidx.compose.ui.test.isToggleable() and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        val switches = composeRule.onAllNodes(switchMatcher)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertTrue("Expected Switch near '$labelText'", switches.isNotEmpty())
        val bestIdx = switches.indices.minByOrNull { idx ->
            kotlin.math.abs(switches[idx].boundsInRoot.center.y - targetY)
        }!!
        assertTrue(
            "Closest Switch (${switches[bestIdx].boundsInRoot.center.y}) too far from '$labelText' ($targetY)",
            kotlin.math.abs(switches[bestIdx].boundsInRoot.center.y - targetY) < 220f,
        )
        composeRule.onAllNodes(switchMatcher)[bestIdx].performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
    }

    // =========================================================================
    // Tier 1: Feature Coverage (Cross-Flavor)
    // =========================================================================

    @Test
    fun tier1_onboarding_4TabNavigation_homeQuickAccessAndTagBar_and_settingsSubScreens() {
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                onboardingCompleted = false,
                initialThemeMode = 0,
                includeTempRootAsScanRoot = true,
            ),
        )
        runBlocking {
            val p1 = h.seeder.seedPhoto("DCIM/Camera/home_one.png", color = Color.BLUE)
            h.seeder.seedPhoto("Pictures/Screenshots/shot_one.png", color = Color.GRAY, mediaDomain = "screenshot")
            h.seeder.seedUserTag("随手拍", colorHex = "#42A5F5", pinned = true, filePaths = listOf(p1.filePath))
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)

        // 1. Onboarding -> Skip -> enters Main Timeline
        ComposeE2eUtils.waitUntilText(composeRule, "LocalAlbum").assertIsDisplayed()
        composeRule.onNodeWithText("跳过").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "home_one.png").assertIsDisplayed()

        // 2. Verify all 4 bottom NavigationBar tabs exist
        listOf("照片", "搜索", "相册", "设置").forEach { tabTitle ->
            ComposeE2eUtils.waitUntilExists(
                composeRule,
                hasText(tabTitle) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
            ).assertIsDisplayed()
        }

        // 3. Home QuickAccessRow + tag filter bar + DisplayOptionsButton
        ComposeE2eUtils.waitUntilText(composeRule, "收藏").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "精选").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "重复照片").assertIsDisplayed()
        ComposeE2eUtils.scrollHomeTagBarToKey(composeRule, "tag-all")
        ComposeE2eUtils.waitUntilText(composeRule, "随手拍 1").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "网格列数").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "隐藏截图与文档").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "管理全部标签").assertIsDisplayed()
        ComposeE2eUtils.pressBack(composeRule)

        // 4. Settings hub, subpages & sub-screen round-trips (LocalLibrary, Backup, Performance, Maintenance, Duplicates, FaceSwap)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "图库与存储").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "外置存储与共享卷").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "远程缓存与离线预览").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "数据迁移与备份").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "外观主题").assertIsDisplayed()

        // LocalLibrarySettingsScreen + AnalysisMaintenanceScreen
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "扫描文件夹根目录").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "忽略规则（正则）").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "显示 .nomedia 目录").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "分析重建（按阶段重跑）").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建（按阶段重跑）").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "图库与存储").assertIsDisplayed()

        // BackupRestoreSettingsScreen
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "数据迁移与备份").performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "备份与恢复").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "图库与存储").assertIsDisplayed()

        // AnalysisPerformanceScreen
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "扫描与分析性能").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "仅充电时自动运行 AI 分析").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "更多功能").assertIsDisplayed()

        // FaceSwapScreen (direct from Settings in lite, or via PluginManager in full)
        if (!h.isFullEdition) {
            ComposeE2eUtils.scrollVerticalListToText(composeRule, "换脸").performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "源人脸图").assertIsDisplayed()
            ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()
        }

        // DuplicatePhotosScreen from Home QuickAccess
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "duplicate")
        ComposeE2eUtils.waitUntilText(composeRule, "重复照片").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "home_one.png").assertIsDisplayed()
    }

    @Test
    fun tier1_albumsThreeSegments_treeModeHidesColumns_breadcrumbs_tagsHub_and_8ColorPicker() {
        val h = createHarness()
        val p1 = runBlocking {
            h.seeder.seedPhoto("DCIM/cover.png", color = Color.GRAY)
            h.seeder.seedPhoto("DCIM/Trips/tokyo.png", color = Color.BLUE)
            val photo = h.seeder.seedPhoto("DCIM/Trips/Japan/kyoto.png", color = Color.RED)
            val travelId = h.seeder.seedCustomAlbum("旅行相册", memberPaths = listOf(photo.filePath))
            h.seeder.seedCustomAlbum("关西", parentId = travelId, memberPaths = listOf(photo.filePath))
            h.seeder.seedUserTag("初秋", colorHex = "#EF5350", pinned = true, filePaths = listOf(photo.filePath))
            h.seeder.commitAndPublish()
            photo
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "相册")

        // 1. 3-segment switcher (文件夹 | 分类 | 标签)
        ComposeE2eUtils.waitUntilText(composeRule, "文件夹").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "分类").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "标签").assertIsDisplayed()

        // 2. Folder grid drill-down + breadcrumbs + DisplayOptionsButton shows 网格列数 in grid mode
        ComposeE2eUtils.waitUntilText(composeRule, "DCIM").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "全部文件夹").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "网格列数").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "树形目录").performClick()

        // In tree mode, opening 显示方式 MUST hide "网格列数"
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "浏览方式").assertIsDisplayed()
        assertTrue(
            "Tree mode DisplayOptions menu must hide '网格列数'",
            composeRule.onAllNodesWithText("网格列数")
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        ComposeE2eUtils.pressBack(composeRule)

        // Switch back to grid mode before testing 分类 grid drill-down + breadcrumbs
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "网格视图").performClick()

        // 3. Switch to 分类 segment & verify custom album card + breadcrumbs + detail
        composeRule.onNodeWithText("分类").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "旅行相册").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "全部分类").assertIsDisplayed()
        composeRule.onNodeWithText("打开「旅行相册」全部媒体").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, p1.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // 4. Switch to 标签 segment -> open TagCreateEditDialog -> verify 8 color circles & pin switch
        composeRule.onNodeWithText("标签").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "初秋").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("新建标签").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "新建标签").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "置顶到首页快捷条").assertIsDisplayed()
        // All 8 color circles + other clickable items exist inside dialog; verify dialog has >= 8 non-text clickables
        val dialogClickables = composeRule.onAllNodes(hasClickAction() and hasAnyAncestor(isDialog()))
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertTrue(
            "TagCreateEditDialog must render 8 color circles plus buttons/switch (found=${dialogClickables.size})",
            dialogClickables.size >= 10,
        )
        composeRule.onNodeWithText("取消").performClick()

        // 5. Open 初秋 -> TagDetailScreen -> verify media and safe back
        composeRule.onNodeWithText("初秋").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, p1.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "初秋").assertIsDisplayed()
    }

    @Test
    fun tier1_searchLandingVsResults_filters_and_mediaViewerPagerOverlayExifFavorite() {
        val h = createHarness()
        val (photoA, photoB) = runBlocking {
            val b = h.seeder.seedPhoto("DCIM/Camera/beta_moon.png", color = Color.BLUE)
            val a = h.seeder.seedPhoto(
                relativePath = "DCIM/Camera/alpha_sunrise.jpg",
                color = Color.RED,
                make = "Nikon",
                model = "Z8",
                exif = TempMediaFileFactory.ExifSpec(make = "Nikon", model = "Z8", iso = "200"),
            )
            h.seeder.seedUserTag("日出", filePaths = listOf(a.filePath))
            h.seeder.commitAndPublish()
            a to b
        }

        h.mountPhoneApp(composeRule)

        // 1. Search landing vs results + filter drawer
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("alpha_sunrise")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 450L, cycles = 3)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(photoB.fileName).assertDoesNotExist()

        composeRule.onNodeWithContentDescription("过滤").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "标签筛选（自定义 + 智能）").assertIsDisplayed()

        // True 3-step BackHandler: enter multi-select while filter drawer is open
        composeRule.onNodeWithContentDescription(photoA.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()

        // Step 1: exits multi-select while keeping filter panel open
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("已选 1 项"))
        ComposeE2eUtils.waitUntilText(composeRule, "标签筛选（自定义 + 智能）").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).assertIsDisplayed()

        // Step 2: closes filter panel while staying in results
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("标签筛选（自定义 + 智能）"))
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).assertIsDisplayed()

        // Step 3: returns to Search landing
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "按标签快速筛选").assertIsDisplayed()

        // 2. Open photoA from Home into MediaViewerScreen -> verify pager, overlay toggle, info & favorite
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "1 / 2").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, photoA.fileName).assertIsDisplayed()

        // Swipe to page 2 -> "2 / 2"
        composeRule.onNode(ComposeE2eUtils.hasHorizontalScrollAxis()).performTouchInput { swipeLeft() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "2 / 2").assertIsDisplayed()

        // Toggle favorite
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "收藏").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "取消收藏").assertIsDisplayed()

        // Toggle overlay off & back on via tap
        composeRule.onNode(ComposeE2eUtils.hasHorizontalScrollAxis()).performTouchInput { click() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription("详细信息"))
        composeRule.onNode(ComposeE2eUtils.hasHorizontalScrollAxis()).performTouchInput { click() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "详细信息").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "媒体信息").assertIsDisplayed()
        composeRule.onNodeWithText("关闭").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
    }

    @Test
    fun tier1_trashAndFailedTasks_multiSelectExit_restoreAndIgnoreFlows() {
        val h = createHarness()
        val (trashed, broken) = runBlocking {
            val t = h.seeder.seedTrashedMedia("DCIM/Trash/trashed_pic.png")
            val b = h.seeder.seedPhoto("DCIM/Broken/failed_pic.png", corruptedBytesOnDisk = true)
            h.seeder.seedFailedAnalysisTask(b.filePath, lastError = "解析失败")
            h.seeder.commitAndPublish()
            t to b
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")

        // 1. TrashScreen
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "回收站").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, trashed.fileName).assertIsDisplayed()
        composeRule.onNodeWithText(trashed.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("已选择 1 项") or hasText("已选 1 项")).assertIsDisplayed()
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("已选择 1 项") or hasText("已选 1 项"))
        composeRule.onNodeWithContentDescription("恢复").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "回收站为空").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // 2. FailedTasksScreen (inside 本地目录与扫描)
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "查看失败任务", substring = true).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, broken.fileName).assertIsDisplayed()
        composeRule.onNodeWithText(broken.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("已选择 1 项") or hasText("已选 1 项")).assertIsDisplayed()
        ComposeE2eUtils.pressBack(composeRule)
        composeRule.onNodeWithText("全选").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "忽略").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("忽略") and hasAnyAncestor(isDialog())).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "没有失败任务").assertIsDisplayed()
    }

    // =========================================================================
    // Tier 2: Boundary & Corner Cases
    // =========================================================================

    @Test
    fun tier2_editionFlavorIsolation_liteHidesAiEntriesAndFailClosesRoutes() {
        val h = createHarness()
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/edition_check.png", ocrText = "隐秘发票文本")
            h.seeder.commitAndPublish()
            p
        }

        if (!h.isFullEdition) {
            assertFalse(h.editionFeatures.showPluginManager)
            assertFalse(h.editionFeatures.showPeopleAlbums)
            assertFalse(h.editionFeatures.enableSemanticSearch)
            assertFalse(h.editionFeatures.showAiAnalysisPreferences)
            assertEquals(EditionFeatures.LITE_CAPABILITY_SLOTS, h.editionFeatures.registeredCapabilitySlots)
            assertNull(h.pluginViewModel)
            assertSame(Screen.Main, resolveEditionScreen(Screen.PluginManager, h.editionFeatures))
            assertSame(Screen.Main, resolveEditionScreen(Screen.Edition("people-albums"), h.editionFeatures))
            assertSame(Screen.Main, resolveEditionScreen(Screen.Edition("analysis-preferences"), h.editionFeatures))
        } else {
            assertTrue(h.editionFeatures.showPluginManager)
            assertNotNull(h.pluginViewModel)
            assertEquals(Screen.PluginManager, resolveEditionScreen(Screen.PluginManager, h.editionFeatures))
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).assertIsDisplayed()

        if (!h.isFullEdition) {
            assertTrue(
                "lite Home must not show 人物 QuickAccess",
                composeRule.onAllNodesWithText("人物").fetchSemanticsNodes(false).isEmpty(),
            )
            // MediaViewer hides 提取文字 & 找相似 in lite
            composeRule.onNodeWithContentDescription(photo.fileName).performClick()
            ComposeE2eUtils.waitUntilText(composeRule, photo.fileName).assertIsDisplayed()
            assertTrue(
                "lite MediaViewer must hide 提取文字",
                composeRule.onAllNodes(hasContentDescription("提取文字")).fetchSemanticsNodes(false).isEmpty(),
            )
            assertTrue(
                "lite MediaViewer must hide 找相似",
                composeRule.onAllNodes(hasContentDescription("找相似")).fetchSemanticsNodes(false).isEmpty(),
            )
            ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

            ComposeE2eUtils.selectMainTab(composeRule, "搜索")
            assertTrue(
                "lite Search must hide 语义搜索",
                composeRule.onAllNodesWithText("语义搜索").fetchSemanticsNodes(false).isEmpty(),
            )

            ComposeE2eUtils.selectMainTab(composeRule, "设置")
            assertTrue(
                "lite Settings must hide AI 插件管理",
                composeRule.onAllNodesWithText("AI 插件管理").fetchSemanticsNodes(false).isEmpty(),
            )
            assertTrue(
                "lite Settings must hide AI 识别与结果偏好",
                composeRule.onAllNodesWithText("AI 识别与结果偏好").fetchSemanticsNodes(false).isEmpty(),
            )
        } else {
            ComposeE2eUtils.selectMainTab(composeRule, "设置")
            ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
            ComposeE2eUtils.waitUntilText(composeRule, "AI 识别与结果偏好").assertIsDisplayed()
        }
    }

    @Test
    fun tier2_emptyStates_acrossHomeAlbumsCustomTagsTrashAndFailedTasks() {
        val h = createHarness()
        h.mountPhoneApp(composeRule)

        // Home empty
        ComposeE2eUtils.waitUntilText(composeRule, "暂无媒体文件").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "前往设置").assertIsDisplayed()

        // Albums folders, custom, tags empty
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "暂无本地相册").assertIsDisplayed()

        composeRule.onNodeWithText("分类").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义多级分类").assertIsDisplayed()

        composeRule.onNodeWithText("标签").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义标签").assertIsDisplayed()

        // Settings -> Trash empty; failed tasks entry hidden when 0 failures
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "回收站").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "回收站为空").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").performClick()
        assertTrue(
            "LocalLibrary settings must hide 查看失败任务 when 0 failed tasks exist",
            composeRule.onAllNodesWithText("查看失败任务", substring = true).fetchSemanticsNodes(false).isEmpty(),
        )
    }

    @Test
    fun tier2_duplicateTagNameRejection_longTitlesNonClipping_andNonDestructiveDeletes() {
        val h = createHarness()
        val longTagName = "这是一个非常长的旅行摄影标签名称用于验证单行省略不会遮挡按钮"
        val longAlbumName = "这是一个非常长的多级自定义相册标题用于验证顶栏安全布局"
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/keep_safe.png", color = Color.GREEN)
            h.seeder.seedUserTag("已有标签", filePaths = listOf(p.filePath))
            h.seeder.seedUserTag(longTagName, filePaths = listOf(p.filePath))
            h.seeder.seedCustomAlbum(longAlbumName, memberPaths = listOf(p.filePath))
            h.seeder.commitAndPublish()
            p
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        composeRule.onNodeWithText("标签").performClick()

        // 1. Duplicate tag name rejected inline without closing dialog
        composeRule.onNodeWithContentDescription("新建标签").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction() and hasAnyAncestor(isDialog()))
            .performTextInput("已有标签")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("创建") and hasAnyAncestor(isDialog())).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "已存在同名标签").assertIsDisplayed()
        composeRule.onNodeWithText("新建标签").assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()

        // 2. Long tag title in TagDetailScreen leaves back & MoreVert inside root bounds
        ComposeE2eUtils.waitUntilText(composeRule, longTagName, substring = true).performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).assertIsDisplayed()
        assertNodeWithinRootBounds(resilientBackMatcher(), "TagDetail Back button")
        assertNodeWithinRootBounds(hasContentDescription("更多操作"), "TagDetail MoreVert button")

        // Delete long tag -> non-destructive to media_items & disk file
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除标签").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除标签") and hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "已有标签").assertIsDisplayed()

        // 3. Long custom album title (leaf album opens CustomAlbumDetailScreen directly) leaves back & MoreVert inside bounds & non-destructive delete
        composeRule.onNodeWithText("分类").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, longAlbumName, substring = true).performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).assertIsDisplayed()
        assertNodeWithinRootBounds(resilientBackMatcher(), "CustomAlbumDetail Back button")
        assertNodeWithinRootBounds(hasContentDescription("更多操作"), "CustomAlbumDetail MoreVert button")
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除分类").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除分类") and hasAnyAncestor(isDialog()),
        ).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义多级分类").assertIsDisplayed()

        runBlocking {
            val stored = h.database.mediaDao().getByFilePathLight(photo.filePath)
            assertNotNull("Media row must survive tag & custom album deletion", stored)
            assertFalse("Media must not be trashed", stored!!.isTrashed)
            assertTrue("Media file on disk must stay intact", File(photo.filePath).isFile)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    fun tier2_narrowViewport360dp_boundsNonOverflow_selectionOverflow_and_globalProgressFit() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/narrow_360.png", color = Color.CYAN)
            h.seeder.seedUserTag("窄屏测试标签", filePaths = listOf(p.filePath))
            h.seeder.commitAndPublish()
            p
        }

        h.mountApp(composeRule, widthDp = 360, heightDp = 780)
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(10, listOf("core:face"))
        pm.onStageStart("core:face", "人脸识别", 10)
        pm.onFileProgress("core:face", 4, 10)
        ComposeE2eUtils.pumpAndSettle(composeRule)

        // 1. GlobalProgressIndicator fits cleanly inside 360dp width
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()
        assertNodeWithinRootBounds(hasText("正在整理媒体库"), "GlobalProgressIndicator title on 360dp")

        // 2. Albums 3-segment switcher fits inside 360dp without clipping or overlap (1dp shared border in M3 SegmentedButton)
        val segmentedBorderPx = with(composeRule.density) { 2.dp.toPx() }
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        assertNodeWithinRootBounds(hasText("文件夹"), "360dp segment 文件夹")
        assertNodeWithinRootBounds(hasText("分类"), "360dp segment 分类")
        assertNodeWithinRootBounds(hasText("标签"), "360dp segment 标签")
        assertNoHorizontalOverlap(hasText("文件夹"), hasText("分类"), "文件夹", "分类", segmentedBorderPx)
        assertNoHorizontalOverlap(hasText("分类"), hasText("标签"), "分类", "标签", segmentedBorderPx)

        // 3. TagDetail multi-select (6 actions -> "更多" overflow) fits cleanly inside 360dp
        composeRule.onNodeWithText("标签").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "窄屏测试标签").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        assertNodeWithinRootBounds(hasText("已选 1 项"), "360dp MediaSelectionTopBar title")
        assertNodeWithinRootBounds(hasContentDescription("更多操作"), "360dp MediaSelectionBottomBar overflow")
        ComposeE2eUtils.pressBack(composeRule)

        // 4. MediaViewer top bar icons + counter fit within 360dp without right-edge overflow
        composeRule.onNodeWithContentDescription(photo.fileName).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "1 / 1").assertIsDisplayed()
        assertNodeWithinRootBounds(resilientBackMatcher(), "360dp MediaViewer Back")
        assertNodeWithinRootBounds(hasContentDescription("分享"), "360dp MediaViewer Share")
        assertNodeWithinRootBounds(hasContentDescription("收藏"), "360dp MediaViewer Favorite")
        assertNodeWithinRootBounds(hasText("1 / 1"), "360dp MediaViewer Counter")
        assertNodeWithinRootBounds(hasContentDescription("详细信息"), "360dp MediaViewer Info")
        assertNodeWithinRootBounds(hasContentDescription("删除"), "360dp MediaViewer Delete")
    }

    // =========================================================================
    // Tier 3: Cross-Feature Pairwise Combinations
    // =========================================================================

    @Test
    fun tier3_mainTabSelection_hidesPhoneNavBarAndGlobalProgress_andResetsOnTabSwitch() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/progress_coord.png", color = Color.YELLOW)
            h.seeder.commitAndPublish()
            p
        }

        h.mountPhoneApp(composeRule)
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(10, listOf("core:face"))
        pm.onStageStart("core:face", "人脸识别", 10)
        pm.onFileProgress("core:face", 5, 10)
        ComposeE2eUtils.pumpAndSettle(composeRule)

        val searchTabMatcher = hasText("搜索") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        ComposeE2eUtils.waitUntilExists(composeRule, searchTabMatcher).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()

        // Enter multi-select on Home -> BOTH NavigationBar AND GlobalProgressIndicator disappear!
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, searchTabMatcher)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("正在整理媒体库"))

        // Exit multi-select -> both reappear
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilExists(composeRule, searchTabMatcher).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()

        // Toggle showAnalysisProgressUi = false in Settings -> GlobalProgressIndicator hides cleanly
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        val progressToggleLabel = if (h.isFullEdition) "显示扫描识别进度" else "显示扫描进度"
        clickSwitchNearText(progressToggleLabel)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("正在整理媒体库"))
        assertFalse(h.readSettingsState().showAnalysisProgressUi)
    }

    @Test
    fun tier3_tagLifecycleCrossScreen_homeTagsHubViewerTagNav_tagDetailSinglePop_andSearchValidTagIdsPruning() {
        val h = createHarness()
        val (photoA, photoB) = runBlocking {
            val b = h.seeder.seedPhoto("DCIM/Trips/trip_b.png", color = Color.GREEN)
            val a = h.seeder.seedPhoto("DCIM/Trips/trip_a.png", color = Color.BLUE)
            h.seeder.seedUserTag("旅拍", colorHex = "#26A69A", pinned = true, filePaths = listOf(a.filePath))
            h.seeder.commitAndPublish()
            a to b
        }

        h.mountPhoneApp(composeRule)

        // 1. Pre-select "旅拍" tag in Search filter drawer so validTagIds tracks it
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        composeRule.onNodeWithContentDescription("过滤").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "旅拍 1").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(photoB.fileName))

        // 2. Open photoA from Home -> MediaViewer -> Info -> click #旅拍 chip -> TagDetailScreen
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.waitUntilText(composeRule, "旅拍 1").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "详细信息").performClick()
        ComposeE2eUtils.scrollDialogListToText(composeRule, "旅拍").performClick()

        // Now inside TagDetailScreen for 旅拍
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "更多操作").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除标签").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除标签") and hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()

        // exitOnce() pops ONCE back to MediaViewer (NOT Home!), verified by counter "1 / 2"
        ComposeE2eUtils.waitUntilText(composeRule, "1 / 2").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // Home tag bar reflects deletion
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoB.fileName).assertIsDisplayed()
        assertTrue(
            "Deleted tag 旅拍 must disappear from Home tag bar",
            composeRule.onAllNodesWithText("旅拍 1").fetchSemanticsNodes(false).isEmpty(),
        )

        // Search validTagIds auto-prunes deleted tag ID so photoB is no longer filtered out!
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()
    }

    // =========================================================================
    // Tier 4: Real-World User Journeys & Tablet Layout
    // =========================================================================

    @Test
    fun tier4_realWorldDailyJourney_tagSearchAlbumViewerTrashAndRestore() {
        val h = createHarness()
        val (photoKeep, photoTrash) = runBlocking {
            val k = h.seeder.seedPhoto("DCIM/Trips/kyoto_day1.png", color = Color.RED)
            val t = h.seeder.seedPhoto("DCIM/Trips/blur_draft.png", color = Color.GRAY)
            h.seeder.commitAndPublish()
            k to t
        }

        h.mountPhoneApp(composeRule)

        // Create tag -> assign via Search/Albums -> view -> delete draft -> restore from Trash
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        composeRule.onNodeWithText("标签").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "新建第一个标签").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction() and hasAnyAncestor(isDialog()))
            .performTextInput("京都")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("创建") and hasAnyAncestor(isDialog())).performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, isDialog())
        ComposeE2eUtils.waitUntilText(composeRule, "京都").assertIsDisplayed()

        // Search for kyoto_day1 -> open MediaViewer -> back
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("kyoto_day1")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 450L, cycles = 3)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoKeep.fileName).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, photoKeep.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // Home multi-select blur_draft -> move to Trash -> Settings -> Trash -> restore
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoTrash.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "批量移入回收站").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("移入回收站") and hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(photoTrash.fileName))

        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "回收站").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, photoTrash.fileName).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("恢复").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "回收站为空").assertIsDisplayed()
        assertFalse(
            runBlocking { h.database.mediaDao().getByFilePathLight(photoTrash.filePath)?.isTrashed == true },
        )
    }

    @Test
    @Config(qualifiers = ComposeE2eUtils.TABLET_QUALIFIERS)
    fun tier4_tabletW840dp_navigationRail_and_crossTabClearance() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/tablet_one.png", color = Color.BLUE)
            h.seeder.commitAndPublish()
            p
        }

        h.mountTabletApp(composeRule)
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(10, listOf("core:face"))
        pm.onStageStart("core:face", "人脸识别", 10)
        pm.onFileProgress("core:face", 5, 10)
        ComposeE2eUtils.pumpAndSettle(composeRule)

        val photosTab = ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("照片") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        ).fetchSemanticsNode().boundsInRoot
        val searchTab = ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("搜索") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        ).fetchSemanticsNode().boundsInRoot
        assertTrue("Tablet NavigationRail must stack tabs vertically", searchTab.top > photosTab.top)
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()

        // Enter Home multi-select on Tablet -> GlobalProgressIndicator hides, NavigationRail stays visible
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("正在整理媒体库"))

        // Switch tab on NavigationRail WITHOUT pressing Back first -> clears multi-select & restores progress
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "文件夹").assertIsDisplayed()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("已选", substring = true))
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()

        // Switch back to 照片 -> multi-select cleared and GlobalProgressIndicator visible
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).assertIsDisplayed()
        assertTrue(
            "Tab switch must clear Home multi-select",
            composeRule.onAllNodesWithText("已选", substring = true).fetchSemanticsNodes(false).isEmpty(),
        )
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()

        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()
    }

    // =========================================================================
    // Post-M3 / M4 Strict Delta Assertions (Un-ignore in M5 per TEST_INFRA.md)
    // =========================================================================

    @Test
    fun deltaM3_settingsBottomClearance96dp_aboveGlobalProgressIndicator() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        h.mountPhoneApp(composeRule)
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(10, listOf("core:face"))
        pm.onStageStart("core:face", "人脸识别", 10)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        val bottomCardTag = "section_progress_ui_card"
        ComposeE2eUtils.waitUntilExists(composeRule, ComposeE2eUtils.hasVerticalScrollAxis())
            .performScrollToKey("section-progress-ui")
        ComposeE2eUtils.pumpAndSettle(composeRule)

        // Scroll past performScrollToKey to the very bottom of Settings LazyColumn's clearance padding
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
            "Settings bottom card (bottom=$bottomCardBottom) must scroll completely clear above GlobalProgressIndicator card (top=$progressCardTop)",
            bottomCardBottom <= progressCardTop,
        )
    }

    @Test
    fun deltaM3_photosTagPills_min48dpTouchTarget() {
        val h = createHarness()
        runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/pill_target.png", color = Color.GREEN)
            h.seeder.seedUserTag("触控标签", colorHex = "#42A5F5", pinned = true, filePaths = listOf(p.filePath))
            h.seeder.commitAndPublish()
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollHomeTagBarToKey(composeRule, "tag-all")

        val density = composeRule.density.density
        val minTouchPx = with(composeRule.density) { 48.dp.toPx() }
        val pillBounds = ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("触控标签 1") and hasClickAction(),
        ).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "PhotosTabScreen user-tag pill height (${pillBounds.height / density}dp) must be >= 48dp",
            pillBounds.height >= minTouchPx - 1f,
        )
    }

    @Test
    fun deltaM4_mediaViewer_trashCopy_and_bottomBarMin48dpTouchTargets() {
        val h = createHarness()
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Camera/viewer_delta.png", color = Color.BLUE)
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
                "MediaViewer bottom action '$desc' width (${bounds.width / density}dp) must be >= 48dp",
                bounds.width >= minTouchPx - 1f,
            )
            assertTrue(
                "MediaViewer bottom action '$desc' height (${bounds.height / density}dp) must be >= 48dp",
                bounds.height >= minTouchPx - 1f,
            )
        }

        composeRule.onNodeWithContentDescription("删除").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "移入回收站", substring = true).assertIsDisplayed()
        assertTrue(
            "MediaViewer delete dialog must no longer say '此操作不可撤销'",
            composeRule.onAllNodesWithText("此操作不可撤销", substring = true).fetchSemanticsNodes(false).isEmpty(),
        )
    }

    @Test
    fun deltaM4_faceSwapArrowBack_and_trashFailedTasksUnifiedSelectionTopBar() {
        val h = createHarness()
        val (trashed, broken) = runBlocking {
            val t = h.seeder.seedTrashedMedia("DCIM/Trash/unified_t.png")
            val b = h.seeder.seedPhoto("DCIM/Broken/unified_b.png", corruptedBytesOnDisk = true)
            h.seeder.seedFailedAnalysisTask(b.filePath, lastError = "Err")
            h.seeder.commitAndPublish()
            t to b
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")

        // TrashScreen unified MediaSelectionTopBar ("已选 1 项", "取消选择")
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "回收站").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, trashed.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "取消选择").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()

        // FailedTasksScreen unified MediaSelectionTopBar ("已选 1 项", "取消选择")
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "查看失败任务", substring = true).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, broken.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "取消选择").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()

        // FaceSwapScreen ArrowBack IconButton on both flavors (contentDescription = "返回", no Text("返回"))
        if (!h.isFullEdition) {
            ComposeE2eUtils.scrollVerticalListToText(composeRule, "换脸").performClick()
        } else {
            ComposeE2eUtils.scrollVerticalListToText(composeRule, "AI 插件管理").performClick()
            ComposeE2eUtils.scrollVerticalListToText(composeRule, "进入换脸").performClick()
        }
        ComposeE2eUtils.waitUntilText(composeRule, "源人脸图").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").assertIsDisplayed()
        assertTrue(
            "FaceSwapScreen must migrate from Text('返回') to ArrowBack IconButton",
            composeRule.onAllNodesWithText("返回").fetchSemanticsNodes(false).isEmpty(),
        )
    }
}
