package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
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
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Tier-4 Full-edition simulated-user E2E suite (`app/src/testFull/`, runs on `fullDebug` only):
 * - `FacesScreen`: long-press directly on avatar triggers quick menu (H17), rename + FTS search,
 *   merge clusters (M3), hide & restore hidden cluster, remove photo from cluster, trashed exclusion
 * - `MediaViewerScreen`: Find Similar -> nested `MediaViewer_2` -> TopBar Back returns to
 *   `MediaViewer_1` (H1), video hides Find Similar icon (H21)
 * - On-demand Live Text OCR error-sentinel rejection guard (M3)
 * - `PluginManagerScreen` updated copy (H20) + navigation to `FaceSwapScreen`
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class FullAiUserJourneysE2eTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var harness: FullSimulatedUserAppHarness? = null

    private fun createHarness(
        config: SimulatedUserAppHarness.HarnessConfig = SimulatedUserAppHarness.HarnessConfig(),
    ): FullSimulatedUserAppHarness = FullSimulatedUserAppHarness(config).also { harness = it }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    @Test
    fun facesScreen_longPressAvatar_renameMergeHideRestoreAndRemovePhoto() {
        val h = createHarness()
        val (mingPhotos, hongPhotos) = runBlocking {
            val clusters = h.seedNamedPersonClusters(
                listOf(
                    FullSimulatedUserAppHarness.PersonClusterSpec(
                        clusterId = "cluster_alpha",
                        personName = "小明",
                        relativePaths = listOf("DCIM/People/ming_1.png", "DCIM/People/ming_2.png"),
                    ),
                    FullSimulatedUserAppHarness.PersonClusterSpec(
                        clusterId = "cluster_beta",
                        personName = null,
                        relativePaths = listOf("DCIM/People/hong_1.png"),
                    ),
                ),
            )
            // Also seed a trashed photo in cluster_alpha to verify it never appears in cluster detail
            val trashed = h.seeder.seedTrashedMedia("DCIM/People/ming_trashed.png")
            h.seeder.seedFace(
                filePath = trashed.filePath,
                clusterId = "cluster_alpha",
                personName = "小明",
                thumbnailPath = trashed.filePath,
            )
            h.seeder.commitAndPublish()
            clusters.getValue("cluster_alpha") to clusters.getValue("cluster_beta")
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "人物 cluste").assertIsDisplayed()

        // 1. H17: Long-press directly on the circular avatar (contentDescription == displayName)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "人物 cluste")
            .performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名 / 修改名称").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名").assertIsDisplayed()
        val input = ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction() and hasAnyAncestor(isDialog()))
        input.performTextClearance()
        input.performTextInput("小红")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithText("确定").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "小红").assertIsDisplayed()

        // 2. Hide "小红", then restore from hidden clusters dialog
        composeRule.onNodeWithContentDescription("小红").performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "隐藏此人物（可随时恢复）").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("小红"))

        ComposeE2eUtils.waitUntilContentDescription(composeRule, "已隐藏的人物").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "已隐藏的人物 (1)").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "恢复显示").performClick()
        composeRule.onNodeWithText("关闭").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "小红").assertIsDisplayed()

        // 3. Merge "小红" into "小明" -> combined 3 photos
        composeRule.onNodeWithContentDescription("小红").performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "合并到其他人物").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("小明") and hasAnyAncestor(isDialog()),
        ).performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("小红"))
        ComposeE2eUtils.waitUntilText(composeRule, "3 张照片").assertIsDisplayed()

        // 4. Open "小明" cluster detail -> trashed photo must NOT appear; remove hong_1 from cluster
        composeRule.onNodeWithContentDescription("小明").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, hongPhotos.first().fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, mingPhotos.first().fileName).assertIsDisplayed()
        assertTrue(
            "Trashed face photo must be excluded from FacesScreen cluster detail",
            composeRule.onAllNodes(hasContentDescription("ming_trashed.png"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )

        composeRule.onNodeWithContentDescription(hongPhotos.first().fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "从该人物移除照片").assertIsDisplayed()
        composeRule.onNodeWithText("移出").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasContentDescription(hongPhotos.first().fileName))
        // Original photo stays intact in media_items
        assertTrue(
            runBlocking { h.database.mediaDao().getByFilePathLight(hongPhotos.first().filePath)?.isTrashed == false },
        )
    }

    @Test
    fun mediaViewer_findSimilarNestedViewerBack_videoHidesSimilar_ocrSentinelGuard_andPluginFaceSwap() {
        val h = createHarness()
        val (photoA, photoB, videoItem) = runBlocking {
            val a = h.seeder.seedPhoto("DCIM/Trips/sunset_a.png", color = Color.RED)
            val b = h.seeder.seedPhoto("DCIM/Trips/sunset_b.png", color = Color.YELLOW)
            val v = h.seeder.seedVideo("DCIM/Trips/ocean_clip.mp4", durationMs = 10_000L)

            val sharedVec = h.fakeSemanticProvider.basisVector(0)
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(a to sharedVec, b to sharedVec),
                queryToVector = emptyMap(),
            )
            // Configure OCR provider to return an authentic error sentinel (empty blocks, 0 confidence) -> M3 guard must reject it!
            h.fakeOcrProvider.rawResultByPath[a.filePath] = com.renyxin.localalbum.core.plugin.capability.OcrProvider.OcrResult(
                fullText = "OCR检测模型未就绪",
                lines = emptyList(),
                blocks = emptyList(),
                averageConfidence = 0f,
            )
            h.seeder.commitAndPublish()
            Triple(a, b, v)
        }

        h.mountPhoneApp(composeRule)

        // 1. Open photoA in MediaViewer_1
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, photoA.fileName).assertIsDisplayed()

        // 2. Trigger Live Text OCR with sentinel response -> must NOT pollute Room ocrText!
        composeRule.onNodeWithContentDescription("提取文字").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "提取文字 (Live Text)").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "未在当前图片中识别到文字。").assertIsDisplayed()
        composeRule.onNodeWithText("关闭").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("提取文字 (Live Text)"))
        assertNull(
            "M3: OCR error sentinel must NEVER be persisted into media_items.ocrText",
            runBlocking { h.database.mediaDao().getByFilePathLight(photoA.filePath)?.ocrText },
        )

        // 3. H1: Find Similar -> click photoB -> opens nested MediaViewer_2 -> Back returns to MediaViewer_1!
        composeRule.onNodeWithContentDescription("找相似").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "相似内容").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasContentDescription(photoB.fileName) and hasAnyAncestor(isDialog()),
        ).performClick()

        // Now in MediaViewer_2 showing photoB
        ComposeE2eUtils.waitUntilText(composeRule, photoB.fileName).assertIsDisplayed()
        // Tap TopBar Back -> MUST return to MediaViewer_1 showing photoA (NOT Home!)
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, photoA.fileName).assertIsDisplayed()
        // Tap Back again -> returns to Home
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, videoItem.fileName).assertIsDisplayed()

        // 4. Project 2: Video viewer now supports Find Similar using video segment embeddings
        composeRule.onNodeWithContentDescription(videoItem.fileName).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, videoItem.fileName).assertIsDisplayed()
        assertEquals(
            "Video viewer must expose Find Similar button when semantic search is enabled",
            1,
            composeRule.onAllNodes(hasContentDescription("找相似"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .size,
        )
        composeRule.onNodeWithContentDescription("返回").performClick()

        // 5. H20: PluginManagerScreen updated copy + navigate to FaceSwapScreen
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()
        composeRule.onNodeWithText("进入换脸").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "换脸").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()
    }
}
