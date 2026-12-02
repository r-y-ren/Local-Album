package com.renyxin.localalbum.e2e

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.renyxin.localalbum.core.image.centerCropSquare
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelManifestParser
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportException
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedClipSemanticProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedImageClassifierSceneProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxRunResult
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxSessionFactory
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxSessionHandle
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxTensorInput
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedPpOcrDbCtcProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedScrfdArcFaceProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedTfliteInterpreterFactory
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedTfliteInterpreterHandle
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.ui.screens.PluginManagerScreen
import com.renyxin.localalbum.ui.vm.PluginViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Tier 5 Adversarial & Hardening Tests for LocalAlbum Full Edition Model Import & Selection.
 *
 * Exercises confirmed bug regression gates and previously untested adversarial corners across
 * parsers, inspectors, Zip security, storage lifecycle, concurrency, providers, and UI.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class ModelImportTier5AdversarialE2eTest {

    @get:Rule
    val composeRule = createComposeRule()

    // =========================================================================
    // 1. Parser & Inspector Adversarial Corners
    // =========================================================================

    @Test
    fun t5_bug_tfliteUnsupportedTensorType_rejectedInsteadOfCoercedToFloat32() {
        FullSimulatedUserAppHarness().use { harness ->
            listOf(7 /* INT16 */, 10 /* FLOAT64 */, 99 /* UNKNOWN */).forEach { badCode ->
                val tfliteBytes = ModelImportTestFixtures.buildTfliteClassifierBytes(
                    inputHeight = 224,
                    inputWidth = 224,
                    numClasses = 4,
                    inputType = badCode,
                    outputType = 0,
                )
                val zipFile = File(harness.mediaFactory.tempRoot, "bad_tflite_dtype_$badCode.zip")
                ModelImportTestFixtures.writeZipEntries(
                    zipFile,
                    linkedMapOf(
                        "manifest.json" to ModelImportTestFixtures.sceneTfliteManifestJson(
                            providerId = "imported:scene:bad_dtype_$badCode",
                            numClasses = 4,
                            hasBackgroundClass = true,
                        ).toByteArray(StandardCharsets.UTF_8),
                        "scene.tflite" to tfliteBytes,
                        "labels.txt" to ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
                    ),
                )

                val importResult = runBlocking { harness.modelPackageImporter.importFromZipFile(zipFile) }
                assertTrue(
                    "TFLite input tensor type code=$badCode must be rejected rather than coerced to FLOAT32",
                    importResult.isFailure,
                )
            }
        }
    }

    @Test
    fun t5_bug_onnxZeroOpsetAndTagOverflowTruncation_rejected() {
        // 1. Opset version = 0 in OperatorSetIdProto
        val zeroOpsetOnnx = ModelImportTestFixtures.buildSemanticVisualOnnxBytes(
            opsetDomains = listOf("" to 0L),
        )
        try {
            OnnxGraphInspector.inspect(zeroOpsetOnnx)
            fail("Expected OnnxGraphInspector to reject opset_import.version <= 0")
        } catch (_: ModelImportException) {
            // Expected
        }

        // 2. Crafted tag with upper bit (1L shl 35) aliasing fieldNumber=7 (GraphProto) if truncated to Int
        val out = ByteArrayOutputStream()
        writeVarint(out, (1L shl 3) or 0L) // ir_version tag
        writeVarint(out, 9L)
        val aliasedTag = (1L shl 35) or (7L shl 3) or 2L
        writeVarint(out, aliasedTag)
        writeVarint(out, 2L)
        out.write(byteArrayOf(0x12, 0x00)) // minimal unknown bytes pretending to be length-delimited
        try {
            OnnxGraphInspector.inspect(out.toByteArray())
            fail("Expected OnnxGraphInspector to reject aliased/64-bit tag overflow")
        } catch (_: ModelImportException) {
            // Expected
        }
    }

    @Test
    fun t5_bug_manifestStrictJsonTypes_rejectCoercionAndFloatTruncation() {
        // String where integer expected for sotTokenId
        val badSemantic = JSONObject(ModelImportTestFixtures.semanticManifestJson()).apply {
            getJSONObject("contract").put("sotTokenId", "not_an_int")
        }.toString()
        assertManifestRejected("sotTokenId string must be rejected", badSemantic)

        // Float where integer expected for blankIndex
        val badOcr = JSONObject(ModelImportTestFixtures.ocrManifestJson()).apply {
            getJSONObject("contract").put("blankIndex", 1.75)
        }.toString()
        assertManifestRejected("blankIndex float 1.75 must not truncate to 1", badOcr)

        // Boolean where string expected for displayName
        val badDisplayName = JSONObject(ModelImportTestFixtures.sceneOnnxManifestJson()).apply {
            put("displayName", true)
        }.toString()
        assertManifestRejected("displayName boolean true must not coerce to \"true\"", badDisplayName)

        // String inside scrfdStrides
        val badStrides = JSONObject(ModelImportTestFixtures.faceManifestJson()).apply {
            getJSONObject("contract").put("scrfdStrides", JSONArray(listOf("8", 16, 32)))
        }.toString()
        assertManifestRejected("scrfdStrides string element must be rejected", badStrides)
    }

    @Test
    fun t5_hardening_faceScrfdIndivisibleStride_rejectedOnImport() {
        FullSimulatedUserAppHarness().use { harness ->
            val zipFile = File(harness.mediaFactory.tempRoot, "indivisible_stride.zip")
            ModelImportTestFixtures.writeZipEntries(
                zipFile,
                linkedMapOf(
                    "manifest.json" to ModelImportTestFixtures.faceManifestJson(
                        providerId = "imported:face:indivisible_stride",
                        detInputSize = 640,
                        scrfdStrides = listOf(12, 32),
                    ).toByteArray(StandardCharsets.UTF_8),
                    "det_10g.onnx" to ModelImportTestFixtures.buildFaceDetectorOnnxBytes(
                        detInputSize = 640,
                        outputSetsCount = 6,
                        scrfdStrides = listOf(12, 32),
                    ),
                    "w600k_r50.onnx" to ModelImportTestFixtures.buildFaceRecognizerOnnxBytes(),
                ),
            )
            val result = runBlocking { harness.modelPackageImporter.importFromZipFile(zipFile) }
            assertTrue("Indivisible scrfdStrides=[12,32] for detInputSize=640 must fail", result.isFailure)
        }
    }

    // =========================================================================
    // 2. Zip & Storage Edge Cases (Orphans, Corruption, Duplicates, Oversize)
    // =========================================================================

    @Test
    fun t5_hardening_zipSecurityCorners_duplicatesHugeManifestZeroByteAndRootSlash() {
        FullSimulatedUserAppHarness().use { harness ->
            val validator = ZipModelSecurityValidator()

            // 1. Genuine raw ZIP with two Central Directory + Local File entries named "labels.txt"
            val dupZip = File(harness.mediaFactory.tempRoot, "duplicate_entries.zip")
            val rawBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry("manifest.json"))
                    zos.write(ModelImportTestFixtures.sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("scene.onnx"))
                    zos.write(ModelImportTestFixtures.buildSceneOnnxBytes())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("labels.txt"))
                    zos.write(ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("labels.dup"))
                    zos.write("hijacked_1\nhijacked_2\nhijacked_3".toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            val patchedBytes = replaceAsciiOccurrences(
                bytes = rawBytes,
                target = "labels.dup".toByteArray(StandardCharsets.US_ASCII),
                replacement = "labels.txt".toByteArray(StandardCharsets.US_ASCII),
                expectedCount = 2, // 1 Local File Header + 1 Central Directory Header
            )
            dupZip.writeBytes(patchedBytes)
            val dupRes = runBlocking { harness.modelPackageImporter.importFromZipFile(dupZip) }
            assertTrue("Duplicate zip entries must be rejected", dupRes.isFailure)
            assertTrue(
                "Expected ZipModelSecurityValidator duplicate entry error, got: ${dupRes.exceptionOrNull()?.message}",
                dupRes.exceptionOrNull()?.message?.contains("重复条目") == true,
            )

            // 2a. Root slash directory entry "/" with otherwise completely valid archive must be rejected independently
            val rootSlashZip = File(harness.mediaFactory.tempRoot, "root_slash_dir.zip")
            ZipOutputStream(rootSlashZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("/"))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(ModelImportTestFixtures.sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("scene.onnx"))
                zos.write(ModelImportTestFixtures.buildSceneOnnxBytes())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("labels.txt"))
                zos.write(ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            val rootSlashRes = runBlocking { harness.modelPackageImporter.importFromZipFile(rootSlashZip) }
            assertTrue("Root slash directory entry '/' must be rejected", rootSlashRes.isFailure)
            assertTrue(
                "Expected illegal directory error for '/', got: ${rootSlashRes.exceptionOrNull()?.message}",
                rootSlashRes.exceptionOrNull()?.message?.contains("非法目录路径") == true,
            )

            // 2b. Valid safe subdirectory entry "weights/" remains accepted by ZipModelSecurityValidator
            val safeSubdirZip = File(harness.mediaFactory.tempRoot, "safe_subdir_dir.zip")
            val subdirManifest = JSONObject(ModelImportTestFixtures.sceneOnnxManifestJson(
                providerId = "imported:scene:safe_subdir_test",
            )).apply {
                getJSONObject("files").put("model", "weights/scene.onnx")
            }.toString()
            ZipOutputStream(safeSubdirZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("weights/"))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(subdirManifest.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("weights/scene.onnx"))
                zos.write(ModelImportTestFixtures.buildSceneOnnxBytes())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("labels.txt"))
                zos.write(ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            val safeSubdirStage = harness.importedModelStorage.prepareStagingDir()
            try {
                val staged = runBlocking { validator.extractAndValidateZipFile(safeSubdirZip, safeSubdirStage) }
                assertEquals("weights/scene.onnx", staged.manifest.files["model"])
            } finally {
                harness.importedModelStorage.releaseStagingDir(safeSubdirStage)
            }

            // 2c. Zero-byte ONNX (without "/") must be rejected independently
            val zeroOnnxZip = File(harness.mediaFactory.tempRoot, "zero_byte_onnx.zip")
            ZipOutputStream(zeroOnnxZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(ModelImportTestFixtures.sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("scene.onnx"))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("labels.txt"))
                zos.write(ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            val zeroRes = runBlocking { harness.modelPackageImporter.importFromZipFile(zeroOnnxZip) }
            assertTrue("Zero-byte ONNX entry must be rejected", zeroRes.isFailure)
            assertTrue(
                "Expected empty-entry error for zero-byte ONNX, got: ${zeroRes.exceptionOrNull()?.message}",
                zeroRes.exceptionOrNull()?.message?.contains("为空") == true,
            )

            // 3. Tiny <256B corrupt .tflite without TFL3 magic
            val tinyBadTfliteZip = File(harness.mediaFactory.tempRoot, "tiny_bad_tflite.zip")
            ModelImportTestFixtures.writeZipEntries(
                tinyBadTfliteZip,
                linkedMapOf(
                    "manifest.json" to ModelImportTestFixtures.sceneTfliteManifestJson(
                        providerId = "imported:scene:tiny_bad_tfl",
                    ).toByteArray(StandardCharsets.UTF_8),
                    "scene.tflite" to ByteArray(64) { 0x42 },
                    "labels.txt" to ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
                ),
            )
            val tinyTflRes = runBlocking { harness.modelPackageImporter.importFromZipFile(tinyBadTfliteZip) }
            assertTrue("Corrupt <256B .tflite without TFL3 magic must be rejected", tinyTflRes.isFailure)

            // 4. Oversized manifest.json (> 1 MiB limit in ZipModelSecurityValidator)
            val hugePad = " ".repeat(1_100_000)
            val hugeManifest = JSONObject(ModelImportTestFixtures.sceneOnnxManifestJson()).apply {
                put("description", hugePad)
            }.toString()
            val hugeZip = File(harness.mediaFactory.tempRoot, "huge_manifest.zip")
            ModelImportTestFixtures.writeZipEntries(
                hugeZip,
                linkedMapOf(
                    "manifest.json" to hugeManifest.toByteArray(StandardCharsets.UTF_8),
                    "scene.onnx" to ModelImportTestFixtures.buildSceneOnnxBytes(),
                    "labels.txt" to ModelImportTestFixtures.minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
                ),
            )
            val stageDir = harness.importedModelStorage.prepareStagingDir()
            try {
                try {
                    runBlocking { validator.extractAndValidateZipFile(hugeZip, stageDir) }
                    fail("Expected ZipModelSecurityValidator to reject >1 MiB manifest.json")
                } catch (_: ModelImportException) {
                    // Expected
                }
            } finally {
                harness.importedModelStorage.releaseStagingDir(stageDir)
            }
        }
    }

    @Test
    fun t5_hardening_storageOrphansCorruptionAndOrtCacheIsolation() {
        FullSimulatedUserAppHarness().use { harness ->
            val filesDir = harness.context.filesDir
            val codeCacheDir = harness.context.codeCacheDir

            // Import two semantic models so we can check ORT cache sibling isolation
            val zipA = ModelImportTestFixtures.createValidSemanticZip(
                File(harness.mediaFactory.tempRoot, "sem_a.zip"),
                providerId = "imported:semantic:alpha_cache",
            )
            val zipB = ModelImportTestFixtures.createValidSemanticZip(
                File(harness.mediaFactory.tempRoot, "sem_b.zip"),
                providerId = "imported:semantic:beta_cache",
            )
            val recA = runBlocking { harness.modelPackageImporter.importFromZipFile(zipA) }.getOrThrow()
            val recB = runBlocking { harness.modelPackageImporter.importFromZipFile(zipB) }.getOrThrow()

            // Create ORT optimization cache artifacts matching OnnxOptimizationCache naming convention
            val ortDir = File(codeCacheDir, "ort_opt").apply { mkdirs() }
            val cacheA = File(
                ortDir,
                "${ImportedModelStorage.ortCacheFilePrefixForProvider(recA.providerId)}visual_123_456.onnx",
            ).apply { writeText("cache_a") }
            val cacheB = File(
                ortDir,
                "${ImportedModelStorage.ortCacheFilePrefixForProvider(recB.providerId)}visual_123_456.onnx",
            ).apply { writeText("cache_b") }

            // Create corrupt/orphan directories under imported_models/scene/ and staging/
            val sceneRoot = File(filesDir, "${ImportedModelStorage.ROOT_DIR_NAME}/scene").apply { mkdirs() }
            val missingMetaDir = File(sceneRoot, "orphan_no_meta").apply { mkdirs() }
            File(missingMetaDir, "manifest.json").writeText(ModelImportTestFixtures.sceneOnnxManifestJson())
            val corruptMetaDir = File(sceneRoot, "orphan_bad_meta").apply { mkdirs() }
            File(corruptMetaDir, "manifest.json").writeText(ModelImportTestFixtures.sceneOnnxManifestJson())
            File(corruptMetaDir, "import_meta.json").writeText("{not valid json")
            val staleStage = File(
                filesDir,
                "${ImportedModelStorage.ROOT_DIR_NAME}/${ImportedModelStorage.STAGING_DIR_NAME}/stale_123",
            ).apply {
                mkdirs()
                File(this, "leftover.tmp").writeText("partial")
            }

            harness.importedModelStorage.cleanupStaleStaging()
            assertFalse("Stale staging dir must be removed on cleanup", staleStage.exists())

            val listed = harness.importedModelStorage.listImportedModels()
            assertEquals(setOf(recA.providerId, recB.providerId), listed.map { it.providerId }.toSet())

            harness.importedModelStorage.deleteImportedModel(recA.providerId).getOrThrow()
            assertFalse("Deleted provider ORT cache must be pruned", cacheA.exists())
            assertTrue("Sibling provider ORT cache must NOT be deleted", cacheB.exists())
        }
    }

    // =========================================================================
    // 3. Concurrency, Rollback & Lifecycle Races
    // =========================================================================

    @Test
    fun t5_bug_deleteDiskFailure_mustPreserveRegistryConsistencyInsteadOfOrphaningDisk() {
        FullSimulatedUserAppHarness().use { harness ->
            val providerId = "imported:scene:locked_delete"
            val zip = ModelImportTestFixtures.createValidSceneOnnxZip(
                File(harness.mediaFactory.tempRoot, "locked_scene.zip"),
                providerId = providerId,
            )
            val record = runBlocking { harness.modelSelectionCoordinator.importModelPackage(Uri.fromFile(zip)) }.getOrThrow()
            val slotDir = File(record.storageDirPath).parentFile!!
            val recordDir = File(record.storageDirPath)

            // Make record dir & parent dir non-writable so File.deleteRecursively() fails cleanly on Linux (non-root)
            check(recordDir.setWritable(false, false))
            check(slotDir.setWritable(false, false))
            try {
                val deleteResult = runBlocking {
                    harness.modelSelectionCoordinator.deleteImportedModelAndFallback("scene", providerId)
                }
                assertTrue("Delete must fail when disk directory is unwritable", deleteResult.isFailure)

                val diskStillExists = harness.importedModelStorage.findByProviderId(providerId) != null
                val registryStillHasProvider = harness.capabilityRegistry.hasProvider("scene", providerId)

                assertEquals(
                    "Registry presence and disk presence must remain consistent on failed delete",
                    diskStillExists,
                    registryStillHasProvider,
                )
            } finally {
                slotDir.setWritable(true, false)
                recordDir.setWritable(true, false)
            }
        }
    }

    @Test
    fun t5_bug_fullReanalysis_clearsPendingRebuildStages() {
        FullSimulatedUserAppHarness().use { harness ->
            val semZip = ModelImportTestFixtures.createValidSemanticZip(
                File(harness.mediaFactory.tempRoot, "sem_rebuild.zip"),
                providerId = "imported:semantic:full_reanalysis_test",
            )
            val sceneZip = ModelImportTestFixtures.createValidSceneOnnxZip(
                File(harness.mediaFactory.tempRoot, "scene_rebuild.zip"),
                providerId = "imported:scene:full_reanalysis_test",
            )
            runBlocking {
                harness.modelSelectionCoordinator.importModelPackage(Uri.fromFile(semZip)).getOrThrow()
                harness.modelSelectionCoordinator.importModelPackage(Uri.fromFile(sceneZip)).getOrThrow()
                harness.modelSelectionCoordinator.switchActiveProvider("semantic", "imported:semantic:full_reanalysis_test").getOrThrow()
                harness.modelSelectionCoordinator.switchActiveProvider("scene", "imported:scene:full_reanalysis_test").getOrThrow()
            }
            assertTrue(
                "Both semantic and scene stages should be pending before full reanalysis",
                runBlocking { harness.modelSelectionCoordinator.pendingRebuildStages.first() }.containsAll(
                    setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE),
                ),
            )

            runBlocking { harness.hybridIndexer.requestFullReanalysis() }

            assertTrue(
                "Full reanalysis should clear pendingRebuildStages just like single-stage rerun",
                runBlocking { harness.modelSelectionCoordinator.pendingRebuildStages.first() }.isEmpty(),
            )
        }
    }

    @Test
    fun t5_hardening_concurrentImportSwitchDelete_stateRemainsConsistent() {
        FullSimulatedUserAppHarness().use { harness ->
            val providerA = "imported:scene:race_a"
            val providerB = "imported:scene:race_b"
            val zipA = ModelImportTestFixtures.createValidSceneOnnxZip(
                File(harness.mediaFactory.tempRoot, "race_a.zip"),
                providerId = providerA,
            )
            val zipB = ModelImportTestFixtures.createValidSceneOnnxZip(
                File(harness.mediaFactory.tempRoot, "race_b.zip"),
                providerId = providerB,
            )
            runBlocking {
                harness.modelSelectionCoordinator.importModelPackage(Uri.fromFile(zipA)).getOrThrow()
                coroutineScope {
                    listOf(
                        async { harness.modelSelectionCoordinator.importModelPackage(Uri.fromFile(zipB)) },
                        async { harness.modelSelectionCoordinator.switchActiveProvider("scene", providerA) },
                        async { harness.modelSelectionCoordinator.deleteImportedModelAndFallback("scene", providerA) },
                        async { harness.modelSelectionCoordinator.switchActiveProvider("scene", providerB) },
                        async { harness.modelSelectionCoordinator.fallbackToDefaultProvider("scene") },
                    ).awaitAll()
                }
            }

            val active = harness.capabilityRegistry.getActiveProvider<SceneProvider>("scene")
            assertNotNull("Active scene provider must never become null after concurrent ops", active)
            val activeId = harness.capabilityRegistry.getActiveProviderId("scene")
            assertNotNull("Active scene providerId must not be null", activeId)
            val registeredIds = harness.capabilityRegistry.slotMetadataList.value
                .first { it.slotId == "scene" }
                .availableProviders
                .map { it.providerId }
                .toSet()
            assertTrue("Active provider must be registered in slot", activeId in registeredIds)
            val persistedId = runBlocking { harness.settingsStore.getActiveProviderIdsSnapshot()["scene"] }
            if (persistedId != null) {
                assertTrue("Persisted providerId '$persistedId' must exist in registry", persistedId in registeredIds)
            }
        }
    }

    @Test
    fun t5_hardening_externalDiskDeletionBeforeRestart_cleanFallbackToDefault() {
        val initialHarness = FullSimulatedUserAppHarness()
        val providerId = "imported:ocr:external_delete_test"
        val zip = ModelImportTestFixtures.createValidOcrZip(
            File(initialHarness.mediaFactory.tempRoot, "ocr_ext_del.zip"),
            providerId = providerId,
        )
        val record = runBlocking {
            val rec = initialHarness.modelSelectionCoordinator.importModelPackage(Uri.fromFile(zip)).getOrThrow()
            initialHarness.modelSelectionCoordinator.switchActiveProvider("ocr", providerId).getOrThrow()
            rec
        }

        // Simulate OS / user deleting the persisted model folder while app is dead
        val companion = try {
            File(record.storageDirPath).deleteRecursively()
            initialHarness.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        } finally {
            initialHarness.close()
        }

        companion.use { restarted ->
            val activeOcr = restarted.capabilityRegistry.getActiveProvider<OcrProvider>("ocr")
            assertNotNull(activeOcr)
            assertEquals(
                "Restart must fall back to default provider when imported model dir vanished",
                restarted.capabilityRegistry.getDefaultProviderId("ocr"),
                activeOcr!!.providerId,
            )
            val persisted = runBlocking { restarted.settingsStore.getActiveProviderIdsSnapshot()["ocr"] }
            assertNull("Stale persisted providerId must be cleared after fallback", persisted)
        }
    }

    // =========================================================================
    // 4. Imported Provider Boundary & Math Corners (Zero Native JNI)
    // =========================================================================

    @Test
    fun t5_bug_clipEotZeroRemapAndExtremeAspectRatioCrop() {
        FullSimulatedUserAppHarness().use { harness ->
            val dir = File(harness.mediaFactory.tempRoot, "clip_boundary").apply { mkdirs() }
            File(dir, "visual.onnx").writeBytes(ModelImportTestFixtures.buildSemanticVisualOnnxBytes())
            File(dir, "text.onnx").writeBytes(ModelImportTestFixtures.buildSemanticTextOnnxBytes())
            // Vocab assigns <|endoftext|> to ID 0 and <|startoftext|> to ID 1, while contract uses 10 & 20
            File(dir, "vocab.json").writeText(
                JSONObject().apply {
                    put("<|endoftext|>", 0)
                    put("<|startoftext|>", 1)
                    put("cat</w>", 5)
                }.toString(),
            )
            File(dir, "merges.txt").writeText("#version: 0.2\nc a\nca t</w>")
            File(dir, "tokenizer_config.json").writeText(ModelImportTestFixtures.minimalClipTokenizerConfigJson())

            val manifestJson = JSONObject(ModelImportTestFixtures.semanticManifestJson()).apply {
                getJSONObject("contract").put("sotTokenId", 10).put("eotTokenId", 20)
            }.toString()
            val manifest = ImportedModelManifestParser.parse(manifestJson)
            val record = ImportedModelRecord(
                providerId = manifest.providerId,
                slotId = manifest.slotId,
                modelId = manifest.modelId,
                displayName = manifest.displayName,
                modelVersion = manifest.modelVersion,
                architectureFamily = manifest.architectureFamily,
                runtime = manifest.runtime,
                storageDirPath = dir.absolutePath,
                importedAtMs = 1L,
                totalBytes = 1024L,
                manifest = manifest,
            )

            var capturedTextTokens: LongArray? = null
            val fakeSessionFactory = object : ImportedOnnxSessionFactory {
                override fun createSession(
                    cacheKey: String,
                    modelFile: File,
                    disableXnnpack: Boolean,
                    intraOpThreads: Int,
                ): ImportedOnnxSessionHandle = object : ImportedOnnxSessionHandle {
                    override val inputNames: Set<String> =
                        setOf(if (modelFile.name.contains("text")) "text" else "image")

                    override fun inputDataType(inputName: String): TensorDataType =
                        if (inputName == "text") TensorDataType.INT64 else TensorDataType.FLOAT32

                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                        val first = inputs.values.first()
                        if (first is ImportedOnnxTensorInput.Int64Tensor) {
                            val buf = first.buffer.duplicate()
                            capturedTextTokens = LongArray(buf.remaining()) { buf.get() }
                        }
                        return object : ImportedOnnxRunResult {
                            private val vec = FloatArray(512) { idx -> if (idx == 0) 1f else 0f }
                            override val outputs: Map<String, Any?> = mapOf("out" to arrayOf(vec))
                            override val firstOutputValue: Any = arrayOf(vec)
                            override fun close() = Unit
                        }
                    }

                    override fun close() = Unit
                }
            }

            val extremeBitmap = Bitmap.createBitmap(1024, 1, Bitmap.Config.ARGB_8888)
            val provider = ImportedClipSemanticProvider(
                record = record,
                sessionFactory = fakeSessionFactory,
                bitmapDecoder = { _, _ -> extremeBitmap },
            )

            runBlocking {
                provider.embedText("cat")
                val tokens = capturedTextTokens!!
                assertEquals("SOT token must be remapped to 10", 10L, tokens[0])
                assertEquals("Word token cat</w> must be preserved at index 1", 5L, tokens[1])
                assertEquals("EOT token must be remapped to 20 at index 2 even when vocab EOT == 0", 20L, tokens[2])

                // Extreme 1024:1 aspect ratio image must not crash with OutOfMemoryError / oversized crop
                val imgEmb = provider.embedImage(File(dir, "dummy.jpg"))
                assertNotNull("Extreme aspect ratio image should yield a normalized embedding cleanly", imgEmb)
                provider.release()
            }
        }
    }

    @Test
    fun t5_hardening_sceneProvider_bgrSwapCropFlagAndNanSafety() {
        FullSimulatedUserAppHarness().use { harness ->
            val dir = File(harness.mediaFactory.tempRoot, "scene_boundary").apply { mkdirs() }
            File(dir, "labels.txt").writeText("cat_a\ncat_b\ncat_c")
            File(dir, "scene.tflite").writeBytes(ByteArray(300))

            val manifestJson = JSONObject(
                ModelImportTestFixtures.sceneTfliteManifestJson(
                    numClasses = 4,
                    hasBackgroundClass = true,
                ),
            ).apply {
                getJSONObject("contract")
                    .put("bgrToRgb", true)
                    .put("cropToSquare", false)
                    .put("normalizeMean", JSONArray(listOf(0.0, 0.0, 0.0)))
                    .put("normalizeStd", JSONArray(listOf(1.0, 1.0, 1.0)))
            }.toString()
            val manifest = ImportedModelManifestParser.parse(manifestJson)
            val record = ImportedModelRecord(
                providerId = manifest.providerId,
                slotId = manifest.slotId,
                modelId = manifest.modelId,
                displayName = manifest.displayName,
                modelVersion = 1,
                architectureFamily = manifest.architectureFamily,
                runtime = manifest.runtime,
                storageDirPath = dir.absolutePath,
                importedAtMs = 1L,
                totalBytes = 1024L,
                manifest = manifest,
            )

            var capturedFirstPixelBgr: Triple<Int, Int, Int>? = null
            var returnNan = false
            val fakeTfliteFactory = object : ImportedTfliteInterpreterFactory {
                override fun createInterpreter(modelFile: File): ImportedTfliteInterpreterHandle =
                    object : ImportedTfliteInterpreterHandle {
                        override val inputDataType: TensorDataType = TensorDataType.UINT8
                        override val outputElementCount: Int = 4
                        override fun run(inputBuffer: ByteBuffer, outputArray: Array<FloatArray>) {
                            val dup = inputBuffer.duplicate()
                            val c0 = dup.get().toInt() and 0xFF
                            val c1 = dup.get().toInt() and 0xFF
                            val c2 = dup.get().toInt() and 0xFF
                            capturedFirstPixelBgr = Triple(c0, c1, c2)
                            if (returnNan) {
                                outputArray[0][0] = Float.NaN
                                outputArray[0][1] = 1f
                                outputArray[0][2] = 0f
                                outputArray[0][3] = 0f
                            } else {
                                // Raw logits including background class at index 0
                                outputArray[0][0] = 5.0f // background (must be stripped)
                                outputArray[0][1] = 0.0f
                                outputArray[0][2] = 2.0f // cat_b wins among non-background or check top
                                outputArray[0][3] = -1.0f
                            }
                        }

                        override fun close() = Unit
                    }
            }

            // Solid pure RED (R=255, G=0, B=0) 400x100 bitmap per call (classify recycles decoded bitmap)
            val provider = ImportedImageClassifierSceneProvider(
                record = record,
                onnxSessionFactory = NoopOnnxSessionFactory(),
                tfliteInterpreterFactory = fakeTfliteFactory,
                bitmapDecoder = { _, _, _ ->
                    Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(android.graphics.Color.rgb(255, 0, 0))
                    }
                },
            )

            runBlocking {
                val res = provider.classify(File(dir, "red.jpg"))
                // bgrToRgb = true means channel order written is B, G, R => (0, 0, 255)
                assertEquals(Triple(0, 0, 255), capturedFirstPixelBgr)
                assertEquals("background", res.topLabel)
                assertEquals(setOf("background", "cat_a", "cat_b", "cat_c"), res.allScores.keys)
                val sumScores = res.allScores.values.sum()
                assertTrue("Probabilities after softmax should sum near 1.0 ($sumScores)", abs(sumScores - 1f) < 0.05f)

                returnNan = true
                try {
                    val nanRes = provider.classify(File(dir, "nan.jpg"))
                    assertFalse("NaN must never leak into SceneResult.confidence", nanRes.confidence.isNaN())
                } catch (_: Exception) {
                    // Expected rejection of NaN model output
                }
                provider.release()
            }
        }
    }

    @Test
    fun t5_bug_sceneProviderExtremeAspectRatioCrop() {
        FullSimulatedUserAppHarness().use { harness ->
            val dir = File(harness.mediaFactory.tempRoot, "scene_extreme_crop").apply { mkdirs() }
            File(dir, "labels.txt").writeText("cat_a\ncat_b\ncat_c")
            File(dir, "scene.tflite").writeBytes(ByteArray(300))
            File(dir, "scene.onnx").writeBytes(ModelImportTestFixtures.buildSceneOnnxBytes())

            // 1. Direct BitmapPreprocess.centerCropSquare boundary & non-recycle contract
            val directExtreme = Bitmap.createBitmap(1024, 1, Bitmap.Config.ARGB_8888)
            val croppedSquare = centerCropSquare(directExtreme, 224)
            assertEquals(224, croppedSquare.width)
            assertEquals(224, croppedSquare.height)
            assertFalse("centerCropSquare must leave caller-owned src unrecycled", directExtreme.isRecycled)
            croppedSquare.recycle()

            try {
                centerCropSquare(directExtreme, 0)
                fail("centerCropSquare must reject size <= 0")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
            directExtreme.recycle()
            try {
                centerCropSquare(directExtreme, 224)
                fail("centerCropSquare must reject already-recycled src")
            } catch (_: IllegalArgumentException) {
                // Expected
            }

            // 2. TFLite path with cropToSquare=true on 1024x1 extreme aspect ratio
            val tfliteManifest = ImportedModelManifestParser.parse(
                JSONObject(
                    ModelImportTestFixtures.sceneTfliteManifestJson(
                        numClasses = 3,
                        hasBackgroundClass = false,
                    ),
                ).apply {
                    getJSONObject("contract").put("cropToSquare", true)
                }.toString(),
            )
            val tfliteRecord = ImportedModelRecord(
                providerId = tfliteManifest.providerId,
                slotId = tfliteManifest.slotId,
                modelId = tfliteManifest.modelId,
                displayName = tfliteManifest.displayName,
                modelVersion = 1,
                architectureFamily = tfliteManifest.architectureFamily,
                runtime = tfliteManifest.runtime,
                storageDirPath = dir.absolutePath,
                importedAtMs = 1L,
                totalBytes = 1024L,
                manifest = tfliteManifest,
            )

            var simulateTfliteOom = false
            var tfliteCalls = 0
            val tfliteFactory = object : ImportedTfliteInterpreterFactory {
                override fun createInterpreter(modelFile: File): ImportedTfliteInterpreterHandle =
                    object : ImportedTfliteInterpreterHandle {
                        override val inputDataType: TensorDataType = TensorDataType.FLOAT32
                        override val outputElementCount: Int = 3
                        override fun run(inputBuffer: ByteBuffer, outputArray: Array<FloatArray>) {
                            tfliteCalls++
                            if (simulateTfliteOom) {
                                throw OutOfMemoryError("Simulated TFLite OOM")
                            }
                            outputArray[0][0] = 0.2f
                            outputArray[0][1] = 3.0f
                            outputArray[0][2] = 0.5f
                        }

                        override fun close() = Unit
                    }
            }

            val tfliteExtremeBmp = Bitmap.createBitmap(1024, 1, Bitmap.Config.ARGB_8888)
            val recycledBmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { recycle() }
            val oomBmp = Bitmap.createBitmap(1024, 1, Bitmap.Config.ARGB_8888)
            var nextTfliteBmp: Bitmap = tfliteExtremeBmp
            val tfliteProvider = ImportedImageClassifierSceneProvider(
                record = tfliteRecord,
                onnxSessionFactory = NoopOnnxSessionFactory(),
                tfliteInterpreterFactory = tfliteFactory,
                bitmapDecoder = { _, _, _ -> nextTfliteBmp },
            )

            runBlocking {
                val res = tfliteProvider.classify(File(dir, "extreme_tfl.jpg"))
                assertEquals("cat_b", res.topLabel)
                assertTrue("Source 1024x1 bitmap must be recycled after TFLite classify", tfliteExtremeBmp.isRecycled)

                // Invalid/recycled bitmap must fail cleanly without invoking inference
                val callsBeforeInvalid = tfliteCalls
                nextTfliteBmp = recycledBmp
                try {
                    tfliteProvider.classify(File(dir, "recycled.jpg"))
                    fail("Expected IllegalArgumentException for recycled/degenerate bitmap")
                } catch (_: IllegalArgumentException) {
                    // Expected
                }
                assertEquals(callsBeforeInvalid, tfliteCalls)

                // OutOfMemoryError must be caught cleanly and recycle decoded bitmap
                simulateTfliteOom = true
                nextTfliteBmp = oomBmp
                val oomRes = tfliteProvider.classify(File(dir, "oom.jpg"))
                assertEquals("unknown", oomRes.topLabel)
                assertTrue("Decoded bitmap must be recycled even when OOM occurs", oomBmp.isRecycled)
                tfliteProvider.release()
            }

            // 3. ONNX path with cropToSquare=true on 1024x1 extreme aspect ratio
            val onnxManifest = ImportedModelManifestParser.parse(
                JSONObject(
                    ModelImportTestFixtures.sceneOnnxManifestJson(
                        numClasses = 3,
                        hasBackgroundClass = false,
                    ),
                ).apply {
                    getJSONObject("contract").put("cropToSquare", true)
                }.toString(),
            )
            val onnxRecord = ImportedModelRecord(
                providerId = onnxManifest.providerId,
                slotId = onnxManifest.slotId,
                modelId = onnxManifest.modelId,
                displayName = onnxManifest.displayName,
                modelVersion = 1,
                architectureFamily = onnxManifest.architectureFamily,
                runtime = onnxManifest.runtime,
                storageDirPath = dir.absolutePath,
                importedAtMs = 1L,
                totalBytes = 1024L,
                manifest = onnxManifest,
            )

            val onnxFactory = object : ImportedOnnxSessionFactory {
                override fun createSession(
                    cacheKey: String,
                    modelFile: File,
                    disableXnnpack: Boolean,
                    intraOpThreads: Int,
                ): ImportedOnnxSessionHandle = object : ImportedOnnxSessionHandle {
                    override val inputNames: Set<String> = setOf("input")
                    override fun inputDataType(inputName: String): TensorDataType = TensorDataType.FLOAT32
                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                        val tensor = inputs.values.first() as ImportedOnnxTensorInput.FloatTensor
                        assertEquals(1L, tensor.shape[0])
                        assertEquals(3L, tensor.shape[1])
                        assertEquals(224L, tensor.shape[2])
                        assertEquals(224L, tensor.shape[3])
                        return object : ImportedOnnxRunResult {
                            private val logits = floatArrayOf(0.1f, 0.2f, 4.0f)
                            override val outputs: Map<String, Any?> = mapOf("out" to arrayOf(logits))
                            override val firstOutputValue: Any = arrayOf(logits)
                            override fun close() = Unit
                        }
                    }

                    override fun close() = Unit
                }
            }

            val onnxExtremeBmp = Bitmap.createBitmap(1, 1024, Bitmap.Config.ARGB_8888)
            val onnxProvider = ImportedImageClassifierSceneProvider(
                record = onnxRecord,
                onnxSessionFactory = onnxFactory,
                tfliteInterpreterFactory = object : ImportedTfliteInterpreterFactory {
                    override fun createInterpreter(modelFile: File) = error("Unexpected TFLite call in ONNX test")
                },
                bitmapDecoder = { _, _, _ -> onnxExtremeBmp },
            )

            runBlocking {
                val res = onnxProvider.classify(File(dir, "extreme_onnx.jpg"))
                assertEquals("cat_c", res.topLabel)
                assertTrue("Source 1x1024 bitmap must be recycled after ONNX classify", onnxExtremeBmp.isRecycled)
                onnxProvider.release()
            }
        }
    }

    @Test
    fun t5_hardening_ocrBlankIndexAtEndAndDynamicBatchFallback() {
        FullSimulatedUserAppHarness().use { harness ->
            val dir = File(harness.mediaFactory.tempRoot, "ocr_boundary").apply { mkdirs() }
            File(dir, "det.onnx").writeBytes(ModelImportTestFixtures.buildOcrDetectorOnnxBytes())
            File(dir, "rec.onnx").writeBytes(ModelImportTestFixtures.buildOcrRecognizerOnnxBytes(vocabOutputDim = 5))
            // 4 chars; blankIndex = 4 (at end!)
            File(dir, "dict.txt").writeText("A\nB\nC\nD")

            val manifestJson = JSONObject(ModelImportTestFixtures.ocrManifestJson(dictSize = 4)).apply {
                getJSONObject("contract").put("blankIndex", 4)
            }.toString()
            val manifest = ImportedModelManifestParser.parse(manifestJson)
            val record = ImportedModelRecord(
                providerId = manifest.providerId,
                slotId = manifest.slotId,
                modelId = manifest.modelId,
                displayName = manifest.displayName,
                modelVersion = 1,
                architectureFamily = manifest.architectureFamily,
                runtime = manifest.runtime,
                storageDirPath = dir.absolutePath,
                importedAtMs = 1L,
                totalBytes = 1024L,
                manifest = manifest,
            )

            val recBatchSizesSeen = mutableListOf<Long>()
            val fakeSessionFactory = object : ImportedOnnxSessionFactory {
                override fun createSession(
                    cacheKey: String,
                    modelFile: File,
                    disableXnnpack: Boolean,
                    intraOpThreads: Int,
                ): ImportedOnnxSessionHandle = object : ImportedOnnxSessionHandle {
                    override val inputNames: Set<String> = setOf("x")
                    override fun inputDataType(inputName: String): TensorDataType = TensorDataType.FLOAT32
                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                        val tensor = inputs.values.first() as ImportedOnnxTensorInput.FloatTensor
                        if (modelFile.name == "det.onnx") {
                            val h = tensor.shape[2].toInt()
                            val w = tensor.shape[3].toInt()
                            assertEquals(0, h % 32)
                            assertEquals(0, w % 32)
                            // Paint two separated high-probability text boxes so batch=2 is attempted
                            val map = Array(h) { y ->
                                FloatArray(w) { x ->
                                    when {
                                        y in (h / 8)..(h / 4) && x in (w / 8)..(w / 2) -> 0.95f
                                        y in (h / 2)..(3 * h / 4) && x in (w / 8)..(w / 2) -> 0.95f
                                        else -> 0.0f
                                    }
                                }
                            }
                            return object : ImportedOnnxRunResult {
                                override val outputs: Map<String, Any?> = mapOf("prob_map" to arrayOf(arrayOf(map)))
                                override val firstOutputValue: Any = arrayOf(arrayOf(map))
                                override fun close() = Unit
                            }
                        } else {
                            val batch = tensor.shape[0]
                            recBatchSizesSeen += batch
                            if (batch > 1L) {
                                throw IllegalStateException("Simulated static batch=1 ONNX model failure")
                            }
                            // 4 timesteps: [idx 0='A', idx 4=blank, idx 1='B', idx 2='C'] -> "ABC"
                            val logits = Array(4) { t ->
                                FloatArray(5) { c ->
                                    when (t) {
                                        0 -> if (c == 0) 0.9f else 0.01f
                                        1 -> if (c == 4) 0.9f else 0.01f
                                        2 -> if (c == 1) 0.9f else 0.01f
                                        else -> if (c == 2) 0.9f else 0.01f
                                    }
                                }
                            }
                            return object : ImportedOnnxRunResult {
                                override val outputs: Map<String, Any?> = mapOf("ctc_logits" to arrayOf(logits))
                                override val firstOutputValue: Any = arrayOf(logits)
                                override fun close() = Unit
                            }
                        }
                    }

                    override fun close() = Unit
                }
            }

            val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            val provider = ImportedPpOcrDbCtcProvider(
                record = record,
                sessionFactory = fakeSessionFactory,
                bitmapDecoder = { bmp },
            )

            runBlocking {
                val r1 = provider.recognize(File(dir, "doc.jpg"))
                assertTrue("Batch rec (>1) should be tried first then fall back to batch=1", recBatchSizesSeen.contains(2L))
                assertTrue("Decoded text must honor blankIndex=4 -> ABC", r1.lines.isNotEmpty() && r1.lines.all { it == "ABC" })

                // Second call should remember supportsDynamicRecBatch=false and avoid batch>1
                val beforeSecondCall = recBatchSizesSeen.size
                provider.recognize(File(dir, "doc2.jpg"))
                val secondCallBatches = recBatchSizesSeen.drop(beforeSecondCall)
                assertTrue("Second OCR call should stay single-item batch=1", secondCallBatches.all { it == 1L })
                provider.release()
            }
        }
    }

    @Test
    fun t5_hardening_scrfdNmsMaxFacesCapAndZeroEmbeddingRejection() {
        FullSimulatedUserAppHarness().use { harness ->
            val dir = File(harness.mediaFactory.tempRoot, "face_boundary").apply { mkdirs() }
            val strides = listOf(16, 32)
            val detBytes = ModelImportTestFixtures.buildFaceDetectorOnnxBytes(
                detInputSize = 320,
                outputSetsCount = 6,
                scrfdStrides = strides,
                scrfdNumAnchors = 2,
            )
            File(dir, "det_10g.onnx").writeBytes(detBytes)
            File(dir, "w600k_r50.onnx").writeBytes(ModelImportTestFixtures.buildFaceRecognizerOnnxBytes())

            val manifest = ImportedModelManifestParser.parse(
                ModelImportTestFixtures.faceManifestJson(
                    detInputSize = 320,
                    scrfdStrides = strides,
                ),
            )
            val record = ImportedModelRecord(
                providerId = manifest.providerId,
                slotId = manifest.slotId,
                modelId = manifest.modelId,
                displayName = manifest.displayName,
                modelVersion = 1,
                architectureFamily = manifest.architectureFamily,
                runtime = manifest.runtime,
                storageDirPath = dir.absolutePath,
                importedAtMs = 1L,
                totalBytes = 1024L,
                manifest = manifest,
            )

            // Stride 16 => 20*20*2 = 800 anchors; stride 32 => 10*10*2 = 200 anchors
            val recCallCount = AtomicInteger(0)
            var emitZeroNormOnFirst = false
            val fakeSessionFactory = object : ImportedOnnxSessionFactory {
                override fun createSession(
                    cacheKey: String,
                    modelFile: File,
                    disableXnnpack: Boolean,
                    intraOpThreads: Int,
                ): ImportedOnnxSessionHandle = object : ImportedOnnxSessionHandle {
                    override val inputNames: Set<String> = setOf("input.1")
                    override fun inputDataType(inputName: String): TensorDataType = TensorDataType.FLOAT32
                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                        if (modelFile.name.startsWith("det")) {
                            val s16 = Array(800) { floatArrayOf(0.01f) }
                            val b16 = Array(800) { FloatArray(4) { 2f } }
                            val k16 = Array(800) { FloatArray(10) { 0.5f } }
                            val s32 = Array(200) { floatArrayOf(0.01f) }
                            val b32 = Array(200) { FloatArray(4) { 2f } }
                            val k32 = Array(200) { FloatArray(10) { 0.5f } }
                            // Activate 10 distinct faces across stride 32 + 1 heavy overlap duplicate on anchor 0/1
                            s32[0][0] = 0.99f
                            s32[1][0] = 0.95f // same spatial cell -> high IoU with anchor 0 -> NMS suppressed!
                            for (idx in 1..9) {
                                s32[idx * 18][0] = 0.90f - idx * 0.01f
                            }
                            return object : ImportedOnnxRunResult {
                                override val outputs: Map<String, Any?> = linkedMapOf(
                                    "score_0" to s16,
                                    "score_1" to s32,
                                    "bbox_0" to b16,
                                    "bbox_1" to b32,
                                    "kps_0" to k16,
                                    "kps_1" to k32,
                                )
                                override val firstOutputValue: Any = s16
                                override fun close() = Unit
                            }
                        } else {
                            val call = recCallCount.incrementAndGet()
                            val emb = if (emitZeroNormOnFirst && call == 1) {
                                FloatArray(512) { 0f }
                            } else {
                                FloatArray(512) { i -> if (i == call % 512) 2f else 0f }
                            }
                            return object : ImportedOnnxRunResult {
                                override val outputs: Map<String, Any?> = mapOf("embedding" to arrayOf(emb))
                                override val firstOutputValue: Any = arrayOf(emb)
                                override fun close() = Unit
                            }
                        }
                    }

                    override fun close() = Unit
                }
            }

            val wideBitmap = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
            val crop = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
            val provider = ImportedScrfdArcFaceProvider(
                record = record,
                sessionFactory = fakeSessionFactory,
                bitmapDecoder = { wideBitmap },
                faceCropper = { _, _, _ -> crop },
            )

            runBlocking {
                val faces = provider.detectFaces(File(dir, "group.jpg"))
                assertTrue("SCRFD must cap faces at <= 8 and apply NMS", faces.size in 2..8)
                faces.forEach { face ->
                    assertTrue(face.box.left in 0f..1f && face.box.right in 0f..1f)
                    assertTrue(face.box.top in 0f..1f && face.box.bottom in 0f..1f)
                    val norm = sqrt(face.embedding.sumOf { (it * it).toDouble() }.toFloat())
                    assertTrue("ArcFace embedding must be L2-normalized", abs(norm - 1f) < 1e-3f)
                    face.landmarks?.forEach { coord ->
                        assertTrue("Landmarks must be clamped in [0,1]", coord in 0f..1f)
                    }
                }

                // Zero-norm embedding on face 1 must skip that face cleanly without throwing
                emitZeroNormOnFirst = true
                recCallCount.set(0)
                val facesAfterZero = provider.detectFaces(File(dir, "group_zero.jpg"))
                assertEquals(faces.size - 1, facesAfterZero.size)
                provider.release()
            }
        }
    }

    // =========================================================================
    // 5. Compose + PluginViewModel UI State Edge Cases
    // =========================================================================

    @Test
    fun t5_hardening_pluginManagerUi_doubleTapDeleteAndStaleBannerClearing() {
        FullSimulatedUserAppHarness().use { harness ->
            val vm = harness.requiredPluginViewModel
            val providerId = "imported:scene:ui_double_tap"
            val zip = ModelImportTestFixtures.createValidSceneOnnxZip(
                File(harness.mediaFactory.tempRoot, "ui_scene.zip"),
                providerId = providerId,
                displayName = "UI 双击测试场景模型",
            )
            runBlocking {
                harness.modelSelectionCoordinator.importModelPackage(Uri.fromFile(zip)).getOrThrow()
                harness.modelSelectionCoordinator.switchActiveProvider("scene", providerId).getOrThrow()
            }
            vm.refreshImportedModels()
            vm.selectSlot("scene")

            composeRule.setContent {
                MaterialTheme {
                    Surface {
                        PluginManagerScreen(
                            viewModel = vm,
                            onNavigateToFaceSwap = {},
                            onBack = {},
                        )
                    }
                }
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)

            // Inject a stale Import Error then clear it via UI / VM action
            vm.importModelPackage(Uri.fromFile(File(harness.mediaFactory.tempRoot, "missing_file.zip")))
            ComposeE2eUtils.waitUntilCondition(
                composeRule = composeRule,
                timeoutMs = 10_000L,
                description = "importState to become Error",
            ) {
                !vm.busyOperation.value &&
                    vm.importState.value is PluginViewModel.ModelImportUiState.Error
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)
            assertTrue(vm.importState.value is PluginViewModel.ModelImportUiState.Error)
            ComposeE2eUtils.scrollVerticalListToNode(composeRule, hasTestTag("saf_import_error"))
            composeRule.onNodeWithTag("saf_import_error").assertIsDisplayed()
            vm.clearImportState()
            ComposeE2eUtils.pumpAndSettle(composeRule)
            assertEquals(PluginViewModel.ModelImportUiState.Idle, vm.importState.value)

            // Trigger delete dialog and confirm deletion of active model
            val deleteTag = "delete_scene_$providerId"
            ComposeE2eUtils.scrollVerticalListToNode(composeRule, hasTestTag(deleteTag))
            val deleteNode = composeRule.onAllNodes(hasTestTag(deleteTag))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .firstOrNull()
            val listNodes = composeRule.onAllNodes(ComposeE2eUtils.hasVerticalScrollAxis())
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
            if (deleteNode != null && listNodes.isNotEmpty() &&
                deleteNode.boundsInRoot.bottom > listNodes.first().boundsInRoot.bottom - 260f
            ) {
                composeRule.onNode(ComposeE2eUtils.hasVerticalScrollAxis()).performTouchInput {
                    swipeUp(startY = height * 0.65f, endY = height * 0.40f, durationMillis = 400L)
                }
                ComposeE2eUtils.pumpAndSettle(composeRule)
                if (composeRule.onAllNodes(hasTestTag(deleteTag)).fetchSemanticsNodes(false).isEmpty()) {
                    ComposeE2eUtils.scrollVerticalListToNode(composeRule, hasTestTag(deleteTag))
                }
            }
            composeRule.onNodeWithTag(deleteTag).assertIsEnabled().performClick()
            ComposeE2eUtils.pumpAndSettle(composeRule)
            ComposeE2eUtils.waitUntilText(composeRule, "删除已导入模型？").assertIsDisplayed()
            composeRule.onNodeWithText("确认删除").assertIsEnabled().performClick()
            // Rapid second delete call while/after delete finishes must remain idempotent
            vm.deleteImportedModel("scene", providerId)
            val defaultId = harness.capabilityRegistry.getDefaultProviderId("scene")
            ComposeE2eUtils.waitUntilCondition(
                composeRule = composeRule,
                timeoutMs = 10_000L,
                description = "delete + fallback to default provider",
            ) {
                !vm.busyOperation.value &&
                    vm.managedSlots.value.firstOrNull { it.slotId == "scene" }?.activeProviderId == defaultId
            }
            ComposeE2eUtils.pumpAndSettle(composeRule)

            val activeScene = harness.capabilityRegistry.getActiveProvider<SceneProvider>("scene")
            assertEquals(harness.capabilityRegistry.getDefaultProviderId("scene"), activeScene?.providerId)
            val sceneSlotUi = vm.managedSlots.value.first { it.slotId == "scene" }
            assertEquals(harness.capabilityRegistry.getDefaultProviderId("scene"), sceneSlotUi.activeProviderId)
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun assertManifestRejected(reason: String, jsonText: String) {
        try {
            ImportedModelManifestParser.parse(jsonText)
            fail(reason)
        } catch (_: ModelImportException) {
            // Expected
        }
    }

    private fun replaceAsciiOccurrences(
        bytes: ByteArray,
        target: ByteArray,
        replacement: ByteArray,
        expectedCount: Int,
    ): ByteArray {
        require(target.size == replacement.size)
        val out = bytes.copyOf()
        var replaced = 0
        var i = 0
        while (i <= out.size - target.size) {
            var matched = true
            for (j in target.indices) {
                if (out[i + j] != target[j]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                System.arraycopy(replacement, 0, out, i, replacement.size)
                replaced++
                i += target.size
            } else {
                i++
            }
        }
        check(replaced == expectedCount) {
            "Expected $expectedCount occurrences of ${String(target, StandardCharsets.US_ASCII)}, replaced $replaced"
        }
        return out
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(b)
                return
            } else {
                out.write(b or 0x80)
            }
        }
    }

    private class NoopOnnxSessionFactory : ImportedOnnxSessionFactory {
        override fun createSession(
            cacheKey: String,
            modelFile: File,
            disableXnnpack: Boolean,
            intraOpThreads: Int,
        ): ImportedOnnxSessionHandle = error("Unexpected ONNX session creation in TFLite test")
    }
}
