package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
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

/**
 * Tier-1 E2E suite (runs on BOTH `fullDebug` and `liteDebug`):
 * - Settings **外观主题** switcher (H3) persisted to real Preferences DataStore
 * - Ignore regex rules, `.nomedia` & progress UI toggles (including Lite/Full copy isolation H16)
 * - Album sort mode sequential save + rebuild (H18)
 * - `AnalysisPerformanceScreen` DataStore sync (H18)
 * - `FailedTasksScreen` multi-select + `BackHandler` + Ignore flow (H9/H20/H21)
 * - `AnalysisMaintenanceScreen` navigation (H20)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class ThemeAndSettingsE2eTest {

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
    fun settingsThemeSwitcher_cyclesDarkLightSystem_andPersistsInDataStore() {
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                onboardingCompleted = true,
                initialThemeMode = 0,
            ),
        )
        runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/theme_sample.png", color = Color.BLUE)
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")

        // H3: Settings must expose 外观主题 card right below 更多功能
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "外观主题").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "深色模式").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "DataStore themeMode == 2 (Dark)") {
            h.readSettingsState().themeMode == 2
        }
        assertEquals(2, h.readSettingsState().themeMode)

        composeRule.onNodeWithText("浅色模式").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "DataStore themeMode == 1 (Light)") {
            h.readSettingsState().themeMode == 1
        }
        assertEquals(1, h.readSettingsState().themeMode)

        composeRule.onNodeWithText("跟随系统").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "DataStore themeMode == 0 (System)") {
            h.readSettingsState().themeMode == 0
        }
        assertEquals(0, h.readSettingsState().themeMode)
    }

    @Test
    fun settingsRulesTogglesSortPerformanceFailedTasksAndMaintenance_workEndToEnd() {
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                includeTempRootAsScanRoot = true,
                albumSortMode = 0,
            ),
        )
        val broken = runBlocking {
            h.seeder.seedPhoto("DCIM/Camera/healthy.png", color = Color.GREEN)
            val bad = h.seeder.seedPhoto("DCIM/Broken/bad_#1?.jpg", isCorrupted = false, corruptedBytesOnDisk = true)
            h.seeder.seedFailedAnalysisTask(bad.filePath, lastError = "解码失败")
            h.seeder.commitAndPublish()
            bad
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")

        // 1. Open AnalysisPerformanceScreen (H18) and return
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "扫描与分析性能").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "扫描与分析性能").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()

        // 2. Add & remove ignore regex rule inside 本地目录与扫描 subpage
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "忽略规则（正则）").assertIsDisplayed()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "添加规则").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("^\\.cache")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithText("添加规则").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "ignoreDirNames contains ^\\.cache") {
            "^\\.cache" in h.readSettingsState().ignoreDirNames
        }
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "^\\.cache").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "ignoreDirNames removes ^\\.cache") {
            "^\\.cache" !in h.readSettingsState().ignoreDirNames
        }
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "图库与存储").assertIsDisplayed()

        // 3. Verify Lite vs Full copy in ProgressUiToggleSection (H16)
        ComposeE2eUtils.waitUntilExists(composeRule, ComposeE2eUtils.hasVerticalScrollAxis())
            .performScrollToKey("section-progress-ui")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        if (h.isFullEdition) {
            ComposeE2eUtils.waitUntilText(composeRule, "显示扫描识别进度").assertIsDisplayed()
            ComposeE2eUtils.waitUntilText(composeRule, "人物页逐文件进度", substring = true).assertIsDisplayed()
        } else {
            ComposeE2eUtils.waitUntilText(composeRule, "显示扫描进度").assertIsDisplayed()
            ComposeE2eUtils.waitUntilText(composeRule, "缩略图处理进度浮层", substring = true).assertIsDisplayed()
            assertTrue(
                "Lite must not mention 人物页 in ProgressUiToggleSection",
                composeRule.onAllNodes(hasText("人物页", substring = true))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
        }

        // 4. Switch album sort mode via Albums tab display menu (H18 sequential save + rebuild;
        //    redundant AlbumSortSection was removed from SettingsTabScreen)
        ComposeE2eUtils.selectMainTab(composeRule, "相册")
        composeRule.onNodeWithContentDescription("显示方式").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "按数量").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "albumSortMode == 3") {
            h.readSettingsState().albumSortMode == 3
        }
        ComposeE2eUtils.selectMainTab(composeRule, "设置")

        // 5. Open AnalysisMaintenanceScreen (H20) via 本地目录与扫描 and return
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "分析重建（按阶段重跑）").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建（按阶段重跑）").assertIsDisplayed()

        // 6. Open FailedTasksScreen (H9/H20/H21), test BackHandler in selection mode, then Ignore task
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "查看失败任务", substring = true).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "失败任务 (1)").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, broken.fileName).assertIsDisplayed()

        // Enter multi-select via long press, press Back to exit multi-select (H21)
        composeRule.onNodeWithText(broken.fileName).performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilText(composeRule, "已选 1 项").assertIsDisplayed()
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "失败任务 (1)").assertIsDisplayed()

        // Select all -> Ignore -> confirm -> verify Room marks file corrupted & removes failed task
        composeRule.onNodeWithText("全选").performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "忽略").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("忽略") and hasAnyAncestor(isDialog()),
        ).performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "没有失败任务").assertIsDisplayed()
        val updated = runBlocking { h.database.mediaDao().getByFilePathLight(broken.filePath) }
        assertTrue("Ignored failed task file must be marked isCorrupted=true", updated?.isCorrupted == true)
        assertFalse("Ignored file must not be trashed", updated?.isTrashed == true)
    }

    @Test
    fun settingsHub_opensAndReturnsFromAllSubpages_respectingFlavorIsolation() {
        val h = createHarness()
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "设置")

        ComposeE2eUtils.waitUntilText(composeRule, "图库与存储").assertIsDisplayed()

        // 1. 本地目录与扫描
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "本地目录与扫描").performClick()
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "扫描文件夹根目录").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "图库与存储").assertIsDisplayed()

        // 2. 外置存储与共享卷
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "外置存储与共享卷").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "探测并挂载外置库 / NAS").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "图库与存储").assertIsDisplayed()

        // 3. 远程缓存与离线预览
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "远程缓存与离线预览").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "总缓存上限 (GB)").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "图库与存储").assertIsDisplayed()

        // 4. 电脑伴侣 (Full-only)
        if (h.isFullEdition) {
            ComposeE2eUtils.scrollVerticalListToText(composeRule, "电脑伴侣（局域网 AI 升级）").performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "局域网电脑全量 AI 升级").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("返回").performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "图库与存储").assertIsDisplayed()
        } else {
            assertTrue(
                "Lite must hide 电脑伴侣 entry in Settings hub",
                composeRule.onAllNodesWithText("电脑伴侣", substring = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
        }

        // 5. 数据迁移与备份
        ComposeE2eUtils.scrollVerticalListToText(composeRule, "数据迁移与备份").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "备份与恢复").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("返回").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "图库与存储").assertIsDisplayed()
    }
}
