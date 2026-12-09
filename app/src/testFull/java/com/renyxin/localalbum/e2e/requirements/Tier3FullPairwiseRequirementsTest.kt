package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.paging.PagingData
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
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.FtsQueryBuilder
import com.renyxin.localalbum.core.search.HybridSearchRanker
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.core.search.SemanticSearcher
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.worker.LanUpgradeWorker
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeLanUpgradeServer
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Instant

/**
 * Tier 3 (Pairwise Cross-Feature Interactions) Full-Only E2E Requirement Tests.
 * Covers T3-05, T3-06, T3-13, T3-14, T3-15, T3-21, T3-22, T3-24-full (8 tests).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier3FullPairwiseRequirementsTest {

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

    @Test
    fun t3_05_mainValidatorDecoupledFromFullTokenizers_validatedV2LoadsInTextCompanionLru3() = runBlocking {
        val zipValidator = ZipModelSecurityValidator()
        val contractValidator = ModelContractAndSmokeValidator(
            runtimeVerifier = RequirementsFullFixtures.createStaticOnnxRuntimeVerifier(),
        )
        val zips = (1..4).map { idx ->
            val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
                targetFile = tempFolder.newFile("t305_$idx.zip"),
                providerId = "imported:semantic:t305_$idx",
                modelId = "t305-m-$idx",
                tokenizerType = if (idx % 2 == 0) "wordpiece" else "sentencepiece",
                pooling = if (idx % 2 == 0) "cls" else "eos",
                embeddingDim = 4,
            )
            val stagingDir = tempFolder.newFolder("t305_stage_$idx")
            val staged = zipValidator.extractAndValidateZipFile(zip, stagingDir)
            contractValidator.validateAndSmokeTest(staged.contentDir, staged.manifest)
            zip
        }

        val modelsRoot = tempFolder.newFolder("t305_models")
        val regStaging = tempFolder.newFolder("t305_reg_stage")
        val closed = mutableListOf<String>()
        val factory = object : TextCompanionRegistry.CompanionSessionFactory {
            override fun openSession(spaceId: String, textModelFile: File) =
                object : TextCompanionRegistry.CompanionSessionHandle {
                    override val inputNames = setOf("input_ids", "attention_mask")
                    override fun inputDataType(inputName: String) = TensorDataType.INT64
                    override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>): Any =
                        arrayOf(arrayOf(floatArrayOf(1f, 0f, 0f, 0f), floatArrayOf(0f, 1f, 0f, 0f)))
                    override fun close() {
                        closed.add(spaceId)
                    }
                }
        }
        val registry = RequirementsFullFixtures.createCustomCompanionRegistry(modelsRoot, regStaging, factory)
        val spaces = zips.map { registry.registerFromZip(it).getOrThrow().spaceId }
        assertEquals(4, registry.activeCompanionSpaces().size)
        assertTrue(registry.cachedSpaceKeys().isEmpty())

        spaces.take(3).forEach { assertNotNull(registry.embedQuery(it, "hello")) }
        assertEquals(0, closed.size)
        assertNotNull(registry.embedQuery(spaces[3], "hello"))
        assertEquals(listOf(spaces[0]), closed)
        assertEquals(setOf(spaces[1], spaces[2], spaces[3]), registry.cachedSpaceKeys())
    }

    @Test
    fun t3_06_textCompanionIsolatedFromCapabilityRegistrySemanticSlot_multiSpaceRrfFusesIncompatibleScales() = runBlocking {
        val (_, registry) = RequirementsFullFixtures.createTestCompanionRegistry(
            tempFolder = tempFolder,
            embeddingDim = 2,
            queryVectorProvider = { _, _ -> floatArrayOf(1f, 0f) },
        )
        val compZip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("t306_comp.zip"),
            providerId = "imported:semantic:t306_siglip2",
            modelId = "siglip2-t306",
            embeddingDim = 2,
            skipEnglishTranslation = true,
        )
        val compSpace = registry.registerFromZip(compZip).getOrThrow().spaceId

        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = registry))
        val evaSpace = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId
        assertEquals(
            h.fakeSemanticProvider.providerId,
            h.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")?.providerId,
        )

        val evaOnly = h.seeder.seedPhoto("DCIM/eva_only.jpg")
        val bothHit = h.seeder.seedPhoto("DCIM/both_hit.jpg")
        val compOnly = h.seeder.seedPhoto("DCIM/comp_only.jpg")

        val evaQuery = FloatArray(64) { if (it == 0) 1f else 0f }
        h.seedDeterministicSemanticCorpus(
            mediaToVector = mapOf(
                evaOnly to FloatArray(64) { if (it == 0) 0.18f else if (it == 1) 0.9836f else 0f },
                bothHit to FloatArray(64) { if (it == 0) 0.14f else if (it == 1) 0.9901f else 0f },
            ),
            queryToVector = mapOf("beach" to evaQuery),
        )
        h.database.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(
                    filePath = compOnly.filePath,
                    embedding = "",
                    spaceId = compSpace,
                    providerId = "imported:semantic:t306_siglip2",
                    modelId = "siglip2-t306",
                    modelVersion = 1,
                    dimension = 2,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.86f, 0.5103f)),
                ),
                MediaEmbedding(
                    filePath = bothHit.filePath,
                    embedding = "",
                    spaceId = compSpace,
                    providerId = "imported:semantic:t306_siglip2",
                    modelId = "siglip2-t306",
                    modelVersion = 1,
                    dimension = 2,
                    embeddingBlob = EmbeddingCodec.encodeQuantized(RequirementsFullFixtures.unitVec(0.80f, 0.6000f)),
                ),
            ),
        )

        val scanCounts = LinkedHashMap<String, Int>()
        val spyDao = object : EmbeddingDao by h.database.embeddingDao() {
            override suspend fun getPagedAfterInSpace(spaceId: String, afterPath: String?, limit: Int): List<MediaEmbedding> {
                scanCounts[spaceId] = (scanCounts[spaceId] ?: 0) + 1
                return h.database.embeddingDao().getPagedAfterInSpace(spaceId, afterPath, limit)
            }
        }
        val searcher = SemanticSearcher(
            provider = h.fakeSemanticProvider,
            embeddingDao = spyDao,
            semanticDao = h.database.semanticDao(),
            textCompanionLookup = registry,
        )

        searcher.searchMultiSpace("beach", activeSpaces = listOf(evaSpace, compSpace), topK = 10, minSimilarity = 0.05f)
        val res2 = searcher.searchMultiSpace("beach", activeSpaces = listOf(evaSpace, compSpace), topK = 10, minSimilarity = 0.05f)
        assertEquals(1, scanCounts[evaSpace])
        assertEquals(1, scanCounts[compSpace])

        val fused = HybridSearchRanker.fuseMultiSpaceResults(
            semanticLists = listOf(res2.getValue(evaSpace), res2.getValue(compSpace)),
            keywordPaths = emptyList(),
            k = 60,
        )
        assertEquals(bothHit.filePath, fused.first().filePath)
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun t3_13_videoSegmentEmbeddingsAndFeatureStoreMarkers_renderScrubMarkersAndInitialSeekJump() {
        val h = createHarness()
        val libId = "t3-13-vid"
        val videoRel = "Trips/concert.mp4"
        val extVideoPath = MediaLocator.toExternalPath(libId, videoRel)
        val evaSpace = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId
        val queryVec = FloatArray(64) { if (it == 0) 1f else 0f }
        val otherVec = FloatArray(64) { if (it == 1) 1f else 0f }

        runBlocking {
            val anchor = h.seeder.seedPhoto("DCIM/anchor_t313.jpg")
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(anchor to otherVec),
                queryToVector = mapOf("encore guitar solo" to queryVec),
            )
            val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
            PortableLibraryFixtures.populateLibrary(
                backend = backend,
                alias = "Concert T7",
                snapshotVersion = "v_t313",
                media = listOf(
                    PortableLibraryFixtures.MediaSeed(videoRel, mediaType = "VIDEO", durationMs = 60_000L),
                ),
                videoSegments = listOf(
                    PortableLibraryFixtures.VideoSegmentSeed(videoRel, evaSpace, 0, 0L, 5_000L, otherVec),
                    PortableLibraryFixtures.VideoSegmentSeed(videoRel, evaSpace, 1, 21_000L, 28_000L, queryVec),
                ),
                featureStore = listOf(
                    PortableLibraryFixtures.FeatureStoreSeed(
                        mediaRelPath = videoRel,
                        dataJson = RequirementsFullFixtures.buildMarkersArrayJson(
                            Triple(8_000L, "face", "主唱"),
                            Triple(21_000L, "vlm", "吉他独奏"),
                        ),
                    ),
                ),
            )
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/t313", "Concert T7"),
                backend = backend,
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "Concert T7"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
            h.seeder.commitAndPublish()

            h.albumRepository.semanticSearch("encore guitar solo")
        }

        val hit = h.albumRepository.semanticSearchResults.value.first { it.mediaItem.filePath == extVideoPath }
        assertEquals(21_000L, hit.initialSeekMs)

        val encoded = encodeScreen(Screen.MediaViewer(extVideoPath, MediaQueryContext.Single, Screen.Search, hit.initialSeekMs))!!
        val decoded = decodeScreen(encoded) as Screen.MediaViewer
        assertEquals(21_000L, decoded.initialSeekMs)

        val playerCtrl = RequirementsFullFixtures.FakeVideoPlayerController(60_000L)
        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val item = MediaItem("vid-t313", extVideoPath, "concert.mp4", MediaType.VIDEO, durationMs = 60_000L, capturedAt = now, modifiedAt = now, libraryId = libId)
        val chipSeeks = mutableListOf<Long>()
        val showVideoContent = androidx.compose.runtime.mutableStateOf(false)

        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                if (!showVideoContent.value) {
                    MediaViewerScreen(
                        mediaPaging = flowOf(PagingData.from(listOf(item))),
                        initialPath = extVideoPath,
                        initialSeekMs = decoded.initialSeekMs,
                        onBack = {},
                        loadVideoMarkers = { EditionUiContribution.loadVideoMarkers(h.albumViewModel, it) },
                        onVideoSeekTo = { chipSeeks += it },
                    )
                } else {
                    VideoContent(
                        filePath = extVideoPath,
                        durationMs = 60_000L,
                        isCurrentPage = true,
                        chromeVisible = true,
                        onShowChrome = {},
                        onToggleChrome = {},
                        onChromeAutoHide = {},
                        onPlaybackActiveChanged = {},
                        initialSeekMs = decoded.initialSeekMs,
                        playerFactory = { playerCtrl.player },
                    )
                }
            }
        }
        ComposeE2eUtils.waitUntilText(composeRule, "0:08 · 主唱").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue(8_000L in chipSeeks)

        composeRule.runOnUiThread { showVideoContent.value = true }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.runOnUiThread { playerCtrl.emitStateReady() }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals(listOf(21_000L), playerCtrl.seeks)
    }

    @Test
    fun t3_14_facesScreenRenameAndTagsDeltas_preservedAcrossIouUpgradeInPortableSync() {
        val h = createHarness()
        val libId = "t3-14-faces"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "Trips/portrait.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        val oldCid = "c_old_1"
        val oldUuid = "clu-$oldCid"

        runBlocking {
            PortableLibraryFixtures.populateLibrary(
                backend = backend,
                alias = "T7 Faces",
                snapshotVersion = "v1",
                media = listOf(PortableLibraryFixtures.MediaSeed(rel, faceClusterId = oldCid, syncTier = "MOBILE_FALLBACK")),
                faces = listOf(
                    PortableLibraryFixtures.FaceSeed(
                        mediaRelPath = rel,
                        clusterId = oldCid,
                        clusterUuid = oldUuid,
                        boxLeft = 0.0f,
                        boxTop = 0.0f,
                        boxRight = 0.75f,
                        boxBottom = 0.5f,
                        syncTier = "MOBILE_FALLBACK",
                        withFaceThumb = false,
                    ),
                ),
            )
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/t314", "T7 Faces"),
                backend = backend,
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "T7 Faces"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "人物 c_old_").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名").assertIsDisplayed()

        val inputs = composeRule.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        inputs[0].performTextClearance()
        inputs[0].performTextInput("小明")
        inputs[1].performTextInput("家人")
        composeRule.onNodeWithText("添加").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("家人") and hasAnyAncestor(isDialog()))
        composeRule.onNodeWithText("确定").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "家人").assertIsDisplayed()

        runBlocking {
            val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
            ComposeE2eUtils.waitUntilCondition(composeRule, description = "deltas flushed") {
                val ops = PortableDeltaCodec.parseNdjson(backend.getText(".localalbum/deltas/$deviceId.ndjson").orEmpty())
                ops.any { it.opType == PortableDeltaCodec.OP_PERSON_NAME_SET } &&
                    ops.any { it.opType == PortableDeltaCodec.OP_PERSON_TAG_ADD }
            }

            val newCid = "c_pc_v2"
            val newUuid = "clu-pc-v2"
            val deltaLen = backend.getBytes(".localalbum/deltas/$deviceId.ndjson")!!.size.toLong()
            PortableLibraryFixtures.populateLibrary(
                backend = backend,
                alias = "T7 Faces",
                snapshotVersion = "v2_pc_upgraded",
                media = listOf(PortableLibraryFixtures.MediaSeed(rel, faceClusterId = newCid, syncTier = "PC_HIGH")),
                faces = listOf(
                    PortableLibraryFixtures.FaceSeed(
                        mediaRelPath = rel,
                        clusterId = newCid,
                        clusterUuid = newUuid,
                        personName = "小明",
                        identityTags = listOf("家人"),
                        boxLeft = 0.25f,
                        boxTop = 0.0f,
                        boxRight = 1.0f,
                        boxBottom = 0.5f,
                        syncTier = "PC_HIGH",
                        withFaceThumb = false,
                    ),
                ),
                compactedDeltaOffsets = mapOf(deviceId to deltaLen),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)

            assertEquals("小明", h.database.faceClusterDao().latestPersonName(newCid))
            assertEquals(listOf("家人"), h.database.faceClusterTagDao().getActiveForCluster(newUuid).map { it.tagName })
            assertTrue(extPath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("家人", KeywordSearchProfile.FULL), 10))
        }
    }

    @Test
    fun t3_15_lanMediaUpgradeClient_atomicCommitAndIncrementalAssignerInheritNameTagsAndHiddenStatus() = runBlocking {
        val h = createHarness()
        val server = createServer()
        val img = File(h.mediaFactory.tempRoot, "t315.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this, color = Color.MAGENTA)
        }
        val media = RequirementsFullFixtures.insertLocalMedia(h.database, img, MediaType.IMAGE)

        val codec = FaceClusterer()
        h.database.faceClusterDao().ensureActiveGeneration(1000L)
        h.database.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, "cid-active", "Alice", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = "clu-active"),
        )
        h.database.faceClusterTagDao().upsert(FaceClusterTagEntity("clu-active", "家人", "家人"))
        h.database.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, "cid-hidden", "HiddenBob", FaceClusterMetaEntity.STATUS_HIDDEN, "local", "local", clusterUuid = "clu-hidden"),
        )
        h.database.faceClusterTagDao().upsert(FaceClusterTagEntity("clu-hidden", "屏蔽标签", "屏蔽标签"))

        h.database.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    filePath = media.filePath,
                    clusterId = "cid-active",
                    clusterUuid = "clu-active",
                    personName = "Alice",
                    embedding = codec.serializeEmbedding(floatArrayOf(1f, 0f, 0f, 0f)),
                    boxLeft = 0.0f,
                    boxTop = 0.0f,
                    boxRight = 0.75f,
                    boxBottom = 0.5f,
                ),
                FaceEntity(
                    filePath = media.filePath,
                    clusterId = "cid-hidden",
                    clusterUuid = "clu-hidden",
                    personName = "HiddenBob",
                    embedding = codec.serializeEmbedding(floatArrayOf(0f, 1f, 0f, 0f)),
                    boxLeft = 0.0f,
                    boxTop = 0.5f,
                    boxRight = 0.5f,
                    boxBottom = 1.0f,
                ),
            ),
        )

        server.imageUpgradeHandler = {
            JSONObject().apply {
                put("embeddings", JSONArray())
                put("aiLabels", JSONArray())
                put(
                    "faces",
                    JSONArray().apply {
                        put(RequirementsFullFixtures.faceJson(0.25, 0.0, 1.0, 0.5, listOf(1.0, 0.0, 0.0, 0.0)))
                        put(RequirementsFullFixtures.faceJson(0.0, 0.5, 0.5, 1.0, listOf(0.0, 1.0, 0.0, 0.0)))
                    },
                )
                put("syncTier", "PC_HIGH")
            }
        }

        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)

        val newFaces = h.database.faceDao().getByFilePath(media.filePath)
        val alice = newFaces.first { it.boxTop < 0.1f }
        val hidden = newFaces.first { it.boxTop > 0.4f }

        assertEquals("Alice", h.database.faceClusterDao().latestPersonName(alice.clusterId!!))
        assertEquals(FaceClusterMetaEntity.STATUS_ACTIVE, h.database.faceClusterDao().latestStatus(alice.clusterId!!))
        val aliceUuid = h.database.faceClusterDao().latestClusterUuid(alice.clusterId!!)!!
        assertEquals(listOf("家人"), h.database.faceClusterTagDao().getActiveForCluster(aliceUuid).map { it.tagName })

        assertEquals("HiddenBob", h.database.faceClusterDao().latestPersonName(hidden.clusterId!!))
        assertEquals(FaceClusterMetaEntity.STATUS_HIDDEN, h.database.faceClusterDao().latestStatus(hidden.clusterId!!))
        val hiddenUuid = h.database.faceClusterDao().latestClusterUuid(hidden.clusterId!!)!!
        assertEquals(listOf("屏蔽标签"), h.database.faceClusterTagDao().getActiveForCluster(hiddenUuid).map { it.tagName })
    }

    @Test
    fun t3_21_lanMediaUpgradeClient_cachesTextPackageZip_enablingOfflineMultiSpaceRrfAndVideoMaxPooling() = runBlocking {
        val (modelsRoot, registry) = RequirementsFullFixtures.createTestCompanionRegistry(
            tempFolder = tempFolder,
            embeddingDim = 4,
            queryVectorProvider = { _, _ -> floatArrayOf(0f, 1f, 0f, 0f) },
        )
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = registry))
        val server = createServer()

        val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("t321_comp.zip"),
            providerId = "imported:semantic:t321",
            modelId = "siglip2-t321",
            embeddingDim = 4,
            skipEnglishTranslation = true,
        )
        val lanSpace = SemanticVectorSpace("imported:semantic:t321", "siglip2-t321", 1, 4).spaceId
        server.activeSpaceId = lanSpace
        server.registerTextPackage(lanSpace, zip.readBytes())

        val videoFile = File(h.mediaFactory.tempRoot, "t321_vid.mp4").apply { writeBytes(ByteArray(512) { 9 }) }
        val video = RequirementsFullFixtures.insertLocalMedia(h.database, videoFile, MediaType.VIDEO, durationMs = 40_000L)
        server.videoProcessHandler = { req ->
            JSONObject().apply {
                put("sessionId", req.sessionId)
                put("syncTier", "PC_HIGH")
                put("faces", JSONArray())
                put(
                    "segmentEmbeddings",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put("segmentIndex", 0)
                                put("startMs", 0L)
                                put("endMs", 5_000L)
                                put("spaceId", lanSpace)
                                put("vector", JSONArray(listOf(1.0, 0.0, 0.0, 0.0)))
                                put("dimension", 4)
                                put("codecId", "float32-le")
                                put("formatVersion", 1)
                                put("modelVersion", 1)
                                put("syncTier", "PC_HIGH")
                            },
                        )
                        put(
                            JSONObject().apply {
                                put("segmentIndex", 1)
                                put("startMs", 19_000L)
                                put("endMs", 25_000L)
                                put("spaceId", lanSpace)
                                put("vector", JSONArray(listOf(0.0, 1.0, 0.0, 0.0)))
                                put("dimension", 4)
                                put("codecId", "float32-le")
                                put("formatVersion", 1)
                                put("modelVersion", 1)
                                put("syncTier", "PC_HIGH")
                            },
                        )
                    },
                )
                put("aiLabels", JSONArray(listOf("concert")))
                put("syncTier", "PC_HIGH")
            }
        }

        val client = LanMediaUpgradeClient(h.context, h.database, registry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)
        assertTrue(File(modelsRoot, "$lanSpace/manifest.json").isFile)

        server.close()
        servers.remove(server)

        val evaSpace = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId
        val localPhoto = h.seeder.seedPhoto("DCIM/offline_eva.jpg")
        val evaVec = FloatArray(64) { if (it == 0) 1f else 0f }
        h.seedDeterministicSemanticCorpus(
            mediaToVector = mapOf(localPhoto to evaVec),
            queryToVector = mapOf("concert" to evaVec),
        )

        val searcher = SemanticSearcher(
            provider = h.fakeSemanticProvider,
            embeddingDao = h.database.embeddingDao(),
            semanticDao = h.database.semanticDao(),
            textCompanionLookup = registry,
            videoSegmentEmbeddingDao = h.database.videoSegmentEmbeddingDao(),
        )
        val perSpace = searcher.searchMultiSpace("concert", activeSpaces = listOf(evaSpace, lanSpace), topK = 10, minSimilarity = 0.2f)
        val fused = HybridSearchRanker.fuseMultiSpaceResults(
            semanticLists = listOf(perSpace.getValue(evaSpace), perSpace.getValue(lanSpace)),
            keywordPaths = emptyList(),
        )
        val vidHit = fused.firstOrNull { it.filePath == video.filePath }
        assertNotNull(vidHit)
        assertEquals(19_000L, vidHit!!.bestTimestampMs)
    }

    @Test
    fun t3_22_lanUpgradeWorker_midUploadDropReapsSessionAndResumesFromCheckpointWithoutDuplicatingBatch1() = runBlocking {
        val h = createHarness()
        val server = createServer()

        val imgFile = File(h.mediaFactory.tempRoot, "a_batch1_photo.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this)
        }
        val vidFile = File(h.mediaFactory.tempRoot, "b_batch2_video.mp4").apply {
            writeBytes(ByteArray(900) { (it % 251).toByte() })
        }
        val mPhoto = RequirementsFullFixtures.insertLocalMedia(h.database, imgFile, MediaType.IMAGE)
        val mVideo = RequirementsFullFixtures.insertLocalMedia(h.database, vidFile, MediaType.VIDEO, durationMs = 15_000L)

        server.injectFailureOnRequestIndex(oneBasedIndex = 4, statusCode = 503, detail = "Wi-Fi drop mid-video")

        val client = LanMediaUpgradeClient(h.context, h.database, h.textCompanionRegistry, chunkSizeBytes = 400)
        LanUpgradeWorker.testClientProvider = { client }

        val first = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(1, first.upgradedCount)
        assertEquals(1, first.failedCount)
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(mPhoto.filePath)!!.syncTier)
        assertEquals("LOCAL", h.database.mediaDao().getByFilePathLight(mVideo.filePath)!!.syncTier)
        assertEquals(LanMediaUpgradeClient.STATUS_FAILED, h.database.lanUpgradeCheckpointDao().get(mVideo.filePath)!!.status)

        server.expireAllUploadSessions()
        assertTrue(server.activeUploadSessionIds().isEmpty())
        server.clearFailureInjections()

        val worker = TestListenableWorkerBuilder<LanUpgradeWorker>(h.context)
            .setInputData(
                workDataOf(
                    LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl,
                    LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 10,
                ),
            )
            .build()
        val res = worker.doWork()
        assertTrue(res is androidx.work.ListenableWorker.Result.Success)

        assertEquals(1, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/image" })
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(mVideo.filePath)!!.syncTier)
        assertEquals(LanMediaUpgradeClient.STATUS_COMPLETED, h.database.lanUpgradeCheckpointDao().get(mVideo.filePath)!!.status)
    }

    @Test
    fun t3_24_full_fullHarnessPortableAiAndLanParity_preservesLazyNativeRuntimeAndEditionIsolation() = runBlocking {
        assertFalse(NativeAiRuntime.isShimReady)
        assertFalse(NativeAiRuntime.isOpenCvReady)

        val (_, registry) = RequirementsFullFixtures.createTestCompanionRegistry(tempFolder, embeddingDim = 4)
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = registry))
        val server = createServer()

        assertTrue(h.isFullEdition)
        assertEquals("full", EditionConfiguration.features.editionId)
        assertTrue(EditionUiContribution.supportsPortableMobileFallback())
        assertTrue(EditionUiContribution.acceptsDestination("people-albums"))
        assertTrue(EditionUiContribution.acceptsDestination("analysis-preferences"))

        val localImg = File(h.mediaFactory.tempRoot, "t324.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this)
        }
        val media = RequirementsFullFixtures.insertLocalMedia(h.database, localImg, MediaType.IMAGE)
        val client = LanMediaUpgradeClient(h.context, h.database, registry)
        val summary = client.upgradePendingBatch(server.baseUrl, maxItems = 5)
        assertEquals(1, summary.upgradedCount)
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(media.filePath)!!.syncTier)

        assertFalse(NativeAiRuntime.isShimReady)
        assertFalse(NativeAiRuntime.isOpenCvReady)
    }
}
