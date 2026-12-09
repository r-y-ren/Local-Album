package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.PagingData
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.lan.LanMediaUpgradeClient
import com.renyxin.localalbum.core.media.VideoTimelineMarker
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionLookup
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionSpaceInfo
import com.renyxin.localalbum.core.plugin.tokenizer.SentencePieceTokenizer
import com.renyxin.localalbum.core.plugin.tokenizer.WordPieceTokenizer
import com.renyxin.localalbum.core.portable.ExternalMobileFallbackScanner
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.PortableSnapshotSyncEngine
import com.renyxin.localalbum.core.search.BilingualQueryBridge
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.ExactPagedVectorIndex
import com.renyxin.localalbum.core.search.FtsQueryBuilder
import com.renyxin.localalbum.core.search.HybridSearchRanker
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.core.search.SemanticSearcher
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import com.renyxin.localalbum.data.worker.LanUpgradeWorker
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeLanUpgradeServer
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.RoomLibrarySeeder
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.Screen
import com.renyxin.localalbum.ui.decodeScreen
import com.renyxin.localalbum.ui.encodeScreen
import com.renyxin.localalbum.ui.screens.MediaViewerScreen
import com.renyxin.localalbum.ui.screens.VideoContent
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.ThemeMode
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.zip.ZipFile
import kotlin.math.abs

/**
 * Tier 1 (Happy-Path Category-Partition) Full-Only E2E Requirement Tests.
 * Covers F7 (5), F8 (5), F17-fallback (2), F20 (5), F21 (5), F22 (5), F23-full (2) = 29 tests.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier1FullAiAndUiRequirementsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private val harnesses = mutableListOf<FullSimulatedUserAppHarness>()
    private val servers = mutableListOf<FakeLanUpgradeServer>()

    private fun createHarness(
        config: SimulatedUserAppHarness.HarnessConfig = SimulatedUserAppHarness.HarnessConfig(),
    ): FullSimulatedUserAppHarness = FullSimulatedUserAppHarness(config).also { harnesses += it }

    private fun createServer(): FakeLanUpgradeServer = FakeLanUpgradeServer().also { servers += it }

    @After
    fun tearDown() {
        LanUpgradeWorker.testClientProvider = null
        servers.asReversed().forEach { runCatching { it.close() } }
        servers.clear()
        harnesses.asReversed().forEach { runCatching { it.close() } }
        harnesses.clear()
        CompactQuantizedVectorIndex.invalidate()
        AnalysisBitmapResolver.resetForTest()
    }

    // =========================================================================
    // F7: Pure-Kotlin Tokenizers & TextCompanionRegistry (5 tests)
    // =========================================================================

    @Test
    fun f7_tier1_01_wordPieceTokenizer_encodesCjkPunctuationAndSubwordsFromVocabTxtAndTokenizerJson() {
        val vocabFile = tempFolder.newFile("wp_vocab.txt").apply {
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
        val encoded = tkFromTxt.encode("海边, PLAYing ＡＢＣ! unkword", maxSeqLen = 12)

        assertEquals(12, encoded.inputIds.size)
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
        val jsonEncoded = tkFromJson.encode("海 playing", maxSeqLen = 6)
        assertEquals(listOf(101L, 202L, 200L, 201L, 102L, 0L), jsonEncoded.inputIds.toList())
        assertEquals(listOf(1L, 1L, 1L, 1L, 1L, 0L), jsonEncoded.attentionMask.toList())
    }

    @Test
    fun f7_tier1_02_sentencePieceTokenizer_encodesNfkcAndSpaceMarkerViaModelProtoAndTokenizerJson() {
        val spModelFile = tempFolder.newFile("sp_unigram.model").apply {
            writeBytes(
                ModelImportTestFixtures.buildMinimalSentencePieceProtoBytes(
                    pieces = listOf(
                        "<unk>" to 0.0f,        // 0
                        "<s>" to 0.0f,          // 1
                        "</s>" to 0.0f,         // 2
                        "\u2581" to -1.0f,      // 3
                        "he" to -1.0f,          // 4
                        "llo" to -1.0f,         // 5
                        "\u2581hello" to -0.4f, // 6
                        "\u2581abc" to -0.3f,   // 7
                    ),
                    unkId = 0,
                    bosId = 1,
                    eosId = 2,
                    padId = -1,
                ),
            )
        }
        val tkProto = SentencePieceTokenizer.fromModelProto(spModelFile, lowercase = true, nfkcNormalize = true)
        val encodedProto = tkProto.encode("hello ＡＢＣ", maxSeqLen = 8)
        assertEquals(listOf(1L, 6L, 7L, 2L, 0L, 0L, 0L, 0L), encodedProto.inputIds.toList())
        assertEquals(listOf(1L, 1L, 1L, 1L, 0L, 0L, 0L, 0L), encodedProto.attentionMask.toList())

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
                                    put(JSONArray().apply { put("\u2581日落"); put(-0.2) })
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
        assertEquals(listOf(3L, 1L, 0L, 0L, 0L), encodedJson.inputIds.toList())
        assertEquals(listOf(1L, 1L, 0L, 0L, 0L), encodedJson.attentionMask.toList())
    }

    @Test
    fun f7_tier1_03_textCompanionRegistry_registersV2ZipAndIgnoresBuiltinEva02Directory() = runBlocking {
        val (modelsRoot, registry) = RequirementsFullFixtures.createTestCompanionRegistry(
            tempFolder = tempFolder,
            embeddingDim = 4,
            queryVectorProvider = { _, _ -> floatArrayOf(0f, 3f, 4f, 0f) },
        )
        // Builtin eva02_clip directory without manifest.json must be skipped cleanly
        val builtinDir = File(modelsRoot, "eva02_clip").apply { mkdirs() }
        File(builtinDir, "eva02_text_int8.onnx").writeBytes(byteArrayOf(1, 2, 3, 4))

        val spZip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("sp_companion.zip"),
            providerId = "imported:semantic:sp_v2",
            modelId = "siglip2-sp",
            displayName = "SigLIP2 SP",
            tokenizerType = "sentencepiece",
            embeddingDim = 4,
            maxSeqLen = 16,
            pooling = "eos",
            skipEnglishTranslation = true,
            outputRank = 3,
            useSpModelFile = true,
        )
        val res = registry.registerFromZip(spZip)
        assertTrue("Expected v2 registration success: ${res.exceptionOrNull()}", res.isSuccess)
        val info = res.getOrThrow()
        assertEquals("sentencepiece", info.tokenizerType)
        assertTrue(info.skipEnglishTranslation)
        assertEquals(listOf(info.spaceId), registry.activeCompanionSpaces().map { it.spaceId })
        assertTrue(File(modelsRoot, "${info.spaceId}/manifest.json").isFile)

        val vec = registry.embedQuery(info.spaceId, "hello")
        assertNotNull(vec)
        assertEquals(1.0f, RequirementsFullFixtures.l2Norm(vec!!), 1e-4f)
    }

    @Test
    fun f7_tier1_04_textCompanionRegistry_appliesAllFourPoolingModesAndL2Normalization() = runBlocking {
        val modelsRoot = tempFolder.newFolder("pooling_models")
        val stagingRoot = tempFolder.newFolder("pooling_staging")
        val tokenMatrix = arrayOf(
            arrayOf(
                floatArrayOf(1f, 0f, 0f, 0f), // index 0: CLS / first_output
                floatArrayOf(0f, 3f, 4f, 0f), // index 1: active token
                floatArrayOf(0f, 0f, 0f, 5f), // index 2: EOS (for attentionMask = [1,1,1,0,...])
                floatArrayOf(9f, 9f, 9f, 9f), // index 3: masked PAD (must be ignored by eos & mean)
            ),
        )
        val factory = object : TextCompanionRegistry.CompanionSessionFactory {
            override fun openSession(
                spaceId: String,
                textModelFile: File,
            ): TextCompanionRegistry.CompanionSessionHandle =
                object : TextCompanionRegistry.CompanionSessionHandle {
                    override val inputNames = setOf("input_ids", "attention_mask")
                    override fun inputDataType(inputName: String) = TensorDataType.INT64
                    override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>): Any =
                        tokenMatrix
                    override fun close() = Unit
                }
        }
        val registry = RequirementsFullFixtures.createCustomCompanionRegistry(modelsRoot, stagingRoot, factory)

        val modes = listOf("cls", "first_output", "eos", "mean")
        val spaceIds = modes.associateWith { mode ->
            val zip = ModelImportTestFixtures.createValidV2CompanionZip(
                targetFile = tempFolder.newFile("pool_$mode.zip"),
                providerId = "imported:semantic:pool_$mode",
                modelId = "pool-$mode",
                displayName = "Pool $mode",
                tokenizerType = "sentencepiece",
                embeddingDim = 4,
                maxSeqLen = 8,
                pooling = mode,
                includeTokenTypeIds = false,
                outputRank = 3,
                useSpModelFile = true,
            )
            registry.registerFromZip(zip).getOrThrow().spaceId
        }

        // "hello" with SentencePiece has [BOS, ▁hello, EOS] -> 3 active tokens (indices 0, 1, 2)
        val clsVec = registry.embedQuery(spaceIds.getValue("cls"), "hello")!!
        val firstVec = registry.embedQuery(spaceIds.getValue("first_output"), "hello")!!
        val eosVec = registry.embedQuery(spaceIds.getValue("eos"), "hello")!!
        val meanVec = registry.embedQuery(spaceIds.getValue("mean"), "hello")!!

        // cls & first_output -> normalized [1, 0, 0, 0]
        assertEquals(1f, clsVec[0], 1e-4f)
        assertEquals(0f, clsVec[3], 1e-4f)
        assertEquals(1f, firstVec[0], 1e-4f)
        assertEquals(1.0f, RequirementsFullFixtures.l2Norm(clsVec), 1e-4f)

        // eos -> index 2 [0, 0, 0, 5] normalized -> [0, 0, 0, 1]
        assertEquals(0f, eosVec[0], 1e-4f)
        assertEquals(1f, eosVec[3], 1e-4f)
        assertEquals(1.0f, RequirementsFullFixtures.l2Norm(eosVec), 1e-4f)

        // mean over indices 0..2: [1/3, 1, 4/3, 5/3] normalized
        val rawMean = floatArrayOf(1f / 3f, 1f, 4f / 3f, 5f / 3f)
        val expectedMean = RequirementsFullFixtures.unitVec(*rawMean)
        for (i in 0 until 4) {
            assertEquals("mean[$i] mismatch", expectedMean[i], meanVec[i], 1e-4f)
        }
        assertEquals(1.0f, RequirementsFullFixtures.l2Norm(meanVec), 1e-4f)
    }

    @Test
    fun f7_tier1_05_editionConfiguration_createTextCompanionLookup_bindsRealRegistryInFull() {
        val h = createHarness()
        assertEquals("full", EditionConfiguration.features.editionId)
        assertTrue(EditionConfiguration.features.enableSemanticSearch)
        assertTrue(EditionConfiguration.features.showPeopleAlbums)
        assertTrue(h.textCompanionLookup is TextCompanionRegistry)
        assertNotNull(h.textCompanionRegistry)

        val directLookup: TextCompanionLookup = EditionConfiguration.createTextCompanionLookup(h.context)
        assertTrue(directLookup is TextCompanionRegistry)
        // Fresh app has zero companion spaces and trimMemory is safe without loading libonnxruntime.so
        assertTrue(directLookup.activeCompanionSpaces().isEmpty())
        directLookup.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
    }

    // =========================================================================
    // F8: Multi-Space RRF & Video Max-Pooling Search (5 tests)
    // =========================================================================

    @Test
    fun f8_tier1_06_compactQuantizedVectorIndex_cachesThreeSpacesWithoutCrossSpaceThrash() = runBlocking {
        val h = createHarness()
        val scanCounts = LinkedHashMap<String, Int>()
        val spyDao = object : EmbeddingDao by h.database.embeddingDao() {
            override suspend fun getPagedAfterInSpace(
                spaceId: String,
                afterPath: String?,
                limit: Int,
            ): List<MediaEmbedding> {
                scanCounts[spaceId] = (scanCounts[spaceId] ?: 0) + 1
                return h.database.embeddingDao().getPagedAfterInSpace(spaceId, afterPath, limit)
            }
        }
        val spaces = listOf("sem:s1", "sem:s2", "sem:s3")
        val rows = spaces.mapIndexed { idx, sp ->
            val path = "/local/img_$idx.jpg"
            MediaEmbedding(
                filePath = path,
                embedding = "",
                spaceId = sp,
                providerId = "p$idx",
                modelId = "m$idx",
                modelVersion = 1,
                dimension = 2,
                embeddingBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f)),
            )
        }
        h.database.embeddingDao().insertEmbeddings(rows)

        val exact = ExactPagedVectorIndex(
            embeddingDao = spyDao,
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = { a, b -> (a[0] * b[0] + a[1] * b[1]) },
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )
        val index = CompactQuantizedVectorIndex(
            embeddingDao = spyDao,
            fallback = exact,
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )

        // Warm 3 spaces (matches DEFAULT_MAX_CACHED_SPACES_PER_DAO = 3)
        spaces.forEach { sp ->
            assertEquals(1, index.search(sp, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.5f).results.size)
        }
        assertEquals(mapOf("sem:s1" to 1, "sem:s2" to 1, "sem:s3" to 1), scanCounts)

        // Repeat alternating queries across all 3 spaces -> zero extra DB scans
        spaces.reversed().forEach { sp ->
            assertEquals(1, index.search(sp, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.5f).results.size)
        }
        assertEquals(mapOf("sem:s1" to 1, "sem:s2" to 1, "sem:s3" to 1), scanCounts)
    }

    @Test
    fun f8_tier1_07_videoSegmentEmbeddingDao_maxPoolingSelectsHighestSegmentAndStartMs() = runBlocking {
        val h = createHarness()
        val video = h.seeder.seedVideo("DCIM/Trips/fireworks.mp4", durationMs = 45_000L)
        val spaceId = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId

        h.database.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(
                    filePath = video.filePath,
                    spaceId = spaceId,
                    segmentIndex = 0,
                    startMs = 0L,
                    endMs = 5_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.10f, 0.995f)),
                    dimension = 2,
                ),
                VideoSegmentEmbeddingEntity(
                    filePath = video.filePath,
                    spaceId = spaceId,
                    segmentIndex = 1,
                    startMs = 18_000L,
                    endMs = 24_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.88f, 0.475f)),
                    dimension = 2,
                ),
                VideoSegmentEmbeddingEntity(
                    filePath = video.filePath,
                    spaceId = spaceId,
                    segmentIndex = 2,
                    startMs = 32_000L,
                    endMs = 38_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.25f, 0.968f)),
                    dimension = 2,
                ),
            ),
        )

        val exact = ExactPagedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = { a, b -> (a[0] * b[0] + a[1] * b[1]) },
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )
        val compact = CompactQuantizedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            fallback = exact,
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )

        val res = compact.search(spaceId, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.2f)
        assertEquals(1, res.results.size)
        assertEquals(video.filePath, res.results[0].filePath)
        assertEquals(18_000L, res.results[0].bestSegmentStartMs)
        assertEquals(0.88f, res.results[0].similarity, 0.02f)
    }

    @Test
    fun f8_tier1_08_semanticSearcher_searchMultiSpace_queriesEva02AndActiveCompanions() = runBlocking {
        val h = createHarness()
        val evaSpace = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId
        val companionSpace = "sem:companion_alpha"
        val evaPhoto = h.seeder.seedPhoto("DCIM/eva.jpg")
        val companionPhoto = h.seeder.seedPhoto("DCIM/comp.jpg")

        val evaVec = FloatArray(64) { if (it == 0) 1f else 0f }
        h.seedDeterministicSemanticCorpus(
            mediaToVector = mapOf(evaPhoto to evaVec),
            queryToVector = mapOf("sunset" to evaVec),
        )
        h.database.embeddingDao().insertEmbedding(
            MediaEmbedding(
                filePath = companionPhoto.filePath,
                embedding = "",
                spaceId = companionSpace,
                providerId = "imported:semantic:comp",
                modelId = "comp",
                modelVersion = 1,
                dimension = 4,
                embeddingBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(0f, 1f, 0f, 0f)),
            ),
        )

        val companionLookup = object : TextCompanionLookup {
            override fun activeCompanionSpaces() = listOf(
                TextCompanionSpaceInfo(
                    spaceId = companionSpace,
                    providerId = "imported:semantic:comp",
                    modelId = "comp",
                    modelVersion = 1,
                    displayName = "Companion",
                    embeddingDim = 4,
                    skipEnglishTranslation = true,
                    tokenizerType = "sentencepiece",
                ),
            )
            override suspend fun embedQuery(spaceId: String, query: String): FloatArray? =
                if (spaceId == companionSpace) floatArrayOf(0f, 1f, 0f, 0f) else null
            override fun trimMemory(level: Int) = Unit
        }

        val searcher = SemanticSearcher(
            provider = h.fakeSemanticProvider,
            embeddingDao = h.database.embeddingDao(),
            semanticDao = h.database.semanticDao(),
            textCompanionLookup = companionLookup,
        )
        val perSpace = searcher.searchMultiSpace(
            query = "sunset",
            activeSpaces = listOf(evaSpace, companionSpace),
            topK = 10,
            minSimilarity = 0.2f,
        )

        assertEquals(setOf(evaSpace, companionSpace), perSpace.keys)
        assertEquals(listOf(evaPhoto.filePath), perSpace.getValue(evaSpace).map { it.filePath })
        assertEquals(listOf(companionPhoto.filePath), perSpace.getValue(companionSpace).map { it.filePath })
    }

    @Test
    fun f8_tier1_09_hybridSearchRanker_fuseMultiSpaceResults_mergesMultiSpaceAndFts4() {
        val listA = listOf(
            SemanticSearcher.SearchResult("/photos/a_only.jpg", similarity = 0.90f),
            SemanticSearcher.SearchResult("/photos/shared.jpg", similarity = 0.70f, matchedTimestampMs = 12_000L),
        )
        val listB = listOf(
            SemanticSearcher.SearchResult("/photos/b_only.jpg", similarity = 0.92f),
            SemanticSearcher.SearchResult("/photos/shared.jpg", similarity = 0.80f, matchedTimestampMs = 24_000L),
        )
        val keywordPaths = listOf("/photos/shared.jpg", "/photos/fts_only.jpg")

        val fused = HybridSearchRanker.fuseMultiSpaceResults(
            semanticLists = listOf(listA, listB),
            keywordPaths = keywordPaths,
            k = 60,
        )
        assertEquals("/photos/shared.jpg", fused.first().filePath)
        assertEquals(
            setOf("/photos/shared.jpg", "/photos/a_only.jpg", "/photos/b_only.jpg", "/photos/fts_only.jpg"),
            fused.map { it.filePath }.toSet(),
        )
        assertNotNull(fused.first().bestTimestampMs)
    }

    @Test
    fun f8_tier1_10_semanticSearcher_skipEnglishTranslationTrue_bypassesBilingualQueryBridge() = runBlocking {
        val h = createHarness()
        val seenQueries = LinkedHashMap<String, String>()
        val spaceSkipTrue = "sem:skip_true"
        val spaceSkipFalse = "sem:skip_false"

        val lookup = object : TextCompanionLookup {
            override fun activeCompanionSpaces() = listOf(
                TextCompanionSpaceInfo(spaceSkipTrue, "p1", "m1", 1, "SkipTrue", 4, skipEnglishTranslation = true, "sentencepiece"),
                TextCompanionSpaceInfo(spaceSkipFalse, "p2", "m2", 1, "SkipFalse", 4, skipEnglishTranslation = false, "sentencepiece"),
            )
            override suspend fun embedQuery(spaceId: String, query: String): FloatArray {
                seenQueries[spaceId] = query
                return floatArrayOf(1f, 0f, 0f, 0f)
            }
            override fun trimMemory(level: Int) = Unit
        }
        val searcher = SemanticSearcher(
            provider = h.fakeSemanticProvider,
            embeddingDao = h.database.embeddingDao(),
            semanticDao = h.database.semanticDao(),
            textCompanionLookup = lookup,
        )

        searcher.searchMultiSpace(
            query = "海边日落",
            activeSpaces = listOf(spaceSkipTrue, spaceSkipFalse),
        )

        assertEquals("海边日落", seenQueries[spaceSkipTrue])
        assertEquals(BilingualQueryBridge.toClipPrompt("海边日落"), seenQueries[spaceSkipFalse])
    }

    // =========================================================================
    // F17-fallback: ExternalMobileFallbackScanner & Full UI Action (2 tests)
    // =========================================================================

    @Test
    fun f17_tier1_11_externalMobileFallbackScanner_writesMobileFallbackPatchAndWebpThumbsWithoutTouchingSnapshots() = runBlocking {
        val h = createHarness()
        val libId = "ext-fallback-t1"
        val rootDir = tempFolder.newFolder("fallback_t1_root")
        val imgFile = RequirementsFullFixtures.writeJpeg(File(rootDir, "DCIM/sunset.jpg"), color = Color.RED)
        val fpHead = imgFile.inputStream().use { MediaLocator.computeFingerprintHead(it) }
        val relPath = "DCIM/sunset.jpg"
        val mediaKey = MediaLocator.computeMediaKey(libId, relPath, imgFile.length(), fpHead)
        val extPath = MediaLocator.toExternalPath(libId, relPath)

        h.database.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "USB-T1",
                transportKind = LibraryVolumeEntity.TRANSPORT_LOCAL,
                localRootPath = rootDir.absolutePath,
                isOnline = true,
            ),
        )
        h.storageBackendRegistry.register(LocalStorageBackend(libId, rootDir, initialWritable = true))

        val caps = RequirementsFullFixtures.createFakeFallbackCapabilities(ocrText = "SUNSET_SIGN")
        val scanner = ExternalMobileFallbackScanner(
            context = h.context,
            database = h.database,
            storageBackendRegistry = h.storageBackendRegistry,
            capabilityRegistry = caps,
            prefsStore = h.externalVolumePreferencesStore,
            syncEngineSupplier = { h.portableSnapshotSyncEngine },
            clockMs = { 50_000L },
        )

        val outcome = scanner.runManualFallback(libId)
        assertTrue("Expected fallback success: $outcome", outcome.success)
        assertEquals(1, outcome.processedCount)
        assertNotNull(outcome.patchRelPath)
        assertFalse("Fallback must never touch snapshots/", File(rootDir, ".localalbum/snapshots").exists())

        assertTrue(File(rootDir, MediaLocator.thumbRelPath("grid", mediaKey)).isFile)
        assertTrue(File(rootDir, MediaLocator.thumbRelPath("preview", mediaKey)).isFile)
        val expectedFaceKey = MediaLocator.computeFaceKey(mediaKey, 0.1f, 0.2f, 0.5f, 0.7f)
        assertTrue(File(rootDir, MediaLocator.thumbRelPath("faces", expectedFaceKey)).isFile)

        val patchZip = File(rootDir, outcome.patchRelPath!!)
        assertTrue(patchZip.isFile)
        ZipFile(patchZip).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText()
            assertTrue(manifest.contains(ExternalMobileFallbackScanner.SYNC_TIER_MOBILE_FALLBACK))
        }

        val media = h.database.mediaDao().getByFilePathLight(extPath)!!
        assertEquals("MOBILE_FALLBACK", media.syncTier)
        assertEquals("SUNSET_SIGN", media.ocrText)
        assertEquals(expectedFaceKey, h.database.faceDao().getByFilePath(extPath).single().faceKey)
    }

    @Test
    fun f17_tier1_12_editionUiContribution_portableMobileFallbackAction_enabledAndTriggersFallback() {
        assertTrue(EditionUiContribution.supportsPortableMobileFallback())
        val triggeredIds = mutableListOf<String>()
        val volume = LibraryVolumeEntity(
            libraryId = "usb-ui-1",
            alias = "USB Drive",
            transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
            safTreeUri = "content://usb/tree",
            isOnline = true,
        )
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                EditionUiContribution.PortableMobileFallbackAction(
                    volume = volume,
                    activeLease = null,
                    isRunning = false,
                    isWritable = true,
                    onRunFallback = { triggeredIds += it },
                )
            }
        }
        composeRule.onNodeWithText("使用本机兜底识别").assertIsDisplayed().assertIsEnabled().performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals(listOf("usb-ui-1"), triggeredIds)
    }

    // =========================================================================
    // F20: FacesScreen Tap-to-Rename & Identity Tags (5 tests)
    // =========================================================================

    @Test
    fun f20_tier1_13_facesScreen_directTapOnClusterName_opensFaceIdentityEditorDialog() {
        val h = createHarness()
        val cid = "cluster_tap_1"
        runBlocking {
            h.seedNamedPersonCluster(cid, personName = null, relativePaths = listOf("DCIM/tap_1.jpg"))
            h.seeder.commitAndPublish()
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "人物 cluste").assertIsDisplayed().performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名").assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
    }

    @Test
    fun f20_tier1_14_facesScreen_renameUpdatesFaceClusterMetaAndFts() {
        val h = createHarness()
        val cid = "cluster_rename_1"
        lateinit var photoPath: String
        runBlocking {
            photoPath = h.seedNamedPersonCluster(cid, personName = null, relativePaths = listOf("DCIM/ren_1.jpg"))
                .single().filePath
            h.seeder.commitAndPublish()
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "人物 cluste").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名").assertIsDisplayed()

        val textInputs = composeRule.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        textInputs[0].performTextClearance()
        textInputs[0].performTextInput("林小雨")
        composeRule.onNodeWithText("确定").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "林小雨").assertIsDisplayed()
        runBlocking {
            assertEquals("林小雨", h.database.faceClusterDao().latestPersonName(cid))
            val ftsHits = h.database.mediaDao().searchTopPathsByFts(
                FtsQueryBuilder.build("林小雨", KeywordSearchProfile.FULL),
                10,
            )
            assertTrue(photoPath in ftsHits)
        }
    }

    @Test
    fun f20_tier1_15_facesScreen_multiIdentityTags_persistFaceClusterTagsAndMakeFtsSearchable() {
        val h = createHarness()
        val cid = "cluster_tags_1"
        val uuid = "clu-$cid"
        lateinit var photoPath: String
        runBlocking {
            photoPath = h.seedNamedPersonCluster(cid, personName = "小明", relativePaths = listOf("DCIM/tags_1.jpg"))
                .single().filePath
            h.seeder.commitAndPublish()
        }
        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "小明").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名").assertIsDisplayed()

        val textInputs = composeRule.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        textInputs[1].performTextInput("家人")
        composeRule.onNodeWithText("添加").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("家人") and hasAnyAncestor(isDialog()))

        textInputs[1].performTextInput("同事")
        composeRule.onNodeWithText("添加").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("同事") and hasAnyAncestor(isDialog()))

        composeRule.onNodeWithText("确定").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "家人").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "同事").assertIsDisplayed()

        runBlocking {
            val activeTags = h.database.faceClusterTagDao().getActiveForCluster(uuid).map { it.tagName }.toSet()
            assertEquals(setOf("家人", "同事"), activeTags)
            assertTrue(photoPath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("家人", KeywordSearchProfile.FULL), 10))
            assertTrue(photoPath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("同事", KeywordSearchProfile.FULL), 10))
        }
    }

    @Test
    fun f20_tier1_16_albumRepository_setPersonNameAndAddTag_emitPersonNameSetAndTagAddDeltas() = runBlocking {
        val h = createHarness()
        val libId = "t7-deltas-f20"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val cid = "c_delta_1"
        val uuid = "clu-$cid"
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            alias = "T7",
            snapshotVersion = "v1",
            media = listOf(PortableLibraryFixtures.MediaSeed("DCIM/p.jpg", faceClusterId = cid)),
            faces = listOf(PortableLibraryFixtures.FaceSeed("DCIM/p.jpg", clusterId = cid, clusterUuid = uuid)),
        )
        h.albumRepository.claimOrMergePortableCandidate(
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/f20", "T7"),
            backend = backend,
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "T7"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)

        h.albumRepository.setPersonName(cid, "阿明")
        assertTrue(h.albumRepository.addPersonIdentityTag(cid, "家人"))

        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        val ops = PortableDeltaCodec.parseNdjson(backend.getText(".localalbum/deltas/$deviceId.ndjson").orEmpty())
        assertTrue(
            ops.any {
                it.opType == PortableDeltaCodec.OP_PERSON_NAME_SET &&
                    JSONObject(it.payloadJson).optString("clusterUuid") == uuid &&
                    JSONObject(it.payloadJson).optString("personName") == "阿明"
            },
        )
        assertTrue(
            ops.any {
                it.opType == PortableDeltaCodec.OP_PERSON_TAG_ADD &&
                    JSONObject(it.payloadJson).optString("clusterUuid") == uuid &&
                    JSONObject(it.payloadJson).optString("tagName") == "家人"
            },
        )
    }

    @Test
    fun f20_tier1_17_albumRepository_removePersonIdentityTag_writesPersonTagRemoveTombstoneAndUpdatesFts() = runBlocking {
        val h = createHarness()
        val libId = "t7-rmtag-f20"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val cid = "c_rm_1"
        val uuid = "clu-$cid"
        val extPath = MediaLocator.toExternalPath(libId, "DCIM/rm.jpg")
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            alias = "T7",
            snapshotVersion = "v1",
            media = listOf(PortableLibraryFixtures.MediaSeed("DCIM/rm.jpg", faceClusterId = cid)),
            faces = listOf(
                PortableLibraryFixtures.FaceSeed(
                    mediaRelPath = "DCIM/rm.jpg",
                    clusterId = cid,
                    clusterUuid = uuid,
                    personName = "张伟",
                    identityTags = listOf("同事", "老友"),
                ),
            ),
        )
        h.albumRepository.claimOrMergePortableCandidate(
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/rmtag", "T7"),
            backend = backend,
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "T7"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)

        assertTrue(h.albumRepository.removePersonIdentityTag(cid, "同事"))

        val activeTags = h.database.faceClusterTagDao().getActiveForCluster(uuid).map { it.tagName }
        assertEquals(listOf("老友"), activeTags)
        assertFalse(extPath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("同事", KeywordSearchProfile.FULL), 10))
        assertTrue(extPath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("老友", KeywordSearchProfile.FULL), 10))

        val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
        val ops = PortableDeltaCodec.parseNdjson(backend.getText(".localalbum/deltas/$deviceId.ndjson").orEmpty())
        assertTrue(
            ops.any {
                it.opType == PortableDeltaCodec.OP_PERSON_TAG_REMOVE &&
                    JSONObject(it.payloadJson).optString("clusterUuid") == uuid &&
                    JSONObject(it.payloadJson).optString("normalizedTag") == "同事"
            },
        )
    }

    // =========================================================================
    // F21: MediaViewerScreen Video Timeline Markers & Timestamp Jump (5 tests)
    // =========================================================================

    @Test
    fun f21_tier1_18_editionUiContribution_loadVideoMarkers_readsFeatureStoreTimelineMarkers() = runBlocking {
        val h = createHarness()
        val video = h.seeder.seedVideo("DCIM/beach.mp4", durationMs = 60_000L)
        h.database.featureStoreDao().insert(
            FeatureStoreEntity(
                filePath = video.filePath,
                pluginId = VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS,
                featureType = "timeline_markers",
                dataJson = RequirementsFullFixtures.buildMarkersArrayJson(
                    Triple(28_000L, "vlm", "海浪拍岸"),
                    Triple(9_000L, "face", "小红"),
                ),
                schemaJson = "[]",
                modelVersion = 1,
            ),
        )
        val loaded = EditionUiContribution.loadVideoMarkers(h.albumViewModel, video.filePath)
        assertEquals(2, loaded.size)
        assertEquals(9_000L, loaded[0].timestampMs)
        assertEquals("小红", loaded[0].label)
        assertEquals(28_000L, loaded[1].timestampMs)
        assertEquals("海浪拍岸", loaded[1].label)
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun f21_tier1_19_mediaViewerScreen_rendersScrubTicksAndTimelineMarkerChips() {
        val h = createHarness()
        val videoEntity = runBlocking {
            val v = h.seeder.seedVideo("DCIM/party.mp4", durationMs = 60_000L)
            h.database.featureStoreDao().insert(
                FeatureStoreEntity(
                    filePath = v.filePath,
                    pluginId = VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS,
                    featureType = "timeline_markers",
                    dataJson = RequirementsFullFixtures.buildMarkersArrayJson(
                        Triple(12_000L, "face", "小明"),
                        Triple(45_000L, "asr", "生日快乐"),
                    ),
                    schemaJson = "[]",
                    modelVersion = 1,
                ),
            )
            v
        }
        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val item = MediaItem(
            id = "vid-render",
            filePath = videoEntity.filePath,
            fileName = videoEntity.fileName,
            type = MediaType.VIDEO,
            durationMs = 60_000L,
            capturedAt = now,
            modifiedAt = now,
        )
        val playerCtrl = RequirementsFullFixtures.FakeVideoPlayerController(60_000L)
        val showRawVideoContent = androidx.compose.runtime.mutableStateOf(false)

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                if (!showRawVideoContent.value) {
                    MediaViewerScreen(
                        mediaPaging = flowOf(PagingData.from(listOf(item))),
                        initialPath = item.filePath,
                        initialSeekMs = 12_000L,
                        onBack = {},
                        loadVideoMarkers = { path -> EditionUiContribution.loadVideoMarkers(h.albumViewModel, path) },
                    )
                } else {
                    VideoContent(
                        filePath = item.filePath,
                        durationMs = 60_000L,
                        isCurrentPage = true,
                        chromeVisible = true,
                        onShowChrome = {},
                        onToggleChrome = {},
                        onChromeAutoHide = {},
                        onPlaybackActiveChanged = {},
                        initialSeekMs = 12_000L,
                        loadVideoMarkers = { path -> EditionUiContribution.loadVideoMarkers(h.albumViewModel, path) },
                        playerFactory = { playerCtrl.player },
                    )
                }
            }
        }
        ComposeE2eUtils.waitUntilText(composeRule, "0:12 · 小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "0:45 · 生日快乐").assertIsDisplayed()

        // Also switch to VideoContent in PLAYING state so scrub-bar + tick Canvas + marker row mount cleanly
        composeRule.runOnUiThread { showRawVideoContent.value = true }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        ComposeE2eUtils.waitUntilText(composeRule, "0:12 · 小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "0:45 · 生日快乐").assertIsDisplayed()
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun f21_tier1_20_mediaViewerScreen_tappingMarkerChip_jumpsPlaybackTimestamp() {
        val h = createHarness()
        val videoEntity = runBlocking {
            val v = h.seeder.seedVideo("DCIM/jump.mp4", durationMs = 60_000L)
            h.database.featureStoreDao().insert(
                FeatureStoreEntity(
                    filePath = v.filePath,
                    pluginId = VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS,
                    featureType = "timeline_markers",
                    dataJson = RequirementsFullFixtures.buildMarkersArrayJson(
                        Triple(15_000L, "vlm", "切蛋糕"),
                        Triple(42_000L, "asr", "吹蜡烛"),
                    ),
                    schemaJson = "[]",
                    modelVersion = 1,
                ),
            )
            v
        }
        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val item = MediaItem(
            id = "vid-jump",
            filePath = videoEntity.filePath,
            fileName = videoEntity.fileName,
            type = MediaType.VIDEO,
            durationMs = 60_000L,
            capturedAt = now,
            modifiedAt = now,
        )
        val seeks = mutableListOf<Long>()

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                MediaViewerScreen(
                    mediaPaging = flowOf(PagingData.from(listOf(item))),
                    initialPath = item.filePath,
                    onBack = {},
                    loadVideoMarkers = { path -> EditionUiContribution.loadVideoMarkers(h.albumViewModel, path) },
                    onVideoSeekTo = { seeks += it },
                )
            }
        }

        ComposeE2eUtils.waitUntilText(composeRule, "0:42 · 吹蜡烛").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue("Expected seek to 42_000L, got $seeks", 42_000L in seeks)
    }

    @Test
    fun f21_tier1_21_viewerV2CodecAndVideoContent_oneShotInitialSeekMsOnStateReady() {
        val screen = Screen.MediaViewer(
            initialPath = "ext://t7/Trips/fireworks.mp4",
            queryContext = MediaQueryContext.Single,
            returnTo = Screen.Search,
            initialSeekMs = 31_500L,
        )
        val encoded = encodeScreen(screen)
        assertNotNull(encoded)
        assertEquals("viewer-v2", encoded!!.first())
        val decoded = decodeScreen(encoded) as? Screen.MediaViewer
        assertEquals(screen, decoded)

        val playerCtrl = RequirementsFullFixtures.FakeVideoPlayerController(60_000L)
        val callbackSeeks = mutableListOf<Long>()
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                VideoContent(
                    filePath = screen.initialPath,
                    durationMs = 60_000L,
                    isCurrentPage = true,
                    chromeVisible = true,
                    onShowChrome = {},
                    onToggleChrome = {},
                    onChromeAutoHide = {},
                    onPlaybackActiveChanged = {},
                    initialSeekMs = 31_500L,
                    onSeekTo = { callbackSeeks += it },
                    playerFactory = { playerCtrl.player },
                )
            }
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.runOnUiThread { playerCtrl.emitStateReady() }
        ComposeE2eUtils.pumpAndSettle(composeRule)

        assertEquals(listOf(31_500L), playerCtrl.seeks)
        assertEquals(listOf(31_500L), callbackSeeks)
    }

    @Test
    fun f21_tier1_22_videoTimelineMarker_parseFromJson_handlesArrayAndObjectAndSortsByTimestamp() {
        val objectJson = JSONObject().apply {
            put(
                "markers",
                JSONArray().apply {
                    put(JSONObject().apply { put("timestampMs", 30_000L); put("kind", "vlm"); put("label", "晚霞") })
                    put(JSONObject().apply { put("timestampMs", 5_000L); put("kind", "face"); put("label", "小明"); put("faceKey", "fk-1") })
                },
            )
        }.toString()
        val fromObj = VideoTimelineMarker.parseFromJson(objectJson)
        assertEquals(
            listOf(
                VideoTimelineMarker(5_000L, "face", "小明", "fk-1"),
                VideoTimelineMarker(30_000L, "vlm", "晚霞", null),
            ),
            fromObj,
        )

        val itemsObjJson = JSONObject().apply {
            put(
                "items",
                JSONArray().apply {
                    put(JSONObject().apply { put("timestampMs", 10_000L); put("label", "开场") })
                },
            )
        }.toString()
        val fromItems = VideoTimelineMarker.parseFromJson(itemsObjJson)
        assertEquals(listOf(VideoTimelineMarker(10_000L, "vlm", "开场", null)), fromItems)
    }

    // =========================================================================
    // F22: LAN Full-Media Upgrade Client & Worker (5 tests)
    // =========================================================================

    @Test
    fun f22_tier1_23_lanMediaUpgradeClient_fetchesCapabilitiesAndUpgradesImagesToPcHigh() = runBlocking {
        val h = createHarness()
        val server = createServer()
        val img = File(h.mediaFactory.tempRoot, "lan_img_1.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this, color = Color.GREEN)
        }
        val media = RequirementsFullFixtures.insertLocalMedia(h.database, img, MediaType.IMAGE)

        server.imageUpgradeHandler = {
            JSONObject().apply {
                put(
                    "embeddings",
                    JSONArray().put(
                        JSONObject().apply {
                            put("spaceId", server.activeSpaceId)
                            put("providerId", server.semanticProviderId)
                            put("modelId", server.semanticModelId)
                            put("modelVersion", 1)
                            put("dimension", 4)
                            put("codecId", "float32-le")
                            put("formatVersion", 1)
                            put("vector", JSONArray(listOf(1.0, 0.0, 0.0, 0.0)))
                            put("syncTier", "PC_HIGH")
                        },
                    ),
                )
                put("ocrText", "INVOICE_99")
                put("vlmSummary", "Mountain cabin snow")
                put("aiLabels", JSONArray(listOf("cabin", "snow")))
                put("sceneType", "mountain")
                put("mediaDomain", "photo")
                put("qualityScore", 0.93)
                put("faces", JSONArray())
                put("syncTier", "PC_HIGH")
            }
        }

        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry)
        val caps = client.fetchCapabilities(server.baseUrl)
        assertEquals("lan-upgrade-v1", caps.protocolVersion)
        assertEquals(server.activeSpaceId, caps.activeSpaceId)

        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)
        assertEquals(0, summary.failedCount)

        val updated = h.database.mediaDao().getByFilePathLight(media.filePath)!!
        assertEquals("PC_HIGH", updated.syncTier)
        assertEquals("INVOICE_99", updated.ocrText)
        assertEquals("cabin,snow", updated.aiLabels)
        assertTrue(media.filePath in h.database.mediaDao().searchTopPathsByFts("Mountain", 10))
        assertNotNull(h.database.embeddingDao().getByFilePathInSpace(media.filePath, server.activeSpaceId))
    }

    @Test
    fun f22_tier1_24_lanMediaUpgradeClient_chunkedVideoUpgradeCommitsSegmentsMarkersAndFts() = runBlocking {
        val h = createHarness()
        val server = createServer()
        val videoBytes = ByteArray(1050) { (it % 251).toByte() }
        val videoFile = File(h.mediaFactory.tempRoot, "lan_vid.mp4").apply { writeBytes(videoBytes) }
        val media = RequirementsFullFixtures.insertLocalMedia(h.database, videoFile, MediaType.VIDEO, durationMs = 20_000L)

        var receivedBytes: ByteArray? = null
        server.videoProcessHandler = { req ->
            receivedBytes = req.assembledVideoBytes
            JSONObject().apply {
                put("sessionId", req.sessionId)
                put("syncTier", "PC_HIGH")
                put("faces", JSONArray())
                put(
                    "segmentEmbeddings",
                    JSONArray().put(
                        JSONObject().apply {
                            put("segmentIndex", 0)
                            put("startMs", 3_000L)
                            put("endMs", 9_000L)
                            put("spaceId", server.activeSpaceId)
                            put("vector", JSONArray(listOf(0.0, 1.0, 0.0, 0.0)))
                            put("dimension", 4)
                            put("codecId", "float32-le")
                            put("formatVersion", 1)
                            put("modelVersion", 1)
                            put("syncTier", "PC_HIGH")
                        },
                    ),
                )
                put("asrText", "Train arriving at platform")
                put("ocrText", "EXIT_A1")
                put("vlmSummary", "Morning subway rush")
                put(
                    "featureStore",
                    JSONArray().put(
                        JSONObject().apply {
                            put("pluginId", VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS)
                            put("featureType", "timeline_markers")
                            put("dataJson", RequirementsFullFixtures.buildMarkersArrayJson(Triple(3_000L, "asr", "Train arriving")))
                            put("schemaJson", "{}")
                            put("modelVersion", 1)
                        },
                    ),
                )
                put("aiLabels", JSONArray(listOf("subway")))
                put("sceneType", "city")
                put("mediaDomain", "photo")
                put("qualityScore", 0.90)
            }
        }

        val client = LanMediaUpgradeClient(
            context = h.context,
            database = h.database,
            textCompanionRegistry = h.textCompanionRegistry,
            chunkSizeBytes = 400,
        )
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)
        assertEquals(3, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/video/upload" })
        assertTrue(videoBytes.contentEquals(receivedBytes))

        assertEquals(1, h.database.videoSegmentEmbeddingDao().getByFilePathInSpace(media.filePath, server.activeSpaceId).size)
        val markers = EditionUiContribution.loadVideoMarkers(h.albumViewModel, media.filePath)
        assertEquals(1, markers.size)
        assertEquals(3_000L, markers[0].timestampMs)
        val updated = h.database.mediaDao().getByFilePathLight(media.filePath)!!
        assertEquals("EXIT_A1", updated.ocrText)
        assertFalse(updated.ocrText!!.contains("Train arriving"))
        assertTrue(media.filePath in h.database.mediaDao().searchTopPathsByFts("platform", 10))
        assertTrue(media.filePath in h.database.mediaDao().searchTopPathsByFts("Morning", 10))
    }

    @Test
    fun f22_tier1_25_lanMediaUpgradeClient_statelessFacesAssignedAndInheritedViaIou() = runBlocking {
        val h = createHarness()
        val server = createServer()
        val img = File(h.mediaFactory.tempRoot, "face_inherit.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this, color = Color.CYAN)
        }
        val media = RequirementsFullFixtures.insertLocalMedia(h.database, img, MediaType.IMAGE)

        val oldCid = "cid-local-ming"
        val oldUuid = "clu-local-ming"
        h.database.faceClusterDao().ensureActiveGeneration(1000L)
        h.database.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, oldCid, "小明", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = oldUuid),
        )
        h.database.faceClusterTagDao().upsert(FaceClusterTagEntity(oldUuid, "家人", "家人"))
        h.database.faceDao().insertFace(
            FaceEntity(
                filePath = media.filePath,
                clusterId = oldCid,
                clusterUuid = oldUuid,
                personName = "小明",
                embedding = RequirementsFullFixtures.serializeFaceEmbedding(floatArrayOf(1f, 0f, 0f, 0f)),
                boxLeft = 0.0f,
                boxTop = 0.0f,
                boxRight = 0.5f,
                boxBottom = 0.5f,
            ),
        )

        val verbatimFaceKey = "ab".repeat(32)
        server.imageUpgradeHandler = {
            JSONObject().apply {
                put("embeddings", JSONArray())
                put("aiLabels", JSONArray())
                put(
                    "faces",
                    JSONArray().put(
                        RequirementsFullFixtures.faceJson(0.0, 0.0, 0.5, 0.5, listOf(1.0, 0.0, 0.0, 0.0), verbatimFaceKey),
                    ),
                )
                put("syncTier", "PC_HIGH")
            }
        }

        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)

        val savedFace = h.database.faceDao().getByFilePath(media.filePath).single()
        assertEquals(verbatimFaceKey, savedFace.faceKey)
        assertNotNull(savedFace.clusterId)
        assertEquals("小明", h.database.faceClusterDao().latestPersonName(savedFace.clusterId!!))
        val newUuid = h.database.faceClusterDao().latestClusterUuid(savedFace.clusterId!!)!!
        assertEquals(listOf("家人"), h.database.faceClusterTagDao().getActiveForCluster(newUuid).map { it.tagName })
    }

    @Test
    fun f22_tier1_26_lanMediaUpgradeClient_syncTextCompanionsCachesPackageIntoModelsDir() = runBlocking {
        val (modelsRoot, registry) = RequirementsFullFixtures.createTestCompanionRegistry(tempFolder, embeddingDim = 4)
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = registry))
        val server = createServer()

        val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("lan_pkg.zip"),
            providerId = "imported:semantic:lan_pkg",
            modelId = "siglip2-base",
            embeddingDim = 4,
        )
        val expectedSpaceId = SemanticVectorSpace("imported:semantic:lan_pkg", "siglip2-base", 1, 4).spaceId
        server.activeSpaceId = expectedSpaceId
        server.registerTextPackage(expectedSpaceId, zip.readBytes())

        val client = LanMediaUpgradeClient(h.context, h.database, registry)
        val caps = client.fetchCapabilities(server.baseUrl)
        val (installed, failed) = client.syncTextCompanions(server.baseUrl, caps)

        assertTrue(expectedSpaceId in installed)
        assertTrue(failed.isEmpty())
        assertTrue(registry.hasSpace(expectedSpaceId))
        assertTrue(File(modelsRoot, "$expectedSpaceId/manifest.json").isFile)
    }

    @Test
    fun f22_tier1_27_lanUpgradeWorker_schedulesKeepAndAppendOrReplace_andSettingsUiTriggersWorker() {
        val h = createHarness()
        val server = createServer()

        LanUpgradeWorker.enqueue(
            context = h.context,
            serverBaseUrl = server.baseUrl,
            existingWorkPolicy = ExistingWorkPolicy.KEEP,
            requiresCharging = true,
            maxItemsPerBatch = 10,
        )
        val keepInfos = h.workManagerHelper.getWorkInfosForUniqueWork(h.context, LanUpgradeWorker.UNIQUE_WORK_NAME)
        assertEquals(1, keepInfos.size)
        assertEquals(WorkInfo.State.ENQUEUED, keepInfos.first().state)
        assertEquals(NetworkType.UNMETERED, keepInfos.first().constraints.requiredNetworkType)
        assertTrue(keepInfos.first().constraints.requiresCharging())

        // Execute worker on 2 pending items with maxItems=1 -> chains APPEND_OR_REPLACE successor
        runBlocking {
            val f1 = File(h.mediaFactory.tempRoot, "wk_1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val f2 = File(h.mediaFactory.tempRoot, "wk_2.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            RequirementsFullFixtures.insertLocalMedia(h.database, f1, MediaType.IMAGE)
            RequirementsFullFixtures.insertLocalMedia(h.database, f2, MediaType.IMAGE)
        }
        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry)
        LanUpgradeWorker.testClientProvider = { client }

        val worker = TestListenableWorkerBuilder<LanUpgradeWorker>(h.context)
            .setInputData(
                workDataOf(
                    LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl,
                    LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 1,
                ),
            )
            .build()
        val res = runBlocking { worker.doWork() }
        assertTrue(res is androidx.work.ListenableWorker.Result.Success)
        val afterInfos = h.workManagerHelper.getWorkInfosForUniqueWork(h.context, LanUpgradeWorker.UNIQUE_WORK_NAME)
        assertTrue(afterInfos.any { !it.state.isFinished })

        // Verify ScanRootsSection / EditionUiContribution LAN settings UI trigger
        val hUi = createHarness()
        composeRule.setContent {
            val externalPrefs by hUi.settingsViewModel.externalVolumePreferences.collectAsStateWithLifecycle()
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                EditionUiContribution.ExternalVolumesCompanionSection(
                    externalPrefs = externalPrefs,
                    settingsViewModel = hUi.settingsViewModel,
                )
            }
        }
        composeRule.onNodeWithText("局域网电脑全量 AI 升级").assertIsDisplayed()
        composeRule.onNodeWithTag("lan_server_url_input").performTextInput(server.baseUrl)
        composeRule.onNodeWithTag("trigger_lan_upgrade_button").performClick()
        ComposeE2eUtils.waitUntilCondition(composeRule, description = "LAN upgrade queued from UI") {
            hUi.workManagerHelper.hasEnqueuedUniqueWork(hUi.context, LanUpgradeWorker.UNIQUE_WORK_NAME)
        }
    }

    // =========================================================================
    // F23-full: FakeLanUpgradeServer & FullSimulatedUserAppHarness (2 tests)
    // =========================================================================

    @Test
    fun f23_tier1_28_fakeLanUpgradeServer_servesCapabilitiesImageChunkedVideoAndTextPackage() = runBlocking {
        val server = createServer()
        val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("f23_pkg.zip"),
            providerId = "imported:semantic:f23",
            modelId = "f23-model",
            embeddingDim = 4,
        )
        val spaceId = SemanticVectorSpace("imported:semantic:f23", "f23-model", 1, 4).spaceId
        server.activeSpaceId = spaceId
        server.registerTextPackage(spaceId, zip.readBytes())

        val (_, registry) = RequirementsFullFixtures.createTestCompanionRegistry(tempFolder, embeddingDim = 4)
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = registry))

        val photo = File(h.mediaFactory.tempRoot, "f23_photo.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this)
        }
        val video = File(h.mediaFactory.tempRoot, "f23_video.mp4").apply {
            writeBytes(ByteArray(900) { 7 })
        }
        RequirementsFullFixtures.insertLocalMedia(h.database, photo, MediaType.IMAGE)
        RequirementsFullFixtures.insertLocalMedia(h.database, video, MediaType.VIDEO, durationMs = 10_000L)

        val client = LanMediaUpgradeClient(h.context, h.database, registry, chunkSizeBytes = 350)
        val caps = client.fetchCapabilities(server.baseUrl)
        assertEquals(spaceId, caps.activeSpaceId)
        val (installed, failed) = client.syncTextCompanions(server.baseUrl, caps)
        assertEquals(listOf(spaceId), installed)
        assertTrue(failed.isEmpty())

        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(2, summary.upgradedCount)
        assertEquals(0, summary.failedCount)
        assertTrue(server.recordedRequests.any { it.path == "/api/lan/v1/capabilities" })
        assertTrue(server.recordedRequests.any { it.path == "/api/lan/v1/models/$spaceId/text_package.zip" })
        assertTrue(server.recordedRequests.any { it.path == "/api/lan/v1/upgrade/image" })
        assertTrue(server.recordedRequests.any { it.path == "/api/lan/v1/upgrade/video/upload" })
        assertTrue(server.recordedRequests.any { it.path == "/api/lan/v1/upgrade/video/process" })
    }

    @Test
    fun f23_tier1_29_fullSimulatedUserAppHarness_runsPortableAiLanLifecycleAndCleanTeardown() = runBlocking {
        val (_, registry) = RequirementsFullFixtures.createTestCompanionRegistry(
            tempFolder = tempFolder,
            embeddingDim = 4,
            queryVectorProvider = { _, _ -> floatArrayOf(1f, 0f, 0f, 0f) },
        )
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = registry))
        val server = createServer()

        val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("lifecycle_pkg.zip"),
            providerId = "imported:semantic:life",
            modelId = "life-model",
            embeddingDim = 4,
        )
        val spaceId = SemanticVectorSpace("imported:semantic:life", "life-model", 1, 4).spaceId
        server.activeSpaceId = spaceId
        server.registerTextPackage(spaceId, zip.readBytes())

        // 1. Mount portable library
        val libId = "f23-life-lib"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        PortableLibraryFixtures.populateLibrary(
            backend = backend,
            alias = "Life T7",
            snapshotVersion = "v1",
            media = listOf(PortableLibraryFixtures.MediaSeed("Trips/life.jpg")),
            embeddings = listOf(
                PortableLibraryFixtures.EmbeddingSeed("Trips/life.jpg", spaceId, floatArrayOf(1f, 0f, 0f, 0f)),
            ),
        )
        h.albumRepository.claimOrMergePortableCandidate(
            candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://life/t7", "Life T7"),
            backend = backend,
            metadata = PortableLibraryProbe.LibraryMetadata(libId, "Life T7"),
        )
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)

        // 2. Upgrade local item via LAN
        val localImg = File(h.mediaFactory.tempRoot, "life_local.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this)
        }
        val localMedia = RequirementsFullFixtures.insertLocalMedia(h.database, localImg, MediaType.IMAGE)
        val client = LanMediaUpgradeClient(h.context, h.database, registry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)
        assertTrue(registry.hasSpace(spaceId))

        // 3. Clean teardown closes harness & server without error
        server.close()
        servers.remove(server)
        h.close()
        harnesses.remove(h)
        assertNotNull(localMedia.filePath)
    }
}
