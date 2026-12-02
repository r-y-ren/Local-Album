package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.ui.vm.PluginViewModel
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
import java.io.File

/**
 * Full-edition (`app/src/testFull/`, runs on `fullDebug` only) UI/UX Upgrade Acceptance E2E Suite.
 *
 * Covers Tiers 1–4 `full`-only requirements across `PluginManagerScreen` 4-slot management,
 * SAF `.zip` import/delete/fallback/rebuild invariants, `FacesScreen`, `AiAnalysisPreferencesScreen`,
 * semantic `SearchScreen`, `DuplicatePhotosScreen` similar tab, `MediaViewer` OCR & Find Similar,
 * `GlobalProgressIndicator` coordination, and `360dp` narrow-screen layout integrity.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class UiUpgradeAcceptanceE2eTest {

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

    private fun resilientBackMatcher(): SemanticsMatcher =
        hasContentDescription("返回") or hasText("返回")

    private fun openPluginManager(h: FullSimulatedUserAppHarness, widthDp: Int? = null, heightDp: Int? = null) {
        if (widthDp != null && heightDp != null) {
            h.mountApp(composeRule, widthDp = widthDp, heightDp = heightDp)
        } else {
            h.mountPhoneApp(composeRule)
        }
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()
    }

    /**
     * Supports both multi-card vertical list (`slot_card_<slotId>`) AND M2 slot-focused inspector
     * (`slot_selector_<slotId>` selecting the active slot panel, including horizontally scrollable rows).
     */
    private fun focusOrScrollToSlot(slotId: String): SemanticsNodeInteraction {
        if (composeRule.onAllNodesWithTag("slot_selector_$slotId")
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        ) {
            val horizontalRows = composeRule.onAllNodes(ComposeE2eUtils.hasHorizontalScrollAxis())
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
            if (horizontalRows.isNotEmpty()) {
                val rowInteractions = composeRule.onAllNodes(ComposeE2eUtils.hasHorizontalScrollAxis())
                for (i in horizontalRows.indices) {
                    val scrolled = runCatching {
                        rowInteractions[i].performScrollToNode(hasTestTag("slot_selector_$slotId"))
                        true
                    }.getOrDefault(false)
                    if (scrolled) {
                        ComposeE2eUtils.pumpAndSettle(composeRule)
                        break
                    }
                }
            }
        }
        val selectorNodes = composeRule.onAllNodesWithTag("slot_selector_$slotId")
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        if (selectorNodes.isNotEmpty()) {
            composeRule.onAllNodesWithTag("slot_selector_$slotId")[0].performClick()
            ComposeE2eUtils.pumpAndSettle(composeRule)
        }
        if (composeRule.onAllNodesWithTag("slot_card_$slotId")
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        ) {
            ComposeE2eUtils.scrollVerticalListToNode(composeRule, hasTestTag("slot_card_$slotId"))
        }
        return ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("slot_card_$slotId"))
    }

    private fun scrollToTag(tag: String): SemanticsNodeInteraction {
        ComposeE2eUtils.scrollVerticalListToNode(composeRule, hasTestTag(tag))
        return ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(tag))
    }

    private fun scrollToClickableTag(tag: String): SemanticsNodeInteraction {
        scrollToTag(tag)
        val node = composeRule.onAllNodes(hasTestTag(tag))
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .firstOrNull()
        val listNodes = composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        if (node != null && listNodes.isNotEmpty()) {
            val listBounds = listNodes.first().boundsInRoot
            if (node.boundsInRoot.bottom > listBounds.bottom - 260f) {
                composeRule.onNode(ComposeE2eUtils.hasVerticalScrollAxis()).performTouchInput {
                    swipeUp(startY = height * 0.62f, endY = height * 0.42f, durationMillis = 400L)
                }
                ComposeE2eUtils.pumpAndSettle(composeRule)
                if (composeRule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes(false).isEmpty()) {
                    scrollToTag(tag)
                }
            }
        }
        return ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(tag))
    }

    private fun clickSwitchNearText(labelText: String) {
        ComposeE2eUtils.scrollVerticalListToText(composeRule, labelText)
        // Ensure the row is scrolled well above any bottom floating GlobalProgressIndicator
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
        val switchMatcher = isToggleable() and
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

    private fun importViaSafUi(h: FullSimulatedUserAppHarness, zipFile: File, expectSuccess: Boolean) {
        h.activityResultRegistry.enqueueOpenDocumentResult(Uri.fromFile(zipFile))
        scrollToClickableTag("saf_import_button").performClick()
        val targetTag = if (expectSuccess) "saf_import_success" else "saf_import_error"
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "SAF import finishes for ${zipFile.name}") {
            !h.requiredPluginViewModel.busyOperation.value &&
                composeRule.onAllNodes(hasTestTag(targetTag))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isNotEmpty()
        }
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag(targetTag)).assertIsDisplayed()
    }

    private fun assertZeroAutoEnqueue(h: FullSimulatedUserAppHarness) {
        assertTrue(
            "Model switch/delete must NEVER auto-enqueue workers: ${h.workManagerHelper.enqueuedClassNames}",
            h.workManagerHelper.enqueuedWorkers.isEmpty(),
        )
        assertTrue(
            "analysis_task_queue must remain empty",
            h.workManagerHelper.getWorkInfosForUniqueWork(h.context, "analysis_task_queue").isEmpty(),
        )
        assertEquals(0, runBlocking { h.database.analysisTaskDao().countActiveUserTasks() })
    }

    private fun assertNodeWithinRootBounds(matcher: SemanticsMatcher, label: String) {
        val rootBounds = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val node = ComposeE2eUtils.waitUntilExists(composeRule, matcher).fetchSemanticsNode()
        val b = node.boundsInRoot
        assertTrue("$label width must be > 0", b.width > 0f)
        assertTrue("$label left (${b.left}) clipped below 0", b.left >= -1f)
        assertTrue(
            "$label right (${b.right}) overflows root right (${rootBounds.right})",
            b.right <= rootBounds.right + 1f,
        )
    }

    // =========================================================================
    // Tier 1: Full-Only Feature Coverage
    // =========================================================================

    @Test
    fun tier1_pluginManager_fourSlotBrowsing_safImportErrorAndSuccess_switchFallbackDelete_and_subNav() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "ui_accept_t1").apply { mkdirs() }
        val badZip = ModelImportTestFixtures.createCustomOpOnnxZipPackage(File(dir, "bad_custom_op.zip"))
        val semZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "valid_sem.zip"))
        val semId = "imported:semantic:eva02_b16_test"

        // 1. Managed slot order invariant: 4 slots, quality strictly excluded
        assertEquals(listOf("semantic", "scene", "face", "ocr"), PluginViewModel.MANAGED_SLOT_ORDER)
        assertEquals(listOf("semantic", "scene", "face", "ocr"), ModelImportSpec.ALLOWED_SLOTS.toList())
        assertFalse("quality" in PluginViewModel.MANAGED_SLOT_ORDER)

        openPluginManager(h)

        // 2. Verify all 4 managed slots accessible and quality slot absent
        listOf("semantic", "scene", "face", "ocr").forEach { slotId ->
            focusOrScrollToSlot(slotId).assertIsDisplayed()
        }
        assertTrue(
            "quality slot card must NEVER exist in PluginManagerScreen",
            composeRule.onAllNodesWithTag("slot_card_quality").fetchSemanticsNodes(false).isEmpty(),
        )

        // 3. Invalid .zip -> saf_import_error; close error banner
        importViaSafUi(h, badZip, expectSuccess = false)
        composeRule.onNodeWithContentDescription("关闭错误提示").performClick()
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasTestTag("saf_import_error"))

        // 4. Valid .zip -> saf_import_success AND does NOT auto-activate!
        importViaSafUi(h, semZip, expectSuccess = true)
        assertEquals(
            "Importing a model must NOT auto-activate it",
            h.fakeSemanticProvider.providerId,
            h.capabilityRegistry.getActiveProviderId("semantic"),
        )
        assertZeroAutoEnqueue(h)

        // 5. Switch to imported semantic model -> pending_rebuild_banner appears -> fallback -> delete active confirm
        focusOrScrollToSlot("semantic")
        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "semantic activated") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == semId
        }
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        assertZeroAutoEnqueue(h)

        // "前往按阶段重建" -> AnalysisMaintenanceScreen -> back
        ComposeE2eUtils.waitUntilText(composeRule, "前往按阶段重建").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()

        // Fallback to default
        focusOrScrollToSlot("semantic")
        scrollToClickableTag("fallback_semantic").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "semantic fallback to default") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == h.fakeSemanticProvider.providerId
        }

        // Re-activate then delete active model -> confirmation dialog -> auto-fallback
        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "semantic re-activated") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == semId
        }
        scrollToClickableTag("delete_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "删除已导入模型？").assertIsDisplayed()
        composeRule.onNodeWithText("确认删除").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "imported semantic deleted") {
            !h.requiredPluginViewModel.busyOperation.value &&
                !h.capabilityRegistry.hasProvider("semantic", semId) &&
                h.capabilityRegistry.getActiveProviderId("semantic") == h.fakeSemanticProvider.providerId
        }
        assertZeroAutoEnqueue(h)

        // 6. Navigate to FaceSwapScreen via "进入换脸" -> back cleanly
        scrollToClickableTag("enter_face_swap_button").assertIsEnabled().performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "源人脸图").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()
    }

    @Test
    fun tier1_fullOnlyFeatures_facesScreen_aiPrefs_semanticSearch_similarDuplicates_and_viewerOcrSimilar() {
        val h = createHarness()
        val (photoA, photoB) = runBlocking {
            val clusterMedia = h.seedNamedPersonCluster(
                clusterId = "cluster_alice",
                personName = "爱丽丝",
                relativePaths = listOf("DCIM/People/alice_1.png", "DCIM/People/alice_2.png"),
            )
            val a = clusterMedia[0]
            val b = clusterMedia[1]
            val sharedVec = h.fakeSemanticProvider.basisVector(0)
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(a to sharedVec, b to sharedVec),
                queryToVector = mapOf("人像微笑" to sharedVec),
            )
            h.configureOcrResult(a.filePath, text = "ALICE_RECEIPT_9988")
            h.seeder.commitAndPublish()
            a to b
        }

        h.mountPhoneApp(composeRule)

        // 1. FacesScreen from QuickAccess
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "爱丽丝").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // 2. DuplicatePhotosScreen "相似与连拍" tab
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "duplicate")
        ComposeE2eUtils.waitUntilText(composeRule, "重复照片").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "相似与连拍", substring = true).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // 3. AiAnalysisPreferencesScreen from Settings
        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "AI 识别与结果偏好").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "人物识别").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "OCR 文字识别").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // 4. Semantic Search + "%" relevance badge
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        val semanticSwitchMatcher = isToggleable() and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ComposeE2eUtils.waitUntilExists(composeRule, semanticSwitchMatcher).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("人像微笑")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 500L, cycles = 3)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "%", substring = true).assertIsDisplayed()

        // 5. MediaViewer OCR + Find Similar
        composeRule.onNodeWithContentDescription(photoA.fileName).performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "提取文字").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "ALICE_RECEIPT_9988", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("关闭").performClick()

        ComposeE2eUtils.waitUntilContentDescription(composeRule, "找相似").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "相似照片").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasContentDescription(photoB.fileName) and hasAnyAncestor(isDialog()),
        ).assertIsDisplayed()
    }

    // =========================================================================
    // Tier 2: Narrow Screen 360dp & Boundary / Zero Auto-Enqueue
    // =========================================================================

    @Test
    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    fun tier2_pluginManager360dpNarrowViewport_nonOverflow_and_globalProgressVisibilityToggle() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        openPluginManager(h, widthDp = 360, heightDp = 780)

        assertNodeWithinRootBounds(hasTestTag("saf_import_card"), "360dp saf_import_card")
        assertNodeWithinRootBounds(hasTestTag("saf_import_button"), "360dp saf_import_button")
        focusOrScrollToSlot("semantic")
        assertNodeWithinRootBounds(hasTestTag("slot_card_semantic"), "360dp slot_card_semantic")

        // Return to Settings & verify GlobalProgressIndicator fits in 360dp and hides when toggle off
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(8, listOf("core:semantic"))
        pm.onStageStart("core:semantic", "语义索引", 8)
        pm.onFileProgress("core:semantic", 4, 8)
        ComposeE2eUtils.pumpAndSettle(composeRule)

        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()
        assertNodeWithinRootBounds(hasText("正在整理媒体库"), "360dp GlobalProgressIndicator")

        clickSwitchNearText("显示扫描识别进度")
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("正在整理媒体库"))
        assertFalse(h.readSettingsState().showAnalysisProgressUi)
    }

    @Test
    fun tier2_safCancellation_isNoOp_and_neverMutatesStorageOrWorkManager() {
        val h = createHarness()
        openPluginManager(h)

        h.activityResultRegistry.enqueueOpenDocumentResult(null)
        scrollToClickableTag("saf_import_button").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        assertTrue(
            "SAF cancellation must not show error banner",
            composeRule.onAllNodesWithTag("saf_import_error").fetchSemanticsNodes(false).isEmpty(),
        )
        assertTrue(
            "SAF cancellation must not show success banner",
            composeRule.onAllNodesWithTag("saf_import_success").fetchSemanticsNodes(false).isEmpty(),
        )
        assertTrue(h.modelPackageImporter.listImportedModels().isEmpty())
        assertZeroAutoEnqueue(h)
    }

    // =========================================================================
    // Tier 3: Cross-Feature Combinations
    // =========================================================================

    @Test
    fun tier3_clipZeroShotScene_semanticSwitch_triggersTwoStageRebuildBanner_and_maintenanceNav() {
        val h = createHarness()
        val dir = File(h.mediaFactory.tempRoot, "clip_two_stage").apply { mkdirs() }
        val semZip = ModelImportTestFixtures.createValidSemanticZip(File(dir, "sem_clip.zip"))
        val semId = "imported:semantic:eva02_b16_test"

        h.registerClipZeroShotSceneProvider(asDefault = true)
        openPluginManager(h)
        importViaSafUi(h, semZip, expectSuccess = true)

        focusOrScrollToSlot("semantic")
        scrollToClickableTag("switch_semantic_$semId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "semantic active with ClipZeroShotSceneProvider") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("semantic") == semId
        }

        // Pending rebuild banner MUST list BOTH 语义索引 AND 场景识别
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "语义索引", substring = true).assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "场景识别", substring = true).assertIsDisplayed()

        // Navigate to AnalysisMaintenanceScreen
        ComposeE2eUtils.waitUntilText(composeRule, "前往按阶段重建").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "分析重建").assertIsDisplayed()
    }

    @Test
    fun tier3_mediaViewerFindSimilarNestedBack_and_globalProgressSelectionCoordination() {
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(includeProgressManager = true))
        val (photoA, photoB) = runBlocking {
            val a = h.seeder.seedPhoto("DCIM/Trips/nest_a.png", color = Color.RED)
            val b = h.seeder.seedPhoto("DCIM/Trips/nest_b.png", color = Color.YELLOW)
            val sharedVec = h.fakeSemanticProvider.basisVector(0)
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(a to sharedVec, b to sharedVec),
                queryToVector = emptyMap(),
            )
            h.seeder.commitAndPublish()
            a to b
        }

        h.mountPhoneApp(composeRule)
        val pm = h.currentPluginAnalysisPipeline().progressManager
        pm.beginPipeline(10, listOf("core:semantic"))
        pm.onStageStart("core:semantic", "语义索引", 10)
        pm.onFileProgress("core:semantic", 5, 10)
        ComposeE2eUtils.pumpAndSettle(composeRule)

        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()

        // Multi-select hides GlobalProgressIndicator; exiting restores it
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName)
            .performTouchInput { longClick() }
        ComposeE2eUtils.waitUntilDoesNotExist(composeRule, hasText("正在整理媒体库"))
        ComposeE2eUtils.pressBack(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "正在整理媒体库").assertIsDisplayed()

        // Nested Find Similar MediaViewer_2 -> Back returns to MediaViewer_1
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photoA.fileName).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, photoA.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "找相似").performClick()
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasContentDescription(photoB.fileName) and hasAnyAncestor(isDialog()),
        ).performClick()

        ComposeE2eUtils.waitUntilText(composeRule, photoB.fileName).assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, photoA.fileName).assertIsDisplayed()
    }

    // =========================================================================
    // Tier 4: Real-World Daily AI User Acceptance Journey
    // =========================================================================

    @Test
    fun tier4_fullDailyAiAcceptanceJourney_pluginImportSwitchFaceSwapFacesSemanticSearchAndOcr() {
        val h = createHarness()
        val photo = runBlocking {
            val cluster = h.seedNamedPersonCluster(
                clusterId = "cluster_journey",
                personName = "林夕",
                relativePaths = listOf("DCIM/Trips/linxi_kyoto.png"),
            )
            val p = cluster.first()
            val vec = h.fakeSemanticProvider.basisVector(0)
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(p to vec),
                queryToVector = mapOf("京都人像" to vec),
            )
            h.configureOcrResult(p.filePath, text = "KYOTO_TICKET_2026")
            h.seeder.commitAndPublish()
            p
        }
        val dir = File(h.mediaFactory.tempRoot, "t4_journey").apply { mkdirs() }
        val sceneZip = ModelImportTestFixtures.createValidSceneOnnxZip(File(dir, "scene_journey.zip"))
        val sceneId = "imported:scene:places_onnx_test"

        // 1. Settings -> PluginManager -> import Scene zip -> activate -> banner -> FaceSwap -> back
        openPluginManager(h)
        importViaSafUi(h, sceneZip, expectSuccess = true)
        focusOrScrollToSlot("scene")
        scrollToClickableTag("switch_scene_$sceneId").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "scene imported active") {
            !h.requiredPluginViewModel.busyOperation.value &&
                h.capabilityRegistry.getActiveProviderId("scene") == sceneId
        }
        ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("pending_rebuild_banner")).assertIsDisplayed()
        assertZeroAutoEnqueue(h)

        ComposeE2eUtils.scrollVerticalListToText(composeRule, "进入换脸").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "源人脸图").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // 2. Home QuickAccess -> FacesScreen -> verify 林夕 -> back
        ComposeE2eUtils.selectMainTab(composeRule, "照片")
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "林夕").assertIsDisplayed()
        ComposeE2eUtils.waitUntilExists(composeRule, resilientBackMatcher()).performClick()

        // 3. Search semantic -> open viewer -> OCR
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        val semanticSwitchMatcher = isToggleable() and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ComposeE2eUtils.waitUntilExists(composeRule, semanticSwitchMatcher).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("京都人像")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 500L, cycles = 3)
        ComposeE2eUtils.waitUntilContentDescription(composeRule, photo.fileName).performClick()
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "提取文字").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "KYOTO_TICKET_2026", substring = true).assertIsDisplayed()
    }

    // =========================================================================
    // Post-M2 / M3 Strict Delta Assertions (Un-ignore in M5 per TEST_INFRA.md)
    // =========================================================================

    @Test
    fun deltaM2_pluginManager_usesArrowBackIcon_and_reducesLegacyClutter() {
        val h = createHarness()
        openPluginManager(h)

        // M2 migrates PluginManagerScreen TopBar from TextButton("返回") to ArrowBack IconButton
        ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").assertIsDisplayed()
        assertTrue(
            "M2 PluginManagerScreen must use ArrowBack icon rather than Text('返回')",
            composeRule.onAllNodesWithText("返回").fetchSemanticsNodes(false).isEmpty(),
        )
        // M2 replaces raw legacy "核心功能模型状态" dump with streamlined slot & FaceSwap hierarchy
        assertTrue(
            "M2 PluginManagerScreen must remove legacy '核心功能模型状态' info dump",
            composeRule.onAllNodesWithText("核心功能模型状态").fetchSemanticsNodes(false).isEmpty(),
        )
    }

    @Test
    fun deltaM3_searchResults_videoBadgeBottomStart_separatedFromScoreBottomEnd() {
        val h = createHarness()
        val video = runBlocking {
            val v = h.seeder.seedVideo("DCIM/Trips/semantic_clip.mp4", durationMs = 24_000L)
            val vec = h.fakeSemanticProvider.basisVector(0)
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(v to vec),
                queryToVector = mapOf("海浪视频" to vec),
            )
            h.seeder.commitAndPublish()
            v
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        val semanticSwitchMatcher = isToggleable() and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ComposeE2eUtils.waitUntilExists(composeRule, semanticSwitchMatcher).performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("海浪视频")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 500L, cycles = 3)

        val thumbBounds = ComposeE2eUtils.waitUntilContentDescription(composeRule, video.fileName)
            .fetchSemanticsNode().boundsInRoot
        val scoreBounds = ComposeE2eUtils.waitUntilText(composeRule, "%", substring = true, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        // Score badge stays strictly at BottomEnd (right half of thumbnail)
        assertTrue(
            "Semantic score badge must sit in BottomEnd right half of cell",
            scoreBounds.center.x >= thumbBounds.center.x,
        )
        // Video duration badge ("0:24", per formatMediaDuration "%d:%02d") sits strictly at BottomStart with zero overlap
        val durationNodes = composeRule.onAllNodes(hasText("0:24", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertTrue("MediaGridCell must display video duration badge '0:24'", durationNodes.isNotEmpty())
        val durBounds = durationNodes.first().boundsInRoot
        assertTrue(
            "Video duration badge ($durBounds) must sit in BottomStart left half of cell ($thumbBounds)",
            durBounds.center.x < thumbBounds.center.x,
        )
        val videoBadgeBounds = composeRule.onAllNodesWithTag("media_grid_video_badge", useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .firstOrNull()?.boundsInRoot ?: durBounds
        val textBadgeBounds = composeRule.onAllNodesWithTag("media_grid_text_badge", useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .firstOrNull()?.boundsInRoot ?: scoreBounds
        val noOverlap = videoBadgeBounds.right <= textBadgeBounds.left + 1f ||
            textBadgeBounds.right <= videoBadgeBounds.left + 1f ||
            videoBadgeBounds.bottom <= textBadgeBounds.top + 1f ||
            textBadgeBounds.bottom <= videoBadgeBounds.top + 1f
        assertTrue(
            "Video badge ($videoBadgeBounds) must have zero bounding-box overlap with score badge ($textBadgeBounds)",
            noOverlap && videoBadgeBounds.right <= textBadgeBounds.left + 1f,
        )
    }

    @Test
    fun editionSearchContribution_spaceMismatchCopyMatchesSettingsAndPlaceholdersAreConcise() {
        val h = createHarness()
        runBlocking {
            val photo = h.seeder.seedPhoto("DCIM/Trips/space_mismatch.png")
            val vec = h.fakeSemanticProvider.basisVector(0)
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(photo to vec),
                queryToVector = mapOf("日落" to vec),
                overrideSpaceId = "legacy-clip-space:v1",
            )
            h.seeder.commitAndPublish()
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.waitUntilText(composeRule, "搜文件名、标签、人物或 OCR", useUnmergedTree = true)
            .assertIsDisplayed()

        val semanticSwitchMatcher = isToggleable() and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        ComposeE2eUtils.waitUntilExists(composeRule, semanticSwitchMatcher).performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "输入描述语义搜索", useUnmergedTree = true)
            .assertIsDisplayed()

        ComposeE2eUtils.waitUntilExists(composeRule, hasSetTextAction()).performTextInput("日落")
        ComposeE2eUtils.pumpAndSettle(composeRule, advanceMs = 500L, cycles = 3)

        ComposeE2eUtils.waitUntilText(composeRule, "语义模型已切换，需重建索引").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(
            composeRule,
            "设置 → 分析重建（按阶段重跑）",
            substring = true,
        ).assertIsDisplayed()
        assertTrue(
            "SPACE_MISMATCH copy must NOT reference legacy '分析维护' label",
            composeRule.onAllNodesWithText("分析维护", substring = true)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty(),
        )
    }
}
