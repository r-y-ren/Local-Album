package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Tier-3 E2E suite (runs on BOTH `fullDebug` and `liteDebug`):
 * - Local hierarchical folder albums: Grid drill-down, breadcrumbs, `BackHandler`, Tree toggle
 * - `AlbumDetailScreen`: Grid vs `DateGroupedView` (H4 Paging 3 + child sub-albums header),
 *   media filter, multi-select `BackHandler` (H21)
 * - 3-level custom virtual albums (`旅行` › `日本` › `京都`): deduplicated subtree counts (M3),
 *   drill-down, `CustomAlbumDetailScreen` (`含子分类` vs `仅本级`), virtual move/remove,
 *   cycle guard, and safe album deletion without deleting original files.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class MultiLevelAlbumsE2eTest {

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
    fun localHierarchicalAlbums_gridDrillBreadcrumbsTreeToggle_andAlbumDetailDateGroupedView() {
        val h = createHarness()
        val (tokyoPhoto, kyotoPhoto, tripVideo) = runBlocking {
            h.seeder.seedPhoto("DCIM/cover.png", color = Color.GRAY)
            val p1 = h.seeder.seedPhoto("DCIM/Trips/tokyo_tower.png", color = Color.RED)
            val p2 = h.seeder.seedPhoto("DCIM/Trips/Japan/kyoto_shrine.png", color = Color.GREEN)
            val v1 = h.seeder.seedVideo("DCIM/Trips/shinkansen.mp4", durationMs = 12_000L)
            h.seeder.commitAndPublish()
            Triple(p1, p2, v1)
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "相册")

        // 1. Hierarchical grid drill-down into DCIM -> Trips -> Japan
        ComposeE2eUtils.waitUntilText(composeRule, "DCIM").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "Trips").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "查看「Trips」直属媒体").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "Japan").assertIsDisplayed()

        // Press Back -> pops drill stack one level back to DCIM
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("查看「Trips」直属媒体"))
        ComposeE2eUtils.waitUntilText(composeRule, "Trips").assertIsDisplayed()

        // Re-drill into Trips and open AlbumDetailScreen for Trips (which has child folder Japan!)
        composeRule.onNodeWithText("Trips").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "查看「Trips」直属媒体").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, tokyoPhoto.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, tripVideo.fileName).assertIsDisplayed()

        // 2. H4: Switch to DateGroupedView via unified DisplayOptionsButton and confirm BOTH child sub-album Japan AND photos render
        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "按日期分组").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "子相册 (1)").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "Japan").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, tokyoPhoto.fileName).assertIsDisplayed()

        // 3. H21: Enter multi-select in AlbumDetailScreen and exit via BackHandler
        composeRule.onNodeWithText(tokyoPhoto.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("已选 1 项"))

        // 4. Drill into child sub-album Japan directly from DateGroupedView header!
        composeRule.onNodeWithText("Japan").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, kyotoPhoto.fileName).assertIsDisplayed()

        // Return to AlbumsTab and verify unified DisplayOptionsButton switches to Tree mode cleanly
        composeRule.onNodeWithContentDescription("返回").performClick()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "树形目录").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "DCIM").assertIsDisplayed()
    }

    @Test
    fun customMultiLevelAlbums_threeLevels_dedupCounts_virtualMoveRemove_andSafeDelete() {
        val h = createHarness()
        val (sharedPhoto, kyotoOnlyPhoto, travelDirectPhoto, travelId, kyotoId) = runBlocking {
            val pShared = h.seeder.seedPhoto("DCIM/Trips/shared_mount.png", color = Color.BLUE)
            val pKyoto = h.seeder.seedPhoto("DCIM/Trips/kyoto_temple.png", color = Color.RED)
            val pDirect = h.seeder.seedPhoto("DCIM/Trips/flight_ticket.png", color = Color.YELLOW)

            val rootId = h.seeder.seedCustomAlbum("旅行", parentId = null, memberPaths = listOf(pDirect.filePath))
            val japanId = h.seeder.seedCustomAlbum("日本", parentId = rootId, memberPaths = listOf(pShared.filePath))
            val leafId = h.seeder.seedCustomAlbum("京都", parentId = japanId, memberPaths = listOf(pShared.filePath, pKyoto.filePath))
            h.seeder.commitAndPublish()
            Tuple5(pShared, pKyoto, pDirect, rootId, leafId)
        }

        // Cycle prevention check in real Room repository
        runBlocking {
            assertFalse(
                "Moving root album under its own grandchild must be rejected",
                h.albumRepository.moveCustomAlbum(travelId, kyotoId),
            )
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "分类").performClick()

        // Drill into 旅行 -> verify deduplicated subtree count = 3 (sharedPhoto counted ONCE, not twice!)
        ComposeE2eUtils.waitUntilText(composeRule, "旅行").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "含子分类共 3 项 · 本级直属 1 项").assertIsDisplayed()

        // Open 旅行 CustomAlbumDetailScreen
        composeRule.onNodeWithText("打开「旅行」全部媒体").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "含子分类 (3)").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, sharedPhoto.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, kyotoOnlyPhoto.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, travelDirectPhoto.fileName).assertIsDisplayed()

        // Toggle to "仅本级 (1)" -> only travelDirectPhoto shows
        composeRule.onNodeWithText("含子分类 (3)").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "仅本级 (1)").assertIsDisplayed()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(kyotoOnlyPhoto.fileName))
        ComposeE2eUtils.waitUntilContentDescription(composeRule, travelDirectPhoto.fileName).assertIsDisplayed()

        // Multi-select travelDirectPhoto -> BackHandler exits -> re-select -> virtually remove from album
        composeRule.onNodeWithContentDescription(travelDirectPhoto.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("已选 1 项"))

        composeRule.onNodeWithContentDescription(travelDirectPhoto.fileName).performTouchInput { longClick() }
        // Verify trash dialog points users to bottom bar ("底栏") rather than old top bar, then cancel & remove virtually
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "移入回收站").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "底栏", substring = true).assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("取消") and hasAnyAncestor(isDialog())).performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "移出当前分类").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "该分类下暂无媒体").assertIsDisplayed()

        // Original photo must remain untouched in Room media_items!
        assertNotNull(
            "Removing photo from virtual album must NEVER delete media_items row",
            runBlocking { h.database.mediaDao().getByFilePathLight(travelDirectPhoto.filePath) },
        )

        // Delete virtual album "旅行" from more menu -> deletes album tree only, preserves all media on disk & Room!
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除分类").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除分类") and hasAnyAncestor(isDialog()),
        ).performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义多级分类").assertIsDisplayed()
        runBlocking {
            assertEquals("All custom albums in deleted subtree must be removed", 0, h.database.customAlbumDao().getAllAlbums().size)
            assertNotNull(h.database.mediaDao().getByFilePathLight(sharedPhoto.filePath))
            assertNotNull(h.database.mediaDao().getByFilePathLight(kyotoOnlyPhoto.filePath))
            assertTrue(java.io.File(sharedPhoto.filePath).isFile)
        }
    }

    @Test
    fun tagsHub_createListToggle_tagDetailRemoveAndAutoBack_andBatchDeleteTagsPreservesMedia() {
        val h = createHarness()
        val (photoA, photoB) = runBlocking {
            val pA = h.seeder.seedPhoto("DCIM/Tags/sunrise.png", color = Color.RED)
            val pB = h.seeder.seedPhoto("DCIM/Tags/ocean.png", color = Color.BLUE)
            h.seeder.seedUserTag("日出", colorHex = "#EF5350", pinned = true, filePaths = listOf(pA.filePath, pB.filePath))
            h.seeder.seedUserTag("海风", colorHex = "#42A5F5", pinned = false, filePaths = listOf(pB.filePath))
            h.seeder.commitAndPublish()
            pA to pB
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        ComposeE2eUtils.waitUntilText(composeRule, "标签").performClick()

        // 1. Both custom tags appear in TagsHub, while smart tags section stays hidden when 0 smart hits exist
        ComposeE2eUtils.waitUntilText(composeRule, "日出").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "海风").assertIsDisplayed()
        assertTrue(
            "TagsHub must hide 智能识别标签 section when library has 0 smart tag hits",
            composeRule.onAllNodes(hasText("智能识别标签"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        composeRule.onNodeWithContentDescription("新建标签").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "新建标签").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction() and hasAnyAncestor(isDialog()))
            .performTextInput("夜景")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("创建") and hasAnyAncestor(isDialog())).performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, isDialog())
        ComposeE2eUtils.waitUntilText(composeRule, "夜景").assertIsDisplayed()

        // 2. Switch between Card Grid and Compact List via unified DisplayOptionsButton
        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "紧凑列表").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "日出").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "卡片网格").performClick()

        // 3. Open "日出" -> TagDetailScreen -> remove photoA from tag -> Back returns cleanly to TagsHub!
        ComposeE2eUtils.waitUntilText(composeRule, "日出").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoB.fileName).assertIsDisplayed()

        composeRule.onNodeWithContentDescription(photoA.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "移出标签").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(photoA.fileName))
        assertNotNull(
            "Removing media from a tag must never delete the photo from Room",
            runBlocking { h.database.mediaDao().getByFilePathLight(photoA.filePath) },
        )

        // Delete "日出" tag from TagDetailScreen MoreVert menu -> auto-returns to TagsHub!
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除标签").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除标签") and hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("日出"))
        ComposeE2eUtils.waitUntilText(composeRule, "海风").assertIsDisplayed()

        // 4. Long-press multi-select batch-delete remaining tags ("海风" + "夜景") -> media untouched!
        composeRule.onNodeWithText("海风").performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 个标签").assertIsDisplayed()
        composeRule.onNodeWithText("夜景").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "已选 2 个标签").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "删除所选标签").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除标签") and hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义标签").assertIsDisplayed()
        runBlocking {
            assertEquals(0, h.database.userTagDao().getTagsWithCounts().size)
            assertFalse(h.database.mediaDao().getByFilePathLight(photoA.filePath)?.isTrashed == true)
            assertFalse(h.database.mediaDao().getByFilePathLight(photoB.filePath)?.isTrashed == true)
        }
    }

    private data class Tuple5<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)
}
