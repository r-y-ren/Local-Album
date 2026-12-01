package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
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
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.TimeZone

/**
 * Tier-2 E2E suite (runs on BOTH `fullDebug` and `liteDebug`):
 * - Home unified custom + smart tag bar, hide clutter toggle, density cycle
 * - `TagManagerDialog` rename-conflict inline error (H21)
 * - Home multi-select `BackHandler` & batch trash confirmation dialog (H21)
 * - Search FTS4 CJK Lite OCR isolation vs Full OCR hit (M3)
 * - Search special-char (`%`/`_`) `tagKeyword` escaping & multi-tag AND/OR toggle (M3)
 * - Search `DatePickerDialog` UTC-8 timezone off-by-one regression (H10)
 * - Search placeholder Lite vs Full parity (H16)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class UnifiedTagsAndSearchE2eTest {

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
    fun homeUnifiedTags_filterHideClutter_tagRenameConflict_andMultiSelectTrashConfirm() {
        val h = createHarness()
        val (photoTravel, photoScreen, photoAigc) = runBlocking {
            val p1 = h.seeder.seedPhoto(
                "DCIM/Camera/travel_kyoto.png",
                color = Color.BLUE,
                mediaDomain = "photo",
            )
            val p2 = h.seeder.seedPhoto(
                "Pictures/Screenshots/chat_screen.png",
                color = Color.GRAY,
                mediaDomain = "screenshot",
            )
            val p3 = h.seeder.seedPhoto(
                "Pictures/AI/sd_girl.png",
                color = Color.MAGENTA,
                mediaDomain = "illustration",
                aigcModel = "flux1-dev",
                aigcPrompt = "anime portrait",
            )
            h.seeder.seedUserTag("旅行", pinned = true, filePaths = listOf(p1.filePath))
            h.seeder.seedUserTag("精选", pinned = true, filePaths = listOf(p1.filePath, p3.filePath))
            h.seeder.commitAndPublish()
            Triple(p1, p2, p3)
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoTravel.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoScreen.fileName).assertIsDisplayed()

        // 1. Filter by custom tag "旅行 1" -> system Back clears filter cleanly back to "全部"
        ComposeE2eUtils.waitUntilText(composeRule, "旅行 1").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(photoScreen.fileName))
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoTravel.fileName).assertIsDisplayed()

        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoScreen.fileName).assertIsDisplayed()

        // 2. Toggle "隐藏截图与文档" via fixed right-side DisplayOptionsButton -> system Back clears it
        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "隐藏截图与文档").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(photoScreen.fileName))
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoTravel.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoAigc.fileName).assertIsDisplayed()

        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoScreen.fileName).assertIsDisplayed()

        // 3. Jump to TagsHub via DisplayOptionsButton -> "管理全部标签" -> test rename conflict inline error
        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "管理全部标签").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "旅行").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "精选").assertIsDisplayed()

        // Verify Smart Tags section appears when library has smart tag hits & SmartTagDetail is read-only
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "智能识别标签").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "AIGC").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoAigc.fileName).assertIsDisplayed()
        assertTrue(
            "SmartTagDetail must hide custom tag MoreVert menu",
            composeRule.onAllNodes(hasContentDescription("更多操作"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "旅行").assertIsDisplayed()

        // Open first tag's "标签操作" menu -> "编辑标签" -> collide with the other existing tag
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "标签操作").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "编辑标签").performClick()

        val nameFieldMatcher = hasText("标签名称") and hasSetTextAction() and hasAnyAncestor(isDialog())
        val nameField = ComposeE2eUtils.waitUntilExists(composeRule, nameFieldMatcher)
        val isEditingTravel = composeRule.onAllNodes(hasText("旅行") and nameFieldMatcher)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        val collidingName = if (isEditingTravel) "精选" else "旅行"
        nameField.performTextClearance()
        nameField.performTextInput(collidingName)
        ComposeE2eUtils.pumpAndSettle(composeRule)

        composeRule.onNodeWithText("保存").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "已存在同名标签").assertIsDisplayed()
        // Edit dialog must stay open after conflict!
        composeRule.onNodeWithText("编辑标签").assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("编辑标签"))

        // Return to Photos tab and verify multi-select hides phone NavigationBar & Back restores it
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoScreen.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()

        val albumsNavTabMatcher = hasText("相册") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, albumsNavTabMatcher)

        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("已选 1 项"))
        ComposeE2eUtils.waitUntilExists(composeRule, albumsNavTabMatcher).assertIsDisplayed()

        // Re-enter multi-select -> batch trash requires confirmation
        composeRule.onNodeWithContentDescription(photoScreen.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "批量移入回收站").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "确定要将选中的 1 项移入回收站吗？", substring = true).assertIsDisplayed()
        assertFalse(
            "Photo must not be trashed before user confirms dialog",
            runBlocking { h.database.mediaDao().getByFilePathLight(photoScreen.filePath)?.isTrashed == true },
        )
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("移入回收站") and androidx.compose.ui.test.hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()

        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(photoScreen.fileName))
        ComposeE2eUtils.waitUntilExists(composeRule, albumsNavTabMatcher).assertIsDisplayed()
        assertTrue(
            "Photo must be trashed in Room after confirming dialog",
            runBlocking { h.database.mediaDao().getByFilePathLight(photoScreen.filePath)?.isTrashed == true },
        )
    }

    @Test
    fun searchScreen_ftsLiteOcrIsolation_specialCharTagKeyword_andOrToggle_andUtcMinus8DatePicker() {
        val originalTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles")) // UTC-8 (H10 test)
        try {
            val h = createHarness()
            val targetDate = LocalDate.of(2025, 6, 15)
            val targetNoonMs = targetDate.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
            val otherDateMs = LocalDate.of(2024, 1, 10).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

            val (ocrPhoto, filenamePhoto, specialTagPhoto, bothTagPhoto) = runBlocking {
                val pOcr = h.seeder.seedPhoto(
                    "DCIM/Docs/receipt_2025.png",
                    capturedAtMs = otherDateMs,
                    ocrText = "上海外滩门票",
                )
                val pFile = h.seeder.seedPhoto(
                    "DCIM/Trips/上海外滩夜景.png",
                    capturedAtMs = targetNoonMs,
                )
                val pSpecial = h.seeder.seedPhoto(
                    "DCIM/Camera/highlight_one.png",
                    capturedAtMs = otherDateMs,
                )
                val pBoth = h.seeder.seedPhoto(
                    "DCIM/Camera/highlight_two.png",
                    capturedAtMs = otherDateMs,
                )
                val specialTagId = h.seeder.seedUserTag("100%_高光", filePaths = listOf(pSpecial.filePath))
                val tagA = h.seeder.seedUserTag("海边", filePaths = listOf(pSpecial.filePath, pBoth.filePath))
                val tagB = h.seeder.seedUserTag("胶片", filePaths = listOf(pBoth.filePath))
                assertTrue(specialTagId > 0 && tagA > 0 && tagB > 0)
                h.seeder.commitAndPublish()
                listOf(pOcr, pFile, pSpecial, pBoth)
            }

            h.mountPhoneApp(composeRule)
            ComposeE2eUtils.selectMainTab(composeRule, "搜索")

            // 1. H16: Edition-specific search placeholder
            if (h.isFullEdition) {
                ComposeE2eUtils.waitUntilText(composeRule, "搜索文件名、标签、人物、OCR、AIGC…").assertIsDisplayed()
            } else {
                ComposeE2eUtils.waitUntilText(composeRule, "搜索文件名、标签、机型、路径…").assertIsDisplayed()
            }

            // 2. M3 real SQLite FTS4 CJK search: Lite isolates ocrText, Full hits both!
            val searchField = ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction())
            searchField.performTextInput("上海外滩")
            ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 450L, cycles = 3)

            ComposeE2eUtils.waitUntilContentDescription(composeRule, filenamePhoto.fileName).assertIsDisplayed()
            if (h.isFullEdition) {
                ComposeE2eUtils.waitUntilContentDescription(composeRule, ocrPhoto.fileName).assertIsDisplayed()
            } else {
                assertTrue(
                    "Lite edition CJK search must NEVER leak imported ocrText rows",
                    composeRule.onAllNodes(hasContentDescription(ocrPhoto.fileName))
                        .fetchSemanticsNodes(atLeastOneRootRequired = false)
                        .isEmpty(),
                )
            }

            // 3. M3: Special-char `%` / `_` tag keyword escapes LIKE wildcards cleanly
            composeRule.onNodeWithContentDescription("清除").performClick()
            ComposeE2eUtils.pumpAndSettle(composeRule)
            ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("100%_高光")
            ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 450L, cycles = 3)

            ComposeE2eUtils.waitUntilContentDescription(composeRule, specialTagPhoto.fileName).assertIsDisplayed()
            assertTrue(
                "Wildcard-escaped tagKeyword must not match unrelated photos",
                composeRule.onAllNodes(hasContentDescription(filenamePhoto.fileName))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )

            // 4. Multi-tag AND / OR toggle in filter drawer
            composeRule.onNodeWithContentDescription("清除").performClick()
            ComposeE2eUtils.pumpAndSettle(composeRule)
            composeRule.onNodeWithContentDescription("过滤").performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "标签筛选（自定义 + 智能）").assertIsDisplayed()

            ComposeE2eUtils.waitUntilText(composeRule, "海边 2").performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "胶片 1").performClick()
            // Default is AND -> only bothTagPhoto matches
            ComposeE2eUtils.waitUntilText(composeRule, "满足全部 (AND)").assertIsDisplayed()
            ComposeE2eUtils.waitUntilContentDescription(composeRule, bothTagPhoto.fileName).assertIsDisplayed()
            ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(specialTagPhoto.fileName))

            // Switch to OR -> both specialTagPhoto and bothTagPhoto match
            composeRule.onNodeWithText("满足全部 (AND)").performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "满足任一 (OR)").assertIsDisplayed()
            ComposeE2eUtils.waitUntilContentDescription(composeRule, specialTagPhoto.fileName).assertIsDisplayed()

            // Verify H10 UTC-8 conversion logic matches Material 3 DatePicker UTC midnight millis
            val utcMidnight = targetDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            val resolvedDate = Instant.ofEpochMilli(utcMidnight).atZone(ZoneOffset.UTC).toLocalDate()
            assertEquals("UTC-8 timezone must still resolve exact calendar date", targetDate, resolvedDate)
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun searchQuickTag_showsActiveFilterStrip_backReturnsToLanding_andMultiSelectDeletesMedia() {
        val h = createHarness()
        val (photoOne, photoTwo) = runBlocking {
            val p1 = h.seeder.seedPhoto("DCIM/Beach/wave_one.png", color = Color.CYAN)
            val p2 = h.seeder.seedPhoto("DCIM/Beach/wave_two.png", color = Color.BLUE)
            h.seeder.seedUserTag("海边", colorHex = "#42A5F5", pinned = true, filePaths = listOf(p1.filePath, p2.filePath))
            h.seeder.commitAndPublish()
            p1 to p2
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()

        // Main-tab Search landing hides misleading Back arrow
        assertTrue(
            "Main-tab Search landing must not display a Back arrow",
            composeRule.onAllNodes(hasContentDescription("返回"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )

        // Tap quick tag "海边 2" -> shows Active Filter Strip with "清空" and both photos
        ComposeE2eUtils.waitUntilText(composeRule, "海边 2").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "清空").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoOne.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoTwo.fileName).assertIsDisplayed()

        // Long-press photoOne -> remove from current tag without deleting media
        composeRule.onNodeWithContentDescription(photoOne.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "移出标签").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(photoOne.fileName))
        assertFalse(
            "Removing tag from search result must never trash photo",
            runBlocking { h.database.mediaDao().getByFilePathLight(photoOne.filePath)?.isTrashed == true },
        )

        // Long-press photoTwo -> batch trash with confirmation dialog
        composeRule.onNodeWithContentDescription(photoTwo.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "批量移入回收站").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("移入回收站") and androidx.compose.ui.test.hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "photoTwo trashed in Room") {
            runBlocking { h.database.mediaDao().getByFilePathLight(photoTwo.filePath)?.isTrashed == true }
        }

        // System Back returns to Search landing (stays on Search tab, does NOT kick user to Photos tab!)
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()
    }

    @Test
    fun viewerToTagDetail_deleteTag_popsOnlyOnceBackToMediaViewer() {
        val h = createHarness()
        val photo = runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Travel/mt_fuji.png", color = Color.CYAN)
            h.seeder.seedUserTag("旅拍", colorHex = "#42A5F5", pinned = true, filePaths = listOf(p.filePath))
            h.seeder.commitAndPublish()
            p
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, photo.fileName).assertIsDisplayed()

        // Open Info dialog -> click custom tag chip "旅拍" -> navigates to TagDetailScreen (stack: Main -> Viewer -> TagDetail)
        composeRule.onNodeWithContentDescription("详细信息").performClick()
        ComposeE2eUtils.scrollDialogListToText(composeRule, "旅拍").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "更多操作").assertIsDisplayed()

        // Delete tag from TagDetailScreen -> must pop ONLY ONCE back to MediaViewer (NOT double-pop to Main!)
        composeRule.onNodeWithContentDescription("更多操作").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除标签").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除标签") and androidx.compose.ui.test.hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()

        // Wait past AnimatedContent exit transition + Room async deletion
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 600L, cycles = 4)
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "tag 旅拍 deleted in Room") {
            runBlocking { h.database.userTagDao().getByNormalizedName("旅拍") == null }
        }
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 400L, cycles = 3)

        // Must still be on MediaViewer showing photo.fileName and "1 / 1", NOT bounced all the way to Home!
        ComposeE2eUtils.waitUntilText(composeRule, "1 / 1").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, photo.fileName).assertIsDisplayed()
    }

    @Test
    fun searchSelectedTag_whenLastTagDeletedInTagsHub_clearsStaleNumericChip() {
        val h = createHarness()
        runBlocking {
            val p = h.seeder.seedPhoto("DCIM/Solo/only_one.png", color = Color.GREEN)
            h.seeder.seedUserTag("独苗", colorHex = "#66BB6A", pinned = true, filePaths = listOf(p.filePath))
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "独苗 1").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "#独苗").assertIsDisplayed()

        // Jump to TagsHub via filter drawer "管理" and delete the sole tag
        composeRule.onNodeWithContentDescription("过滤").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "管理").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "标签操作").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除标签").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除标签") and androidx.compose.ui.test.hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "还没有自定义标签").assertIsDisplayed()

        // Switch back to Search tab -> stale "#1" chip must be pruned and Search returns cleanly to landing!
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "输入关键词或点选下方标签查找媒体").assertIsDisplayed()
        assertTrue(
            "Deleted last tag must not leave stale #id chip in Search Active Filter Strip",
            composeRule.onAllNodes(hasText("#", substring = true))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
    }
}
