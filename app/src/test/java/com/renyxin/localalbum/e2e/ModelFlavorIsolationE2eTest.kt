package com.renyxin.localalbum.e2e

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionFeatures
import com.renyxin.localalbum.ui.Screen
import com.renyxin.localalbum.ui.resolveEditionScreen
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Dual-flavor (`fullDebug` & `liteDebug`) baseline E2E suite verifying:
 * 1. Flavor capability-slot & `EditionFeatures` / `PluginViewModel` / route-guard isolation.
 * 2. Settings UI isolation (`lite` hides `"AI 插件管理"` & `"AI 识别与结果偏好"`, keeps `"换脸"`;
 *    `full` opens `"AI 插件管理"` & navigates back cleanly).
 * 3. Cold-start lazy native-runtime boundary (`NativeAiRuntime.isShimReady` / `isOpenCvReady`).
 * 4. Structural integrity of all 4-slot valid & adversarial `.zip` / Protobuf / TFL3 test fixtures.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class ModelFlavorIsolationE2eTest {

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
    fun compiledEdition_enforcesExactSlotMatrixAndPluginManagerRouting() {
        val h = createHarness()
        val features = h.editionFeatures

        if (h.isFullEdition) {
            assertTrue("full edition must enable showPluginManager", features.showPluginManager)
            assertEquals(EditionFeatures.ALL_CAPABILITY_SLOTS, features.registeredCapabilitySlots)
            assertNotNull("full edition must create PluginViewModel", h.pluginViewModel)
            assertEquals(Screen.PluginManager, resolveEditionScreen(Screen.PluginManager, features))

            assertNotNull(h.capabilityRegistry.getActiveProvider<FaceProvider>("face"))
            assertNotNull(h.capabilityRegistry.getActiveProvider<SceneProvider>("scene"))
            assertNotNull(h.capabilityRegistry.getActiveProvider<QualityProvider>("quality"))
            assertNotNull(h.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic"))
            assertNotNull(h.capabilityRegistry.getActiveProvider<OcrProvider>("ocr"))
        } else {
            assertEquals("lite", features.editionId)
            assertFalse("lite edition must keep showPluginManager = false", features.showPluginManager)
            assertEquals(EditionFeatures.LITE_CAPABILITY_SLOTS, features.registeredCapabilitySlots)
            assertEquals(setOf("face", "scene", "quality"), features.registeredCapabilitySlots)
            assertNull("lite edition must NOT instantiate PluginViewModel", h.pluginViewModel)
            assertSame(
                "lite edition must fail-close Screen.PluginManager to Screen.Main",
                Screen.Main,
                resolveEditionScreen(Screen.PluginManager, features),
            )

            assertNotNull(h.capabilityRegistry.getActiveProvider<FaceProvider>("face"))
            assertNotNull(h.capabilityRegistry.getActiveProvider<SceneProvider>("scene"))
            assertNotNull(h.capabilityRegistry.getActiveProvider<QualityProvider>("quality"))
            assertEquals(0, h.capabilityRegistry.getProviderCount("semantic"))
            assertEquals(0, h.capabilityRegistry.getProviderCount("ocr"))
            assertNull(h.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic"))
            assertNull(h.capabilityRegistry.getActiveProvider<OcrProvider>("ocr"))
        }
    }

    @Test
    fun settingsUi_enforcesPluginManagerVisibility_andBaselineNavigation() {
        val h = createHarness()
        h.mountPhoneApp(composeRule)

        ComposeE2eUtils.selectMainTab(composeRule, "设置")
        ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()

        if (h.isFullEdition) {
            ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
            composeRule.onNodeWithText("AI 插件管理").performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
            ComposeE2eUtils.waitUntilExists(composeRule, hasTestTag("saf_import_card")).assertIsDisplayed()
            ComposeE2eUtils.waitUntilContentDescription(composeRule, "返回").performClick()
            ComposeE2eUtils.waitUntilText(composeRule, "更多功能").assertIsDisplayed()
            ComposeE2eUtils.waitUntilText(composeRule, "AI 插件管理").assertIsDisplayed()
        } else {
            assertTrue(
                "lite Settings must NOT show AI 插件管理",
                composeRule.onAllNodesWithText("AI 插件管理")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
            assertTrue(
                "lite Settings must NOT show AI 识别与结果偏好",
                composeRule.onAllNodesWithText("AI 识别与结果偏好")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
            ComposeE2eUtils.waitUntilText(composeRule, "换脸").assertIsDisplayed()
        }
    }

    @Test
    fun coldStart_doesNotInitializeNativeShimOrOpenCv() {
        val h = createHarness()
        assertFalse("NativeAiRuntime.isShimReady must stay false on cold start", NativeAiRuntime.isShimReady)
        assertFalse("NativeAiRuntime.isOpenCvReady must stay false on cold start", NativeAiRuntime.isOpenCvReady)
        assertTrue(h.capabilityRegistry.getProviderCount("face") >= 1)
    }

    @Test
    fun liteStartup_ignoresStalePersistedFullSlotSelectionsInSharedSettingsStore() {
        val h1 = createHarness()
        runBlocking {
            h1.settingsStore.setActiveProviderId("semantic", "imported:semantic:stale_eva02")
            h1.settingsStore.setActiveProviderId("scene", "imported:scene:stale_classifier")
            h1.settingsStore.setActiveProviderId("ocr", "imported:ocr:stale_ppocr")
            h1.settingsStore.addPendingRebuildStages(listOf("core:semantic", "core:ocr"))
        }
        val persistedBefore = runBlocking { h1.settingsRepository.getActiveProviderIdsSnapshot() }
        assertEquals("imported:semantic:stale_eva02", persistedBefore["semantic"])
        assertEquals("imported:scene:stale_classifier", persistedBefore["scene"])
        assertEquals("imported:ocr:stale_ppocr", persistedBefore["ocr"])

        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harness = h2

        if (!h2.isFullEdition) {
            // T2-F8-04: lite ignores semantic/ocr selections and never registers those slots
            assertEquals(0, h2.capabilityRegistry.getProviderCount("semantic"))
            assertEquals(0, h2.capabilityRegistry.getProviderCount("ocr"))
            assertNull(h2.capabilityRegistry.getActiveProviderId("semantic"))
            assertNull(h2.capabilityRegistry.getActiveProviderId("ocr"))
            assertNull(h2.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic"))
            assertNull(h2.capabilityRegistry.getActiveProvider<OcrProvider>("ocr"))
            assertEquals(h2.fakeSceneProvider.providerId, h2.capabilityRegistry.getActiveProviderId("scene"))
            assertNull(h2.pluginViewModel)
            assertFalse("core:semantic" in h2.pluginAnalysisPipeline.requiredStageIds)
            assertFalse("core:ocr" in h2.pluginAnalysisPipeline.requiredStageIds)

            h2.mountPhoneApp(composeRule)
            ComposeE2eUtils.selectMainTab(composeRule, "设置")
            assertTrue(
                "lite Settings must ignore stale persisted slots and hide AI 插件管理",
                composeRule.onAllNodesWithText("AI 插件管理")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
            assertTrue(
                "lite Settings must hide AI 识别与结果偏好",
                composeRule.onAllNodesWithText("AI 识别与结果偏好")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .isEmpty(),
            )
        } else {
            // Full startup with missing imported model directories falls back to built-in defaults & clears stale keys
            assertEquals(h2.fakeSemanticProvider.providerId, h2.capabilityRegistry.getActiveProviderId("semantic"))
            assertEquals(h2.fakeSceneProvider.providerId, h2.capabilityRegistry.getActiveProviderId("scene"))
            assertEquals(h2.fakeOcrProvider.providerId, h2.capabilityRegistry.getActiveProviderId("ocr"))
            val persistedAfter = runBlocking { h2.settingsRepository.getActiveProviderIdsSnapshot() }
            assertFalse("semantic" in persistedAfter)
            assertFalse("scene" in persistedAfter)
            assertFalse("ocr" in persistedAfter)
        }
    }

    @Test
    fun modelImportFixtures_fourSlotValidAndAdversarialZips_matchSpecStructure() {
        val h = createHarness()
        val fixturesDir = File(h.mediaFactory.tempRoot, "fixture_self_check").apply { mkdirs() }

        // 1. Valid 4-slot packages (semantic, scene ONNX & TFLite, face, ocr)
        val semanticZip = ModelImportTestFixtures.createValidSemanticZip(File(fixturesDir, "semantic.zip"))
        val sceneOnnxZip = ModelImportTestFixtures.createValidSceneOnnxZip(File(fixturesDir, "scene_onnx.zip"))
        val sceneTfliteZip = ModelImportTestFixtures.createValidSceneTfliteZip(File(fixturesDir, "scene_tflite.zip"))
        val faceZip = ModelImportTestFixtures.createValidFaceZip(File(fixturesDir, "face.zip"))
        val ocrZip = ModelImportTestFixtures.createValidOcrZip(File(fixturesDir, "ocr.zip"))

        listOf(
            semanticZip to "semantic",
            sceneOnnxZip to "scene",
            sceneTfliteZip to "scene",
            faceZip to "face",
            ocrZip to "ocr",
        ).forEach { (zipFile, expectedSlot) ->
            ZipFile(zipFile).use { zip ->
                val manifestEntry = zip.getEntry("manifest.json")
                assertNotNull("${zipFile.name} must contain manifest.json at root", manifestEntry)
                val manifest = JSONObject(
                    zip.getInputStream(manifestEntry).bufferedReader(StandardCharsets.UTF_8).readText(),
                )
                assertEquals(1, manifest.getInt("schemaVersion"))
                assertEquals(expectedSlot, manifest.getString("slotId"))
                assertTrue(manifest.getString("providerId").startsWith("imported:$expectedSlot:"))

                val filesObj = manifest.getJSONObject("files")
                val keys = filesObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val relPath = filesObj.getString(key)
                    val entry = zip.getEntry(relPath)
                    assertNotNull("${zipFile.name} missing referenced file '$relPath'", entry)
                    val bytes = zip.getInputStream(entry).readBytes()
                    when {
                        relPath.endsWith(".onnx") -> {
                            assertFalse(
                                "Valid ONNX '$relPath' must be Protobuf varint, not bogus 'ONNX' header",
                                bytes.size >= 4 && String(bytes, 0, 4, StandardCharsets.US_ASCII) == "ONNX",
                            )
                            // First field in ModelProto is ir_version (tag 0x08)
                            assertEquals(0x08.toByte(), bytes[0])
                        }
                        relPath.endsWith(".tflite") -> {
                            assertTrue(
                                "Genuine TFLite fixture '$relPath' must exceed 256 bytes so FlatBuffer parser runs (actual=${bytes.size})",
                                bytes.size > 256,
                            )
                            assertEquals("TFL3", String(bytes, 4, 4, StandardCharsets.US_ASCII))
                            val rootOff = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                            assertTrue("Valid TFLite root table offset must be >= 8", rootOff in 8 until (bytes.size - 4))
                            val vtableRel = ByteBuffer.wrap(bytes, rootOff, 4).order(ByteOrder.LITTLE_ENDIAN).int
                            val vtablePos = rootOff - vtableRel
                            assertTrue("Valid TFLite vtablePos must be in bounds", vtablePos in 8 until rootOff)
                            val vtableSize = ByteBuffer.wrap(bytes, vtablePos, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                            assertTrue("Valid TFLite vtableSize must be >= 4 (not stub)", vtableSize >= 4)
                        }
                    }
                }
            }
        }

        // Positive boundary: scene with hasBackgroundClass=true and numClasses == labelsCount (spec allows labels or labels+1)
        val sceneBgEqualZip = ModelImportTestFixtures.createValidSceneTfliteZip(
            File(fixturesDir, "scene_tflite_bg_equal.zip"),
            numClasses = 4,
            hasBackgroundClass = true,
            labelsCount = 4,
        )
        ZipFile(sceneBgEqualZip).use { zip ->
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText())
            assertEquals(4, manifest.getJSONObject("contract").getInt("numClasses"))
            assertTrue(manifest.getJSONObject("contract").getBoolean("hasBackgroundClass"))
            val labels = zip.getInputStream(zip.getEntry("labels.txt")).bufferedReader().readLines()
            assertEquals(4, labels.size)
        }

        // 2. Adversarial packages: Zip Slip, Custom Op (opset + node), Zip Bomb, Bogus ONNX, Symlink
        val zipSlipFile = ModelImportTestFixtures.createZipSlipPackage(
            File(fixturesDir, "zip_slip.zip"),
            traversalEntry = "../../evil.onnx",
        )
        ZipFile(zipSlipFile).use { zip ->
            assertNotNull(zip.getEntry("../../evil.onnx"))
        }

        val customOpFile = ModelImportTestFixtures.createCustomOpOnnxZipPackage(
            File(fixturesDir, "custom_op.zip"),
            customDomain = "com.evil.custom",
            inOpsetImport = true,
            inNodeDomain = true,
        )
        ZipFile(customOpFile).use { zip ->
            val onnxBytes = zip.getInputStream(zip.getEntry("scene.onnx")).readBytes()
            val asAscii = String(onnxBytes, StandardCharsets.UTF_8)
            assertTrue(
                "Custom-op fixture must encode disallowed domain in ModelProto",
                asAscii.contains("com.evil.custom"),
            )
        }

        val bogusOnnxFile = ModelImportTestFixtures.createBogusOnnxMagicZipPackage(File(fixturesDir, "bogus.zip"))
        ZipFile(bogusOnnxFile).use { zip ->
            val bogusBytes = zip.getInputStream(zip.getEntry("scene.onnx")).readBytes()
            assertEquals("ONNX", String(bogusBytes, 0, 4, StandardCharsets.US_ASCII))
        }

        val zipBombFile = ModelImportTestFixtures.createZipBombPackage(
            File(fixturesDir, "zip_bomb.zip"),
            uncompressedBytes = 8 * 1024 * 1024,
        )
        ZipFile(zipBombFile).use { zip ->
            val entry = zip.getEntry("scene.onnx")
            assertNotNull(entry)
            assertEquals(8L * 1024L * 1024L, entry.size)
            assertTrue("Zip bomb compressed payload must be small", zipBombFile.length() < 64 * 1024)
        }

        val symlinkZipFile = ModelImportTestFixtures.createSymlinkZipPackage(
            File(fixturesDir, "symlink.zip"),
            symlinkEntryName = "scene.onnx",
        )
        val rawSymlinkBytes = symlinkZipFile.readBytes()
        assertTrue(
            "Symlink zip central directory must carry Unix mode 0xA1FF0000",
            containsCentralDirExternalAttr(rawSymlinkBytes, 0xA1FF shl 16),
        )
    }

    @Test
    fun modelImportFixtures_extendedProtobufTfliteZipBombAndContractMismatches_areWellFormed() {
        val h = createHarness()
        val fixturesDir = File(h.mediaFactory.tempRoot, "fixture_extended_check").apply { mkdirs() }

        // 1. ONNX FunctionProto custom-op (ModelProto.functions = 25, FunctionProto.node = 7)
        val fnCustomZip = ModelImportTestFixtures.createCustomOpFunctionZipPackage(
            File(fixturesDir, "fn_custom.zip"),
            customDomain = "com.evil.fn",
        )
        ZipFile(fnCustomZip).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("scene.onnx")).readBytes()
            val text = String(bytes, StandardCharsets.UTF_8)
            assertTrue("FunctionProto fixture must contain function domain & node domain", text.contains("com.evil.fn"))
            // Field 25 wire type 2 tag = (25 << 3) | 2 = 202 = 0xCA 0x01
            assertTrue(
                "FunctionProto fixture must encode ModelProto.functions field 25 tag (0xCA 0x01)",
                containsByteSequence(bytes, byteArrayOf(0xCA.toByte(), 0x01)),
            )
            // FunctionProto.node = field 7 wire type 2 tag = (7 << 3) | 2 = 0x3A
            assertTrue(
                "FunctionProto fixture must encode FunctionProto.node field 7 tag (0x3A)",
                bytes.contains(0x3A.toByte()),
            )
        }

        // 2. ONNX Nested If/Loop subgraph custom-op (AttributeProto.g = 6, graphs = 11)
        val subIfZip = ModelImportTestFixtures.createCustomOpSubgraphZipPackage(
            File(fixturesDir, "sub_if.zip"),
            customDomain = "com.evil.sub",
            useGraphsList = false,
        )
        val subLoopZip = ModelImportTestFixtures.createCustomOpSubgraphZipPackage(
            File(fixturesDir, "sub_loop.zip"),
            customDomain = "com.evil.sub",
            useGraphsList = true,
        )
        ZipFile(subIfZip).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("scene.onnx")).readBytes()
            assertTrue(String(bytes, StandardCharsets.UTF_8).contains("com.evil.sub"))
            // AttributeProto.g = field 6 wire type 2 tag = 0x32
            assertTrue(bytes.contains(0x32.toByte()))
        }
        ZipFile(subLoopZip).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("scene.onnx")).readBytes()
            assertTrue(String(bytes, StandardCharsets.UTF_8).contains("com.evil.sub"))
            // AttributeProto.graphs = field 11 wire type 2 tag = 0x5A
            assertTrue(bytes.contains(0x5A.toByte()))
        }

        // 3. ONNX TensorProto.data_location == EXTERNAL (field 14 = 1)
        val extDataZip = ModelImportTestFixtures.createExternalDataZipPackage(File(fixturesDir, "ext_data.zip"))
        ZipFile(extDataZip).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("scene.onnx")).readBytes()
            assertTrue(String(bytes, StandardCharsets.UTF_8).contains("../../../../etc/passwd"))
            // Field 14 varint tag = (14 << 3) | 0 = 0x70, value = 0x01
            assertTrue(containsByteSequence(bytes, byteArrayOf(0x70, 0x01)))
        }

        // 4. Truncated & overlong Protobuf varint
        val truncZip = ModelImportTestFixtures.createTruncatedVarintZipPackage(File(fixturesDir, "trunc.zip"), overlong = false)
        val overlongZip = ModelImportTestFixtures.createTruncatedVarintZipPackage(File(fixturesDir, "overlong.zip"), overlong = true)
        ZipFile(truncZip).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("scene.onnx")).readBytes()
            assertEquals(0x80.toByte(), bytes.last())
        }
        ZipFile(overlongZip).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry("scene.onnx")).readBytes()
            assertTrue(bytes.size >= 13)
        }

        // 5. TFLite BuiltinOperator.CUSTOM = 32 & non-empty custom_code variants
        listOf(
            ModelImportTestFixtures.createCustomOpTfliteZipPackage(File(fixturesDir, "tfl_custom_both.zip"), 32, "evil_custom"),
            ModelImportTestFixtures.createCustomOpTfliteZipPackage(File(fixturesDir, "tfl_custom_code32.zip"), 32, null),
            ModelImportTestFixtures.createCustomOpTfliteZipPackage(File(fixturesDir, "tfl_custom_str.zip"), 25, "evil_custom"),
        ).forEach { tflBadZip ->
            ZipFile(tflBadZip).use { zip ->
                val tflBytes = zip.getInputStream(zip.getEntry("scene.tflite")).readBytes()
                assertTrue(tflBytes.size > 256)
                assertEquals("TFL3", String(tflBytes, 4, 4, StandardCharsets.US_ASCII))
            }
        }

        // 6. Zip Bomb with unknown streaming size (-1 in ZipInputStream, spoofed 1024 in CD)
        val unknownBombZip = ModelImportTestFixtures.createZipBombUnknownSizePackage(
            File(fixturesDir, "bomb_unknown.zip"),
            uncompressedBytes = 8 * 1024 * 1024,
        )
        var sawUnknownStreamSize = false
        ZipInputStream(FileInputStream(unknownBombZip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name == "scene.onnx") {
                    assertEquals(-1L, entry.size)
                    sawUnknownStreamSize = true
                }
                entry = zis.nextEntry
            }
        }
        assertTrue("ZipInputStream must observe entry.size == -1 for streaming bomb", sawUnknownStreamSize)
        ZipFile(unknownBombZip).use { zip ->
            val entry = zip.getEntry("scene.onnx")
            assertNotNull(entry)
            assertEquals(1024L, entry.size)
            val actualRead = zip.getInputStream(entry).readBytes().size
            assertEquals(8 * 1024 * 1024, actualRead)
        }

        // 7. All ContractMismatchKind variants build cleanly
        ModelImportTestFixtures.ContractMismatchKind.entries.forEach { kind ->
            val slot = when (kind) {
                ModelImportTestFixtures.ContractMismatchKind.SLOT_ARCH_MISMATCH,
                ModelImportTestFixtures.ContractMismatchKind.WRONG_TENSOR_DTYPE,
                ModelImportTestFixtures.ContractMismatchKind.WRONG_TENSOR_DIM,
                ModelImportTestFixtures.ContractMismatchKind.SEMANTIC_IMAGE_SIZE_MISMATCH,
                -> "semantic"
                ModelImportTestFixtures.ContractMismatchKind.WRONG_FACE_DETECTOR_OUTPUT_COUNT,
                ModelImportTestFixtures.ContractMismatchKind.FACE_RECOGNIZER_INPUT_MISMATCH,
                ModelImportTestFixtures.ContractMismatchKind.FACE_EMBEDDING_DIM_MISMATCH,
                ModelImportTestFixtures.ContractMismatchKind.FACE_NO_FIVE_POINT_LANDMARKS,
                ModelImportTestFixtures.ContractMismatchKind.FACE_SCRFD_STRIDES_MISMATCH,
                -> "face"
                ModelImportTestFixtures.ContractMismatchKind.WRONG_DICT_SIZE,
                ModelImportTestFixtures.ContractMismatchKind.OCR_REC_HEIGHT_MISMATCH,
                ModelImportTestFixtures.ContractMismatchKind.OCR_DET_OUTPUT_SHAPE_MISMATCH,
                -> "ocr"
                else -> "scene"
            }
            val mismatchZip = ModelImportTestFixtures.createContractMismatchZipPackage(
                File(fixturesDir, "mismatch_${kind.name.lowercase()}.zip"),
                slotId = slot,
                mismatchKind = kind,
            )
            ZipFile(mismatchZip).use { zip ->
                assertTrue("${mismatchZip.name} must be non-empty valid zip", zip.size() >= 2)
                if (kind in setOf(
                        ModelImportTestFixtures.ContractMismatchKind.WRONG_TENSOR_DTYPE,
                        ModelImportTestFixtures.ContractMismatchKind.WRONG_TENSOR_DIM,
                        ModelImportTestFixtures.ContractMismatchKind.SEMANTIC_IMAGE_SIZE_MISMATCH,
                        ModelImportTestFixtures.ContractMismatchKind.SLOT_ARCH_MISMATCH,
                        ModelImportTestFixtures.ContractMismatchKind.FACE_SCRFD_STRIDES_MISMATCH,
                    )
                ) {
                    val manifestEntry = zip.getEntry("manifest.json")
                    assertNotNull("${mismatchZip.name} must contain manifest.json", manifestEntry)
                    val manifest = JSONObject(
                        zip.getInputStream(manifestEntry).bufferedReader(StandardCharsets.UTF_8).readText(),
                    )
                    val filesObj = manifest.getJSONObject("files")
                    val keys = filesObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val relPath = filesObj.getString(key)
                        val entry = zip.getEntry(relPath)
                        assertNotNull(
                            "${mismatchZip.name} missing manifest.files['$key']='$relPath' (would mask $kind)",
                            entry,
                        )
                        val bytes = zip.getInputStream(entry).readBytes()
                        assertTrue(
                            "${mismatchZip.name} has empty manifest.files['$key']='$relPath'",
                            bytes.isNotEmpty(),
                        )
                    }
                    if (kind == ModelImportTestFixtures.ContractMismatchKind.FACE_SCRFD_STRIDES_MISMATCH) {
                        val contract = manifest.getJSONObject("contract")
                        val detInputSize = contract.getInt("detInputSize")
                        val stridesJson = contract.getJSONArray("scrfdStrides")
                        val strides = (0 until stridesJson.length()).map { stridesJson.getInt(it) }
                        assertEquals(listOf(16, 32, 64), strides)
                        assertTrue(
                            "FACE_SCRFD_STRIDES_MISMATCH strides $strides must evenly divide detInputSize=$detInputSize",
                            strides.all { detInputSize % it == 0 },
                        )
                    }
                }
            }
        }

        // Verify MISSING_AUXILIARY_FILE for "semantic" omits ONLY merges.txt (with tokenizer_config.json present)
        val missingSemanticAuxZip = ModelImportTestFixtures.createContractMismatchZipPackage(
            File(fixturesDir, "mismatch_missing_aux_semantic.zip"),
            slotId = "semantic",
            mismatchKind = ModelImportTestFixtures.ContractMismatchKind.MISSING_AUXILIARY_FILE,
        )
        ZipFile(missingSemanticAuxZip).use { zip ->
            val manifestEntry = zip.getEntry("manifest.json")
            assertNotNull("mismatch_missing_aux_semantic.zip must contain manifest.json", manifestEntry)
            val manifest = JSONObject(
                zip.getInputStream(manifestEntry).bufferedReader(StandardCharsets.UTF_8).readText(),
            )
            val filesObj = manifest.getJSONObject("files")
            assertEquals("merges.txt", filesObj.getString("merges"))
            assertEquals("tokenizer_config.json", filesObj.getString("tokenizerConfig"))
            assertNull(
                "MISSING_AUXILIARY_FILE('semantic') must omit merges.txt",
                zip.getEntry("merges.txt"),
            )
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == "merges") continue
                val relPath = filesObj.getString(key)
                val entry = zip.getEntry(relPath)
                assertNotNull(
                    "MISSING_AUXILIARY_FILE('semantic') must keep '$relPath' so only merges.txt is missing",
                    entry,
                )
                assertTrue(
                    "MISSING_AUXILIARY_FILE('semantic') entry '$relPath' must be non-empty",
                    zip.getInputStream(entry).readBytes().isNotEmpty(),
                )
            }
        }
    }

    private fun containsByteSequence(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        for (i in 0..(haystack.size - needle.size)) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }

    private fun containsCentralDirExternalAttr(zipBytes: ByteArray, expectedAttr: Int): Boolean {
        val buf = ByteBuffer.wrap(zipBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in zipBytes.size - 22 downTo 0) {
            if (zipBytes[i] == 0x50.toByte() &&
                zipBytes[i + 1] == 0x4B.toByte() &&
                zipBytes[i + 2] == 0x05.toByte() &&
                zipBytes[i + 3] == 0x06.toByte()
            ) {
                val count = buf.getShort(i + 10).toInt() and 0xFFFF
                var offset = buf.getInt(i + 16)
                repeat(count) {
                    val nameLen = buf.getShort(offset + 28).toInt() and 0xFFFF
                    val extraLen = buf.getShort(offset + 30).toInt() and 0xFFFF
                    val commentLen = buf.getShort(offset + 32).toInt() and 0xFFFF
                    if (buf.getInt(offset + 38) == expectedAttr) return true
                    offset += 46 + nameLen + extraLen + commentLen
                }
                return false
            }
        }
        return false
    }
}
