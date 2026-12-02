package com.renyxin.localalbum.core.plugin.modelimport

import android.content.Context
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.ModelReadiness
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedProviderRegistryHelper
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.core.pipeline.FullScanFeaturePolicy
import com.renyxin.localalbum.core.pipeline.LiteScanFeaturePolicy
import com.renyxin.localalbum.edition.EditionFeatures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File
import java.nio.charset.StandardCharsets

class ModelPackageImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class StaticBackedRuntimeVerifier(
        private val tfliteNumClassesHint: Int = 4,
        private val tfliteSizeHint: Int = 224,
        private val delayMs: Long = 0L,
        private val failWithMessage: String? = null,
        private val overrideOnnxOutputs: ((File, List<ModelRuntimeVerifier.ProbedOutput>) -> List<ModelRuntimeVerifier.ProbedOutput>)? = null,
    ) : ModelRuntimeVerifier {

        override suspend fun verifyOnnx(
            modelFile: File,
            timeoutMs: Long,
            planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) {
            kotlinx.coroutines.withTimeout(timeoutMs) {
                if (delayMs > 0L) delay(delayMs)
                failWithMessage?.let { throw ModelImportException(it) }

                val inspected = OnnxGraphInspector.inspect(modelFile)
                val inputs = inspected.inputs.map { t ->
                    ModelRuntimeVerifier.ProbedTensor(
                        name = t.name,
                        dataType = t.elemType.manifestType ?: TensorDataType.FLOAT32,
                        shape = t.dims.map { it.value ?: -1L }.toLongArray(),
                    )
                }
                val outputs = inspected.outputs.map { t ->
                    ModelRuntimeVerifier.ProbedTensor(
                        name = t.name,
                        dataType = t.elemType.manifestType ?: TensorDataType.FLOAT32,
                        shape = t.dims.map { it.value ?: -1L }.toLongArray(),
                    )
                }

                val feed = planInputs(inputs, outputs)
                val firstSpecShape = when (val first = feed.values.first()) {
                    is ModelRuntimeVerifier.DummyInputSpec.Float4d -> first.shape
                    is ModelRuntimeVerifier.DummyInputSpec.Uint84d -> first.shape
                    is ModelRuntimeVerifier.DummyInputSpec.TokenIds2d -> first.shape
                }

                val runOutputs = outputs.map { out ->
                    val resolvedShape = LongArray(out.shape.size) { idx ->
                        val d = out.shape[idx]
                        when {
                            d > 0L -> d
                            idx == 0 -> 1L
                            out.shape.size == 4 && idx >= 2 && firstSpecShape.size == 4 -> firstSpecShape[idx]
                            out.shape.size == 3 && idx == 1 -> 16L
                            else -> 1L
                        }
                    }
                    val count = resolvedShape.fold(1L) { acc, v -> acc * v }.toInt().coerceAtMost(200_000)
                    ModelRuntimeVerifier.ProbedOutput(
                        name = out.name,
                        dataType = out.dataType,
                        shape = resolvedShape,
                        floatValues = FloatArray(count) { 0.1f },
                    )
                }
                val finalOutputs = overrideOnnxOutputs?.invoke(modelFile, runOutputs) ?: runOutputs
                validateOutputs(finalOutputs)
            }
        }

        override suspend fun verifyTflite(
            modelFile: File,
            timeoutMs: Long,
            planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) {
            kotlinx.coroutines.withTimeout(timeoutMs) {
                if (delayMs > 0L) delay(delayMs)
                failWithMessage?.let { throw ModelImportException(it) }

                val inspected = TfliteModelInspector.inspect(modelFile)
                val inputs = if (inspected.hasParsedGraph) {
                    inspected.inputTensors.map {
                        ModelRuntimeVerifier.ProbedTensor(it.name, it.dataType, it.shape.map { d -> d.toLong() }.toLongArray())
                    }
                } else {
                    listOf(
                        ModelRuntimeVerifier.ProbedTensor(
                            name = "input_0",
                            dataType = TensorDataType.FLOAT32,
                            shape = longArrayOf(1L, tfliteSizeHint.toLong(), tfliteSizeHint.toLong(), 3L),
                        ),
                    )
                }
                val outputs = if (inspected.hasParsedGraph) {
                    inspected.outputTensors.map {
                        ModelRuntimeVerifier.ProbedTensor(it.name, it.dataType, it.shape.map { d -> d.toLong() }.toLongArray())
                    }
                } else {
                    listOf(
                        ModelRuntimeVerifier.ProbedTensor(
                            name = "output_0",
                            dataType = TensorDataType.FLOAT32,
                            shape = longArrayOf(1L, tfliteNumClassesHint.toLong()),
                        ),
                    )
                }

                planInput(inputs, outputs)
                val outShape = outputs[0].shape
                val count = outShape.fold(1L) { acc, d -> acc * d.coerceAtLeast(1L) }.toInt()
                validateOutputs(
                    listOf(
                        ModelRuntimeVerifier.ProbedOutput(
                            name = outputs[0].name,
                            dataType = TensorDataType.FLOAT32,
                            shape = outShape,
                            floatValues = FloatArray(count) { 0.25f },
                        ),
                    ),
                )
            }
        }
    }

    private fun newImporter(
        filesDir: File,
        codeCacheDir: File,
        verifier: ModelRuntimeVerifier = StaticBackedRuntimeVerifier(),
        smokeTimeoutMs: Long = 5_000L,
    ): ModelPackageImporter {
        val storage = ImportedModelStorage(filesDir = filesDir, codeCacheDir = codeCacheDir)
        return ModelPackageImporter(
            context = null,
            storage = storage,
            zipValidator = ZipModelSecurityValidator(),
            contractValidator = ModelContractAndSmokeValidator(
                runtimeVerifier = verifier,
                smokeTimeoutMs = smokeTimeoutMs,
            ),
        )
    }

    @Test
    fun `imports all 4 slots lists them and deletes storage plus ort_opt cache cleanly`() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val codeCacheDir = tempFolder.newFolder("code_cache")
        val importer = newImporter(filesDir, codeCacheDir)

        val semanticZip = ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("semantic.zip"))
        val sceneOnnxZip = ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("scene_onnx.zip"))
        val sceneTfliteZip = ModelImportUnitTestFixtures.createValidSceneTfliteZip(tempFolder.newFile("scene_tflite.zip"))
        val faceZip = ModelImportUnitTestFixtures.createValidFaceZip(tempFolder.newFile("face.zip"))
        val ocrZip = ModelImportUnitTestFixtures.createValidOcrZip(tempFolder.newFile("ocr.zip"))

        val r1 = importer.importFromZipFile(semanticZip)
        val r2 = importer.importFromZipFile(sceneOnnxZip)
        val r3 = importer.importFromZipFile(sceneTfliteZip)
        val r4 = importer.importFromZipFile(faceZip)
        val r5 = importer.importFromZipFile(ocrZip)

        assertTrue("semantic import failed: ${r1.exceptionOrNull()}", r1.isSuccess)
        assertTrue("scene onnx import failed: ${r2.exceptionOrNull()}", r2.isSuccess)
        assertTrue("scene tflite import failed: ${r3.exceptionOrNull()}", r3.isSuccess)
        assertTrue("face import failed: ${r4.exceptionOrNull()}", r4.isSuccess)
        assertTrue("ocr import failed: ${r5.exceptionOrNull()}", r5.isSuccess)

        val all = importer.listImportedModels()
        assertEquals(5, all.size)
        assertEquals(2, importer.listImportedModels("scene").size)
        assertEquals(1, importer.listImportedModels("semantic").size)
        assertEquals(1, importer.listImportedModels("face").size)
        assertEquals(1, importer.listImportedModels("ocr").size)

        // Duplicate providerId is cleanly rejected without damaging existing directory
        val dupResult = importer.importFromZipFile(semanticZip)
        assertTrue(dupResult.isFailure)
        assertEquals(1, importer.listImportedModels("semantic").size)
        assertTrue(File(r1.getOrThrow().storageDirPath).isDirectory)

        // Create matching ort_opt cache files and verify deleteImportedModel prunes both dir & cache
        val ortOptDir = File(codeCacheDir, "ort_opt").apply { mkdirs() }
        val pid = r1.getOrThrow().providerId
        val cacheVisual = File(ortOptDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(pid)}visual_100_1.onnx").apply {
            writeText("cached")
        }
        val cacheText = File(ortOptDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider(pid)}text_100_1.onnx").apply {
            writeText("cached")
        }
        val unrelatedCache = File(ortOptDir, "v2_builtin_eva02_visual_100_1.onnx").apply {
            writeText("keep")
        }

        val delRes = importer.deleteImportedModel(pid)
        assertTrue(delRes.isSuccess)
        assertFalse(File(r1.getOrThrow().storageDirPath).exists())
        assertFalse(cacheVisual.exists())
        assertFalse(cacheText.exists())
        assertTrue(unrelatedCache.exists())
        assertEquals(0, importer.listImportedModels("semantic").size)
    }

    @Test
    fun `rejects all contract mismatches with zero residue in imported_models and staging`() = runBlocking {
        val filesDir = tempFolder.newFolder("files_mismatch")
        val codeCacheDir = tempFolder.newFolder("cache_mismatch")
        val importer = newImporter(filesDir, codeCacheDir)

        val cases = listOf(
            "semantic" to ModelImportUnitTestFixtures.ContractMismatchKind.MISSING_AUXILIARY_FILE,
            "scene" to ModelImportUnitTestFixtures.ContractMismatchKind.WRONG_LABELS_COUNT,
            "ocr" to ModelImportUnitTestFixtures.ContractMismatchKind.WRONG_DICT_SIZE,
            "semantic" to ModelImportUnitTestFixtures.ContractMismatchKind.WRONG_TENSOR_DTYPE,
            "semantic" to ModelImportUnitTestFixtures.ContractMismatchKind.WRONG_TENSOR_DIM,
            "face" to ModelImportUnitTestFixtures.ContractMismatchKind.WRONG_FACE_DETECTOR_OUTPUT_COUNT,
            "scene" to ModelImportUnitTestFixtures.ContractMismatchKind.UNSUPPORTED_SCHEMA_VERSION,
            "semantic" to ModelImportUnitTestFixtures.ContractMismatchKind.SLOT_ARCH_MISMATCH,
            "scene" to ModelImportUnitTestFixtures.ContractMismatchKind.INVALID_PROVIDER_PREFIX,
            "scene" to ModelImportUnitTestFixtures.ContractMismatchKind.MANIFEST_IN_SUBDIR,
        )

        for ((idx, pair) in cases.withIndex()) {
            val (slot, kind) = pair
            val zip = ModelImportUnitTestFixtures.createContractMismatchZipPackage(
                tempFolder.newFile("mismatch_${idx}_$kind.zip"),
                slotId = slot,
                mismatchKind = kind,
            )
            val result = importer.importFromZipFile(zip)
            assertTrue("Expected failure for $kind", result.isFailure)
        }

        assertStorageCompletelyClean(importer.storage)
    }

    @Test
    fun `rejects invalid tflite header custom op onnx and bogus onnx with zero residue`() = runBlocking {
        val filesDir = tempFolder.newFolder("files_sec")
        val codeCacheDir = tempFolder.newFolder("cache_sec")
        val importer = newImporter(filesDir, codeCacheDir)

        val bogusOnnx = ModelImportUnitTestFixtures.createBogusOnnxMagicZipPackage(tempFolder.newFile("bogus.zip"))
        val customOpOpset = ModelImportUnitTestFixtures.createCustomOpOnnxZipPackage(
            tempFolder.newFile("custom_opset.zip"),
            inOpsetImport = true,
            inNodeDomain = false,
        )
        val customOpNode = ModelImportUnitTestFixtures.createCustomOpOnnxZipPackage(
            tempFolder.newFile("custom_node.zip"),
            inOpsetImport = false,
            inNodeDomain = true,
        )
        val badTflite = ModelImportUnitTestFixtures.createInvalidTfliteHeaderZipPackage(tempFolder.newFile("bad_tfl.zip"))

        assertTrue(importer.importFromZipFile(bogusOnnx).isFailure)
        assertTrue(importer.importFromZipFile(customOpOpset).isFailure)
        assertTrue(importer.importFromZipFile(customOpNode).isFailure)
        assertTrue(importer.importFromZipFile(badTflite).isFailure)

        assertStorageCompletelyClean(importer.storage)
    }

    @Test
    fun `rejects truncated EOCD totalEntries and split-CD symlink polyglots with zero residue`() = runBlocking {
        val filesDir = tempFolder.newFolder("files_cd_polyglot")
        val codeCacheDir = tempFolder.newFolder("cache_cd_polyglot")
        val importer = newImporter(filesDir, codeCacheDir)

        val truncatedEntriesZip = ModelImportUnitTestFixtures.createTruncatedEocdEntriesSymlinkPackage(
            tempFolder.newFile("eocd_truncated_entries_symlink.zip"),
        )
        val splitCdZip = ModelImportUnitTestFixtures.createSplitCentralDirectorySymlinkPackage(
            tempFolder.newFile("split_cd_proof.zip"),
        )

        val resTrunc = importer.importFromZipFile(truncatedEntriesZip)
        assertTrue("Expected failure for truncated EOCD totalEntries symlink", resTrunc.isFailure)
        assertTrue(resTrunc.exceptionOrNull() is ModelImportException)

        val resSplit = importer.importFromZipFile(splitCdZip)
        assertTrue("Expected failure for split-CD polyglot symlink", resSplit.isFailure)
        assertTrue(resSplit.exceptionOrNull() is ModelImportException)

        assertStorageCompletelyClean(importer.storage)
    }

    @Test
    fun `rejects dummy inference failure and timeout with zero residue`() = runBlocking {
        val filesDir = tempFolder.newFolder("files_smoke")
        val codeCacheDir = tempFolder.newFolder("cache_smoke")
        val zip = ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("scene_ok.zip"))

        val failingImporter = newImporter(
            filesDir,
            codeCacheDir,
            verifier = StaticBackedRuntimeVerifier(failWithMessage = "boom"),
        )
        val failRes = failingImporter.importFromZipFile(zip)
        assertTrue(failRes.isFailure)
        assertStorageCompletelyClean(failingImporter.storage)

        val timeoutImporter = newImporter(
            filesDir,
            codeCacheDir,
            verifier = StaticBackedRuntimeVerifier(delayMs = 500L),
            smokeTimeoutMs = 40L,
        )
        val timeoutRes = timeoutImporter.importFromZipFile(zip)
        assertTrue("Expected timeout failure", timeoutRes.isFailure)
        assertStorageCompletelyClean(timeoutImporter.storage)
    }

    @Test
    fun `ocr dictionary preserves fullwidth space u3000 without trimming`() {
        val dictFile = tempFolder.newFile("ppocr_dict.txt")
        dictFile.writeText("\u3000\n中\n文\n", StandardCharsets.UTF_8)
        val lines = ModelContractAndSmokeValidator.loadDictionaryLines(dictFile)
        assertEquals(listOf("\u3000", "中", "文"), lines)
    }

    @Test
    fun `listImportedModels skips stale staging and incomplete directories`() = runBlocking {
        val filesDir = tempFolder.newFolder("files_scan")
        val codeCacheDir = tempFolder.newFolder("cache_scan")
        val storage = ImportedModelStorage(filesDir, codeCacheDir)

        // Create stale staging & incomplete model dir (missing import_meta.json)
        val stale = File(storage.stagingRootDir, "old-uuid").apply { mkdirs() }
        File(stale, "manifest.json").writeText("{}")
        val incomplete = File(storage.rootDir, "scene/broken_dir").apply { mkdirs() }
        File(incomplete, "manifest.json").writeText(ModelImportUnitTestFixtures.sceneOnnxManifestJson())

        val importer = newImporter(filesDir, codeCacheDir)
        val okZip = ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("ok.zip"))
        assertTrue(importer.importFromZipFile(okZip).isSuccess)

        val list = storage.listImportedModels()
        assertEquals(1, list.size)
        assertFalse(stale.exists())
    }

    @Test
    fun `ImportedProviderRegistryHelper gates strictly on showPluginManager and allowed slots`() = runBlocking {
        val filesDir = tempFolder.newFolder("files_gate")
        val codeCacheDir = tempFolder.newFolder("cache_gate")
        val importer = newImporter(filesDir, codeCacheDir)
        assertTrue(importer.importFromZipFile(ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("s.zip"))).isSuccess)
        assertTrue(importer.importFromZipFile(ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("sc.zip"))).isSuccess)
        assertTrue(importer.importFromZipFile(ModelImportUnitTestFixtures.createValidFaceZip(tempFolder.newFile("f.zip"))).isSuccess)
        assertTrue(importer.importFromZipFile(ModelImportUnitTestFixtures.createValidOcrZip(tempFolder.newFile("o.zip"))).isSuccess)

        val mockCtx = Mockito.mock(Context::class.java)
        Mockito.`when`(mockCtx.applicationContext).thenReturn(mockCtx)
        Mockito.`when`(mockCtx.filesDir).thenReturn(filesDir)
        Mockito.`when`(mockCtx.codeCacheDir).thenReturn(codeCacheDir)

        // 1) Lite EditionFeatures: showPluginManager = false -> ZERO imported providers registered
        val liteFeatures = EditionFeatures(
            editionId = "lite",
            scanFeaturePolicy = LiteScanFeaturePolicy,
            registeredCapabilitySlots = EditionFeatures.LITE_CAPABILITY_SLOTS,
            keywordSearchProfile = KeywordSearchProfile.LITE,
            showPeopleAlbums = false,
            enableSemanticSearch = false,
            showAiAnalysisPreferences = false,
            showPluginManager = false,
            showFaceSwap = true,
            allowFaceClusterMaintenance = false,
        )
        val liteRegistry = createBaseRegistry(includeFullSlots = false)
        val liteCount = ImportedProviderRegistryHelper.registerImportedProviders(
            context = mockCtx,
            registry = liteRegistry,
            storage = importer.storage,
            editionFeatures = liteFeatures,
        )
        assertEquals(0, liteCount)
        assertEquals(1, liteRegistry.getProviderCount("face"))
        assertEquals(1, liteRegistry.getProviderCount("scene"))

        // 2) Full EditionFeatures: showPluginManager = true -> all 4 imported slots registered with IMPORTED + READY
        val fullFeatures = EditionFeatures(
            editionId = "full",
            scanFeaturePolicy = FullScanFeaturePolicy,
            registeredCapabilitySlots = EditionFeatures.ALL_CAPABILITY_SLOTS,
            keywordSearchProfile = KeywordSearchProfile.FULL,
            showPeopleAlbums = true,
            enableSemanticSearch = true,
            showAiAnalysisPreferences = true,
            showPluginManager = true,
            showFaceSwap = true,
            allowFaceClusterMaintenance = true,
        )
        val fullRegistry = createBaseRegistry(includeFullSlots = true)
        val fullCount = ImportedProviderRegistryHelper.registerImportedProviders(
            context = mockCtx,
            registry = fullRegistry,
            storage = importer.storage,
            editionFeatures = fullFeatures,
        )
        assertEquals(4, fullCount)
        for (slot in listOf("semantic", "scene", "face", "ocr")) {
            assertEquals(2, fullRegistry.getProviderCount(slot))
            val importedMeta = fullRegistry.slotMetadataList.value.first { it.slotId == slot }
                .availableProviders.first { it.providerId.startsWith("imported:") }
            assertEquals(ProviderType.IMPORTED, importedMeta.providerType)
            assertEquals(ModelReadiness.READY, importedMeta.modelStatus)
            assertNotNull(importedMeta.displayName)
        }
    }

    private fun createBaseRegistry(includeFullSlots: Boolean): CapabilityRegistryV2 {
        val registry = CapabilityRegistryV2()
        registry.registerSlot(CapabilitySlot("face", "人脸", "", FaceProvider::class, "builtin:face", "🧑", true))
        registry.registerProvider("face", "builtin:face", object : FaceProvider {
            override val providerId = "builtin:face"
            override val displayName = "Builtin Face"
            override val embeddingDim = 512
            override suspend fun detectFaces(file: File) = emptyList<FaceProvider.DetectedFace>()
            override suspend fun release() {}
        }, isDefault = true)

        registry.registerSlot(CapabilitySlot("scene", "场景", "", SceneProvider::class, "builtin:scene", "🏷️", false))
        registry.registerProvider("scene", "builtin:scene", object : SceneProvider {
            override val providerId = "builtin:scene"
            override val displayName = "Builtin Scene"
            override val labels = listOf("unknown")
            override suspend fun classify(file: File) = SceneProvider.SceneResult("unknown", 1f)
            override suspend fun release() {}
        }, isDefault = true)

        if (includeFullSlots) {
            registry.registerSlot(CapabilitySlot("semantic", "语义", "", SemanticEmbedProvider::class, "builtin:sem", "🔍", false))
            registry.registerProvider("semantic", "builtin:sem", object : SemanticEmbedProvider {
                override val providerId = "builtin:sem"
                override val displayName = "Builtin Semantic"
                override val embeddingDim = 512
                override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = FloatArray(512)
                override suspend fun embedText(query: String) = FloatArray(512)
                override suspend fun release() {}
            }, isDefault = true)

            registry.registerSlot(CapabilitySlot("ocr", "OCR", "", OcrProvider::class, "builtin:ocr", "📝", false))
            registry.registerProvider("ocr", "builtin:ocr", object : OcrProvider {
                override val providerId = "builtin:ocr"
                override val displayName = "Builtin OCR"
                override suspend fun recognize(file: File) = OcrProvider.OcrResult("")
                override suspend fun release() {}
            }, isDefault = true)
        }
        return registry
    }

    @Test
    fun `rejects manifest with uppercase providerId empty files or duplicate file paths`() {
        val uppercaseManifest = ModelImportUnitTestFixtures.sceneOnnxManifestJson(
            providerId = "imported:scene:UpperCaseId",
        )
        try {
            ImportedModelManifestParser.parse(uppercaseManifest)
            fail("Expected ModelImportException for uppercase providerId")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }

        val duplicateFilesManifest = """
            {
              "schemaVersion": 1,
              "slotId": "scene",
              "architectureFamily": "image_classifier_onnx",
              "providerId": "imported:scene:dup_paths",
              "modelId": "dup-paths",
              "displayName": "Dup Paths",
              "modelVersion": 1,
              "runtime": "onnx",
              "files": {
                "model": "same.onnx",
                "labels": "same.onnx"
              },
              "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": 3
              }
            }
        """.trimIndent()
        try {
            ImportedModelManifestParser.parse(duplicateFilesManifest)
            fail("Expected ModelImportException for duplicate file paths")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("重复"))
        }

        val emptyFilesManifest = """
            {
              "schemaVersion": 1,
              "slotId": "scene",
              "architectureFamily": "image_classifier_onnx",
              "providerId": "imported:scene:empty_files",
              "modelId": "empty-files",
              "displayName": "Empty Files",
              "modelVersion": 1,
              "runtime": "onnx",
              "files": {},
              "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": 3
              }
            }
        """.trimIndent()
        try {
            ImportedModelManifestParser.parse(emptyFilesManifest)
            fail("Expected ModelImportException for empty files")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }

    @Test
    fun `rejects manifest with excessive spatial or context dimensions exceeding upper bounds`() {
        val badManifests = listOf(
            ModelImportUnitTestFixtures.semanticManifestJson(imageSize = 100_000),
            ModelImportUnitTestFixtures.semanticManifestJson(contextLength = 10_000),
            ModelImportUnitTestFixtures.sceneOnnxManifestJson(inputWidth = 10_000),
            ModelImportUnitTestFixtures.ocrManifestJson(detMaxSide = 8192),
            ModelImportUnitTestFixtures.ocrManifestJson(recMaxWidth = 100_000),
        )
        for (json in badManifests) {
            try {
                ImportedModelManifestParser.parse(json)
                fail("Expected ModelImportException for oversized dimension")
            } catch (e: ModelImportException) {
                assertTrue(e.message!!.isNotEmpty())
            }
        }
    }

    @Test
    fun `AndroidModelRuntimeVerifier checkedElementCount rejects overflow and huge memory allocations`() {
        assertEquals(1 * 3 * 224 * 224, AndroidModelRuntimeVerifier.checkedElementCount(longArrayOf(1L, 3L, 224L, 224L), 4, "ok"))
        val badShapes = listOf(
            longArrayOf(1L, 3L, 100_000L, 100_000L),
            longArrayOf(Long.MAX_VALUE, 2L),
            longArrayOf(1L, 0L),
            longArrayOf(),
        )
        for (shape in badShapes) {
            try {
                AndroidModelRuntimeVerifier.checkedElementCount(shape, 4, "bad")
                fail("Expected ModelImportException for shape ${shape.contentToString()}")
            } catch (e: ModelImportException) {
                assertTrue(e.message!!.isNotEmpty())
            }
        }
    }

    @Test
    fun `deleteImportedModel prunes exact provider ort_opt cache without deleting prefix-similar or 82-char sibling caches`() = runBlocking {
        val filesDir = tempFolder.newFolder("files_ort")
        val codeCacheDir = tempFolder.newFolder("cache_ort")
        val importer = newImporter(filesDir, codeCacheDir)

        val zipFoo = ModelImportUnitTestFixtures.createValidSceneOnnxZip(
            tempFolder.newFile("foo.zip"),
            providerId = "imported:scene:foo",
        )
        val zipFooBar = ModelImportUnitTestFixtures.createValidSceneOnnxZip(
            tempFolder.newFile("foo_bar.zip"),
            providerId = "imported:scene:foo_bar",
        )
        assertTrue(importer.importFromZipFile(zipFoo).isSuccess)
        assertTrue(importer.importFromZipFile(zipFooBar).isSuccess)

        val ortOptDir = File(codeCacheDir, "ort_opt").apply { mkdirs() }
        val cacheFoo = File(ortOptDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider("imported:scene:foo")}cls_10_100.onnx").apply {
            writeText("foo")
        }
        val cacheFooBar = File(ortOptDir, "${ImportedModelStorage.ortCacheFilePrefixForProvider("imported:scene:foo_bar")}cls_10_200.onnx").apply {
            writeText("foo_bar")
        }

        // Verify 82-char providerIds differing only in the last 2 characters produce distinct prefixes
        val longPid1 = "imported:semantic:" + "a".repeat(62) + "11"
        val longPid2 = "imported:semantic:" + "a".repeat(62) + "22"
        assertEquals(82, longPid1.length)
        assertNotEquals(
            ImportedModelStorage.ortCacheFilePrefixForProvider(longPid1),
            ImportedModelStorage.ortCacheFilePrefixForProvider(longPid2),
        )

        assertTrue(importer.deleteImportedModel("imported:scene:foo").isSuccess)
        assertFalse(cacheFoo.exists())
        assertTrue(cacheFooBar.exists())
    }

    @Test
    fun `concurrent importFromZipFile calls complete independently without deleting active staging dir`() = runBlocking {
        val filesDir = tempFolder.newFolder("files_conc")
        val codeCacheDir = tempFolder.newFolder("cache_conc")
        val firstInVerifier = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val delegate = StaticBackedRuntimeVerifier()

        val gatedVerifier = object : ModelRuntimeVerifier {
            override suspend fun verifyOnnx(
                modelFile: File,
                timeoutMs: Long,
                planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
                validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
            ) {
                if (modelFile.parentFile?.parentFile != null && !firstInVerifier.isCompleted) {
                    firstInVerifier.complete(Unit)
                    releaseFirst.await()
                }
                delegate.verifyOnnx(modelFile, timeoutMs, planInputs, validateOutputs)
            }

            override suspend fun verifyTflite(
                modelFile: File,
                timeoutMs: Long,
                planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
                validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
            ) = delegate.verifyTflite(modelFile, timeoutMs, planInput, validateOutputs)
        }

        val importer = newImporter(filesDir, codeCacheDir, verifier = gatedVerifier, smokeTimeoutMs = 10_000L)
        val zip1 = ModelImportUnitTestFixtures.createValidSceneOnnxZip(
            tempFolder.newFile("conc1.zip"),
            providerId = "imported:scene:conc_one",
        )
        val zip2 = ModelImportUnitTestFixtures.createValidSceneOnnxZip(
            tempFolder.newFile("conc2.zip"),
            providerId = "imported:scene:conc_two",
        )

        val job1 = async { importer.importFromZipFile(zip1) }
        firstInVerifier.await()
        // Import 2 starts and runs prepareStagingDir() while Import 1 is mid-flight in staging
        val res2 = importer.importFromZipFile(zip2)
        releaseFirst.complete(Unit)
        val res1 = job1.await()

        assertTrue("Import 1 failed: ${res1.exceptionOrNull()}", res1.isSuccess)
        assertTrue("Import 2 failed: ${res2.exceptionOrNull()}", res2.isSuccess)
        assertEquals(2, importer.listImportedModels("scene").size)
        assertTrue(importer.storage.stagingRootDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `validates real dist model_packages zip bundles when present on disk`() = runBlocking {
        val projectRoot = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { cur ->
            cur.parentFile?.takeUnless { it == cur }
        }.firstOrNull { File(it, "dist/model_packages").isDirectory } ?: return@runBlocking

        val distDir = File(projectRoot, "dist/model_packages")
        val zips = distDir.listFiles { f -> f.isFile && f.extension == "zip" }?.sortedBy { it.name }.orEmpty()
        if (zips.isEmpty()) return@runBlocking

        val validator = ZipModelSecurityValidator()
        val contractValidator = ModelContractAndSmokeValidator(
            runtimeVerifier = StaticBackedRuntimeVerifier(),
            smokeTimeoutMs = 30_000L,
        )
        for (zip in zips) {
            val staging = tempFolder.newFolder("dist_${zip.nameWithoutExtension}")
            try {
                val staged = validator.extractAndValidateZipFile(zip, File(staging, "content"))
                contractValidator.validateAndSmokeTest(staged.contentDir, staged.manifest)
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    @Test
    fun `rejects unknown manifest files keys reserved metadata filenames and non-integer versions`() {
        // 1. Unknown files keys rejected per slot (while valid optional keys are accepted)
        val validSemantic = org.json.JSONObject(ModelImportUnitTestFixtures.semanticManifestJson())
        ImportedModelManifestParser.parse(validSemantic.toString())

        val semanticUnknownKey = org.json.JSONObject(ModelImportUnitTestFixtures.semanticManifestJson()).apply {
            getJSONObject("files").put("unexpectedPayload", "extra.bin")
        }.toString()
        val sceneUnknownKey = org.json.JSONObject(ModelImportUnitTestFixtures.sceneOnnxManifestJson()).apply {
            getJSONObject("files").put("tokenizerConfig", "extra.json")
        }.toString()
        val faceUnknownKey = org.json.JSONObject(ModelImportUnitTestFixtures.faceManifestJson()).apply {
            getJSONObject("files").put("extraModel", "extra.onnx")
        }.toString()
        val ocrWithOptionalConfigs = org.json.JSONObject(ModelImportUnitTestFixtures.ocrManifestJson()).apply {
            getJSONObject("files").put("detectorConfig", "det.yml")
            getJSONObject("files").put("recognizerConfig", "rec.yml")
        }.toString()
        ImportedModelManifestParser.parse(ocrWithOptionalConfigs)
        val ocrUnknownKey = org.json.JSONObject(ModelImportUnitTestFixtures.ocrManifestJson()).apply {
            getJSONObject("files").put("labels", "extra.txt")
        }.toString()

        for (badJson in listOf(semanticUnknownKey, sceneUnknownKey, faceUnknownKey, ocrUnknownKey)) {
            try {
                ImportedModelManifestParser.parse(badJson)
                fail("Expected ModelImportException for unknown files key")
            } catch (e: ModelImportException) {
                assertTrue("Unexpected error message: ${e.message}", e.message!!.contains("未知字段"))
            }
        }

        // 2. Reserved metadata filenames rejected in files values
        for (reserved in listOf("manifest.json", "import_meta.json")) {
            val reservedManifest = org.json.JSONObject(ModelImportUnitTestFixtures.sceneOnnxManifestJson()).apply {
                getJSONObject("files").put("labels", reserved)
            }.toString()
            try {
                ImportedModelManifestParser.parse(reservedManifest)
                fail("Expected ModelImportException for reserved filename $reserved")
            } catch (e: ModelImportException) {
                assertTrue("Unexpected error message: ${e.message}", e.message!!.contains(reserved))
            }
        }

        // 3. Non-integer schemaVersion / modelVersion rejected (floats, strings, booleans)
        val nonIntVersions = listOf<Any>(1.9, "1", true)
        for (badVer in nonIntVersions) {
            val badSchema = org.json.JSONObject(ModelImportUnitTestFixtures.sceneOnnxManifestJson()).apply {
                put("schemaVersion", badVer)
            }.toString()
            try {
                ImportedModelManifestParser.parse(badSchema)
                fail("Expected ModelImportException for non-integer schemaVersion=$badVer")
            } catch (e: ModelImportException) {
                assertTrue("Unexpected error message: ${e.message}", e.message!!.contains("schemaVersion"))
            }

            val badModelVer = org.json.JSONObject(ModelImportUnitTestFixtures.sceneOnnxManifestJson()).apply {
                put("modelVersion", badVer)
            }.toString()
            try {
                ImportedModelManifestParser.parse(badModelVer)
                fail("Expected ModelImportException for non-integer modelVersion=$badVer")
            } catch (e: ModelImportException) {
                assertTrue("Unexpected error message: ${e.message}", e.message!!.contains("modelVersion"))
            }
        }
    }

    private fun assertStorageCompletelyClean(storage: ImportedModelStorage) {
        assertTrue(storage.listImportedModels().isEmpty())
        for (slot in ModelImportSpec.ALLOWED_SLOTS) {
            val slotDir = File(storage.rootDir, slot)
            if (slotDir.exists()) {
                assertTrue(
                    "Slot $slot should be empty after rejected import",
                    slotDir.listFiles().orEmpty().isEmpty(),
                )
            }
        }
        if (storage.stagingRootDir.exists()) {
            assertTrue(
                "Staging root should have no leftover subdirs",
                storage.stagingRootDir.listFiles().orEmpty().isEmpty(),
            )
        }
    }
}
