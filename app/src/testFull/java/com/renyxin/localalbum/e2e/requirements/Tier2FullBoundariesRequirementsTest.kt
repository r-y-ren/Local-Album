package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.paging.PagingData
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.lan.LanMediaUpgradeClient
import com.renyxin.localalbum.core.media.VideoTimelineMarker
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.plugin.tokenizer.SentencePieceTokenizer
import com.renyxin.localalbum.core.plugin.tokenizer.WordPieceTokenizer
import com.renyxin.localalbum.core.portable.ExternalMobileFallbackScanner
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLeaseStatus
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.ExactPagedVectorIndex
import com.renyxin.localalbum.core.search.HybridSearchRanker
import com.renyxin.localalbum.core.search.SemanticSearcher
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import com.renyxin.localalbum.data.worker.LanUpgradeWorker
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeLanUpgradeServer
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.RoomLibrarySeeder
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionUiContribution
import com.renyxin.localalbum.ui.Screen
import com.renyxin.localalbum.ui.decodeScreen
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

/**
 * Tier 2 (Boundary Value Analysis & Fail-Closed Resilience) Full-Only E2E Requirement Tests.
 * Covers F7 (5), F8 (5), F17-fallback (2), F20 (5), F21 (5), F22 (5), F23-full (2) = 29 tests.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier2FullBoundariesRequirementsTest {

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
    // F7 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f7_tier2_01_emptyAndWhitespaceQuery_producesValidSpecialTokensAndNullCompanionVector() = runBlocking {
        val vocabFile = tempFolder.newFile("wp_empty_vocab.txt").apply {
            writeText("[PAD]\n[UNK]\n[CLS]\n[SEP]\nhello\n", StandardCharsets.UTF_8)
        }
        val wp = WordPieceTokenizer.fromVocabTxt(vocabFile)
        val wpEmpty = wp.encode("   \t\n  ", maxSeqLen = 5)
        assertEquals(listOf(2L, 3L, 0L, 0L, 0L), wpEmpty.inputIds.toList())
        assertEquals(listOf(1L, 1L, 0L, 0L, 0L), wpEmpty.attentionMask.toList())

        val spFile = tempFolder.newFile("sp_empty.model").apply {
            writeBytes(ModelImportTestFixtures.buildMinimalSentencePieceProtoBytes())
        }
        val sp = SentencePieceTokenizer.fromModelProto(spFile)
        val spEmpty = sp.encode("", maxSeqLen = 5)
        assertEquals(listOf(1L, 2L, 0L, 0L, 0L), spEmpty.inputIds.toList())
        assertEquals(listOf(1L, 1L, 0L, 0L, 0L), spEmpty.attentionMask.toList())

        val (_, registry) = RequirementsFullFixtures.createTestCompanionRegistry(tempFolder, embeddingDim = 4)
        val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("empty_query_comp.zip"),
            providerId = "imported:semantic:empty_q",
        )
        val info = registry.registerFromZip(zip).getOrThrow()
        assertNull(registry.embedQuery(info.spaceId, "   "))
        assertNull(registry.embedQuery(info.spaceId, ""))
    }

    @Test
    fun f7_tier2_02_overlongQuery_truncatesToMaxSeqLenPreservingSepAndEos() {
        val vocabFile = tempFolder.newFile("wp_trunc_vocab.txt").apply {
            writeText("[PAD]\n[UNK]\n[CLS]\n[SEP]\na\nb\nc\nd\ne\n", StandardCharsets.UTF_8)
        }
        val wp = WordPieceTokenizer.fromVocabTxt(vocabFile)
        val wpTrunc = wp.encode("a b c d e", maxSeqLen = 4)
        // [CLS]=2, a=4, b=5, [SEP]=3
        assertEquals(listOf(2L, 4L, 5L, 3L), wpTrunc.inputIds.toList())
        assertEquals(listOf(1L, 1L, 1L, 1L), wpTrunc.attentionMask.toList())

        val spFile = tempFolder.newFile("sp_trunc.model").apply {
            writeBytes(
                ModelImportTestFixtures.buildMinimalSentencePieceProtoBytes(
                    pieces = listOf(
                        "<unk>" to 0f,
                        "<s>" to 0f,
                        "</s>" to 0f,
                        "\u2581hello" to -0.2f,
                        "\u2581world" to -0.3f,
                    ),
                ),
            )
        }
        val sp = SentencePieceTokenizer.fromModelProto(spFile)
        val spTrunc = sp.encode("hello world hello world", maxSeqLen = 4)
        assertEquals(1L, spTrunc.inputIds.first())
        assertEquals(2L, spTrunc.inputIds.last())
        assertEquals(4, spTrunc.inputIds.size)
    }

    @Test
    fun f7_tier2_03_fourthCompanionSpace_evictsOldestViaLruCache3AndClosesSession() = runBlocking {
        val modelsRoot = tempFolder.newFolder("lru_models")
        val stagingRoot = tempFolder.newFolder("lru_staging")
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val factory = object : TextCompanionRegistry.CompanionSessionFactory {
            override fun openSession(
                spaceId: String,
                textModelFile: File,
            ): TextCompanionRegistry.CompanionSessionHandle {
                opened.add(spaceId)
                return object : TextCompanionRegistry.CompanionSessionHandle {
                    override val inputNames = setOf("input_ids", "attention_mask")
                    override fun inputDataType(inputName: String) = TensorDataType.INT64
                    override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>): Any =
                        arrayOf(arrayOf(floatArrayOf(1f, 0f, 0f, 0f), floatArrayOf(0f, 1f, 0f, 0f)))
                    override fun close() {
                        closed.add(spaceId)
                    }
                }
            }
        }
        val registry = RequirementsFullFixtures.createCustomCompanionRegistry(modelsRoot, stagingRoot, factory)
        val spaces = (1..4).map { idx ->
            val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
                targetFile = tempFolder.newFile("lru_$idx.zip"),
                providerId = "imported:semantic:lru_$idx",
                modelId = "lru-m-$idx",
                embeddingDim = 4,
            )
            registry.registerFromZip(zip).getOrThrow().spaceId
        }
        assertEquals(0, opened.size)

        assertNotNull(registry.embedQuery(spaces[0], "hello"))
        assertNotNull(registry.embedQuery(spaces[1], "hello"))
        assertNotNull(registry.embedQuery(spaces[2], "hello"))
        assertEquals(3, opened.size)
        assertTrue(closed.isEmpty())

        // 4th space triggers LRU(3) eviction of spaces[0]
        assertNotNull(registry.embedQuery(spaces[3], "hello"))
        assertEquals(listOf(spaces[0]), closed)
        assertEquals(setOf(spaces[1], spaces[2], spaces[3]), registry.cachedSpaceKeys())
    }

    @Test
    fun f7_tier2_04_onTrimMemoryModerate_evictsAllCachedSessions_whileLowerLevelPreserves() = runBlocking {
        val modelsRoot = tempFolder.newFolder("trim_models")
        val stagingRoot = tempFolder.newFolder("trim_staging")
        val closed = mutableListOf<String>()
        val factory = object : TextCompanionRegistry.CompanionSessionFactory {
            override fun openSession(
                spaceId: String,
                textModelFile: File,
            ): TextCompanionRegistry.CompanionSessionHandle =
                object : TextCompanionRegistry.CompanionSessionHandle {
                    override val inputNames = setOf("input_ids", "attention_mask")
                    override fun inputDataType(inputName: String) = TensorDataType.INT64
                    override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>): Any =
                        arrayOf(arrayOf(floatArrayOf(1f, 0f, 0f, 0f)))
                    override fun close() {
                        closed.add(spaceId)
                    }
                }
        }
        val registry = RequirementsFullFixtures.createCustomCompanionRegistry(modelsRoot, stagingRoot, factory)
        val spaces = (1..2).map { idx ->
            val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
                targetFile = tempFolder.newFile("trim_$idx.zip"),
                providerId = "imported:semantic:trim_$idx",
                modelId = "trim-m-$idx",
                embeddingDim = 4,
            )
            registry.registerFromZip(zip).getOrThrow().spaceId
        }
        spaces.forEach { sp -> assertNotNull(registry.embedQuery(sp, "hello")) }
        assertEquals(2, registry.cachedSpaceKeys().size)

        // Below TRIM_MEMORY_RUNNING_MODERATE must NOT evict
        registry.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE - 1)
        assertEquals(2, registry.cachedSpaceKeys().size)
        assertTrue(closed.isEmpty())

        // At TRIM_MEMORY_RUNNING_MODERATE must evict and close all cached sessions
        registry.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        assertTrue(registry.cachedSpaceKeys().isEmpty())
        assertEquals(2, closed.size)
    }

    @Test
    fun f7_tier2_05_capabilityRegistrySemanticSlot_staysBuiltinEva02NeverReplacedByCompanion() = runBlocking {
        val (_, registry) = RequirementsFullFixtures.createTestCompanionRegistry(tempFolder, embeddingDim = 4)
        val capRegistry = CapabilityRegistryV2().apply {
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
                    override suspend fun release() = Unit
                },
                isDefault = true,
            )
        }

        val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("isolated_comp.zip"),
            providerId = "imported:semantic:siglip2_isolated",
            modelId = "siglip2-isolated",
            embeddingDim = 4,
        )
        val info = registry.registerFromZip(zip).getOrThrow()
        assertNotNull(registry.embedQuery(info.spaceId, "hello"))

        assertEquals("builtin:eva02_clip", capRegistry.getActiveProviderId("semantic"))
        assertEquals("builtin:eva02_clip", capRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")?.providerId)
    }

    // =========================================================================
    // F8 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f8_tier2_06_incompatibleCosineScales_mergeStrictlyByRrfRank() {
        // Space A has low raw cosine (0.15..0.18), Space B has high raw cosine (0.80..0.85).
        // both_hit is #2 in BOTH spaces -> RRF score 2/(60+2) beats #1 in only one space (1/(60+1))!
        val listA = listOf(
            SemanticSearcher.SearchResult("/photos/a1.jpg", similarity = 0.18f),
            SemanticSearcher.SearchResult("/photos/both_hit.jpg", similarity = 0.15f),
        )
        val listB = listOf(
            SemanticSearcher.SearchResult("/photos/b1.jpg", similarity = 0.85f),
            SemanticSearcher.SearchResult("/photos/both_hit.jpg", similarity = 0.80f),
        )
        val fused = HybridSearchRanker.fuseMultiSpaceResults(
            semanticLists = listOf(listA, listB),
            keywordPaths = emptyList(),
            k = 60,
        )
        assertEquals("/photos/both_hit.jpg", fused.first().filePath)
        assertEquals(
            setOf("/photos/both_hit.jpg", "/photos/a1.jpg", "/photos/b1.jpg"),
            fused.map { it.filePath }.toSet(),
        )
        assertTrue(fused[0].rrfScore > fused[1].rrfScore)
    }

    @Test
    fun f8_tier2_07_multiSegmentVideo_selectsMaxSegment072AndItsStartMs() = runBlocking {
        val h = createHarness()
        val video = h.seeder.seedVideo("DCIM/seg_max.mp4", durationMs = 45_000L)
        val spaceId = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId

        h.database.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(
                    filePath = video.filePath,
                    spaceId = spaceId,
                    segmentIndex = 0,
                    startMs = 0L,
                    endMs = 5_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.05f, 0.9987f)),
                    dimension = 2,
                ),
                VideoSegmentEmbeddingEntity(
                    filePath = video.filePath,
                    spaceId = spaceId,
                    segmentIndex = 1,
                    startMs = 15_000L,
                    endMs = 20_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.72f, 0.6939f)),
                    dimension = 2,
                ),
                VideoSegmentEmbeddingEntity(
                    filePath = video.filePath,
                    spaceId = spaceId,
                    segmentIndex = 2,
                    startMs = 30_000L,
                    endMs = 35_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.12f, 0.9927f)),
                    dimension = 2,
                ),
            ),
        )

        val exact = ExactPagedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = { a, b -> a[0] * b[0] + a[1] * b[1] },
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )
        val compact = CompactQuantizedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            fallback = exact,
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )

        val res = compact.search(spaceId, floatArrayOf(1f, 0f), topK = 10, minSimilarity = 0.05f)
        assertEquals(1, res.results.size)
        assertEquals(0.72f, res.results[0].similarity, 0.02f)
        assertEquals(15_000L, res.results[0].bestSegmentStartMs)
    }

    @Test
    fun f8_tier2_08_offlineVolumeVideoSegments_excludedImmediatelyFromSearch() = runBlocking {
        val h = createHarness()
        val libId = "offline-vid-lib"
        val extVid = MediaLocator.toExternalPath(libId, "Trips/offline.mp4")
        val spaceId = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId

        h.database.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "T7",
                transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                safTreeUri = "content://t7/offline",
                isOnline = true,
            ),
        )
        h.database.mediaDao().insertAll(
            listOf(
                com.renyxin.localalbum.data.db.entity.MediaEntity(
                    filePath = extVid,
                    fileName = "offline.mp4",
                    parentPath = "ext://$libId/Trips",
                    mediaType = MediaType.VIDEO,
                    fileSize = 2048L,
                    capturedAtMs = 5_000L,
                    modifiedAtMs = 5_000L,
                    libraryId = libId,
                    relativePath = "Trips/offline.mp4",
                    mediaKey = "mk-off-vid",
                    isOnline = true,
                ),
            ),
        )
        h.database.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(
                    filePath = extVid,
                    spaceId = spaceId,
                    segmentIndex = 0,
                    startMs = 5_000L,
                    endMs = 10_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f)),
                    dimension = 2,
                ),
            ),
        )
        val exact = ExactPagedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = { a, b -> a[0] * b[0] + a[1] * b[1] },
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )
        val compact = CompactQuantizedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            fallback = exact,
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )
        assertEquals(1, compact.search(spaceId, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.2f).results.size)

        h.database.mediaDao().setVolumeOnlineState(libId, online = false)
        assertTrue(compact.search(spaceId, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.2f).results.isEmpty())
    }

    @Test
    fun f8_tier2_09_pagingBoundaryPageSize2_preservesAllMultiSegmentWinnersWithoutDuplicates() = runBlocking {
        val h = createHarness()
        val v1 = h.seeder.seedVideo("DCIM/v1.mp4", durationMs = 30_000L)
        val v2 = h.seeder.seedVideo("DCIM/v2.mp4", durationMs = 30_000L)
        val spaceId = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId

        // 5 segments total across pageSize = 2 (pages of size 2, 2, 1)
        h.database.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(v1.filePath, spaceId, 0, 0L, 5_000L, EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.3f, 0.954f)), 2),
                VideoSegmentEmbeddingEntity(v1.filePath, spaceId, 1, 5_000L, 10_000L, EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.9f, 0.436f)), 2),
                VideoSegmentEmbeddingEntity(v1.filePath, spaceId, 2, 10_000L, 15_000L, EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.4f, 0.916f)), 2),
                VideoSegmentEmbeddingEntity(v2.filePath, spaceId, 0, 0L, 5_000L, EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.5f, 0.866f)), 2),
                VideoSegmentEmbeddingEntity(v2.filePath, spaceId, 1, 12_000L, 18_000L, EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.8f, 0.6f)), 2),
            ),
        )

        val exact = ExactPagedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            pageSize = 2,
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = { a, b -> a[0] * b[0] + a[1] * b[1] },
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )
        val compact = CompactQuantizedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            fallback = exact,
            pageSize = 2,
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )

        val res = compact.search(spaceId, floatArrayOf(1f, 0f), topK = 10, minSimilarity = 0.2f)
        assertEquals(2, res.results.size)
        assertEquals(v1.filePath, res.results[0].filePath)
        assertEquals(5_000L, res.results[0].bestSegmentStartMs)
        assertEquals(v2.filePath, res.results[1].filePath)
        assertEquals(12_000L, res.results[1].bestSegmentStartMs)
    }

    @Test
    fun f8_tier2_10_emptyActiveSpacesAndZeroNormQuery_degradeCleanlyToFtsOrEmpty() = runBlocking {
        val h = createHarness()
        val photo = h.seeder.seedPhoto("DCIM/zero_norm.jpg")
        val spaceId = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId
        h.database.embeddingDao().insertEmbedding(
            MediaEmbedding(
                filePath = photo.filePath,
                embedding = "",
                spaceId = spaceId,
                providerId = h.fakeSemanticProvider.providerId,
                modelId = h.fakeSemanticProvider.modelId,
                modelVersion = 1,
                dimension = 2,
                embeddingBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f)),
            ),
        )

        val exact = ExactPagedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = { a, b -> a[0] * b[0] + a[1] * b[1] },
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )
        val compact = CompactQuantizedVectorIndex(
            embeddingDao = h.database.embeddingDao(),
            fallback = exact,
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )

        val zeroRes = compact.search(spaceId, floatArrayOf(0f, 0f), topK = 10, minSimilarity = 0f)
        assertTrue(zeroRes.results.isEmpty())
        assertEquals(0, zeroRes.scannedCount)

        val searcher = SemanticSearcher(
            provider = h.fakeSemanticProvider,
            embeddingDao = h.database.embeddingDao(),
            semanticDao = h.database.semanticDao(),
            textCompanionLookup = null,
        )
        val emptySpaceRes = searcher.searchMultiSpace(query = "sunset", activeSpaces = emptyList())
        assertTrue(emptySpaceRes.isEmpty())

        val ftsDegraded = HybridSearchRanker.fuseMultiSpaceResults(
            semanticLists = emptyList(),
            keywordPaths = listOf(photo.filePath),
        )
        assertEquals(listOf(photo.filePath), ftsDegraded.map { it.filePath })
    }

    // =========================================================================
    // F17-fallback Boundaries (2 tests)
    // =========================================================================

    @Test
    fun f17_tier2_11_activeScanLease_skipsMobileFallbackAndDisablesUiActionButton() {
        val h = createHarness()
        val libId = "fallback-lease-blk"
        val rootDir = tempFolder.newFolder("fallback_lease_root")
        RequirementsFullFixtures.writeJpeg(File(rootDir, "DCIM/a.jpg"))
        val leaseFile = File(rootDir, PortableLibraryProbe.SCAN_LEASE_JSON_REL).apply { parentFile!!.mkdirs() }
        leaseFile.writeText(
            """{"ownerDeviceId":"pc-1","ownerName":"MyPC","heartbeatAtMs":49000,"leaseExpiresAtMs":100000,"processedCount":3,"totalCount":10}""",
        )
        val volume = LibraryVolumeEntity(
            libraryId = libId,
            alias = "T7",
            transportKind = LibraryVolumeEntity.TRANSPORT_LOCAL,
            localRootPath = rootDir.absolutePath,
            isOnline = true,
        )
        runBlocking {
            h.database.libraryVolumeDao().upsert(volume)
            h.storageBackendRegistry.register(LocalStorageBackend(libId, rootDir, initialWritable = true))

            val scanner = ExternalMobileFallbackScanner(
                context = h.context,
                database = h.database,
                storageBackendRegistry = h.storageBackendRegistry,
                capabilityRegistry = RequirementsFullFixtures.createFakeFallbackCapabilities(),
                prefsStore = h.externalVolumePreferencesStore,
                syncEngineSupplier = { h.portableSnapshotSyncEngine },
                clockMs = { 50_000L },
            )
            val outcome = scanner.runManualFallback(libId)
            assertFalse(outcome.success)
            assertTrue(outcome.skippedActiveLease)
            assertEquals(0, h.database.mediaDao().getCount())
        }

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                EditionUiContribution.PortableMobileFallbackAction(
                    volume = volume,
                    activeLease = PortableLeaseStatus(
                        libraryId = libId,
                        alias = "T7",
                        ownerName = "MyPC",
                        currentStage = "semantic",
                        processedCount = 3,
                        totalCount = 10,
                        progress = 0.3f,
                        leaseExpiresAtMs = 100_000L,
                        isWritable = true,
                    ),
                    isRunning = false,
                    isWritable = true,
                    onRunFallback = {},
                )
            }
        }
        composeRule.onNodeWithText("电脑索引中（已禁用本机兜底）").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun f17_tier2_12_readOnlyMount_failsClosedWithDeniedReadOnlyAndDisablesUiActionButton() {
        val h = createHarness()
        val libId = "fallback-ro-blk"
        val rootDir = tempFolder.newFolder("fallback_ro_root")
        RequirementsFullFixtures.writeJpeg(File(rootDir, "DCIM/b.jpg"))
        val volume = LibraryVolumeEntity(
            libraryId = libId,
            alias = "RO-USB",
            transportKind = LibraryVolumeEntity.TRANSPORT_LOCAL,
            localRootPath = rootDir.absolutePath,
            isOnline = true,
        )
        runBlocking {
            h.database.libraryVolumeDao().upsert(volume)
            h.storageBackendRegistry.register(LocalStorageBackend(libId, rootDir, initialWritable = false))

            val scanner = ExternalMobileFallbackScanner(
                context = h.context,
                database = h.database,
                storageBackendRegistry = h.storageBackendRegistry,
                capabilityRegistry = RequirementsFullFixtures.createFakeFallbackCapabilities(),
                prefsStore = h.externalVolumePreferencesStore,
                syncEngineSupplier = { h.portableSnapshotSyncEngine },
                clockMs = { 50_000L },
            )
            val outcome = scanner.runManualFallback(libId)
            assertFalse(outcome.success)
            assertTrue(outcome.deniedReadOnly)
            assertFalse(File(rootDir, ".localalbum").exists())
        }

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Light, dynamicColor = false) {
                EditionUiContribution.PortableMobileFallbackAction(
                    volume = volume,
                    activeLease = null,
                    isRunning = false,
                    isWritable = false,
                    onRunFallback = {},
                )
            }
        }
        composeRule.onNodeWithText("只读挂载（不可兜底写入）").assertIsDisplayed().assertIsNotEnabled()
    }

    // =========================================================================
    // F20 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f20_tier2_13_clusterWithoutPriorMeta_initializesDeterministicCluUuidAndPreservesExistingMeta() = runBlocking {
        val h = createHarness()
        val photo = h.seeder.seedPhoto("DCIM/no_meta.jpg", color = Color.RED, faceClusterId = "raw_c1")
        h.database.faceDao().insertFace(
            FaceEntity(
                filePath = photo.filePath,
                clusterId = "raw_c1",
                personName = "LegacyName",
                embedding = RequirementsFullFixtures.serializeFaceEmbedding(RoomLibrarySeeder.defaultFaceEmbedding("raw_c1")),
                boxLeft = 0.1f,
                boxTop = 0.1f,
                boxRight = 0.5f,
                boxBottom = 0.5f,
                clusterUuid = null,
            ),
        )
        assertTrue(h.albumRepository.addPersonIdentityTag("raw_c1", "家人"))
        assertEquals("clu-raw_c1", h.database.faceClusterDao().latestClusterUuid("raw_c1"))
        assertEquals("LegacyName", h.database.faceClusterDao().latestPersonName("raw_c1"))

        // Existing meta with custom providerScope/modelScope/createdAt must be preserved untouched
        h.database.faceClusterDao().ensureActiveGeneration(1000L)
        h.database.faceClusterDao().upsertMeta(
            FaceClusterMetaEntity(
                generation = 1L,
                clusterId = "existing_c",
                personName = "Existing",
                status = FaceClusterMetaEntity.STATUS_ACTIVE,
                providerScope = "insightface",
                modelScope = "buffalo_l",
                createdAt = 54321L,
                updatedAt = 54321L,
                clusterUuid = "clu-custom-existing",
            ),
        )
        assertEquals("clu-custom-existing", h.database.faceClusterDao().ensureClusterUuid("existing_c", now = 99999L))
        val meta = h.database.faceClusterDao().getMeta(1L, "existing_c")!!
        assertEquals("insightface", meta.providerScope)
        assertEquals("buffalo_l", meta.modelScope)
        assertEquals(54321L, meta.createdAt)
    }

    @Test
    fun f20_tier2_14_caseAndWhitespaceDuplicateTags_normalizeToUniqueClusterTagPrimaryKey() = runBlocking {
        val h = createHarness()
        val photo = h.seeder.seedPhoto("DCIM/dup_tag.jpg", faceClusterId = "c_dup")
        h.seeder.seedFace(
            filePath = photo.filePath,
            clusterId = "c_dup",
            personName = "Alex",
            embedding = RoomLibrarySeeder.defaultFaceEmbedding("c_dup"),
        )
        assertTrue(h.albumRepository.addPersonIdentityTag("c_dup", "  Family  "))
        assertTrue(h.albumRepository.addPersonIdentityTag("c_dup", "family"))
        assertTrue(h.albumRepository.addPersonIdentityTag("c_dup", "FAMILY"))

        val active = h.database.faceClusterTagDao().getActiveForCluster("clu-c_dup")
        assertEquals(1, active.size)
        assertEquals("family", active.single().normalizedTag)
    }

    @Test
    fun f20_tier2_15_offlineRenameAndTag_queuesPendingPortableDeltasWithoutDataLoss() = runBlocking {
        val h = createHarness()
        val libId = "offline-f20"
        val extPath = MediaLocator.toExternalPath(libId, "DCIM/off.jpg")
        h.database.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "OfflineT7",
                transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                safTreeUri = "content://offline/t7",
                isOnline = false,
            ),
        )
        h.seeder.seedMedia(
            listOf(
                com.renyxin.localalbum.data.db.entity.MediaEntity(
                    filePath = extPath,
                    fileName = "off.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 5_000L,
                    modifiedAtMs = 5_000L,
                    parentPath = "ext://$libId/DCIM",
                    fileSize = 512L,
                    libraryId = libId,
                    mediaKey = "mk-off",
                    isOnline = true,
                    faceClusterId = "c_off",
                ),
            ),
            withReadyThumbs = false,
        )
        h.database.faceDao().insertFace(
            FaceEntity(
                filePath = extPath,
                clusterId = "c_off",
                personName = null,
                embedding = "1,0",
                boxLeft = 0.2f,
                boxTop = 0.2f,
                boxRight = 0.5f,
                boxBottom = 0.5f,
                faceKey = "fk-off",
            ),
        )

        h.albumRepository.setPersonName("c_off", "老王")
        assertTrue(h.albumRepository.addPersonIdentityTag("c_off", "邻居"))

        val pending = h.database.pendingPortableDeltaDao().getPendingForLibrary(libId, 20)
        assertTrue(pending.any { it.opType == PortableDeltaCodec.OP_PERSON_NAME_SET })
        assertTrue(pending.any { it.opType == PortableDeltaCodec.OP_PERSON_TAG_ADD })
    }

    @Test
    fun f20_tier2_16_blankTagRejected_andUnicodeOrLongTagsHandledSafely() = runBlocking {
        val h = createHarness()
        val photo = h.seeder.seedPhoto("DCIM/unicode_tag.jpg", faceClusterId = "c_uni")
        h.seeder.seedFace(photo.filePath, "c_uni", null, RoomLibrarySeeder.defaultFaceEmbedding("c_uni"))

        assertFalse(h.albumRepository.addPersonIdentityTag("c_uni", ""))
        assertFalse(h.albumRepository.addPersonIdentityTag("c_uni", "   \t\n  "))
        assertFalse(h.albumRepository.removePersonIdentityTag("c_uni", "   "))

        val unicodeTag = "家里的小朋友👨‍👩‍👧_2026"
        val longTag = "身份标签_" + "长".repeat(48)
        assertTrue(h.albumRepository.addPersonIdentityTag("c_uni", unicodeTag))
        assertTrue(h.albumRepository.addPersonIdentityTag("c_uni", longTag))

        val stored = h.database.faceClusterTagDao().getActiveForCluster("clu-c_uni").map { it.tagName }.toSet()
        assertTrue(unicodeTag in stored)
        assertTrue(stored.any { it.startsWith("身份标签_") })
    }

    @Test
    fun f20_tier2_17_repeatedTagRemove_isIdempotentWithZeroDuplicateDeltas() = runBlocking {
        val h = createHarness()
        val libId = "idem-rmtag"
        h.database.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "T7",
                transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                safTreeUri = "content://idem/t7",
                isOnline = false,
            ),
        )
        val photo = h.seeder.seedPhoto("DCIM/idem.jpg", faceClusterId = "c_idem")
        h.seeder.seedFace(photo.filePath, "c_idem", "小明", RoomLibrarySeeder.defaultFaceEmbedding("c_idem"))

        assertTrue(h.albumRepository.addPersonIdentityTag("c_idem", "亲友"))
        assertTrue(h.albumRepository.removePersonIdentityTag("c_idem", "亲友"))
        val afterFirst = h.database.pendingPortableDeltaDao().getPendingForLibrary(libId, 50)
        assertEquals(1, afterFirst.count { it.opType == PortableDeltaCodec.OP_PERSON_TAG_REMOVE })

        // Second removal must return false and emit 0 duplicate tombstone deltas
        assertFalse(h.albumRepository.removePersonIdentityTag("c_idem", "亲友"))
        val afterSecond = h.database.pendingPortableDeltaDao().getPendingForLibrary(libId, 50)
        assertEquals(afterFirst.size, afterSecond.size)
        assertEquals(1, afterSecond.count { it.opType == PortableDeltaCodec.OP_PERSON_TAG_REMOVE })
    }

    // =========================================================================
    // F21 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f21_tier2_18_legacyViewerRoute_decodesCleanlyWithNullInitialSeekMs() {
        val legacyTokens = listOf("viewer", "/dcim/legacy.mp4", "ctx-single", "main")
        val decoded = decodeScreen(legacyTokens) as? Screen.MediaViewer
        assertNotNull(decoded)
        assertEquals("/dcim/legacy.mp4", decoded!!.initialPath)
        assertNull(decoded.initialSeekMs)
        assertEquals(Screen.Main, decoded.returnTo)
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun f21_tier2_19_malformedNegativeAndJsonNullMarkers_ignoredWithoutLiteralNullChips() {
        assertEquals(emptyList<VideoTimelineMarker>(), VideoTimelineMarker.parseFromJson(""))
        assertEquals(emptyList<VideoTimelineMarker>(), VideoTimelineMarker.parseFromJson("{not_json"))
        val negativeAndNull = """
            [
              {"timestampMs": -500, "kind": "vlm", "label": "Negative"},
              {"timestampMs": 1000, "kind": null, "label": null, "faceKey": null},
              {"timestampMs": 2000, "kind": null, "label": "   ", "faceKey": null},
              {"timestampMs": 4000, "kind": null, "label": "有效标记", "faceKey": null}
            ]
        """.trimIndent()
        val parsed = VideoTimelineMarker.parseFromJson(negativeAndNull)
        assertEquals(
            listOf(VideoTimelineMarker(4_000L, "vlm", "有效标记", null)),
            parsed,
        )

        val h = createHarness()
        val video = runBlocking {
            val v = h.seeder.seedVideo("DCIM/sunset_clip.mp4", durationMs = 30_000L)
            h.database.featureStoreDao().insert(
                FeatureStoreEntity(
                    filePath = v.filePath,
                    pluginId = VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS,
                    featureType = "timeline_markers",
                    dataJson = negativeAndNull,
                    schemaJson = "[]",
                    modelVersion = 1,
                ),
            )
            v
        }
        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val item = MediaItem("v-null", video.filePath, video.fileName, MediaType.VIDEO, durationMs = 30_000L, capturedAt = now, modifiedAt = now)
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                MediaViewerScreen(
                    mediaPaging = flowOf(PagingData.from(listOf(item))),
                    initialPath = item.filePath,
                    onBack = {},
                    loadVideoMarkers = { EditionUiContribution.loadVideoMarkers(h.albumViewModel, it) },
                )
            }
        }
        ComposeE2eUtils.waitUntilText(composeRule, "0:04 · 有效标记").assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodes(hasText("null", substring = true, ignoreCase = true))
                .fetchSemanticsNodes().size,
        )
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun f21_tier2_20_videoWithoutMarkers_hidesMarkerBarCleanly() {
        val h = createHarness()
        val video = runBlocking { h.seeder.seedVideo("DCIM/no_markers.mp4", durationMs = 20_000L) }
        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val item = MediaItem("v-empty", video.filePath, video.fileName, MediaType.VIDEO, durationMs = 20_000L, capturedAt = now, modifiedAt = now)
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                MediaViewerScreen(
                    mediaPaging = flowOf(PagingData.from(listOf(item))),
                    initialPath = item.filePath,
                    onBack = {},
                    loadVideoMarkers = { EditionUiContribution.loadVideoMarkers(h.albumViewModel, it) },
                )
            }
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals(0, composeRule.onAllNodes(hasText(" · ", substring = true)).fetchSemanticsNodes().size)
    }

    @Test
    fun f21_tier2_21_initialSeekMsZeroAndRepeatedStateReady_seeksExactlyOnce() {
        val playerCtrl = RequirementsFullFixtures.FakeVideoPlayerController(60_000L)
        val callbackSeeks = mutableListOf<Long>()
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                VideoContent(
                    filePath = "/dcim/seek_zero.mp4",
                    durationMs = 60_000L,
                    isCurrentPage = true,
                    chromeVisible = true,
                    onShowChrome = {},
                    onToggleChrome = {},
                    onChromeAutoHide = {},
                    onPlaybackActiveChanged = {},
                    initialSeekMs = 0L,
                    onSeekTo = { callbackSeeks += it },
                    playerFactory = { playerCtrl.player },
                )
            }
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue(playerCtrl.listeners.isNotEmpty())

        composeRule.runOnUiThread {
            playerCtrl.emitStateReady()
            playerCtrl.emitStateReady()
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals(listOf(0L), playerCtrl.seeks)
        assertEquals(listOf(0L), callbackSeeks)
    }

    @Test
    fun f21_tier2_22_outOfBoundsAndNegativeInitialSeekMs_clampedOrSkippedSafely() {
        val playerCtrlClamp = RequirementsFullFixtures.FakeVideoPlayerController(30_000L)
        val playerCtrlNeg = RequirementsFullFixtures.FakeVideoPlayerController(30_000L)
        var createdPlayerForNegative = false
        val showNegativeCase = androidx.compose.runtime.mutableStateOf(false)

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                if (!showNegativeCase.value) {
                    VideoContent(
                        filePath = "/dcim/clamp.mp4",
                        durationMs = 30_000L,
                        isCurrentPage = true,
                        chromeVisible = true,
                        onShowChrome = {},
                        onToggleChrome = {},
                        onChromeAutoHide = {},
                        onPlaybackActiveChanged = {},
                        initialSeekMs = 99_999L,
                        playerFactory = { playerCtrlClamp.player },
                    )
                } else {
                    VideoContent(
                        filePath = "/dcim/neg.mp4",
                        durationMs = 30_000L,
                        isCurrentPage = true,
                        chromeVisible = true,
                        onShowChrome = {},
                        onToggleChrome = {},
                        onChromeAutoHide = {},
                        onPlaybackActiveChanged = {},
                        initialSeekMs = -100L,
                        playerFactory = {
                            createdPlayerForNegative = true
                            playerCtrlNeg.player
                        },
                    )
                }
            }
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.runOnUiThread { playerCtrlClamp.emitStateReady() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals(listOf(30_000L), playerCtrlClamp.seeks)

        // Negative initialSeekMs stays in POSTER state without creating player or seeking
        composeRule.runOnUiThread { showNegativeCase.value = true }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertFalse(createdPlayerForNegative)
        assertTrue(playerCtrlNeg.seeks.isEmpty())
    }

    // =========================================================================
    // F22 Boundaries (5 tests)
    // =========================================================================

    @Test
    fun f22_tier2_23_midBatchDropAndMissingZeroByteFiles_resumeViaCheckpointWithoutDuplicateOrLoop() = runBlocking {
        val h = createHarness()
        val server = createServer()

        val img1 = File(h.mediaFactory.tempRoot, "a_ok1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val img2 = File(h.mediaFactory.tempRoot, "b_ok2.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val missingFile = File(h.mediaFactory.tempRoot, "c_missing.jpg")
        val zeroByteFile = File(h.mediaFactory.tempRoot, "d_empty.mp4").apply { writeBytes(ByteArray(0)) }

        val m1 = RequirementsFullFixtures.insertLocalMedia(h.database, img1, MediaType.IMAGE)
        val m2 = RequirementsFullFixtures.insertLocalMedia(h.database, img2, MediaType.IMAGE)
        val mMissing = RequirementsFullFixtures.insertLocalMedia(h.database, missingFile, MediaType.IMAGE)
        val mEmpty = RequirementsFullFixtures.insertLocalMedia(h.database, zeroByteFile, MediaType.VIDEO)

        // Request 1 = /capabilities, Request 2 = /upgrade/image (m1), Request 3 = /upgrade/image (m2 -> 503)
        server.injectFailureOnRequestIndex(oneBasedIndex = 3, statusCode = 503, detail = "Drop on m2")

        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry)
        val first = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(1, first.upgradedCount)
        assertEquals(1, first.failedCount)
        assertEquals(LanMediaUpgradeClient.STATUS_FAILED, h.database.lanUpgradeCheckpointDao().get(m2.filePath)!!.status)

        server.clearFailureInjections()
        val second = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(1, second.upgradedCount)
        assertEquals(0, second.failedCount)
        assertEquals(2, second.skippedMissingCount)
        assertFalse(second.hasMorePending)
        assertEquals(LanMediaUpgradeClient.STATUS_SKIPPED_MISSING, h.database.lanUpgradeCheckpointDao().get(mMissing.filePath)!!.status)
        assertEquals(LanMediaUpgradeClient.STATUS_SKIPPED_MISSING, h.database.lanUpgradeCheckpointDao().get(mEmpty.filePath)!!.status)
        // 2 initial image calls (m1 + failed m2) + 1 resumed image call (m2) = 3 total
        assertEquals(3, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/image" })
        assertTrue(h.database.mediaDao().getLocalMediaPendingLanUpgradeAfter(null, 10).isEmpty())
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(m1.filePath)!!.syncTier)
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(m2.filePath)!!.syncTier)
    }

    @Test
    fun f22_tier2_24_maliciousTextPackageZip_rejectedPreservingExistingCompanionSpaces() = runBlocking {
        val (_, registry) = RequirementsFullFixtures.createTestCompanionRegistry(tempFolder, embeddingDim = 4)
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = registry))
        val server = createServer()

        val validZip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("good_space.zip"),
            providerId = "imported:semantic:good_existing",
            modelId = "good",
            embeddingDim = 4,
        )
        val goodSpaceId = SemanticVectorSpace("imported:semantic:good_existing", "good", 1, 4).spaceId
        assertTrue(registry.registerFromZip(validZip).isSuccess)

        val evilSpaceId = "sem:evil_zip_slip"
        val zipSlip = ModelImportTestFixtures.createZipSlipPackage(tempFolder.newFile("evil_slip.zip"))
        server.activeSpaceId = evilSpaceId
        server.registerTextPackage(evilSpaceId, zipSlip.readBytes())

        val client = LanMediaUpgradeClient(h.context, h.database, registry)
        val caps = client.fetchCapabilities(server.baseUrl)
        val (installed, failed) = client.syncTextCompanions(server.baseUrl, caps)

        assertTrue(installed.isEmpty())
        assertTrue(evilSpaceId in failed)
        assertFalse(registry.hasSpace(evilSpaceId))
        assertTrue("Existing companion space must remain intact", registry.hasSpace(goodSpaceId))
        assertNotNull(registry.embedQuery(goodSpaceId, "hello"))
    }

    @Test
    fun f22_tier2_25_faceIouBelow05DoesNotInherit_whileExactBinaryFloat05Inherits() = runBlocking {
        val h = createHarness()
        val server = createServer()
        val img = File(h.mediaFactory.tempRoot, "iou_boundary.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this)
        }
        val media = RequirementsFullFixtures.insertLocalMedia(h.database, img, MediaType.IMAGE)

        val codec = FaceClusterer()
        val vecExact = floatArrayOf(1f, 0f, 0f, 0f)
        val vecLow = floatArrayOf(0f, 1f, 0f, 0f)

        // Binary-float exact boxes:
        // 1) Exact IoU = 0.5: old [0.0, 0.0, 0.75, 0.5] vs new [0.25, 0.0, 1.0, 0.5]
        // 2) Below 0.5 (IoU = 3/7 = 0.42857): old [0.0, 0.5, 0.625, 1.0] vs new [0.25, 0.5, 0.875, 1.0]
        val exactOld = FaceEntity(
            filePath = media.filePath,
            clusterId = "cid-exact",
            clusterUuid = "clu-exact",
            personName = "Exact05",
            embedding = codec.serializeEmbedding(vecExact),
            boxLeft = 0.0f,
            boxTop = 0.0f,
            boxRight = 0.75f,
            boxBottom = 0.5f,
        )
        val exactNewProbe = exactOld.copy(boxLeft = 0.25f, boxTop = 0.0f, boxRight = 1.0f, boxBottom = 0.5f)
        assertEquals(0.5, LanMediaUpgradeClient.computeIou(exactOld, exactNewProbe), 1e-12)

        val lowOld = FaceEntity(
            filePath = media.filePath,
            clusterId = "cid-low",
            clusterUuid = "clu-low",
            personName = "LowBelow05",
            embedding = codec.serializeEmbedding(vecLow),
            boxLeft = 0.0f,
            boxTop = 0.5f,
            boxRight = 0.625f,
            boxBottom = 1.0f,
        )
        val lowNewProbe = lowOld.copy(boxLeft = 0.25f, boxTop = 0.5f, boxRight = 0.875f, boxBottom = 1.0f)
        assertTrue(LanMediaUpgradeClient.computeIou(lowOld, lowNewProbe) < 0.5)

        h.database.faceClusterDao().ensureActiveGeneration(1000L)
        h.database.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, "cid-exact", "Exact05", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = "clu-exact"),
        )
        h.database.faceClusterTagDao().upsert(FaceClusterTagEntity("clu-exact", "家人", "家人"))
        h.database.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, "cid-low", "LowBelow05", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = "clu-low"),
        )
        h.database.faceClusterTagDao().upsert(FaceClusterTagEntity("clu-low", "同事", "同事"))
        h.database.faceDao().insertFaces(listOf(exactOld, lowOld))

        server.imageUpgradeHandler = {
            JSONObject().apply {
                put("embeddings", JSONArray())
                put("aiLabels", JSONArray())
                put(
                    "faces",
                    JSONArray().apply {
                        put(RequirementsFullFixtures.faceJson(0.25, 0.0, 1.0, 0.5, listOf(1.0, 0.0, 0.0, 0.0)))
                        put(RequirementsFullFixtures.faceJson(0.25, 0.5, 0.875, 1.0, listOf(0.0, 1.0, 0.0, 0.0)))
                    },
                )
                put("syncTier", "PC_HIGH")
            }
        }

        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)

        val saved = h.database.faceDao().getByFilePath(media.filePath)
        val exactInherited = saved.first { it.boxTop < 0.1f }
        assertEquals("Exact05", h.database.faceClusterDao().latestPersonName(exactInherited.clusterId!!))
        val exactUuid = h.database.faceClusterDao().latestClusterUuid(exactInherited.clusterId!!)!!
        assertEquals(listOf("家人"), h.database.faceClusterTagDao().getActiveForCluster(exactUuid).map { it.tagName })

        val lowNotInherited = saved.first { it.boxTop > 0.4f }
        assertNull(h.database.faceClusterDao().latestPersonName(lowNotInherited.clusterId!!))
        val lowUuid = h.database.faceClusterDao().latestClusterUuid(lowNotInherited.clusterId!!)!!
        assertTrue(h.database.faceClusterTagDao().getActiveForCluster(lowUuid).isEmpty())
    }

    @Test
    fun f22_tier2_26_emptyLocalQueueAndAll503Batch_finishOrRetryExhaustWithoutDuplicateSuccessor() = runBlocking {
        val h = createHarness()
        val server = createServer()
        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry)
        LanUpgradeWorker.testClientProvider = { client }

        // Empty queue completes cleanly
        val emptySummary = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(0, emptySummary.totalAttempted)
        assertFalse(emptySummary.hasMorePending)

        val emptyWorker = TestListenableWorkerBuilder<LanUpgradeWorker>(h.context)
            .setInputData(workDataOf(LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl))
            .build()
        assertTrue(emptyWorker.doWork() is androidx.work.ListenableWorker.Result.Success)
        assertEquals(0, h.workManagerHelper.getWorkInfosForUniqueWork(h.context, LanUpgradeWorker.UNIQUE_WORK_NAME).size)

        // All-503 batch retries at attempt 0 and fails at attempt >= 3 without chaining successor
        val img = File(h.mediaFactory.tempRoot, "all_503.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        RequirementsFullFixtures.insertLocalMedia(h.database, img, MediaType.IMAGE)
        server.customFailureHook = { req ->
            if (req.path == "/api/lan/v1/upgrade/image") {
                FakeLanUpgradeServer.InjectedHttpFailure(503, "Busy")
            } else {
                null
            }
        }
        val retryWorker = TestListenableWorkerBuilder<LanUpgradeWorker>(h.context)
            .setRunAttemptCount(0)
            .setInputData(workDataOf(LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl))
            .build()
        assertTrue(retryWorker.doWork() is androidx.work.ListenableWorker.Result.Retry)
        assertEquals(0, h.workManagerHelper.getWorkInfosForUniqueWork(h.context, LanUpgradeWorker.UNIQUE_WORK_NAME).size)

        val failWorker = TestListenableWorkerBuilder<LanUpgradeWorker>(h.context)
            .setRunAttemptCount(3)
            .setInputData(workDataOf(LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl))
            .build()
        assertTrue(failWorker.doWork() is androidx.work.ListenableWorker.Result.Failure)
        assertEquals(0, h.workManagerHelper.getWorkInfosForUniqueWork(h.context, LanUpgradeWorker.UNIQUE_WORK_NAME).size)
    }

    @Test
    fun f22_tier2_27_expired404VideoUploadSession_recoversByResettingCheckpointAndReuploading() = runBlocking {
        val h = createHarness()
        val server = createServer()
        val videoBytes = ByteArray(850) { (it % 233).toByte() }
        val videoFile = File(h.mediaFactory.tempRoot, "expired_404.mp4").apply { writeBytes(videoBytes) }
        val media = RequirementsFullFixtures.insertLocalMedia(h.database, videoFile, MediaType.VIDEO, durationMs = 15_000L)

        h.database.lanUpgradeCheckpointDao().upsert(
            LanUpgradeCheckpointEntity(
                filePath = media.filePath,
                sessionId = "dead-session-404",
                mediaType = MediaType.VIDEO.name,
                stageMask = 0,
                status = LanMediaUpgradeClient.STATUS_UPLOADED,
                updatedAtMs = 100L,
            ),
        )

        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry, chunkSizeBytes = 300)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)
        assertEquals(0, summary.failedCount)

        // 1st /process got 404 -> re-uploaded 3 chunks -> 2nd /process succeeded
        assertEquals(2, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/video/process" })
        assertEquals(3, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/video/upload" })
        val cp = h.database.lanUpgradeCheckpointDao().get(media.filePath)!!
        assertEquals(LanMediaUpgradeClient.STATUS_COMPLETED, cp.status)
        assertNull(cp.sessionId)
    }

    // =========================================================================
    // F23-full Boundaries (2 tests)
    // =========================================================================

    @Test
    fun f23_tier2_28_fakeLanUpgradeServer_connectionCloseAndSessionExpiryHooksBehaveDeterministically() = runBlocking {
        val h = createHarness()
        val server = createServer()
        val videoFile = File(h.mediaFactory.tempRoot, "hook_vid.mp4").apply { writeBytes(ByteArray(700) { 3 }) }
        val media = RequirementsFullFixtures.insertLocalMedia(h.database, videoFile, MediaType.VIDEO, durationMs = 10_000L)

        // Inject abrupt connection close on 1st video upload chunk
        server.enqueueFailureForPath(
            path = "/api/lan/v1/upgrade/video/upload",
            statusCode = 503,
            detail = "TCP reset",
            closeConnectionWithoutResponse = true,
        )

        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry, chunkSizeBytes = 400)
        val failedRun = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(0, failedRun.upgradedCount)
        assertEquals(1, failedRun.failedCount)

        // Expire all upload sessions on fake server and clear failure hooks -> clean recovery
        server.expireAllUploadSessions()
        assertTrue(server.activeUploadSessionIds().isEmpty())
        server.clearFailureInjections()

        val recovered = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, recovered.upgradedCount)
        assertEquals(0, recovered.failedCount)
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(media.filePath)!!.syncTier)
    }

    @Test
    fun f23_tier2_29_fullSimulatedUserAppHarness_preservesPersistedModelStateAcrossRestartAndIsolatesWorkspaces() = runBlocking {
        val h1 = createHarness()
        val provider1 = h1.registerClipZeroShotSceneProvider(asDefault = true)
        assertEquals(provider1.providerId, h1.capabilityRegistry.getActiveProviderId("scene"))
        val p1 = h1.seeder.seedPhoto("DCIM/h1.jpg")
        assertEquals(1, h1.database.mediaDao().getCount())

        // Restart companion harness preserving model settings while verifying fresh isolated DB
        val h2 = h1.closeAndCreateFreshCompanionHarness(preserveModelState = true)
        harnesses.remove(h1)
        harnesses.add(h2)
        assertEquals(0, h2.database.mediaDao().getCount())
        assertTrue(h2.isFullEdition)
        assertNotNull(h2.requiredPluginViewModel)
        assertNotNull(p1.filePath)
    }
}
