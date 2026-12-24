package com.renyxin.localalbum.core.plugin.modelimport

import android.content.Context
import com.renyxin.localalbum.core.pipeline.FullScanFeaturePolicy
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedProviderRegistryHelper
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.edition.EditionFeatures
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File
import java.nio.charset.StandardCharsets

class ModelPackageV2ValidationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class StaticV2RuntimeVerifier : ModelRuntimeVerifier {
        val recordedInputsByModel = LinkedHashMap<String, Map<String, ModelRuntimeVerifier.DummyInputSpec>>()

        override suspend fun verifyOnnx(
            modelFile: File,
            timeoutMs: Long,
            planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) {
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
            recordedInputsByModel[modelFile.name] = feed

            val out = outputs.first()
            val resolvedShape = LongArray(out.shape.size) { idx ->
                val d = out.shape[idx]
                when {
                    d > 0L -> d
                    idx == 0 -> 1L
                    out.shape.size == 3 && idx == 1 -> 16L
                    else -> 1L
                }
            }
            val count = resolvedShape.fold(1L) { acc, v -> acc * v }.toInt()
            validateOutputs(
                listOf(
                    ModelRuntimeVerifier.ProbedOutput(
                        name = out.name,
                        dataType = out.dataType,
                        shape = resolvedShape,
                        floatValues = FloatArray(count) { 0.25f },
                    ),
                ),
            )
        }

        override suspend fun verifyTflite(
            modelFile: File,
            timeoutMs: Long,
            planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) = error("Unused in v2 semantic test")
    }

    private suspend fun validateZip(
        zipFile: File,
        verifier: StaticV2RuntimeVerifier = StaticV2RuntimeVerifier(),
    ): ZipModelSecurityValidator.StagedPackage {
        val staging = tempFolder.newFolder("stage_${zipFile.nameWithoutExtension}_${System.nanoTime()}")
        val staged = ZipModelSecurityValidator().extractAndValidateZipFile(zipFile, File(staging, "content"))
        ModelContractAndSmokeValidator(runtimeVerifier = verifier).validateAndSmokeTest(
            staged.contentDir,
            staged.manifest,
        )
        return staged
    }

    @Test
    fun `valid v2 text_only_companion wordpiece 3-input and sentencepiece 2-input pass security and smoke validation`() = runBlocking {
        val wpZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("wp_3in.zip"),
            providerId = "imported:semantic:bge_m3_wp",
            modelId = "bge-small-zh-v1.5",
            tokenizerType = "wordpiece",
            embeddingDim = 512,
            maxSeqLen = 64,
            pooling = "cls",
            includeTokenTypeIds = true,
            elemType = ModelImportTestFixtures.OnnxElemType.INT64,
            outputRank = 3,
        )
        val wpVerifier = StaticV2RuntimeVerifier()
        val wpStaged = validateZip(wpZip, wpVerifier)
        assertEquals(2, wpStaged.manifest.schemaVersion)
        assertEquals(ModelImportSpec.MODE_TEXT_ONLY_COMPANION, wpStaged.manifest.mode)
        val wpContract = wpStaged.manifest.contract as ImportedSlotContract.SemanticClipContract
        assertEquals("wordpiece", wpContract.tokenizerType)
        assertEquals("cls", wpContract.pooling)
        assertTrue(wpContract.skipEnglishTranslation)
        val wpFeed = wpVerifier.recordedInputsByModel.getValue("text_model.onnx")
        assertEquals(setOf("input_ids", "attention_mask", "token_type_ids"), wpFeed.keys)

        val spZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("sp_2in_spmodel.zip"),
            providerId = "imported:semantic:siglip2_sp",
            modelId = "siglip2-base",
            tokenizerType = "sentencepiece",
            embeddingDim = 768,
            maxSeqLen = 64,
            pooling = "eos",
            includeTokenTypeIds = false,
            elemType = ModelImportTestFixtures.OnnxElemType.INT32,
            outputRank = 2,
            useSpModelFile = true,
        )
        val spVerifier = StaticV2RuntimeVerifier()
        val spStaged = validateZip(spZip, spVerifier)
        val spContract = spStaged.manifest.contract as ImportedSlotContract.SemanticClipContract
        assertEquals("sentencepiece", spContract.tokenizerType)
        assertEquals("int32", spContract.inputBindings?.dtype)
        val spFeed = spVerifier.recordedInputsByModel.getValue("text_model.onnx")
        assertEquals(setOf("input_ids", "attention_mask"), spFeed.keys)
        assertEquals(
            TensorDataType.INT32,
            (spFeed.getValue("input_ids") as ModelRuntimeVerifier.DummyInputSpec.TokenIds2d).dataType,
        )
    }

    @Test
    fun `v2 manifest round-trips via toJson and parse preserving mode and inputBindings`() {
        val raw = ModelImportTestFixtures.v2CompanionManifestJson(
            tokenizerType = "wordpiece",
            tokenTypeIdsName = "token_type_ids",
            pooling = "mean",
        )
        val parsed = ImportedModelManifestParser.parse(raw)
        val serialized = ImportedModelManifestParser.toJson(parsed)
        val reparsed = ImportedModelManifestParser.parse(serialized)
        assertEquals(parsed, reparsed)
        assertEquals(2, reparsed.schemaVersion)
        assertEquals(ModelImportSpec.MODE_TEXT_ONLY_COMPANION, reparsed.mode)
    }

    @Test
    fun `v1 manifest strictly rejects missing visualModel, companion mode, and v2 fields`() = runBlocking {
        // 1. v1 with mode=text_only_companion
        val v1Companion = JSONObject(ModelImportTestFixtures.semanticManifestJson()).apply {
            put("mode", "text_only_companion")
        }.toString()
        assertThrowsModelImportException { ImportedModelManifestParser.parse(v1Companion) }

        // 2. v1 with v2 contract fields
        val v1WithV2Contract = JSONObject(ModelImportTestFixtures.semanticManifestJson()).apply {
            getJSONObject("contract").put("tokenizerType", "wordpiece")
        }.toString()
        assertThrowsModelImportException { ImportedModelManifestParser.parse(v1WithV2Contract) }

        // 3. v1 missing visualModel
        val v1NoVisual = JSONObject(ModelImportTestFixtures.semanticManifestJson()).apply {
            getJSONObject("files").remove("visualModel")
        }.toString()
        assertThrowsModelImportException { ImportedModelManifestParser.parse(v1NoVisual) }

        // 4. valid v1 still passes
        val validV1Zip = ModelImportTestFixtures.createValidSemanticZip(tempFolder.newFile("valid_v1.zip"))
        val staged = validateZip(validV1Zip)
        assertEquals(1, staged.manifest.schemaVersion)
        assertNull(staged.manifest.mode)
    }

    @Test
    fun `v2 rejects more than 3 inputs, unbound multi-inputs, visualModel in companion, and bad assets`() = runBlocking {
        // 1. >3 inputs in ONNX textModel
        val fourInputsOnnx = ModelImportTestFixtures.buildMultiInputTextOnnxBytes(
            inputSpecs = listOf(
                "input_ids" to ModelImportTestFixtures.OnnxElemType.INT64,
                "attention_mask" to ModelImportTestFixtures.OnnxElemType.INT64,
                "token_type_ids" to ModelImportTestFixtures.OnnxElemType.INT64,
                "position_ids" to ModelImportTestFixtures.OnnxElemType.INT64,
            ),
            seqLen = 64,
            embeddingDim = 768,
        )
        val zip4 = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("four_inputs.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    tokenTypeIdsName = "token_type_ids",
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to fourInputsOnnx,
                "tokenizer.json" to ModelImportTestFixtures.minimalTokenizerJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )
        assertThrowsModelImportException { validateZip(zip4) }

        // 2. 2-input ONNX with missing inputBindings
        val noBindingsManifest = JSONObject(ModelImportTestFixtures.v2CompanionManifestJson()).apply {
            getJSONObject("contract").remove("inputBindings")
        }.toString()
        val zipUnbound = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("unbound.zip"),
            linkedMapOf(
                "manifest.json" to noBindingsManifest.toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "tokenizer.json" to ModelImportTestFixtures.minimalTokenizerJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )
        assertThrowsModelImportException { validateZip(zipUnbound) }

        // 3. visualModel inside text_only_companion
        val companionWithVisualManifest = JSONObject(ModelImportTestFixtures.v2CompanionManifestJson()).apply {
            getJSONObject("files").put("visualModel", "visual.onnx")
        }.toString()
        assertThrowsModelImportException { ImportedModelManifestParser.parse(companionWithVisualManifest) }

        // 4. text_only_companion on non-semantic slot
        val sceneCompanionManifest = JSONObject(ModelImportTestFixtures.sceneOnnxManifestJson(schemaVersion = 2)).apply {
            put("mode", "text_only_companion")
        }.toString()
        assertThrowsModelImportException { ImportedModelManifestParser.parse(sceneCompanionManifest) }

        // 5. corrupt spModel protobuf & invalid UTF-8 vocabTxt & bad tokenizerJson
        val zipBadSp = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("bad_sp.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    filesOverride = mapOf("textModel" to "text_model.onnx", "spModel" to "spiece.model"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "spiece.model" to byteArrayOf(0x00, 0x7F),
            ),
        )
        assertThrowsModelImportException { validateZip(zipBadSp) }

        val zipBadUtf8Vocab = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("bad_utf8_vocab.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    tokenizerType = "wordpiece",
                    filesOverride = mapOf("textModel" to "text_model.onnx", "vocabTxt" to "vocab.txt"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "vocab.txt" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()),
            ),
        )
        assertThrowsModelImportException { validateZip(zipBadUtf8Vocab) }

        // 6. external data in v2 text ONNX rejected
        val extOnnx = ModelImportTestFixtures.buildMultiInputTextOnnxBytes(
            externalInitializer = ModelImportTestFixtures.OnnxExternalInitializerDef(name = "ext_w"),
        )
        val zipExt = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("ext_v2.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson().toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to extOnnx,
                "tokenizer.json" to ModelImportTestFixtures.minimalTokenizerJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )
        assertThrowsModelImportException { validateZip(zipExt) }
    }

    @Test
    fun `ImportedProviderRegistryHelper never registers text_only_companion into CapabilityRegistryV2 semantic slot`() = runBlocking {
        val dir = tempFolder.newFolder("companion_record_dir")
        val manifest = ImportedModelManifestParser.parse(ModelImportTestFixtures.v2CompanionManifestJson())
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
            totalBytes = 100L,
            manifest = manifest,
        )

        val registry = CapabilityRegistryV2().apply {
            registerSlot(CapabilitySlot("semantic", "语义", "", SemanticEmbedProvider::class, "builtin:eva02_clip", "🔍", false))
            registerProvider(
                slotId = "semantic",
                providerId = "builtin:eva02_clip",
                provider = object : SemanticEmbedProvider {
                    override val providerId = "builtin:eva02_clip"
                    override val displayName = "Builtin EVA02"
                    override val embeddingDim = 768
                    override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = FloatArray(768)
                    override suspend fun embedText(query: String) = FloatArray(768)
                    override suspend fun release() {}
                },
                isDefault = true,
            )
        }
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
        val mockCtx = Mockito.mock(Context::class.java)
        Mockito.`when`(mockCtx.applicationContext).thenReturn(mockCtx)

        assertFalse(
            ImportedProviderRegistryHelper.registerSingleRecord(
                context = mockCtx,
                registry = registry,
                record = record,
                editionFeatures = fullFeatures,
            ),
        )
        assertNull(ImportedProviderRegistryHelper.createProviderForRecord(mockCtx, record))
        assertEquals("builtin:eva02_clip", registry.getActiveProviderId("semantic"))
        assertEquals(1, registry.getProviderCount("semantic"))
    }

    @Test
    fun `v2 rejects spModel with non-length-delimited field 1 or corrupt TrainerSpec`() = runBlocking {
        val baseSp = ModelImportTestFixtures.buildMinimalSentencePieceProtoBytes()

        // 1. Valid pieces entry followed by bogus field 1 with wireType 0 (varint: tag=(1<<3)|0=0x08, val=0x01)
        val extraF1VarintSp = baseSp + byteArrayOf(0x08, 0x01)
        val zipBadF1 = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("bad_sp_f1_varint.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    filesOverride = mapOf("textModel" to "text_model.onnx", "spModel" to "spiece.model"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "spiece.model" to extraF1VarintSp,
            ),
        )
        assertThrowsModelImportException { validateZip(zipBadF1) }

        // 2. Bogus field 2 (TrainerSpec) with wireType 0 (tag=(2<<3)|0=0x10, val=0x01)
        val badF2WireTypeSp = baseSp + byteArrayOf(0x10, 0x01)
        val zipBadF2Wire = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("bad_sp_f2_varint.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    filesOverride = mapOf("textModel" to "text_model.onnx", "spModel" to "spiece.model"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "spiece.model" to badF2WireTypeSp,
            ),
        )
        assertThrowsModelImportException { validateZip(zipBadF2Wire) }

        // 3. Valid outer field 2 length containing invalid inner wireType=6 (tag=(1<<3)|6=0x0E)
        val corruptTrainerSpecSp = baseSp + byteArrayOf(0x12, 0x01, 0x0E)
        val zipCorruptTrainer = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("bad_sp_corrupt_trainer.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    filesOverride = mapOf("textModel" to "text_model.onnx", "spModel" to "spiece.model"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "spiece.model" to corruptTrainerSpecSp,
            ),
        )
        assertThrowsModelImportException { validateZip(zipCorruptTrainer) }

        // 4. Truncated varint inside TrainerSpec (tag=0x12, len=1, body=0x80)
        val truncatedTrainerSpecSp = baseSp + byteArrayOf(0x12, 0x01, 0x80.toByte())
        val zipTruncTrainer = ModelImportTestFixtures.writeZipEntries(
            tempFolder.newFile("bad_sp_trunc_trainer.zip"),
            linkedMapOf(
                "manifest.json" to ModelImportTestFixtures.v2CompanionManifestJson(
                    filesOverride = mapOf("textModel" to "text_model.onnx", "spModel" to "spiece.model"),
                ).toByteArray(StandardCharsets.UTF_8),
                "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(),
                "spiece.model" to truncatedTrainerSpecSp,
            ),
        )
        assertThrowsModelImportException { validateZip(zipTruncTrainer) }
    }

    @Test
    fun `ZipModelSecurityValidator exposes v2 text asset keys`() {
        assertTrue("tokenizerJson" in ZipModelSecurityValidator.TEXT_ASSET_KEYS)
        assertTrue("vocabTxt" in ZipModelSecurityValidator.TEXT_ASSET_KEYS)
        assertTrue("spModel" in ZipModelSecurityValidator.TEXT_ASSET_KEYS)
        assertTrue("tags" in ZipModelSecurityValidator.TEXT_ASSET_KEYS)
        assertTrue("tagTranslations" in ZipModelSecurityValidator.TEXT_ASSET_KEYS)
    }

    @Test
    fun `v2 semantic parses resizeMode addBos padTokenId and rejects them in v1`() {
        val v2Json = """
            {
              "schemaVersion": 2,
              "slotId": "semantic",
              "mode": "full_dual_encoder",
              "architectureFamily": "clip_dual_encoder_onnx",
              "providerId": "imported:semantic:siglip2_base",
              "modelId": "siglip2-base",
              "displayName": "SigLIP 2 Base",
              "modelVersion": 1,
              "runtime": "onnx",
              "files": {
                "visualModel": "visual.onnx",
                "textModel": "text.onnx",
                "tokenizerJson": "tokenizer.json"
              },
              "contract": {
                "imageSize": 224,
                "contextLength": 64,
                "maxSeqLen": 64,
                "embeddingDim": 768,
                "tokenizerType": "sentencepiece",
                "pooling": "eos",
                "resizeMode": "squash",
                "addBos": false,
                "padTokenId": 1,
                "mean": [0.5, 0.5, 0.5],
                "std": [0.5, 0.5, 0.5]
              }
            }
        """.trimIndent()
        val parsed = ImportedModelManifestParser.parse(v2Json)
        val c = parsed.contract as ImportedSlotContract.SemanticClipContract
        assertEquals("squash", c.resizeMode)
        assertEquals(false, c.addBos)
        assertEquals(1, c.padTokenId)

        val roundTrip = ImportedModelManifestParser.parse(ImportedModelManifestParser.toJson(parsed))
        assertEquals(c, roundTrip.contract)

        // Reject invalid resizeMode
        assertThrowsModelImportException {
            ImportedModelManifestParser.parse(v2Json.replace("\"squash\"", "\"pad_letterbox\""))
        }
        // Reject negative padTokenId
        assertThrowsModelImportException {
            ImportedModelManifestParser.parse(v2Json.replace("\"padTokenId\": 1", "\"padTokenId\": -1"))
        }
        // Reject v2-only fields in schemaVersion=1
        val v1WithResize = """
            {
              "schemaVersion": 1,
              "slotId": "semantic",
              "architectureFamily": "clip_dual_encoder_onnx",
              "providerId": "imported:semantic:clip_v1",
              "modelId": "clip-v1",
              "displayName": "CLIP v1",
              "modelVersion": 1,
              "runtime": "onnx",
              "files": {
                "visualModel": "visual.onnx",
                "textModel": "text.onnx",
                "vocab": "vocab.json",
                "merges": "merges.txt"
              },
              "contract": {
                "imageSize": 224,
                "embeddingDim": 512,
                "resizeMode": "squash"
              }
            }
        """.trimIndent()
        assertThrowsModelImportException { ImportedModelManifestParser.parse(v1WithResize) }
    }

    @Test
    fun `face contract parses recColorOrder and rejects invalid values`() {
        val base = """
            {
              "schemaVersion": 1,
              "slotId": "face",
              "architectureFamily": "scrfd_arcface_onnx",
              "providerId": "imported:face:adaface_ir101",
              "modelId": "adaface-ir101",
              "displayName": "AdaFace IR-101",
              "modelVersion": 1,
              "runtime": "onnx",
              "files": {
                "detectorModel": "det.onnx",
                "recognizerModel": "rec.onnx"
              },
              "contract": {
                "detInputSize": 640,
                "recInputSize": 112,
                "embeddingDim": 512,
                "recColorOrder": "BGR"
              }
            }
        """.trimIndent()
        val parsed = ImportedModelManifestParser.parse(base)
        val c = parsed.contract as ImportedSlotContract.FaceScrfdArcFaceContract
        assertEquals("bgr", c.recColorOrder)

        val roundTrip = ImportedModelManifestParser.parse(ImportedModelManifestParser.toJson(parsed))
        assertEquals(c, roundTrip.contract)

        assertThrowsModelImportException {
            ImportedModelManifestParser.parse(base.replace("\"BGR\"", "\"hsv\""))
        }
    }

    @Test
    fun `multilabel_tagger_onnx manifest parses and passes contract validation`() = kotlinx.coroutines.runBlocking {
        val manifestJson = """
            {
              "schemaVersion": 1,
              "slotId": "scene",
              "architectureFamily": "multilabel_tagger_onnx",
              "providerId": "imported:scene:wd_vit_v3",
              "modelId": "wd-vit-v3-int8",
              "displayName": "WD ViT v3 INT8",
              "modelVersion": 1,
              "runtime": "onnx",
              "files": {
                "model": "model.onnx",
                "tags": "selected_tags.csv",
                "tagTranslations": "tags_zh.csv"
              },
              "contract": {
                "imageSize": 448,
                "colorOrder": "bgr",
                "scale": 1.0,
                "layout": "nhwc",
                "generalThreshold": 0.35,
                "characterThreshold": 0.85,
                "maxTags": 24,
                "includeRating": true
              }
            }
        """.trimIndent()
        val parsed = ImportedModelManifestParser.parse(manifestJson)
        val c = parsed.contract as ImportedSlotContract.SceneMultilabelTaggerContract
        assertEquals(448, c.imageSize)
        assertEquals("bgr", c.colorOrder)
        assertEquals("nhwc", c.layout)
        assertEquals(24, c.maxTags)

        val roundTrip = ImportedModelManifestParser.parse(ImportedModelManifestParser.toJson(parsed))
        assertEquals(c, roundTrip.contract)

        // Build minimal valid NHWC ONNX [1, 448, 448, 3] -> [1, 3]
        val contentDir = tempFolder.newFolder("tagger_content")
        File(contentDir, "selected_tags.csv").writeText(
            "tag_id,name,category,count\n9999,general,9,1000\n1,blue_sky,0,500\n2,miku,4,300\n",
            StandardCharsets.UTF_8,
        )
        File(contentDir, "tags_zh.csv").writeText("blue_sky,蓝天\n", StandardCharsets.UTF_8)
        File(contentDir, "model.onnx").writeBytes(
            ModelImportTestFixtures.buildMinimalOnnxProtoBytes(
                inputs = listOf(
                    ModelImportTestFixtures.OnnxTensorDef(
                        name = "input_1",
                        elemType = ModelImportTestFixtures.OnnxElemType.FLOAT,
                        dims = listOf(
                            ModelImportTestFixtures.OnnxDim.Fixed(1),
                            ModelImportTestFixtures.OnnxDim.Fixed(448),
                            ModelImportTestFixtures.OnnxDim.Fixed(448),
                            ModelImportTestFixtures.OnnxDim.Fixed(3),
                        ),
                    ),
                ),
                outputs = listOf(
                    ModelImportTestFixtures.OnnxTensorDef(
                        name = "predictions_sigmoid",
                        elemType = ModelImportTestFixtures.OnnxElemType.FLOAT,
                        dims = listOf(
                            ModelImportTestFixtures.OnnxDim.Fixed(1),
                            ModelImportTestFixtures.OnnxDim.Fixed(3),
                        ),
                    ),
                ),
            ),
        )
        val dummyShapes = mutableListOf<LongArray>()
        val validator = ModelContractAndSmokeValidator(
            runtimeVerifier = object : ModelRuntimeVerifier {
                override suspend fun verifyOnnx(
                    modelFile: File,
                    timeoutMs: Long,
                    planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
                    validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
                ) {
                    val feed = planInputs(
                        listOf(ModelRuntimeVerifier.ProbedTensor("input_1", TensorDataType.FLOAT32, longArrayOf(1L, 448L, 448L, 3L))),
                        listOf(ModelRuntimeVerifier.ProbedTensor("predictions_sigmoid", TensorDataType.FLOAT32, longArrayOf(1L, 3L))),
                    )
                    val spec = feed.getValue("input_1") as ModelRuntimeVerifier.DummyInputSpec.Float4d
                    dummyShapes.add(spec.shape)
                    validateOutputs(
                        listOf(
                            ModelRuntimeVerifier.ProbedOutput(
                                name = "predictions_sigmoid",
                                dataType = TensorDataType.FLOAT32,
                                shape = longArrayOf(1L, 3L),
                                floatValues = floatArrayOf(0.8f, 0.5f, 0.1f),
                            ),
                        ),
                    )
                }

                override suspend fun verifyTflite(
                    modelFile: File,
                    timeoutMs: Long,
                    planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
                    validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
                ) = error("Unused")
            },
        )
        validator.validateAndSmokeTest(contentDir, parsed)
        assertEquals(listOf(1L, 448L, 448L, 3L), dummyShapes.single().toList())
    }

    private inline fun assertThrowsModelImportException(block: () -> Unit) {
        try {
            block()
            fail("Expected ModelImportException")
        } catch (_: ModelImportException) {
            // expected
        }
    }
}
