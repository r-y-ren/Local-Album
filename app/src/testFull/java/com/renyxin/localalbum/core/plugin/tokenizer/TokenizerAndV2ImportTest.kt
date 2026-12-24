package com.renyxin.localalbum.core.plugin.tokenizer

import android.content.ComponentCallbacks2
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelManifest
import com.renyxin.localalbum.core.plugin.modelimport.ImportedSlotContract
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class TokenizerAndV2ImportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `wordPieceTokenizer handles CJK punctuation and subwords from vocabTxt and tokenizerJson`() {
        val vocabFile = tempFolder.newFile("vocab.txt").apply {
            writeText(
                listOf(
                    "[PAD]", // 0
                    "[UNK]", // 1
                    "[CLS]", // 2
                    "[SEP]", // 3
                    ",",     // 4
                    "!",     // 5
                    "play",  // 6
                    "##ing", // 7
                    "海",    // 8
                    "边",    // 9
                    "abc",   // 10
                ).joinToString("\n"),
                StandardCharsets.UTF_8,
            )
        }
        val tkFromTxt = WordPieceTokenizer.fromVocabTxt(vocabFile, lowercase = true, nfkcNormalize = true)
        val encoded = tkFromTxt.encode("海边, PLAYing ＡＢＣ! xyz", maxSeqLen = 12)

        assertEquals(12, encoded.inputIds.size)
        // [CLS]=2, 海=8, 边=9, ,=4, play=6, ##ing=7, abc=10, !=5, xyz->[UNK]=1, [SEP]=3, [PAD]=0, 0
        assertEquals(
            listOf(2L, 8L, 9L, 4L, 6L, 7L, 10L, 5L, 1L, 3L, 0L, 0L),
            encoded.inputIds.toList(),
        )
        assertEquals(
            listOf(1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, 0L, 0L),
            encoded.attentionMask.toList(),
        )
        assertTrue(encoded.tokenTypeIds.all { it == 0L })

        val tokenizerJsonFile = tempFolder.newFile("wp_tokenizer.json").apply {
            writeText(
                JSONObject().apply {
                    put(
                        "model",
                        JSONObject().apply {
                            put("type", "WordPiece")
                            put(
                                "vocab",
                                JSONObject().apply {
                                    put("[PAD]", 0)
                                    put("[UNK]", 100)
                                    put("[CLS]", 101)
                                    put("[SEP]", 102)
                                    put("play", 200)
                                    put("##ing", 201)
                                    put("海", 202)
                                },
                            )
                        },
                    )
                }.toString(),
                StandardCharsets.UTF_8,
            )
        }
        val tkFromJson = WordPieceTokenizer.fromTokenizerJson(tokenizerJsonFile)
        val encodedJson = tkFromJson.encode("海 playing", maxSeqLen = 6)
        assertEquals(listOf(101L, 202L, 200L, 201L, 102L, 0L), encodedJson.inputIds.toList())
        assertEquals(listOf(1L, 1L, 1L, 1L, 1L, 0L), encodedJson.attentionMask.toList())
    }

    @Test
    fun `sentencePieceTokenizer normalizes NFKC and scores Unigram pieces with Viterbi DP`() {
        // 1) Binary Protobuf .model: "\u2581hello" (-0.5) should beat "\u2581" (-1.0) + "he" (-1.0) + "llo" (-1.0) = -3.0
        val spModelFile = tempFolder.newFile("spiece.model").apply {
            writeBytes(
                ModelImportTestFixtures.buildMinimalSentencePieceProtoBytes(
                    pieces = listOf(
                        "<unk>" to 0.0f,       // 0
                        "<s>" to 0.0f,         // 1
                        "</s>" to 0.0f,        // 2
                        "\u2581" to -1.0f,     // 3
                        "he" to -1.0f,         // 4
                        "llo" to -1.0f,        // 5
                        "\u2581hello" to -0.5f,// 6
                        "\u2581abc" to -0.4f,  // 7
                    ),
                    unkId = 0,
                    bosId = 1,
                    eosId = 2,
                    padId = -1,
                ),
            )
        }
        val tkModel = SentencePieceTokenizer.fromModelProto(spModelFile, lowercase = true, nfkcNormalize = true)
        val encodedModel = tkModel.encode("hello ＡＢＣ", maxSeqLen = 8)
        // Expected: [<s>=1, \u2581hello=6, \u2581abc=7, </s>=2, pad=0, 0, 0, 0]
        assertEquals(listOf(1L, 6L, 7L, 2L, 0L, 0L, 0L, 0L), encodedModel.inputIds.toList())
        assertEquals(listOf(1L, 1L, 1L, 1L, 0L, 0L, 0L, 0L), encodedModel.attentionMask.toList())

        // 2) HuggingFace tokenizer.json Unigram with <pad>=0, </s>=1, byte fallback
        val tjFile = tempFolder.newFile("sp_tokenizer.json").apply {
            writeText(
                JSONObject().apply {
                    put(
                        "model",
                        JSONObject().apply {
                            put("type", "Unigram")
                            put("unk_id", 2)
                            put(
                                "vocab",
                                JSONArray().apply {
                                    put(JSONArray().apply { put("<pad>"); put(0.0) })
                                    put(JSONArray().apply { put("</s>"); put(0.0) })
                                    put(JSONArray().apply { put("<unk>"); put(0.0) })
                                    put(JSONArray().apply { put("\u2581日落"); put(-0.3) })
                                    put(JSONArray().apply { put("日"); put(-2.0) })
                                    put(JSONArray().apply { put("落"); put(-2.0) })
                                },
                            )
                        },
                    )
                }.toString(),
                StandardCharsets.UTF_8,
            )
        }
        val tkJson = SentencePieceTokenizer.fromTokenizerJson(tjFile, lowercase = true, nfkcNormalize = true)
        val encodedJson = tkJson.encode("日落", maxSeqLen = 5)
        // [▁日落=3, </s>=1, <pad>=0, 0, 0]
        assertEquals(listOf(3L, 1L, 0L, 0L, 0L), encodedJson.inputIds.toList())
        assertEquals(listOf(1L, 1L, 0L, 0L, 0L), encodedJson.attentionMask.toList())
    }

    @Test
    fun `textCompanionRegistry caches max three spaces and leaves builtin eva02 slot untouched`() = runBlocking {
        val modelsRoot = tempFolder.newFolder("models")
        // Builtin models/eva02_clip directory without manifest.json must be ignored
        File(modelsRoot, "eva02_clip").mkdirs()
        File(modelsRoot, "eva02_clip/eva02_text_int8.onnx").writeBytes(byteArrayOf(1, 2, 3))

        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val seenFeeds = LinkedHashMap<String, Set<String>>()

        val fakeSessionFactory = object : TextCompanionRegistry.CompanionSessionFactory {
            override fun openSession(
                spaceId: String,
                textModelFile: File,
            ): TextCompanionRegistry.CompanionSessionHandle {
                opened.add(spaceId)
                return object : TextCompanionRegistry.CompanionSessionHandle {
                    override val inputNames: Set<String> = setOf("input_ids", "attention_mask")
                    override fun inputDataType(inputName: String): TensorDataType = TensorDataType.INT64
                    override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>): Any {
                        seenFeeds[spaceId] = inputs.keys
                        // Return rank-3 [1, 3, 4] so pooling + L2 norm runs
                        return arrayOf(
                            arrayOf(
                                floatArrayOf(3f, 4f, 0f, 0f),
                                floatArrayOf(0f, 3f, 4f, 0f),
                                floatArrayOf(0f, 0f, 3f, 4f),
                            ),
                        )
                    }

                    override fun close() {
                        closed.add(spaceId)
                    }
                }
            }
        }

        val staticVerifier = object : ModelRuntimeVerifier {
            override suspend fun verifyOnnx(
                modelFile: File,
                timeoutMs: Long,
                planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
                validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
            ) {
                val inspected = OnnxGraphInspector.inspect(modelFile)
                val inputs = inspected.inputs.map {
                    ModelRuntimeVerifier.ProbedTensor(
                        it.name,
                        it.elemType.manifestType ?: TensorDataType.INT64,
                        it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                    )
                }
                val outputs = inspected.outputs.map {
                    ModelRuntimeVerifier.ProbedTensor(
                        it.name,
                        it.elemType.manifestType ?: TensorDataType.FLOAT32,
                        it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                    )
                }
                planInputs(inputs, outputs)
                validateOutputs(
                    listOf(
                        ModelRuntimeVerifier.ProbedOutput(
                            name = outputs.first().name,
                            dataType = TensorDataType.FLOAT32,
                            shape = longArrayOf(1L, 16L, 4L),
                            floatValues = FloatArray(64) { 0.1f },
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
        }

        val registry = TextCompanionRegistry(
            modelsRootDir = modelsRoot,
            sessionFactory = fakeSessionFactory,
            zipValidator = ZipModelSecurityValidator(),
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = staticVerifier),
            tempStagingRootDir = tempFolder.newFolder("staging"),
        )

        val spaces = (1..4).map { idx ->
            val zip = ModelImportTestFixtures.createValidV2CompanionZip(
                targetFile = tempFolder.newFile("companion_$idx.zip"),
                providerId = "imported:semantic:companion_$idx",
                modelId = "companion-model-$idx",
                displayName = "Companion $idx",
                tokenizerType = if (idx % 2 == 0) "wordpiece" else "sentencepiece",
                embeddingDim = 4,
                maxSeqLen = 16,
                pooling = if (idx % 2 == 0) "cls" else "eos",
                includeTokenTypeIds = false,
                outputRank = 3,
            )
            val res = registry.registerFromZip(zip)
            assertTrue("Companion $idx import failed: ${res.exceptionOrNull()}", res.isSuccess)
            res.getOrThrow()
        }

        // Lazy: registering 4 companions must open 0 ORT sessions
        assertEquals(0, opened.size)
        assertEquals(4, registry.activeCompanionSpaces().size)

        // Builtin CapabilityRegistryV2 semantic slot remains untouched
        val capabilityRegistry = CapabilityRegistryV2().apply {
            registerSlot(CapabilitySlot("semantic", "语义", "", SemanticEmbedProvider::class, "builtin:eva02_clip", "🔍", false))
            registerProvider(
                slotId = "semantic",
                providerId = "builtin:eva02_clip",
                provider = object : SemanticEmbedProvider {
                    override val providerId = "builtin:eva02_clip"
                    override val displayName = "EVA02"
                    override val embeddingDim = 768
                    override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = FloatArray(768)
                    override suspend fun embedText(query: String) = FloatArray(768)
                    override suspend fun release() {}
                },
                isDefault = true,
            )
        }
        assertEquals("builtin:eva02_clip", capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")?.providerId)

        // Query all 4 spaces -> LruCache(3) evicts and closes space[0]
        val vec1 = registry.embedQuery(spaces[0].spaceId, "hello")
        assertNotNull(vec1)
        val norm1 = sqrt(vec1!!.sumOf { (it * it).toDouble() }).toFloat()
        assertEquals(1.0f, norm1, 1e-4f)

        assertNotNull(registry.embedQuery(spaces[1].spaceId, "hello"))
        assertNotNull(registry.embedQuery(spaces[2].spaceId, "hello"))
        assertEquals(3, opened.size)
        assertEquals(0, closed.size)

        // Loading space 4 evicts space 1
        assertNotNull(registry.embedQuery(spaces[3].spaceId, "hello"))
        assertEquals(4, opened.size)
        assertEquals(listOf(spaces[0].spaceId), closed)
        assertEquals(
            setOf(spaces[1].spaceId, spaces[2].spaceId, spaces[3].spaceId),
            registry.cachedSpaceKeys(),
        )
        assertEquals(setOf("input_ids", "attention_mask"), seenFeeds[spaces[0].spaceId])

        // trimMemory(TRIM_MEMORY_RUNNING_MODERATE) evicts and closes all remaining 3 sessions
        registry.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        assertTrue(registry.cachedSpaceKeys().isEmpty())
        assertEquals(4, closed.size)
        assertEquals("builtin:eva02_clip", capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")?.providerId)
    }

    @Test
    fun `textCompanionRegistry defers session close until in-flight embedQuery completes under trimMemory and LRU eviction`() = runBlocking {
        val modelsRoot = tempFolder.newFolder("models_concurrent")
        val closedFlagBySpace = ConcurrentHashMap<String, AtomicBoolean>()
        val closedOrder = Collections.synchronizedList(mutableListOf<String>())
        val useAfterCloseDetected = AtomicBoolean(false)

        var targetSpaceId: String? = null
        var enteredRunLatch = CountDownLatch(1)
        var releaseRunLatch = CountDownLatch(1)
        val blockNextRun = AtomicBoolean(false)

        val blockingSessionFactory = object : TextCompanionRegistry.CompanionSessionFactory {
            override fun openSession(
                spaceId: String,
                textModelFile: File,
            ): TextCompanionRegistry.CompanionSessionHandle {
                val closedFlag = AtomicBoolean(false)
                closedFlagBySpace[spaceId] = closedFlag
                return object : TextCompanionRegistry.CompanionSessionHandle {
                    override val inputNames: Set<String> = setOf("input_ids", "attention_mask")
                    override fun inputDataType(inputName: String): TensorDataType = TensorDataType.INT64
                    override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>): Any {
                        if (spaceId == targetSpaceId && blockNextRun.compareAndSet(true, false)) {
                            enteredRunLatch.countDown()
                            assertTrue(
                                "Timed out waiting for concurrent eviction trigger",
                                releaseRunLatch.await(5, TimeUnit.SECONDS),
                            )
                        }
                        if (closedFlag.get()) {
                            useAfterCloseDetected.set(true)
                            throw IllegalStateException("Session already closed during run for $spaceId")
                        }
                        return arrayOf(
                            arrayOf(
                                floatArrayOf(3f, 4f, 0f, 0f),
                                floatArrayOf(0f, 3f, 4f, 0f),
                            ),
                        )
                    }

                    override fun close() {
                        closedFlag.set(true)
                        closedOrder.add(spaceId)
                    }
                }
            }
        }

        val staticVerifier = object : ModelRuntimeVerifier {
            override suspend fun verifyOnnx(
                modelFile: File,
                timeoutMs: Long,
                planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
                validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
            ) {
                val inspected = OnnxGraphInspector.inspect(modelFile)
                val inputs = inspected.inputs.map {
                    ModelRuntimeVerifier.ProbedTensor(
                        it.name,
                        it.elemType.manifestType ?: TensorDataType.INT64,
                        it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                    )
                }
                val outputs = inspected.outputs.map {
                    ModelRuntimeVerifier.ProbedTensor(
                        it.name,
                        it.elemType.manifestType ?: TensorDataType.FLOAT32,
                        it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                    )
                }
                planInputs(inputs, outputs)
                validateOutputs(
                    listOf(
                        ModelRuntimeVerifier.ProbedOutput(
                            name = outputs.first().name,
                            dataType = TensorDataType.FLOAT32,
                            shape = longArrayOf(1L, 16L, 4L),
                            floatValues = FloatArray(64) { 0.1f },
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
        }

        val registry = TextCompanionRegistry(
            modelsRootDir = modelsRoot,
            sessionFactory = blockingSessionFactory,
            zipValidator = ZipModelSecurityValidator(),
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = staticVerifier),
            tempStagingRootDir = tempFolder.newFolder("staging_concurrent"),
        )

        val spaces = (1..4).map { idx ->
            val zip = ModelImportTestFixtures.createValidV2CompanionZip(
                targetFile = tempFolder.newFile("conc_companion_$idx.zip"),
                providerId = "imported:semantic:conc_$idx",
                modelId = "conc-model-$idx",
                displayName = "Conc $idx",
                tokenizerType = "wordpiece",
                embeddingDim = 4,
                maxSeqLen = 16,
                pooling = "cls",
                includeTokenTypeIds = false,
                outputRank = 3,
            )
            registry.registerFromZip(zip).getOrThrow()
        }

        // Case A: Concurrent trimMemory(TRIM_MEMORY_RUNNING_MODERATE) during in-flight session.run()
        targetSpaceId = spaces[0].spaceId
        enteredRunLatch = CountDownLatch(1)
        releaseRunLatch = CountDownLatch(1)
        blockNextRun.set(true)

        val trimJob = async(Dispatchers.Default) {
            registry.embedQuery(spaces[0].spaceId, "hello")
        }
        assertTrue(enteredRunLatch.await(5, TimeUnit.SECONDS))

        registry.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        assertTrue(registry.cachedSpaceKeys().isEmpty())
        assertFalse(
            "Session must NOT be closed while embedQuery is mid-run()",
            closedFlagBySpace.getValue(spaces[0].spaceId).get(),
        )

        releaseRunLatch.countDown()
        val trimVec = trimJob.await()
        assertNotNull(trimVec)
        assertFalse(useAfterCloseDetected.get())
        assertTrue(
            "Retired session must close once in-flight embedQuery releases lease",
            closedFlagBySpace.getValue(spaces[0].spaceId).get(),
        )

        // Case B: Concurrent 4th-space LRU eviction during in-flight session.run() on spaces[0]
        closedOrder.clear()
        enteredRunLatch = CountDownLatch(1)
        releaseRunLatch = CountDownLatch(1)
        blockNextRun.set(true)

        val lruJob = async(Dispatchers.Default) {
            registry.embedQuery(spaces[0].spaceId, "hello")
        }
        assertTrue(enteredRunLatch.await(5, TimeUnit.SECONDS))

        assertNotNull(registry.embedQuery(spaces[1].spaceId, "hello"))
        assertNotNull(registry.embedQuery(spaces[2].spaceId, "hello"))
        assertNotNull(registry.embedQuery(spaces[3].spaceId, "hello"))
        assertFalse(
            "LRU-evicted session must NOT close while embedQuery is still inside run()",
            closedFlagBySpace.getValue(spaces[0].spaceId).get(),
        )

        releaseRunLatch.countDown()
        val lruVec = lruJob.await()
        assertNotNull(lruVec)
        assertFalse(useAfterCloseDetected.get())
        assertTrue(
            "LRU-evicted session must close after in-flight embedQuery completes",
            closedFlagBySpace.getValue(spaces[0].spaceId).get(),
        )
    }

    @Test
    fun `sentencePieceTokenizer fromModelProto performs BPE merges when modelType is 2`() {
        val bpeModelFile = tempFolder.newFile("sp_bpe.model").apply {
            writeBytes(
                ModelImportTestFixtures.buildMinimalSentencePieceProtoBytes(
                    pieces = listOf(
                        "<unk>" to 0.0f,     // 0
                        "<s>" to 0.0f,       // 1
                        "</s>" to 0.0f,      // 2
                        "\u2581" to -0.1f,   // 3
                        "a" to -0.2f,        // 4
                        "b" to -0.3f,        // 5
                        "\u2581a" to -1.0f,  // 6
                        "\u2581ab" to -2.0f, // 7
                    ),
                    unkId = 0,
                    bosId = 1,
                    eosId = 2,
                    padId = -1,
                    modelType = 2, // BPE
                ),
            )
        }
        val tk = SentencePieceTokenizer.fromModelProto(bpeModelFile, lowercase = true, nfkcNormalize = true)
        val encoded = tk.encode("ab", maxSeqLen = 6)
        assertEquals(listOf(1L, 7L, 2L, 0L, 0L, 0L), encoded.inputIds.toList())
        assertEquals(listOf(1L, 1L, 1L, 0L, 0L, 0L), encoded.attentionMask.toList())
    }

    @Test
    fun `sentencePieceTokenizer excludes BYTE type 6 pieces from surface matching while preserving byte fallback`() {
        val spPieces = listOf(
            Triple("<unk>", 0.0f, 2),      // 0 UNKNOWN
            Triple("<s>", 0.0f, 3),        // 1 CONTROL
            Triple("</s>", 0.0f, 3),       // 2 CONTROL
            Triple("\u2581", -0.1f, 1),    // 3 NORMAL
            Triple("<", -1.0f, 1),         // 4 NORMAL
            Triple("0", -1.0f, 1),         // 5 NORMAL
            Triple("x", -1.0f, 1),         // 6 NORMAL
            Triple("4", -1.0f, 1),         // 7 NORMAL
            Triple("1", -1.0f, 1),         // 8 NORMAL
            Triple(">", -1.0f, 1),         // 9 NORMAL
            Triple("<0x41>", 0.0f, 6),     // 10 BYTE
            Triple("<0xF0>", 0.0f, 6),     // 11 BYTE
            Triple("<0x9F>", 0.0f, 6),     // 12 BYTE
            Triple("<0x98>", 0.0f, 6),     // 13 BYTE
            Triple("<0x80>", 0.0f, 6),     // 14 BYTE
        )

        for (modelType in listOf(1, 2)) {
            val spFile = tempFolder.newFile("sp_byte_type_$modelType.model").apply {
                writeBytes(buildSentencePieceProtoWithTypes(spPieces, modelType = modelType))
            }
            val tk = SentencePieceTokenizer.fromModelProto(spFile, lowercase = false, nfkcNormalize = true)

            // Literal "<0x41>" must tokenize as literal characters '<','0','x','4','1','>', NOT BYTE piece 10
            val literalEncoded = tk.encode("<0x41>", maxSeqLen = 10)
            assertEquals(
                "Literal <0x41> matched BYTE token in modelType=$modelType",
                listOf(1L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 2L, 0L),
                literalEncoded.inputIds.toList(),
            )

            // Unknown UTF-8 emoji "😀" (F0 9F 98 80) must still use BYTE fallback tokens 11..14
            val emojiEncoded = tk.encode("😀", maxSeqLen = 8)
            assertEquals(
                "Emoji UTF-8 byte fallback failed in modelType=$modelType",
                listOf(1L, 3L, 11L, 12L, 13L, 14L, 2L, 0L),
                emojiEncoded.inputIds.toList(),
            )
        }
    }

    @Test
    fun `sentencePieceTokenizer fromModelProto rejects malformed protobuf payloads safely`() {
        val baseSp = ModelImportTestFixtures.buildMinimalSentencePieceProtoBytes()
        val malformedPayloads = listOf(
            "empty" to ByteArray(0),
            "field1_varint" to (baseSp + byteArrayOf(0x08, 0x01)),
            "corrupt_trainerspec" to (baseSp + byteArrayOf(0x12, 0x01, 0x0E)),
            "truncated_fixed32" to (baseSp + byteArrayOf(0x1D, 0x01, 0x02)),
            "length_overrun" to (baseSp + byteArrayOf(0x0A, 0x7F, 0x0A, 0x01, 'a'.code.toByte())),
        )
        for ((label, payload) in malformedPayloads) {
            val file = tempFolder.newFile("malformed_$label.model").apply { writeBytes(payload) }
            var failedWithIae = false
            try {
                SentencePieceTokenizer.fromModelProto(file)
            } catch (_: IllegalArgumentException) {
                failedWithIae = true
            }
            assertTrue("Expected IllegalArgumentException for $label", failedWithIae)
        }
    }

    @Test
    fun `sentencePieceTokenizer fromTokenizerJson auto-enables NFKC when Precompiled normalizer is declared`() {
        val tokFile = tempFolder.newFile("xlmr_normalizer.json").apply {
            writeText(
                """
                {
                  "normalizer": { "type": "Precompiled", "precompiled_charsmap": "" },
                  "added_tokens": [
                    {"id": 0, "content": "<s>", "special": true},
                    {"id": 1, "content": "<pad>", "special": true},
                    {"id": 2, "content": "</s>", "special": true},
                    {"id": 3, "content": "<unk>", "special": true}
                  ],
                  "model": {
                    "type": "Unigram",
                    "unk_id": 3,
                    "vocab": [
                      ["<s>", 0.0],
                      ["<pad>", 0.0],
                      ["</s>", 0.0],
                      ["<unk>", 0.0],
                      ["▁", -1.0],
                      ["海", -2.0],
                      ["!", -2.0]
                    ]
                  }
                }
                """.trimIndent(),
                StandardCharsets.UTF_8,
            )
        }
        // Even with nfkcNormalize = false in manifest, Precompiled/NFKC normalizer in tokenizer.json
        // converts full-width '！' -> '!' instead of <unk> (3).
        val tk = SentencePieceTokenizer.fromTokenizerJson(tokFile, lowercase = false, nfkcNormalize = false)
        val encoded = tk.encode("海！", maxSeqLen = 8)
        assertEquals(
            listOf(0L, 4L, 5L, 6L, 2L, 1L, 1L, 1L),
            encoded.inputIds.toList(),
        )
    }

    @Test
    fun `sentencePieceTokenizer honors addBosOverride false and padIdOverride for SigLIP2 Gemma`() {
        val tokFile = tempFolder.newFile("gemma_siglip2.json").apply {
            writeText(
                """
                {
                  "added_tokens": [
                    {"id": 0, "content": "<pad>", "special": true},
                    {"id": 1, "content": "<eos>", "special": true},
                    {"id": 2, "content": "<bos>", "special": true},
                    {"id": 3, "content": "<unk>", "special": true}
                  ],
                  "model": {
                    "type": "Unigram",
                    "unk_id": 3,
                    "vocab": [
                      ["<pad>", 0.0],
                      ["<eos>", 0.0],
                      ["<bos>", 0.0],
                      ["<unk>", 0.0],
                      ["▁cat", -1.0]
                    ]
                  }
                }
                """.trimIndent(),
                StandardCharsets.UTF_8,
            )
        }
        val tk = SentencePieceTokenizer.fromTokenizerJson(
            tokenizerJsonFile = tokFile,
            lowercase = true,
            nfkcNormalize = true,
            addBosOverride = false,
            padIdOverride = 1,
        )
        val encoded = tk.encode("Cat", maxSeqLen = 5)
        // Expected: [▁cat(4), <eos>(1), pad(1), pad(1), pad(1)] — NO <bos>(2)!
        assertEquals(listOf(4L, 1L, 1L, 1L, 1L), encoded.inputIds.toList())
        assertEquals(listOf(1L, 1L, 0L, 0L, 0L), encoded.attentionMask.toList())
    }

    @Test
    fun `fullSemanticTextTokenizerLoader loads sentencepiece with addBos false`() {
        val dir = tempFolder.newFolder("full_loader_sp")
        File(dir, "tokenizer.json").writeText(
            """
            {
              "added_tokens": [
                {"id": 0, "content": "<pad>", "special": true},
                {"id": 1, "content": "<eos>", "special": true},
                {"id": 2, "content": "<bos>", "special": true},
                {"id": 3, "content": "<unk>", "special": true}
              ],
              "model": {
                "type": "Unigram",
                "unk_id": 3,
                "vocab": [
                  ["<pad>", 0.0],
                  ["<eos>", 0.0],
                  ["<bos>", 0.0],
                  ["<unk>", 0.0],
                  ["▁dog", -1.0]
                ]
              }
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val record = com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord(
            providerId = "imported:semantic:siglip2_full",
            slotId = "semantic",
            modelId = "siglip2-full",
            displayName = "SigLIP 2 Full",
            modelVersion = 1,
            architectureFamily = "clip_dual_encoder_onnx",
            runtime = "onnx",
            storageDirPath = dir.absolutePath,
            importedAtMs = 1L,
            totalBytes = 10L,
            manifest = ImportedModelManifest(
                schemaVersion = 2,
                slotId = "semantic",
                mode = "full_dual_encoder",
                architectureFamily = "clip_dual_encoder_onnx",
                providerId = "imported:semantic:siglip2_full",
                modelId = "siglip2-full",
                displayName = "SigLIP 2 Full",
                modelVersion = 1,
                runtime = "onnx",
                description = null,
                files = mapOf(
                    "visualModel" to "visual.onnx",
                    "textModel" to "text.onnx",
                    "tokenizerJson" to "tokenizer.json",
                ),
                contract = ImportedSlotContract.SemanticClipContract(
                    imageSize = 224,
                    contextLength = 5,
                    maxSeqLen = 5,
                    embeddingDim = 4,
                    tokenizerType = "sentencepiece",
                    lowercase = true,
                    nfkcNormalize = true,
                    addBos = false,
                    padTokenId = 0,
                ),
            ),
        )
        val tk = com.renyxin.localalbum.core.plugin.modelimport.FullSemanticTextTokenizerLoader.load(record)
        val encoded = tk.encode("DOG", maxSeqLen = 5)
        assertEquals(listOf(4L, 1L, 0L, 0L, 0L), encoded.inputIds.toList())
        assertEquals(listOf(1L, 1L, 0L, 0L, 0L), encoded.attentionMask.toList())
    }

    private fun buildSentencePieceProtoWithTypes(
        pieces: List<Triple<String, Float, Int>>,
        modelType: Int = 1,
        unkId: Int = 0,
        bosId: Int = 1,
        eosId: Int = 2,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        for ((piece, score, type) in pieces) {
            val spEntry = ByteArrayOutputStream().apply {
                val pieceBytes = piece.toByteArray(StandardCharsets.UTF_8)
                writeProtoVarint(this, (1L shl 3) or 2L)
                writeProtoVarint(this, pieceBytes.size.toLong())
                write(pieceBytes)
                writeProtoVarint(this, (2L shl 3) or 5L)
                val bits = java.lang.Float.floatToIntBits(score)
                write(bits and 0xFF)
                write((bits ushr 8) and 0xFF)
                write((bits ushr 16) and 0xFF)
                write((bits ushr 24) and 0xFF)
                writeProtoVarint(this, (3L shl 3) or 0L)
                writeProtoVarint(this, type.toLong())
            }.toByteArray()
            writeProtoVarint(out, (1L shl 3) or 2L)
            writeProtoVarint(out, spEntry.size.toLong())
            out.write(spEntry)
        }
        val trainerSpec = ByteArrayOutputStream().apply {
            writeProtoVarint(this, (3L shl 3) or 0L)
            writeProtoVarint(this, modelType.toLong())
            writeProtoVarint(this, (40L shl 3) or 0L)
            writeProtoVarint(this, unkId.toLong())
            writeProtoVarint(this, (41L shl 3) or 0L)
            writeProtoVarint(this, bosId.toLong())
            writeProtoVarint(this, (42L shl 3) or 0L)
            writeProtoVarint(this, eosId.toLong())
        }.toByteArray()
        writeProtoVarint(out, (2L shl 3) or 2L)
        writeProtoVarint(out, trainerSpec.size.toLong())
        out.write(trainerSpec)
        return out.toByteArray()
    }

    private fun writeProtoVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }
}
