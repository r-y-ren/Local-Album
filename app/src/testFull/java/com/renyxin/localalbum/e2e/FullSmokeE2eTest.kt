package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Full-edition E2E smoke test suite (`app/src/testFull/`, runs on `fullDebug` only).
 *
 * Exercises Full-only People/Faces albums, deterministic hybrid CLIP semantic search,
 * PluginManagerScreen + AiAnalysisPreferencesScreen, and on-demand Viewer Live Text OCR
 * through the real Compose UI, real ViewModels, real Repositories, and real Room v36 SQLite/FTS4.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class FullSmokeE2eTest {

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
    fun fullQuickAccess_peopleCard_opensFacesScreenWithSeededClusters() {
        val h = createHarness()
        runBlocking {
            h.seedNamedPersonCluster(
                clusterId = "cluster_ming",
                personName = "小明",
                relativePaths = listOf(
                    "DCIM/People/ming_1.png",
                    "DCIM/People/ming_2.png",
                ),
            )
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "ming_1.png").assertIsDisplayed()

        // Scroll QuickAccess to People card ("人物") and open FacesScreen
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()

        // Verify FacesScreen stats & seeded cluster card
        ComposeE2eUtils.waitUntilText(composeRule, "小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "2 张照片").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "人脸").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "已聚类").assertIsDisplayed()

        // Open cluster detail and verify photos load
        composeRule.onNodeWithContentDescription("小明").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "命名人物").assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "ming_1.png").assertIsDisplayed()

        // Back out cleanly to cluster grid, then to Home
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "2 张照片").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "ming_1.png").assertIsDisplayed()
    }

    @Test
    fun fullSearch_semanticSwitch_togglesModeAndExecutesDeterministicHybridSearch() {
        val h = createHarness()
        runBlocking {
            val beach = h.seeder.seedPhoto("DCIM/Trips/beach_sunset.png", color = Color.rgb(240, 140, 60))
            val office = h.seeder.seedPhoto("DCIM/Work/office_desk.png", color = Color.rgb(120, 120, 130))

            val sunsetVec = h.fakeSemanticProvider.basisVector(0)
            val officeVec = h.fakeSemanticProvider.basisVector(1)

            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(
                    beach to sunsetVec,
                    office to officeVec,
                ),
                queryToVector = mapOf(
                    "海边日落" to sunsetVec,
                ),
            )
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "beach_sunset.png").assertIsDisplayed()

        // Switch to Search tab
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "语义搜索").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "（关键词匹配）").assertIsDisplayed()

        // Toggle semantic mode on via the explicit Role.Switch matcher
        val semanticSwitchMatcher = isToggleable() and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ComposeE2eUtils.waitUntilExists(composeRule, semanticSwitchMatcher).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "（中/英文语义 + 人物/OCR/AIGC 混合检索）").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "试试搜索").assertIsDisplayed()

        // Enter semantic query and advance past 300ms debounce
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("海边日落")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 500L, cycles = 3)

        // Assert semantic hit and adaptive search toolbar appear (without misleading raw cosine "%" badge)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "beach_sunset.png").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "按相关度").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "智能混合").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("office_desk.png").assertDoesNotExist()
    }

    @Test
    fun fullSettings_opensPluginManagerScreen_andAiAnalysisPreferences() {
        val h = createHarness()
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/sample.png")
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")

        // 1. Open PluginManagerScreen
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "语义检索").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "人脸识别与聚类").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "换脸功能").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "进入换脸").assertIsDisplayed().assertIsEnabled()

        // PluginManagerScreen uses ArrowBack IconButton ("返回")
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()

        // 2. Open AiAnalysisPreferencesScreen
        ComposeE2eUtils.waitUntilText(composeRule, "AI 识别与结果偏好").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "人物识别").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "OCR 文字识别").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "语义搜索").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "精选推荐").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "当前设置已保存").assertIsDisplayed()
    }

    @Test
    fun fullOnDemandOcr_usesDeterministicFakeOcrProviderAndPersistsToRoom() {
        val h = createHarness()
        val receipt = runBlocking {
            val entity = h.seeder.seedPhoto("DCIM/Docs/receipt_invoice.png", color = Color.WHITE)
            h.configureOcrResult(
                filePath = entity.filePath,
                text = "发票代码 88990011 合计金额 256元",
            )
            h.seeder.commitAndPublish()
            entity
        }

        h.mountPhoneApp(composeRule)

        // Open MediaViewer for receipt_invoice.png
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "receipt_invoice.png").performClick()

        // Trigger on-demand Live Text OCR via top bar action
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "提取文字").performClick()

        // Verify Live Text dialog displays deterministic FakeOcrProvider text
        ComposeE2eUtils.waitUntilText(composeRule, "提取文字 (Live Text)").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "发票代码 88990011", substring = true).assertIsDisplayed()

        // Verify FakeOcrProvider was invoked and result persisted into Room media_items + FTS4
        assertTrue(
            "FakeOcrProvider must be invoked for receipt file",
            h.fakeOcrProvider.recognizedPaths.contains(receipt.filePath),
        )
        val persistedText = runBlocking {
            h.database.mediaDao().getByFilePathLight(receipt.filePath)?.ocrText
        }
        assertEquals("发票代码 88990011 合计金额 256元", persistedText)
    }
}
