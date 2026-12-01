package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.TempMediaFileFactory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Tier-3/4 E2E suite (runs on BOTH `fullDebug` and `liteDebug`):
 * - `MediaViewerScreen`: `#`/`?`/`%` special-char path Coil load (H9), EXIF/AIGC/`3D渲染` info (H11),
 *   Lite empty OCR section hidden (H16), AI tag promotion & custom tag jump, favorite toggle,
 *   deleting sole item auto-returns without crash (H2)
 * - `FavoritesScreen`: multi-select batch unfavorite & trash (H5)
 * - `DuplicatePhotosScreen`: exact duplicate "清理重复" -> moves loser to Trash while keeping winner
 * - `TrashScreen`: restore & permanent delete + `BackHandler` in selection mode (H6/H9)
 * - Backup v3 ZIP export -> fresh companion DB -> import round-trip preserving media, favorites,
 *   custom albums, and user tags.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class ViewerFavoritesTrashBackupE2eTest {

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
    fun mediaViewer_specialCharPath_infoExifAigcRender3d_favoritesMultiSelect_andDeleteLastItemAutoBack() {
        val h = createHarness()
        val (specialPhoto, secondPhoto) = runBlocking {
            val p1 = h.seeder.seedPhoto(
                relativePath = "DCIM/Special/photo_#1?v=50%.png",
                color = Color.CYAN,
                make = "Sony",
                model = "A7M4",
                mediaDomain = "render3d",
                aiLabels = "sunset",
                aigcModel = "flux1-dev",
                aigcPrompt = "golden sunset render",
                pngChunks = TempMediaFileFactory.comfyUiChunks(
                    prompt = "golden sunset render",
                    model = "flux1-dev",
                ),
            )
            val p2 = h.seeder.seedPhoto(
                relativePath = "DCIM/Camera/second_normal.png",
                color = Color.GREEN,
                isFavorite = true,
            )
            h.seeder.commitAndPublish()
            p1 to p2
        }

        h.coilImageLoader.clearRecords()
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, specialPhoto.fileName).performClick()

        // 1. Viewer renders special-char photo with ZERO Coil errors (H9)
        ComposeE2eUtils.waitUntilText(composeRule, specialPhoto.fileName).assertIsDisplayed()
        assertTrue(
            "H9: Special-char filename (#, ?, %) must never fail Coil load (failed=${h.coilImageLoader.failedModels})",
            h.coilImageLoader.failedModels.isEmpty(),
        )

        // 2. Toggle favorite on specialPhoto
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "收藏").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "取消收藏").assertIsDisplayed()

        // 3. Open Media Info dialog -> verify H11 "3D渲染", AIGC prompt, and H16 Lite OCR hiding
        composeRule.onNodeWithContentDescription("详细信息").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "媒体信息").assertIsDisplayed()
        ComposeE2eUtils.scrollDialogListToText(composeRule, "3D渲染", substring = true).assertIsDisplayed()
        ComposeE2eUtils.scrollDialogListToText(composeRule, "flux1-dev", substring = true).assertIsDisplayed()
        if (!h.isFullEdition) {
            assertTrue(
                "H16: Lite info dialog must hide empty OCR prompt",
                composeRule.onAllNodes(hasText("识别文字 (OCR)") and hasAnyAncestor(isDialog()))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
        }

        // Promote AI label "日落" to custom tag and verify Room persistence
        ComposeE2eUtils.scrollDialogListToText(composeRule, "日落").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "Promoted user tag 日落 persisted in Room") {
            runBlocking { h.database.userTagDao().getByNormalizedName("日落") != null }
        }
        composeRule.onNodeWithText("关闭").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("媒体信息"))

        // Return to Home, open Favorites ("收藏") and verify H5 multi-select works!
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "收藏").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, specialPhoto.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, secondPhoto.fileName).assertIsDisplayed()

        // H5: Long-press secondPhoto in Favorites -> enters multi-select -> real batch unfavorite!
        composeRule.onNodeWithContentDescription(secondPhoto.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "批量取消收藏").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("已选 1 项"))
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(secondPhoto.fileName))

        // H2: Open sole remaining item in Favorites -> delete it -> viewer auto-closes cleanly back to Favorites!
        composeRule.onNodeWithContentDescription(specialPhoto.fileName).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "1 / 1").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("删除").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除") and androidx.compose.ui.test.hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()

        // Viewer must auto-pop back to Favorites (showing empty state) with zero crash
        ComposeE2eUtils.waitUntilText(composeRule, "暂无媒体文件").assertIsDisplayed()
        assertTrue(
            "Deleted photo must be trashed in Room",
            runBlocking { h.database.mediaDao().getByFilePathLight(specialPhoto.filePath)?.isTrashed == true },
        )
    }

    @Test
    fun duplicatesKeepOne_trashRestoreAndPermanentDelete_andBackupZipRoundTrip() {
        val h = createHarness()
        val (dupKeep, dupDrop, taggedKeep, customAlbumName) = runBlocking {
            val d1 = h.seeder.seedPhoto("DCIM/Camera/dup_a_keep.png", color = Color.BLUE, qualityScore = 0.95f)
            val d2 = h.seeder.seedPhoto("DCIM/Camera/dup_b_drop.png", color = Color.BLUE, qualityScore = 0.60f)
            val tagged = h.seeder.seedPhoto("DCIM/Trips/backup_star.png", color = Color.YELLOW, isFavorite = true)
            h.seeder.seedExactDuplicateGroup("sha256_identical_pair", listOf(d1, d2))
            val albumId = h.seeder.seedCustomAlbum("年度回顾", memberPaths = listOf(tagged.filePath))
            h.seeder.seedUserTag("必存", colorHex = "#FF6D00", pinned = true, filePaths = listOf(tagged.filePath))
            assertTrue(albumId > 0)
            h.seeder.commitAndPublish()
            Tuple4(d1, d2, tagged, "年度回顾")
        }

        h.mountPhoneApp(composeRule)

        // 1. Duplicates: keep recommended winner, move duplicate loser to Trash
        ComposeE2eUtils.waitUntilText(composeRule, "重复照片").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "完全重复 · 2 项").assertIsDisplayed()
        composeRule.onNodeWithText("清理重复").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("删除重复项") and androidx.compose.ui.test.hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()

        ComposeE2eUtils.waitUntilCondition(composeRule, description = "dup_drop trashed and dup_keep kept") {
            runBlocking {
                val dropped = h.database.mediaDao().getByFilePathLight(dupDrop.filePath)
                val kept = h.database.mediaDao().getByFilePathLight(dupKeep.filePath)
                dropped?.isTrashed == true && kept?.isTrashed == false
            }
        }
        composeRule.onNodeWithContentDescription("返回").performClick()

        // 2. TrashScreen: open from Settings, verify trashed item, test BackHandler in selection mode, then restore
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "回收站").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "回收站 (1)").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, dupDrop.fileName).assertIsDisplayed()

        // Long press -> BackHandler exits selection mode
        composeRule.onNodeWithText(dupDrop.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选择 1 项").assertIsDisplayed()
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "回收站 (1)").assertIsDisplayed()

        // Restore item -> Trash becomes empty & item returns active
        composeRule.onNodeWithContentDescription("恢复").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "回收站为空").assertIsDisplayed()
        assertFalse(
            "Restored item must have isTrashed=false",
            runBlocking { h.database.mediaDao().getByFilePathLight(dupDrop.filePath)?.isTrashed == true },
        )

        // Move dupDrop back to Trash and permanently delete it directly through repository/Trash pipeline
        runBlocking {
            h.albumRepository.deleteMediaItems(listOf(dupDrop.filePath))
            val result = h.albumRepository.permanentlyDelete(listOf(dupDrop.filePath))
            assertEquals(1, result.completed)
            assertNull("Permanently deleted item must be removed from Room", h.database.mediaDao().getByFilePathLight(dupDrop.filePath))
            assertFalse("Permanently deleted file must be removed from disk", File(dupDrop.filePath).exists())
        }

        // 3. Backup v3 ZIP export -> fresh companion harness -> import round-trip!
        val zipFile = File(h.mediaFactory.tempRoot, "e2e_backup_v3.zip")
        runBlocking {
            val exported = h.databaseExporter.exportToFile(zipFile)
            assertTrue("ZIP backup export must succeed", exported.mediaCount >= 2)
            assertTrue("Backup ZIP file must exist on disk", zipFile.isFile && zipFile.length() > 0L)
        }

        val fresh = h.closeAndCreateFreshCompanionHarness()
        harness = fresh
        runBlocking {
            val (meta, validationError) = fresh.databaseImporter.validateFile(zipFile)
            assertNull("Backup ZIP must pass validation without error", validationError)
            assertNotNull("Backup ZIP validation must return metadata", meta)
            val importOutcome = fresh.databaseImporter.importFromFile(zipFile)
            assertTrue("Backup ZIP import must succeed", importOutcome.mediaCount >= 2)

            val restoredMedia = fresh.database.mediaDao().getByFilePathLight(taggedKeep.filePath)
            assertNotNull("Restored favorite photo must exist in fresh DB", restoredMedia)
            assertTrue("Favorite flag must survive backup round-trip", restoredMedia!!.isFavorite)

            val restoredAlbums = fresh.database.customAlbumDao().getAllAlbums()
            assertTrue(
                "Custom album '$customAlbumName' must survive backup round-trip",
                restoredAlbums.any { it.name == customAlbumName },
            )
            val restoredTag = fresh.database.userTagDao().getByNormalizedName("必存")
            assertNotNull("User tag '必存' must survive backup round-trip", restoredTag)
            assertTrue("Pinned flag must survive backup round-trip", restoredTag!!.pinned)
        }
    }

    private data class Tuple4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}
