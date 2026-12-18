package com.renyxin.localalbum.core.search

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelManifest
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ImportedSlotContract
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportUnitTestFixtures
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionLookup
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionSpaceInfo
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedClipSemanticProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxRunResult
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxSessionFactory
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxSessionHandle
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedOnnxTensorInput
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentSearchRow
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.SemanticSearchState
import com.renyxin.localalbum.data.repo.SettingsRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class MultiSpaceRrfAndVideoSearchTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        CompactQuantizedVectorIndex.invalidate()
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        CompactQuantizedVectorIndex.invalidate()
        db.close()
    }

    @Test
    fun `multiSpaceRrf fuses eva02 and siglip2 without cross-space cache thrash`() = runTest {
        val evaProvider = object : SemanticEmbedProvider {
            override val providerId = "builtin:eva02_clip"
            override val modelId = "eva02-clip-b16-224"
            override val modelVersion = 1
            override val displayName = "EVA02"
            override val embeddingDim = 2
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = floatArrayOf(1f, 0f)
            override suspend fun embedText(query: String) = floatArrayOf(1f, 0f)
            override suspend fun release() {}
        }
        val evaSpaceId = SemanticVectorSpace.from(evaProvider).spaceId
        val siglipSpaceId = SemanticVectorSpace(
            providerId = "imported:semantic:siglip2",
            modelId = "siglip2-base",
            modelVersion = 1,
            dimension = 2,
        ).spaceId

        // Incompatible cosine ranges: EVA02 ~0.18 vs SigLIP2 ~0.85
        val rows = listOf(
            MediaEmbedding(
                filePath = "/photos/eva_top.jpg",
                embedding = "",
                spaceId = evaSpaceId,
                providerId = evaProvider.providerId,
                modelId = evaProvider.modelId,
                modelVersion = evaProvider.modelVersion,
                dimension = 2,
                embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.18f, 0.9836f)),
            ),
            MediaEmbedding(
                filePath = "/photos/both_hit.jpg",
                embedding = "",
                spaceId = evaSpaceId,
                providerId = evaProvider.providerId,
                modelId = evaProvider.modelId,
                modelVersion = evaProvider.modelVersion,
                dimension = 2,
                embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.14f, 0.9901f)),
            ),
            MediaEmbedding(
                filePath = "/photos/siglip_top.jpg",
                embedding = "",
                spaceId = siglipSpaceId,
                providerId = "imported:semantic:siglip2",
                modelId = "siglip2-base",
                modelVersion = 1,
                dimension = 2,
                embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.85f, 0.5268f)),
            ),
            MediaEmbedding(
                filePath = "/photos/both_hit.jpg",
                embedding = "",
                spaceId = siglipSpaceId,
                providerId = "imported:semantic:siglip2",
                modelId = "siglip2-base",
                modelVersion = 1,
                dimension = 2,
                embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.80f, 0.6000f)),
            ),
        )
        db.embeddingDao().insertEmbeddings(rows)

        val scanCountBySpace = LinkedHashMap<String, Int>()
        val spyEmbeddingDao = object : EmbeddingDao by db.embeddingDao() {
            override suspend fun getPagedAfterInSpace(
                spaceId: String,
                afterPath: String?,
                limit: Int,
            ): List<MediaEmbedding> {
                scanCountBySpace[spaceId] = (scanCountBySpace[spaceId] ?: 0) + 1
                return db.embeddingDao().getPagedAfterInSpace(spaceId, afterPath, limit)
            }
        }

        val companionLookup = object : TextCompanionLookup {
            override fun activeCompanionSpaces(): List<TextCompanionSpaceInfo> = listOf(
                TextCompanionSpaceInfo(
                    spaceId = siglipSpaceId,
                    providerId = "imported:semantic:siglip2",
                    modelId = "siglip2-base",
                    modelVersion = 1,
                    displayName = "SigLIP2",
                    embeddingDim = 2,
                    skipEnglishTranslation = true,
                    tokenizerType = "sentencepiece",
                ),
            )

            override suspend fun embedQuery(spaceId: String, query: String): FloatArray? =
                if (spaceId == siglipSpaceId) floatArrayOf(1f, 0f) else null

            override fun trimMemory(level: Int) = Unit
        }

        val searcher = SemanticSearcher(
            provider = evaProvider,
            embeddingDao = spyEmbeddingDao,
            semanticDao = db.semanticDao(),
            textCompanionLookup = companionLookup,
        )

        val pass1 = searcher.searchMultiSpace(
            query = "sunset",
            activeSpaces = listOf(evaSpaceId, siglipSpaceId),
            topK = 10,
            minSimilarity = 0.05f,
        )
        assertEquals(1, scanCountBySpace[evaSpaceId])
        assertEquals(1, scanCountBySpace[siglipSpaceId])
        assertEquals("/photos/eva_top.jpg", pass1[evaSpaceId]?.firstOrNull()?.filePath)
        assertEquals("/photos/siglip_top.jpg", pass1[siglipSpaceId]?.firstOrNull()?.filePath)

        // Second alternating multi-space query must hit per-DAO LRU(3) with zero extra DB scans
        val pass2 = searcher.searchMultiSpace(
            query = "sunset",
            activeSpaces = listOf(evaSpaceId, siglipSpaceId),
            topK = 10,
            minSimilarity = 0.05f,
        )
        assertEquals(1, scanCountBySpace[evaSpaceId])
        assertEquals(1, scanCountBySpace[siglipSpaceId])

        // Invalidating siglipSpaceId only must NOT invalidate evaSpaceId
        CompactQuantizedVectorIndex.invalidate(siglipSpaceId)
        searcher.searchMultiSpace(
            query = "sunset",
            activeSpaces = listOf(evaSpaceId, siglipSpaceId),
            topK = 10,
            minSimilarity = 0.05f,
        )
        assertEquals(1, scanCountBySpace[evaSpaceId])
        assertEquals(2, scanCountBySpace[siglipSpaceId])

        // RRF fuses rank positions: both_hit (#2 in both = 2/(60+2)) beats single-space #1 (1/(60+1))
        val fused = HybridSearchRanker.fuseMultiSpaceResults(
            semanticLists = listOf(pass2.getValue(evaSpaceId), pass2.getValue(siglipSpaceId)),
            keywordPaths = emptyList(),
            k = 60,
        )
        assertEquals("/photos/both_hit.jpg", fused.first().filePath)
    }

    @Test
    fun `videoSegmentMaxPooling returns highest segment similarity per video and excludes offline`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val evaProvider = object : SemanticEmbedProvider {
            override val providerId = "builtin:eva02_clip"
            override val modelId = "eva02-clip-b16-224"
            override val modelVersion = 1
            override val displayName = "EVA02"
            override val embeddingDim = 2
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = floatArrayOf(1f, 0f)
            override suspend fun embedText(query: String) = floatArrayOf(1f, 0f)
            override suspend fun release() {}
        }
        val spaceId = SemanticVectorSpace.from(evaProvider).spaceId

        val videoPath = "ext://lib-v1/trip.mp4"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = videoPath,
                    fileName = "trip.mp4",
                    parentPath = "ext://lib-v1",
                    mediaType = MediaType.VIDEO,
                    fileSize = 1024L,
                    capturedAtMs = 5_000L,
                    modifiedAtMs = 5_000L,
                    libraryId = "lib-v1",
                    relativePath = "trip.mp4",
                    mediaKey = "mk-trip-1",
                    isOnline = true,
                ),
            ),
        )
        db.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(
                    filePath = videoPath,
                    spaceId = spaceId,
                    segmentIndex = 0,
                    startMs = 0L,
                    endMs = 5_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.05f, 0.9987f)),
                    dimension = 2,
                ),
                VideoSegmentEmbeddingEntity(
                    filePath = videoPath,
                    spaceId = spaceId,
                    segmentIndex = 1,
                    startMs = 15_000L,
                    endMs = 20_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.72f, 0.6939f)),
                    dimension = 2,
                ),
                VideoSegmentEmbeddingEntity(
                    filePath = videoPath,
                    spaceId = spaceId,
                    segmentIndex = 2,
                    startMs = 30_000L,
                    endMs = 35_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.12f, 0.9927f)),
                    dimension = 2,
                ),
            ),
        )

        // Direct VectorIndex test with pageSize = 2 (straddling segment 1 and segment 2 across page boundary)
        val exactIndex = ExactPagedVectorIndex(
            embeddingDao = db.embeddingDao(),
            pageSize = 2,
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = { a, b ->
                var dot = 0.0
                for (i in a.indices) dot += a[i] * b[i]
                dot.toFloat()
            },
            videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
        )
        val compactIndex = CompactQuantizedVectorIndex(
            embeddingDao = db.embeddingDao(),
            fallback = exactIndex,
            pageSize = 2,
            videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
        )

        val exactRes = exactIndex.search(spaceId, floatArrayOf(1f, 0f), topK = 10, minSimilarity = 0.10f)
        assertEquals(1, exactRes.results.size)
        assertEquals(videoPath, exactRes.results[0].filePath)
        assertEquals(0.72f, exactRes.results[0].similarity, 0.02f)
        assertEquals(15_000L, exactRes.results[0].bestSegmentStartMs)

        // Even with 0 rows in media_embeddings, CompactQuantizedVectorIndex must NOT return early
        val compactRes = compactIndex.search(spaceId, floatArrayOf(1f, 0f), topK = 10, minSimilarity = 0.10f)
        assertEquals(1, compactRes.results.size)
        assertEquals(0.72f, compactRes.results[0].similarity, 0.02f)
        assertEquals(15_000L, compactRes.results[0].bestSegmentStartMs)

        // End-to-end AlbumRepository.semanticSearch propagates initialSeekMs = 15_000L
        val settingsRepo = SettingsRepository(SettingsStore(context)) { _ -> }
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            embeddingDao = db.embeddingDao(),
            semanticSearchEnabled = true,
            semanticProviderFactory = { evaProvider },
            context = context,
        )
        repo.semanticSearch("trip")
        val onlineResults = repo.semanticSearchResults.value
        assertEquals(1, onlineResults.size)
        assertEquals(videoPath, onlineResults[0].mediaItem.filePath)
        assertEquals(15_000L, onlineResults[0].initialSeekMs)

        // Offline volume hides video segment results
        db.mediaDao().setVolumeOnlineState("lib-v1", online = false)
        val offlineRes = compactIndex.search(spaceId, floatArrayOf(1f, 0f), topK = 10, minSimilarity = 0.10f)
        assertTrue(offlineRes.results.isEmpty())

        repo.semanticSearch("trip")
        assertTrue(repo.semanticSearchResults.value.isEmpty())
    }

    @Test
    fun `skipEnglishTranslation bypasses BilingualQueryBridge for multilingual encoder`() = runTest {
        val dir = tempFolder.newFolder("multilingual_clip")
        File(dir, "visual.onnx").writeBytes(byteArrayOf(1))
        File(dir, "text.onnx").writeBytes(byteArrayOf(2))
        File(dir, "vocab.json").writeText(ModelImportUnitTestFixtures.minimalClipVocabJson(), StandardCharsets.UTF_8)
        File(dir, "merges.txt").writeText(ModelImportUnitTestFixtures.minimalClipMergesTxt(), StandardCharsets.UTF_8)

        fun buildRecord(skip: Boolean): ImportedModelRecord = ImportedModelRecord(
            providerId = "imported:semantic:multi_${skip}",
            slotId = "semantic",
            modelId = "multi-clip",
            displayName = "Multi CLIP",
            modelVersion = 1,
            architectureFamily = "clip_dual_encoder_onnx",
            runtime = "onnx",
            storageDirPath = dir.absolutePath,
            importedAtMs = 1L,
            totalBytes = 100L,
            manifest = ImportedModelManifest(
                schemaVersion = 2,
                slotId = "semantic",
                architectureFamily = "clip_dual_encoder_onnx",
                providerId = "imported:semantic:multi_${skip}",
                modelId = "multi-clip",
                displayName = "Multi CLIP",
                modelVersion = 1,
                runtime = "onnx",
                description = null,
                files = mapOf(
                    "visualModel" to "visual.onnx",
                    "textModel" to "text.onnx",
                    "vocab" to "vocab.json",
                    "merges" to "merges.txt",
                ),
                contract = ImportedSlotContract.SemanticClipContract(
                    imageSize = 224,
                    contextLength = 16,
                    embeddingDim = 2,
                    skipEnglishTranslation = skip,
                ),
            ),
        )

        val capturedIdsBySkip = LinkedHashMap<Boolean, LongArray>()
        for (skip in listOf(true, false)) {
            val fakeFactory = object : ImportedOnnxSessionFactory {
                override fun createSession(
                    cacheKey: String,
                    modelFile: File,
                    disableXnnpack: Boolean,
                    intraOpThreads: Int,
                ): ImportedOnnxSessionHandle = object : ImportedOnnxSessionHandle {
                    override val inputNames = setOf("text")
                    override fun inputDataType(inputName: String) = TensorDataType.INT64
                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                        val tensor = inputs.values.first() as ImportedOnnxTensorInput.Int64Tensor
                        val buf = tensor.buffer.duplicate()
                        val arr = LongArray(buf.remaining())
                        buf.get(arr)
                        capturedIdsBySkip[skip] = arr
                        return object : ImportedOnnxRunResult {
                            override val outputs = mapOf("out" to arrayOf(floatArrayOf(1f, 0f)))
                            override val firstOutputValue = arrayOf(floatArrayOf(1f, 0f))
                            override fun close() {}
                        }
                    }

                    override fun close() {}
                }
            }
            val provider = ImportedClipSemanticProvider(
                record = buildRecord(skip),
                sessionFactory = fakeFactory,
                bitmapDecoder = { _, _ -> null },
            )
            assertEquals(skip, provider.skipEnglishTranslation)
            provider.embedText("猫")
            provider.release()
        }

        // With skip=true, "猫" bypasses BilingualQueryBridge (does NOT translate to "cat" = vocab id 3);
        // with skip=false, BilingualQueryBridge translates "猫" -> "cat" -> vocab id 3.
        assertTrue(3L !in capturedIdsBySkip.getValue(true).toList())
        assertTrue(3L in capturedIdsBySkip.getValue(false).toList())

        // Verify SemanticSearcher.searchMultiSpace honors skipEnglishTranslation for companion spaces
        val seenQueries = LinkedHashMap<String, String>()
        val spaceSkipTrue = "sem:companion_skip_true"
        val spaceSkipFalse = "sem:companion_skip_false"
        val primaryProvider = object : SemanticEmbedProvider {
            override val providerId = "builtin:eva02_clip"
            override val modelId = "eva02"
            override val modelVersion = 1
            override val displayName = "EVA02"
            override val embeddingDim = 2
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = floatArrayOf(1f, 0f)
            override suspend fun embedText(query: String) = floatArrayOf(1f, 0f)
            override suspend fun release() {}
        }
        val companionLookup = object : TextCompanionLookup {
            override fun activeCompanionSpaces() = listOf(
                TextCompanionSpaceInfo(spaceSkipTrue, "p1", "m1", 1, "SkipTrue", 2, skipEnglishTranslation = true, "sentencepiece"),
                TextCompanionSpaceInfo(spaceSkipFalse, "p2", "m2", 1, "SkipFalse", 2, skipEnglishTranslation = false, "sentencepiece"),
            )

            override suspend fun embedQuery(spaceId: String, query: String): FloatArray {
                seenQueries[spaceId] = query
                return floatArrayOf(1f, 0f)
            }

            override fun trimMemory(level: Int) = Unit
        }
        val searcher = SemanticSearcher(
            provider = primaryProvider,
            embeddingDao = db.embeddingDao(),
            textCompanionLookup = companionLookup,
        )
        searcher.searchMultiSpace(
            query = "海边日落",
            activeSpaces = listOf(spaceSkipTrue, spaceSkipFalse),
        )
        assertEquals("海边日落", seenQueries[spaceSkipTrue])
        assertEquals(BilingualQueryBridge.toClipPrompt("海边日落"), seenQueries[spaceSkipFalse])
    }

    @Test
    fun `fuseMultiSpaceResults selects bestTimestampMs using deduplicated rank`() {
        val listA = listOf(
            SemanticSearcher.SearchResult("/photos/dup.mp4", similarity = 0.95f, matchedTimestampMs = 1_000L),
            SemanticSearcher.SearchResult("/photos/dup.mp4", similarity = 0.90f, matchedTimestampMs = 2_000L),
            // Raw index 2, but deduplicated rank is 1!
            SemanticSearcher.SearchResult("/photos/target.mp4", similarity = 0.70f, matchedTimestampMs = 11_000L),
        )
        val listB = listOf(
            SemanticSearcher.SearchResult("/photos/other1.mp4", similarity = 0.92f, matchedTimestampMs = 3_000L),
            SemanticSearcher.SearchResult("/photos/other2.mp4", similarity = 0.88f, matchedTimestampMs = 4_000L),
            // Raw index 2 and deduplicated rank 2; higher raw similarity than listA, but worse deduplicated rank (2 > 1).
            SemanticSearcher.SearchResult("/photos/target.mp4", similarity = 0.85f, matchedTimestampMs = 22_000L),
        )

        val fused = HybridSearchRanker.fuseMultiSpaceResults(
            semanticLists = listOf(listA, listB),
            keywordPaths = emptyList(),
            k = 60,
        )
        val targetHit = fused.first { it.filePath == "/photos/target.mp4" }
        assertEquals(11_000L, targetHit.bestTimestampMs)
    }

    @Test
    fun `compactQuantizedVectorIndex returns empty on zero-norm query regardless of dbCount and findSimilarMedia filters offline`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val evaProvider = object : SemanticEmbedProvider {
            override val providerId = "builtin:eva02_clip"
            override val modelId = "eva02-clip-b16-224"
            override val modelVersion = 1
            override val displayName = "EVA02"
            override val embeddingDim = 2
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = floatArrayOf(1f, 0f)
            override suspend fun embedText(query: String) = floatArrayOf(1f, 0f)
            override suspend fun release() {}
        }
        val spaceId = SemanticVectorSpace.from(evaProvider).spaceId

        val anchorPath = "/local/anchor.jpg"
        val onlineMatchPath = "/local/online_match.jpg"
        val offlineMatchPath = "ext://lib-off/offline_match.jpg"

        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = anchorPath,
                    fileName = "anchor.jpg",
                    parentPath = "/local",
                    mediaType = MediaType.IMAGE,
                    fileSize = 100L,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    isOnline = true,
                ),
                MediaEntity(
                    filePath = onlineMatchPath,
                    fileName = "online_match.jpg",
                    parentPath = "/local",
                    mediaType = MediaType.IMAGE,
                    fileSize = 100L,
                    capturedAtMs = 2_000L,
                    modifiedAtMs = 2_000L,
                    isOnline = true,
                ),
                MediaEntity(
                    filePath = offlineMatchPath,
                    fileName = "offline_match.jpg",
                    parentPath = "ext://lib-off",
                    mediaType = MediaType.IMAGE,
                    fileSize = 100L,
                    capturedAtMs = 3_000L,
                    modifiedAtMs = 3_000L,
                    libraryId = "lib-off",
                    relativePath = "offline_match.jpg",
                    mediaKey = "mk-off",
                    isOnline = false,
                ),
            ),
        )
        db.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(
                    filePath = "/local/video.mp4",
                    spaceId = spaceId,
                    segmentIndex = 0,
                    startMs = 5_000L,
                    endMs = 10_000L,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(1f, 0f)),
                    dimension = 2,
                ),
            ),
        )

        val exactIndex = ExactPagedVectorIndex(
            embeddingDao = db.embeddingDao(),
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = ::cosineSimilarityUnitSafe,
            videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
        )
        val compactIndex = CompactQuantizedVectorIndex(
            embeddingDao = db.embeddingDao(),
            fallback = exactIndex,
            videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
        )

        // 1. dbCount == 0 + zero-norm query with minSimilarity = 0f -> emptyList(), scannedCount = 0
        val emptyZeroQuery = compactIndex.search(spaceId, floatArrayOf(0f, 0f), topK = 10, minSimilarity = 0f)
        assertTrue(emptyZeroQuery.results.isEmpty())
        assertEquals(0, emptyZeroQuery.scannedCount)

        // 2. dbCount > 0 + zero-norm query with minSimilarity = 0f -> identical emptyList(), scannedCount = 0
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(
                    filePath = anchorPath,
                    embedding = "",
                    spaceId = spaceId,
                    providerId = evaProvider.providerId,
                    modelId = evaProvider.modelId,
                    modelVersion = evaProvider.modelVersion,
                    dimension = 2,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(1f, 0f)),
                ),
                MediaEmbedding(
                    filePath = onlineMatchPath,
                    embedding = "",
                    spaceId = spaceId,
                    providerId = evaProvider.providerId,
                    modelId = evaProvider.modelId,
                    modelVersion = evaProvider.modelVersion,
                    dimension = 2,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.9f, 0.4359f)),
                ),
                MediaEmbedding(
                    filePath = offlineMatchPath,
                    embedding = "",
                    spaceId = spaceId,
                    providerId = evaProvider.providerId,
                    modelId = evaProvider.modelId,
                    modelVersion = evaProvider.modelVersion,
                    dimension = 2,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(unitVec(0.95f, 0.3122f)),
                ),
            ),
        )
        CompactQuantizedVectorIndex.invalidate(spaceId)
        val nonEmptyZeroQuery = compactIndex.search(spaceId, floatArrayOf(0f, 0f), topK = 10, minSimilarity = 0f)
        assertTrue(nonEmptyZeroQuery.results.isEmpty())
        assertEquals(0, nonEmptyZeroQuery.scannedCount)

        // 3. AlbumRepository.findSimilarMedia must exclude offline media (isOnline = false)
        val settingsRepo = SettingsRepository(SettingsStore(context)) { _ -> }
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            embeddingDao = db.embeddingDao(),
            semanticSearchEnabled = true,
            semanticProviderFactory = { evaProvider },
            context = context,
        )
        val similar = repo.findSimilarMedia(anchorPath, topK = 10)
        assertEquals(listOf(onlineMatchPath), similar.map { it.filePath })
    }

    @Test
    fun `compact index caches video segment matrix and invalidates on offline toggle and invalidate call`() = runTest {
        val spaceId = "sem:video_cache_space"
        val v1Path = "/storage/emulated/0/DCIM/v_cache_1.mp4"
        val v2Path = "/storage/emulated/0/DCIM/v_cache_2.mp4"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = v1Path,
                    fileName = "v_cache_1.mp4",
                    parentPath = "/storage/emulated/0/DCIM",
                    mediaType = MediaType.VIDEO,
                    fileSize = 4096L,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    isOnline = true,
                ),
                MediaEntity(
                    filePath = v2Path,
                    fileName = "v_cache_2.mp4",
                    parentPath = "/storage/emulated/0/DCIM",
                    mediaType = MediaType.VIDEO,
                    fileSize = 4096L,
                    capturedAtMs = 2_000L,
                    modifiedAtMs = 2_000L,
                    libraryId = "lib-vcache",
                    relativePath = "v_cache_2.mp4",
                    isOnline = true,
                ),
            ),
        )
        db.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(v1Path, spaceId, 0, 0L, 4_000L, EmbeddingCodec.encodeQuantized(unitVec(0.2f, 0.98f)), 2),
                VideoSegmentEmbeddingEntity(v1Path, spaceId, 1, 12_000L, 16_000L, EmbeddingCodec.encodeQuantized(unitVec(0.85f, 0.527f)), 2),
                VideoSegmentEmbeddingEntity(v2Path, spaceId, 0, 20_000L, 25_000L, EmbeddingCodec.encode(unitVec(0.95f, 0.312f)), 2, codecId = EmbeddingCodec.CODEC_ID),
            ),
        )

        var videoDbPageCalls = 0
        val spyVideoDao = object : VideoSegmentEmbeddingDao by db.videoSegmentEmbeddingDao() {
            override suspend fun getSearchRowsPagedAfterInSpace(
                spaceId: String,
                afterPath: String?,
                afterSegment: Int,
                limit: Int,
            ): List<VideoSegmentSearchRow> {
                videoDbPageCalls++
                return db.videoSegmentEmbeddingDao().getSearchRowsPagedAfterInSpace(spaceId, afterPath, afterSegment, limit)
            }
        }
        val exactIndex = ExactPagedVectorIndex(
            embeddingDao = db.embeddingDao(),
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = ::cosineSimilarityUnitSafe,
            videoSegmentEmbeddingDao = spyVideoDao,
        )
        val compactIndex = CompactQuantizedVectorIndex(
            embeddingDao = db.embeddingDao(),
            fallback = exactIndex,
            videoSegmentEmbeddingDao = spyVideoDao,
        )

        val res1 = compactIndex.search(spaceId, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.2f)
        assertEquals(1, videoDbPageCalls)
        assertEquals(listOf(v2Path, v1Path), res1.results.map { it.filePath })
        assertEquals(20_000L, res1.results[0].bestSegmentStartMs)
        assertEquals(12_000L, res1.results[1].bestSegmentStartMs)

        // Second query hits in-memory video matrix with 0 extra SQLite page reads
        val res2 = compactIndex.search(spaceId, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.2f)
        assertEquals(1, videoDbPageCalls)
        assertEquals(res1.results.map { it.filePath }, res2.results.map { it.filePath })

        // Toggling volume offline immediately excludes v2 without explicit invalidate()
        db.mediaDao().setVolumeOnlineState("lib-vcache", online = false)
        val resOffline = compactIndex.search(spaceId, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.2f)
        assertEquals(listOf(v1Path), resOffline.results.map { it.filePath })

        // Restore online + insert higher-scoring segment + invalidate -> rebuilt cleanly
        db.mediaDao().setVolumeOnlineState("lib-vcache", online = true)
        db.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(v1Path, spaceId, 2, 30_000L, 35_000L, EmbeddingCodec.encodeQuantized(unitVec(0.999f, 0.044f)), 2),
            ),
        )
        CompactQuantizedVectorIndex.invalidate(spaceId)
        val callsBeforeRebuild = videoDbPageCalls
        val resRebuilt = compactIndex.search(spaceId, floatArrayOf(1f, 0f), topK = 5, minSimilarity = 0.2f)
        assertTrue(videoDbPageCalls > callsBeforeRebuild)
        assertEquals(v1Path, resRebuilt.results.first().filePath)
        assertEquals(30_000L, resRebuilt.results.first().bestSegmentStartMs)
    }

    @Test
    fun `compact index Tier 2 streaming SQ8 fallback handles oversized images and video segments across pages`() = runTest {
        val spaceId = "sem:tier2_streaming_space"
        val photos = (1..4).map { i -> "/storage/emulated/0/DCIM/stream_p_$i.jpg" }
        val videos = (1..3).map { i -> "/storage/emulated/0/DCIM/stream_v_$i.mp4" }
        db.mediaDao().insertAll(
            photos.mapIndexed { idx, p ->
                MediaEntity(
                    filePath = p,
                    fileName = "stream_p_${idx + 1}.jpg",
                    parentPath = "/storage/emulated/0/DCIM",
                    mediaType = MediaType.IMAGE,
                    fileSize = 1024L,
                    capturedAtMs = 1_000L + idx,
                    modifiedAtMs = 1_000L + idx,
                    isOnline = true,
                )
            } + videos.mapIndexed { idx, v ->
                MediaEntity(
                    filePath = v,
                    fileName = "stream_v_${idx + 1}.mp4",
                    parentPath = "/storage/emulated/0/DCIM",
                    mediaType = MediaType.VIDEO,
                    fileSize = 2048L,
                    capturedAtMs = 2_000L + idx,
                    modifiedAtMs = 2_000L + idx,
                    isOnline = true,
                )
            },
        )
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(photos[0], "", 1, 100L, "p", EmbeddingCodec.encodeQuantized(unitVec(0.92f, 0.391f)), "p", "m", 2, spaceId),
                MediaEmbedding(photos[1], "", 1, 100L, "p", EmbeddingCodec.encodeQuantized(unitVec(0.40f, 0.916f)), "p", "m", 2, spaceId),
                MediaEmbedding(photos[2], "", 1, 100L, "p", EmbeddingCodec.encode(unitVec(0.80f, 0.600f)), "p", "m", 2, spaceId, codecId = EmbeddingCodec.CODEC_ID),
                MediaEmbedding(photos[3], "", 1, 100L, "p", EmbeddingCodec.encodeQuantized(unitVec(0.10f, 0.995f)), "p", "m", 2, spaceId),
            ),
        )
        db.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(videos[0], spaceId, 0, 1_000L, 4_000L, EmbeddingCodec.encodeQuantized(unitVec(0.30f, 0.954f)), 2),
                VideoSegmentEmbeddingEntity(videos[0], spaceId, 1, 9_000L, 12_000L, EmbeddingCodec.encodeQuantized(unitVec(0.98f, 0.199f)), 2),
                VideoSegmentEmbeddingEntity(videos[0], spaceId, 2, 15_000L, 18_000L, EmbeddingCodec.encodeQuantized(unitVec(0.50f, 0.866f)), 2),
                VideoSegmentEmbeddingEntity(videos[1], spaceId, 0, 5_000L, 9_000L, EmbeddingCodec.encodeQuantized(unitVec(0.86f, 0.510f)), 2),
                VideoSegmentEmbeddingEntity(videos[1], spaceId, 1, 14_000L, 18_000L, EmbeddingCodec.encodeQuantized(unitVec(0.20f, 0.980f)), 2),
                VideoSegmentEmbeddingEntity(videos[2], spaceId, 0, 22_000L, 26_000L, EmbeddingCodec.encodeQuantized(unitVec(0.65f, 0.760f)), 2),
                VideoSegmentEmbeddingEntity(videos[2], spaceId, 1, 28_000L, 32_000L, EmbeddingCodec.encodeQuantized(unitVec(0.60f, 0.800f)), 2),
            ),
        )

        val exactIndex = ExactPagedVectorIndex(
            embeddingDao = db.embeddingDao(),
            pageSize = 2,
            decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
            cosineSimilarity = ::cosineSimilarityUnitSafe,
            videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
        )
        // Force Tier 2 streaming SQ8 path via tiny vector & byte caps + pageSize=2
        val streamingCompactIndex = CompactQuantizedVectorIndex(
            embeddingDao = db.embeddingDao(),
            fallback = exactIndex,
            pageSize = 2,
            maxCachedVectors = 2,
            videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
            maxCachedVideoSegments = 2,
            maxImageMatrixBytes = 1L,
            maxVideoMatrixBytes = 1L,
        )

        val query = floatArrayOf(1f, 0f)
        val exactRes = exactIndex.search(spaceId, query, topK = 5, minSimilarity = 0.2f)
        val streamRes = streamingCompactIndex.search(spaceId, query, topK = 5, minSimilarity = 0.2f, excludedPath = null)
        assertEquals(exactRes.results.map { it.filePath }, streamRes.results.map { it.filePath })
        assertEquals(videos[0], streamRes.results.first().filePath)
        assertEquals(9_000L, streamRes.results.first().bestSegmentStartMs)

        // excludedPath suppresses matching anchor cleanly on Tier 2 streaming path too
        val excludedRes = streamingCompactIndex.search(spaceId, query, topK = 5, minSimilarity = 0.2f, excludedPath = videos[0])
        assertTrue(excludedRes.results.none { it.filePath == videos[0] })
        assertEquals(photos[0], excludedRes.results.first().filePath)
    }

    @Test
    fun `findSimilar searches companion space when active provider differs and fuses multi-space hits`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val builtInProvider = object : SemanticEmbedProvider {
            override val providerId = "model:eva02_clip"
            override val modelId = "eva02_clip_b16"
            override val modelVersion = 1
            override val displayName = "EVA02"
            override val embeddingDim = 2
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = unitVec(1f, 0f)
            override suspend fun embedText(query: String) = unitVec(1f, 0f)
            override suspend fun release() {}
        }
        val builtInSpaceId = SemanticVectorSpace.from(builtInProvider).spaceId
        val companionSpaceId = "pc:xlmr_vith14:v1:d2"

        val anchor = "/storage/emulated/0/DCIM/anchor.jpg"
        val matchComp = "/storage/emulated/0/DCIM/match_comp.jpg"
        val matchBoth = "/storage/emulated/0/DCIM/match_both.jpg"
        val farImg = "/storage/emulated/0/DCIM/far.jpg"
        db.mediaDao().insertAll(
            listOf(anchor, matchComp, matchBoth, farImg).mapIndexed { idx, path ->
                MediaEntity(
                    filePath = path,
                    fileName = File(path).name,
                    parentPath = "/storage/emulated/0/DCIM",
                    mediaType = MediaType.IMAGE,
                    fileSize = 2048L,
                    capturedAtMs = 1_000L + idx,
                    modifiedAtMs = 1_000L + idx,
                    isOnline = true,
                )
            },
        )
        // anchor + matchComp exist ONLY in PC Companion space (built-in space has 0 anchor embeddings)
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(anchor, "", 1, 100L, "pc", EmbeddingCodec.encodeQuantized(unitVec(1f, 0f)), "pc", "xlmr", 2, companionSpaceId),
                MediaEmbedding(matchComp, "", 1, 100L, "pc", EmbeddingCodec.encodeQuantized(unitVec(0.95f, 0.312f)), "pc", "xlmr", 2, companionSpaceId),
                MediaEmbedding(matchBoth, "", 1, 100L, "pc", EmbeddingCodec.encodeQuantized(unitVec(0.80f, 0.600f)), "pc", "xlmr", 2, companionSpaceId),
                MediaEmbedding(farImg, "", 1, 100L, "pc", EmbeddingCodec.encodeQuantized(unitVec(0f, 1f)), "pc", "xlmr", 2, companionSpaceId),
            ),
        )
        CompactQuantizedVectorIndex.invalidate()

        val settingsRepo = SettingsRepository(SettingsStore(context)) { _ -> }
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            embeddingDao = db.embeddingDao(),
            semanticSearchEnabled = true,
            semanticProviderFactory = { builtInProvider },
            context = context,
        )

        val compOnlySimilar = repo.findSimilarMedia(anchor, topK = 10)
        assertEquals(listOf(matchComp, matchBoth), compOnlySimilar.map { it.filePath })

        // Now also add anchor + matchBoth in builtInSpace -> multi-space RRF fusion ranks matchBoth (present in both spaces)
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(anchor, "", 1, 100L, "builtin", EmbeddingCodec.encodeQuantized(unitVec(1f, 0f)), "builtin", "eva", 2, builtInSpaceId),
                MediaEmbedding(matchBoth, "", 1, 100L, "builtin", EmbeddingCodec.encodeQuantized(unitVec(0.99f, 0.141f)), "builtin", "eva", 2, builtInSpaceId),
            ),
        )
        CompactQuantizedVectorIndex.invalidate()

        val fusedSimilar = repo.findSimilarMedia(anchor, topK = 10)
        assertEquals(matchBoth, fusedSimilar.first().filePath)
        assertTrue(matchComp in fusedSimilar.map { it.filePath })
    }

    @Test
    fun `semanticSearch skips built-in embedText for companion-only index and avoids false SPACE_MISMATCH`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Application>()
        var builtInTextCalls = 0
        val builtInProvider = object : SemanticEmbedProvider {
            override val providerId = "model:eva02_clip"
            override val modelId = "eva02_clip_b16"
            override val modelVersion = 1
            override val displayName = "EVA02"
            override val embeddingDim = 2
            override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = unitVec(1f, 0f)
            override suspend fun embedText(query: String): FloatArray {
                builtInTextCalls++
                return unitVec(1f, 0f)
            }
            override suspend fun release() {}
        }
        val companionSpaceId = "pc:xlmr_vith14:v1:d2"
        val photoPath = "/storage/emulated/0/DCIM/comp_sunset.jpg"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = photoPath,
                    fileName = "comp_sunset.jpg",
                    parentPath = "/storage/emulated/0/DCIM",
                    mediaType = MediaType.IMAGE,
                    fileSize = 2048L,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    isOnline = true,
                ),
            ),
        )
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(photoPath, "", 1, 100L, "pc", EmbeddingCodec.encodeQuantized(unitVec(1f, 0f)), "pc", "xlmr", 2, companionSpaceId),
            ),
        )
        CompactQuantizedVectorIndex.invalidate()

        var returnNullForCompanion = false
        val companionLookup = object : TextCompanionLookup {
            override fun activeCompanionSpaces(): List<TextCompanionSpaceInfo> = listOf(
                TextCompanionSpaceInfo(
                    spaceId = companionSpaceId,
                    providerId = "pc",
                    modelId = "xlmr_vith14",
                    modelVersion = 1,
                    displayName = "XLM-R Companion",
                    embeddingDim = 2,
                    skipEnglishTranslation = true,
                    tokenizerType = "sentencepiece",
                ),
            )
            override suspend fun embedQuery(spaceId: String, query: String): FloatArray? =
                if (returnNullForCompanion) null else unitVec(1f, 0f)
            override fun trimMemory(level: Int) = Unit
        }

        val settingsRepo = SettingsRepository(SettingsStore(context)) { _ -> }
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            embeddingDao = db.embeddingDao(),
            semanticSearchEnabled = true,
            semanticProviderFactory = { builtInProvider },
            textCompanionLookup = companionLookup,
            context = context,
        )

        // 1. Companion-only DB skips built-in embedText completely and succeeds
        repo.semanticSearch("日落")
        assertEquals(SemanticSearchState.SUCCESS, repo.semanticSearchState.value)
        assertEquals(listOf(photoPath), repo.semanticSearchResults.value.map { it.mediaItem.filePath })
        assertEquals(0, builtInTextCalls)

        // 2. Transient companion encode failure reports MODEL_NOT_READY, never SPACE_MISMATCH
        returnNullForCompanion = true
        repo.semanticSearch("海边")
        assertEquals(SemanticSearchState.MODEL_NOT_READY, repo.semanticSearchState.value)
        assertFalse(repo.semanticSearchState.value == SemanticSearchState.SPACE_MISMATCH)

        // 3. Genuine unregistered space mismatch (no companion covers dbSpaces) still reports SPACE_MISMATCH
        val repoNoCompanion = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            embeddingDao = db.embeddingDao(),
            semanticSearchEnabled = true,
            semanticProviderFactory = { builtInProvider },
            textCompanionLookup = com.renyxin.localalbum.core.plugin.modelimport.NoOpTextCompanionLookup,
            context = context,
        )
        repoNoCompanion.semanticSearch("海边")
        assertEquals(SemanticSearchState.SPACE_MISMATCH, repoNoCompanion.semanticSearchState.value)
    }

    private fun unitVec(x: Float, y: Float): FloatArray {
        val norm = sqrt((x * x + y * y).toDouble()).toFloat()
        return floatArrayOf(x / norm, y / norm)
    }
}
