package com.renyxin.localalbum.e2e

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.media3.common.Player
import androidx.paging.PagingData
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.lan.LanMediaUpgradeClient
import com.renyxin.localalbum.core.media.VideoTimelineMarker
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.search.FtsQueryBuilder
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.worker.LanUpgradeWorker
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeLanUpgradeServer
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.RoomLibrarySeeder
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionUiContribution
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
import java.lang.reflect.Proxy
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class FullPortableAiAndLanUpgradeE2eTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private val harnesses = mutableListOf<FullSimulatedUserAppHarness>()
    private val servers = mutableListOf<FakeLanUpgradeServer>()

    private fun createHarness(
        config: SimulatedUserAppHarness.HarnessConfig = SimulatedUserAppHarness.HarnessConfig(),
    ): FullSimulatedUserAppHarness = FullSimulatedUserAppHarness(config).also { harnesses += it }

    @After
    fun tearDown() {
        LanUpgradeWorker.testClientProvider = null
        servers.asReversed().forEach { runCatching { it.close() } }
        servers.clear()
        harnesses.asReversed().forEach { runCatching { it.close() } }
        harnesses.clear()
    }

    @Test
    fun mountT7WithV2SentencePieceCompanion_multiSpaceRrfSearchAcrossEva02AndSiglip2_whileLocalCaptureKeepsEva02() {
        val modelsRoot = tempFolder.newFolder("companion_models")
        val companionRegistry = FullSimulatedUserAppHarness.createTestTextCompanionRegistry(
            modelsRootDir = modelsRoot,
            tempStagingRootDir = tempFolder.newFolder("companion_staging"),
            embeddingDim = 4,
            queryVectorProvider = { _, _ -> floatArrayOf(0f, 1f, 0f, 0f) },
        )
        val companionZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("siglip2_companion_v2.zip"),
            providerId = "imported:semantic:t7_siglip2",
            modelId = "siglip2-base",
            displayName = "T7 SigLIP2",
            tokenizerType = "sentencepiece",
            embeddingDim = 4,
            maxSeqLen = 16,
            pooling = "eos",
            skipEnglishTranslation = true,
            includeTokenTypeIds = false,
            outputRank = 3,
            useSpModelFile = true,
        )
        val regResult = runBlocking { companionRegistry.registerFromZip(companionZip) }
        assertTrue("v2 companion registration failed: ${regResult.exceptionOrNull()}", regResult.isSuccess)
        val companionSpace = regResult.getOrThrow()
        assertEquals("sentencepiece", companionSpace.tokenizerType)
        assertTrue(companionSpace.skipEnglishTranslation)

        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                textCompanionLookupOverride = companionRegistry,
            ),
        )

        val localVec = FloatArray(64) { if (it == 0) 1f else 0f }
        val localCaptureVec = FloatArray(64) {
            when (it) {
                0 -> 0.95f
                1 -> 0.3122f
                else -> 0f
            }
        }
        val siglipVec = floatArrayOf(0f, 1f, 0f, 0f)
        val evaSpaceId = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId
        lateinit var localPhoto1: MediaEntity
        lateinit var localCapturedPhoto: MediaEntity
        val libId = "t7-siglip2-lib"
        val extRel = "Trips/siglip_harbor.jpg"
        val extPath = MediaLocator.toExternalPath(libId, extRel)

        runBlocking {
            // Seed local EVA02 photo
            localPhoto1 = h.seeder.seedPhoto("DCIM/local_sunset.jpg")
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(localPhoto1 to localVec),
                queryToVector = mapOf("sunset harbor" to localVec),
            )

            // Verify capabilityRegistry "semantic" slot remains EVA02-CLIP (never replaced by companion!)
            val activeSemantic = h.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")
            assertEquals(h.fakeSemanticProvider.providerId, activeSemantic?.providerId)

            // Capture/analyze a second local photo -> must embed in EVA02 space, NOT T7 SigLIP2 space
            localCapturedPhoto = h.seeder.seedPhoto("DCIM/local_capture_2.jpg")
            h.fakeSemanticProvider.setImageVector(localCapturedPhoto.filePath, localCaptureVec)
            val capVec = activeSemantic!!.embedImage(File(localCapturedPhoto.filePath), null)!!
            h.seeder.seedSemanticEmbeddings(
                provider = h.fakeSemanticProvider,
                vectorsByPath = mapOf(localCapturedPhoto.filePath to capVec),
                activateMeta = false,
            )
            assertNotNull(h.database.embeddingDao().getByFilePathInSpace(localCapturedPhoto.filePath, evaSpaceId))
            assertNull(h.database.embeddingDao().getByFilePathInSpace(localCapturedPhoto.filePath, companionSpace.spaceId))

            // Mount T7 with SigLIP2 embedding
            val t7Backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
            PortableLibraryFixtures.populateLibrary(
                backend = t7Backend,
                alias = "Samsung T7",
                snapshotVersion = "v_siglip_1",
                media = listOf(
                    PortableLibraryFixtures.MediaSeed(
                        relPath = extRel,
                        capturedAtMs = 5_000L,
                        syncTier = "PC_HIGH",
                    ),
                ),
                embeddings = listOf(
                    PortableLibraryFixtures.EmbeddingSeed(
                        mediaRelPath = extRel,
                        spaceId = companionSpace.spaceId,
                        providerId = companionSpace.providerId,
                        modelId = companionSpace.modelId,
                        modelVersion = companionSpace.modelVersion,
                        vector = siglipVec,
                    ),
                ),
            )
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/tree/primary", "T7"),
                backend = t7Backend,
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "T7"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, t7Backend)
            h.seeder.commitAndPublish()
        }

        // UI multi-space RRF search in SearchScreen returns both local EVA02 and T7 SigLIP2 results
        h.mountPhoneApp(composeRule)
        composeRule.onNodeWithText("搜索").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNode(isToggleable()).performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNode(hasSetTextAction()).performTextInput("sunset harbor")
        ComposeE2eUtils.waitUntilCondition(
            composeRule = composeRule,
            description = "multi-space RRF results contain both local EVA02 and T7 SigLIP2 items",
        ) {
            val paths = h.albumRepository.semanticSearchResults.value.map { it.mediaItem.filePath }.toSet()
            localPhoto1.filePath in paths && extPath in paths
        }
        val hits = h.albumRepository.semanticSearchResults.value.map { it.mediaItem.filePath }.toSet()
        assertTrue(localPhoto1.filePath in hits)
        assertTrue(localCapturedPhoto.filePath in hits)
        assertTrue(extPath in hits)
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun videoSegmentedSearch_populatesInitialSeekMs_andFeatureStoreMarkerBubbleSeeksInViewer() {
        val h = createHarness()
        val libId = "t7-video-markers"
        val videoRel = "Trips/fireworks.mp4"
        val extVideoPath = MediaLocator.toExternalPath(libId, videoRel)
        val evaSpaceId = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId
        val queryVec = FloatArray(64) { if (it == 0) 1f else 0f }
        val orthogonalVec = FloatArray(64) { if (it == 1) 1f else 0f }

        runBlocking {
            h.fakeSemanticProvider.setQueryVector("fireworks celebration", queryVec)
            // Seed semantic index meta so EVA02 space is active
            val anchorPhoto = h.seeder.seedPhoto("DCIM/anchor.jpg")
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(anchorPhoto to orthogonalVec),
                queryToVector = mapOf("fireworks celebration" to queryVec),
            )

            val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
            PortableLibraryFixtures.populateLibrary(
                backend = backend,
                alias = "T7 Video",
                snapshotVersion = "v_vid_1",
                media = listOf(
                    PortableLibraryFixtures.MediaSeed(
                        relPath = videoRel,
                        mediaType = "VIDEO",
                        capturedAtMs = 8_000L,
                        durationMs = 60_000L,
                        syncTier = "PC_HIGH",
                    ),
                ),
                videoSegments = listOf(
                    PortableLibraryFixtures.VideoSegmentSeed(
                        mediaRelPath = videoRel,
                        spaceId = evaSpaceId,
                        segmentIndex = 0,
                        startMs = 0L,
                        endMs = 5_000L,
                        vector = orthogonalVec,
                    ),
                    PortableLibraryFixtures.VideoSegmentSeed(
                        mediaRelPath = videoRel,
                        spaceId = evaSpaceId,
                        segmentIndex = 1,
                        startMs = 24_000L,
                        endMs = 30_000L,
                        vector = queryVec,
                    ),
                ),
                featureStore = listOf(
                    PortableLibraryFixtures.FeatureStoreSeed(
                        mediaRelPath = videoRel,
                        dataJson = JSONArray().apply {
                            put(
                                JSONObject().apply {
                                    put("timestampMs", 12_000L)
                                    put("kind", "face")
                                    put("label", "小明")
                                },
                            )
                            put(
                                JSONObject().apply {
                                    put("timestampMs", 24_000L)
                                    put("kind", "vlm")
                                    put("label", "烟花绽放")
                                },
                            )
                        }.toString(),
                    ),
                ),
            )
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/tree/vid", "T7 Video"),
                backend = backend,
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "T7 Video"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
            h.seeder.commitAndPublish()

            // Verify semantic search returns video with initialSeekMs = 24_000L
            h.albumRepository.semanticSearch("fireworks celebration")
            val vidHit = h.albumRepository.semanticSearchResults.value
                .firstOrNull { it.mediaItem.filePath == extVideoPath }
            assertNotNull(vidHit)
            assertEquals(24_000L, vidHit!!.initialSeekMs)
        }

        // Verify marker bubbles load from feature_store & tapping marker bubble seeks
        val now = Instant.ofEpochMilli(1_735_689_600_000L)
        val videoItem = MediaItem(
            id = "vid-t7",
            filePath = extVideoPath,
            fileName = "fireworks.mp4",
            type = MediaType.VIDEO,
            durationMs = 60_000L,
            capturedAt = now,
            modifiedAt = now,
            libraryId = libId,
        )
        val listeners = mutableListOf<Player.Listener>()
        val playerSeeks = mutableListOf<Long>()
        val fakePlayer = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.add(it) }
                    Unit
                }
                "removeListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.remove(it) }
                    Unit
                }
                "getPlaybackState" -> Player.STATE_IDLE
                "getDuration" -> 60_000L
                "getCurrentPosition" -> playerSeeks.lastOrNull() ?: 0L
                "seekTo" -> {
                    (args?.getOrNull(0) as? Number)?.toLong()?.let { playerSeeks.add(it) }
                    Unit
                }
                "getApplicationLooper" -> Looper.getMainLooper()
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        } as Player

        val showRawVideoContent = androidx.compose.runtime.mutableStateOf(false)
        val recordedSeeks = mutableListOf<Long>()
        composeRule.setContent {
            LocalAlbumTheme(themeMode = ThemeMode.Dark, dynamicColor = false) {
                if (!showRawVideoContent.value) {
                    MediaViewerScreen(
                        mediaPaging = flowOf(PagingData.from(listOf(videoItem))),
                        initialPath = extVideoPath,
                        initialSeekMs = 24_000L,
                        onBack = {},
                        loadVideoMarkers = { path ->
                            EditionUiContribution.loadVideoMarkers(h.albumViewModel, path)
                        },
                        onVideoSeekTo = { recordedSeeks += it },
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
                        initialSeekMs = 24_000L,
                        playerFactory = { fakePlayer },
                    )
                }
            }
        }
        ComposeE2eUtils.waitUntilText(composeRule, "0:12 · 小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "0:24 · 烟花绽放").assertIsDisplayed()
        composeRule.onNodeWithText("0:12 · 小明").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertTrue("Marker bubble tap must seek to 12_000L", 12_000L in recordedSeeks)

        // Also verify initialSeekMs triggers one-shot seekTo on Player.STATE_READY
        composeRule.runOnUiThread { showRawVideoContent.value = true }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.runOnUiThread {
            listeners.toList().forEach { it.onPlaybackStateChanged(Player.STATE_READY) }
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
        assertEquals(listOf(24_000L), playerSeeks)
    }

    @Test
    fun facesScreen_directTapRenameAndIdentityTag_updatesFts_andFlushesPortableDeltas() {
        val h = createHarness()
        val libId = "t7-faces-e2e"
        val t7Backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val photoRel = "Trips/family_portrait.jpg"
        val extPath = MediaLocator.toExternalPath(libId, photoRel)
        val clusterId = "t7_cluster_1"
        val clusterUuid = "clu-$clusterId"

        runBlocking {
            PortableLibraryFixtures.populateLibrary(
                backend = t7Backend,
                alias = "T7 Faces",
                snapshotVersion = "v_faces_1",
                media = listOf(
                    PortableLibraryFixtures.MediaSeed(
                        relPath = photoRel,
                        capturedAtMs = 9_000L,
                        faceClusterId = clusterId,
                        syncTier = "PC_HIGH",
                    ),
                ),
                faces = listOf(
                    PortableLibraryFixtures.FaceSeed(
                        mediaRelPath = photoRel,
                        clusterId = clusterId,
                        clusterUuid = clusterUuid,
                        personName = null,
                        withFaceThumb = false,
                    ),
                ),
            )
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/tree/faces", "T7 Faces"),
                backend = t7Backend,
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "T7 Faces"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, t7Backend)
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "人物 t7_clu").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("人物 t7_clu").assertIsDisplayed()

        // Direct tap on cluster name opens FaceIdentityEditorDialog
        composeRule.onNodeWithText("人物 t7_clu").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名").assertIsDisplayed()

        val textInputs = composeRule.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        textInputs[0].performTextClearance()
        textInputs[0].performTextInput("小明")
        textInputs[1].performTextInput("家人")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithText("添加").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("家人") and hasAnyAncestor(isDialog()))
        composeRule.onNodeWithText("确定").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "家人").assertIsDisplayed()

        runBlocking {
            assertEquals("小明", h.database.faceClusterDao().latestPersonName(clusterId))
            assertEquals(
                listOf("家人"),
                h.database.faceClusterTagDao().getActiveForCluster(clusterUuid).map { it.tagName },
            )
            val ftsHits = h.database.mediaDao().searchTopPathsByFts(
                FtsQueryBuilder.build("家人", KeywordSearchProfile.FULL),
                10,
            )
            assertTrue("FTS search on identity tag '家人' must hit $extPath", extPath in ftsHits)

            // Writable backend automatically flushed deltas/ to .localalbum/deltas/<deviceId>.ndjson
            val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
            ComposeE2eUtils.waitUntilCondition(
                composeRule = composeRule,
                description = "deltas flushed to T7 FakeStorageBackend",
            ) {
                val text = t7Backend.getText(".localalbum/deltas/$deviceId.ndjson").orEmpty()
                val ops = PortableDeltaCodec.parseNdjson(text)
                ops.any { it.opType == PortableDeltaCodec.OP_PERSON_NAME_SET } &&
                    ops.any { it.opType == PortableDeltaCodec.OP_PERSON_TAG_ADD }
            }
            val flushedOps = PortableDeltaCodec.parseNdjson(
                t7Backend.getText(".localalbum/deltas/$deviceId.ndjson").orEmpty(),
            )
            assertTrue(
                flushedOps.any {
                    it.opType == PortableDeltaCodec.OP_PERSON_NAME_SET &&
                        JSONObject(it.payloadJson).optString("personName") == "小明"
                },
            )
            assertTrue(
                flushedOps.any {
                    it.opType == PortableDeltaCodec.OP_PERSON_TAG_ADD &&
                        JSONObject(it.payloadJson).optString("tagName") == "家人"
                },
            )
        }
    }

    @Test
    fun lanUpgrade_downloadsCompanionZip_recoversMidTransferDropViaCheckpoint_andInheritsFacesViaIoU() = runBlocking {
        val modelsRoot = tempFolder.newFolder("lan_models")
        val companionRegistry = FullSimulatedUserAppHarness.createTestTextCompanionRegistry(
            modelsRootDir = modelsRoot,
            tempStagingRootDir = tempFolder.newFolder("lan_staging"),
            embeddingDim = 4,
        )
        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(
                textCompanionLookupOverride = companionRegistry,
            ),
        )
        val server = FakeLanUpgradeServer().also { servers += it }

        val companionZip = ModelImportTestFixtures.createValidV2CompanionZip(
            targetFile = tempFolder.newFile("lan_siglip2.zip"),
            providerId = "imported:semantic:lan_siglip2",
            modelId = "siglip2-base",
            displayName = "LAN SigLIP2",
            tokenizerType = "sentencepiece",
            embeddingDim = 4,
            maxSeqLen = 16,
            pooling = "eos",
            skipEnglishTranslation = true,
            includeTokenTypeIds = false,
            outputRank = 3,
        )
        val lanSpaceId = SemanticVectorSpace(
            providerId = "imported:semantic:lan_siglip2",
            modelId = "siglip2-base",
            modelVersion = 1,
            dimension = 4,
        ).spaceId
        server.activeSpaceId = lanSpaceId
        server.registerTextPackage(lanSpaceId, companionZip.readBytes())

        // Seed 1 local photo (with existing annotated face for IoU >= 0.5 inheritance) and 1 local video
        val photoFile = File(h.mediaFactory.tempRoot, "a_lan_photo.jpg").apply {
            writeBytes(PortableLibraryFixtures.minimalPngBytes())
        }
        val videoFile = File(h.mediaFactory.tempRoot, "b_lan_video.mp4").apply {
            writeBytes(ByteArray(1024) { (it % 251).toByte() })
        }
        val localPhoto = MediaEntity(
            filePath = photoFile.absolutePath,
            fileName = photoFile.name,
            mediaType = MediaType.IMAGE,
            capturedAtMs = 10_000L,
            modifiedAtMs = 10_000L,
            parentPath = photoFile.parent ?: "/",
            fileSize = photoFile.length(),
            syncTier = "LOCAL",
        )
        val localVideo = MediaEntity(
            filePath = videoFile.absolutePath,
            fileName = videoFile.name,
            mediaType = MediaType.VIDEO,
            capturedAtMs = 9_000L,
            modifiedAtMs = 9_000L,
            parentPath = videoFile.parent ?: "/",
            fileSize = videoFile.length(),
            durationMs = 30_000L,
            syncTier = "LOCAL",
        )
        h.database.mediaDao().insertAll(listOf(localPhoto, localVideo))

        // Seed old LOCAL face with "Alice" + "家人" tag for IoU >= 0.5 inheritance
        val codec = FaceClusterer()
        val oldCid = "local_alice_cid"
        val oldUuid = "clu-local-alice"
        h.database.faceClusterDao().ensureActiveGeneration(1000L)
        h.database.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, oldCid, "Alice", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = oldUuid),
        )
        h.database.faceClusterTagDao().upsert(FaceClusterTagEntity(oldUuid, "家人", "家人"))
        h.database.faceDao().insertFace(
            FaceEntity(
                filePath = localPhoto.filePath,
                clusterId = oldCid,
                clusterUuid = oldUuid,
                personName = "Alice",
                embedding = codec.serializeEmbedding(floatArrayOf(1f, 0f, 0f, 0f)),
                boxLeft = 0.10f,
                boxTop = 0.10f,
                boxRight = 0.40f,
                boxBottom = 0.40f,
            ),
        )

        val verbatimFaceKey = "fe".repeat(32)
        server.imageUpgradeHandler = {
            JSONObject().apply {
                put(
                    "embeddings",
                    JSONArray().put(
                        JSONObject().apply {
                            put("spaceId", lanSpaceId)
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
                put("ocrText", "LAN_OCR_TEXT")
                put("vlmSummary", "Family picnic afternoon")
                put("aiLabels", JSONArray(listOf("picnic", "park")))
                put("sceneType", "outdoor")
                put("mediaDomain", "photo")
                put("qualityScore", 0.94)
                put(
                    "faces",
                    JSONArray().put(
                        JSONObject().apply {
                            put("boxLeft", 0.11)
                            put("boxTop", 0.11)
                            put("boxRight", 0.40)
                            put("boxBottom", 0.40)
                            put("embedding", JSONArray(listOf(1.0, 0.0, 0.0, 0.0)))
                            put("confidence", 0.99)
                            put("faceKey", verbatimFaceKey)
                        },
                    ),
                )
                put("syncTier", "PC_HIGH")
            }
        }
        server.videoProcessHandler = { req ->
            JSONObject().apply {
                put("sessionId", req.sessionId)
                put("syncTier", "PC_HIGH")
                put("faces", JSONArray())
                put(
                    "segmentEmbeddings",
                    JSONArray().put(
                        JSONObject().apply {
                            put("segmentIndex", 0)
                            put("startMs", 5_000L)
                            put("endMs", 15_000L)
                            put("spaceId", lanSpaceId)
                            put("vector", JSONArray(listOf(0.0, 1.0, 0.0, 0.0)))
                            put("dimension", 4)
                            put("codecId", "float32-le")
                            put("formatVersion", 1)
                            put("modelVersion", 1)
                            put("syncTier", "PC_HIGH")
                        },
                    ),
                )
                put("asrText", "Happy birthday song")
                put("ocrText", "CAKE_SHOP")
                put("vlmSummary", "Candlelight cake cutting")
                put(
                    "featureStore",
                    JSONArray().put(
                        JSONObject().apply {
                            put("pluginId", VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS)
                            put("featureType", "timeline_markers")
                            put(
                                "dataJson",
                                JSONArray().put(
                                    JSONObject().apply {
                                        put("timestampMs", 5_000L)
                                        put("kind", "asr")
                                        put("label", "Happy birthday")
                                    },
                                ).toString(),
                            )
                            put("schemaJson", "{}")
                            put("modelVersion", 1)
                        },
                    ),
                )
                put("aiLabels", JSONArray(listOf("birthday", "cake")))
                put("sceneType", "indoor")
                put("mediaDomain", "photo")
                put("qualityScore", 0.91)
            }
        }

        // Request 1 = /capabilities, Request 2 = /text_package.zip, Request 3 = /upgrade/image (photo),
        // Request 4 = /upgrade/video/upload chunk 0 -> inject 503 mid-transfer drop!
        server.injectFailureOnRequestIndex(oneBasedIndex = 4, statusCode = 503, detail = "Mid-transfer drop")

        val client = LanMediaUpgradeClient(
            context = h.context,
            database = h.database,
            textCompanionRegistry = companionRegistry,
            chunkSizeBytes = 400,
        )
        LanUpgradeWorker.testClientProvider = { client }

        val firstRun = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(1, firstRun.upgradedCount)
        assertEquals(1, firstRun.failedCount)
        assertTrue(firstRun.hasMorePending)
        assertTrue(companionRegistry.hasSpace(lanSpaceId))
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(localPhoto.filePath)!!.syncTier)
        assertEquals("LOCAL", h.database.mediaDao().getByFilePathLight(localVideo.filePath)!!.syncTier)
        assertEquals(LanMediaUpgradeClient.STATUS_FAILED, h.database.lanUpgradeCheckpointDao().get(localVideo.filePath)!!.status)

        // Verify IoU >= 0.5 inheritance preserved "Alice" + "家人" tag & verbatim faceKey on upgraded photo
        val newPhotoFace = h.database.faceDao().getByFilePath(localPhoto.filePath).single()
        assertEquals(verbatimFaceKey, newPhotoFace.faceKey)
        assertEquals("Alice", h.database.faceClusterDao().latestPersonName(newPhotoFace.clusterId!!))
        val newUuid = h.database.faceClusterDao().latestClusterUuid(newPhotoFace.clusterId!!)!!
        assertEquals(listOf("家人"), h.database.faceClusterTagDao().getActiveForCluster(newUuid).map { it.tagName })

        // Clear failure injection and resume via LanUpgradeWorker
        server.clearFailureInjections()
        LanUpgradeWorker.enqueue(
            context = h.context,
            serverBaseUrl = server.baseUrl,
            existingWorkPolicy = ExistingWorkPolicy.KEEP,
            requiresCharging = true,
        )
        val enqueued = h.workManagerHelper.getWorkInfosForUniqueWork(h.context, LanUpgradeWorker.UNIQUE_WORK_NAME)
        assertEquals(1, enqueued.size)
        assertEquals(WorkInfo.State.ENQUEUED, enqueued.first().state)

        val worker = TestListenableWorkerBuilder<LanUpgradeWorker>(h.context)
            .setInputData(
                workDataOf(
                    LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl,
                    LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 10,
                ),
            )
            .build()
        val workerResult = worker.doWork()
        assertTrue(workerResult is androidx.work.ListenableWorker.Result.Success)

        // Photo was NOT re-uploaded (still exactly 1 /upgrade/image call total)
        assertEquals(1, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/image" })
        // Video had 1 failed chunk 0 attempt + 3 resumed chunks (400 + 400 + 224) and 1 /process call
        assertEquals(4, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/video/upload" })
        assertEquals(1, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/video/process" })

        val upgradedVideo = h.database.mediaDao().getByFilePathLight(localVideo.filePath)!!
        assertEquals("PC_HIGH", upgradedVideo.syncTier)
        assertEquals("CAKE_SHOP", upgradedVideo.ocrText)
        assertFalse(upgradedVideo.ocrText!!.contains("Happy birthday"))
        assertEquals(1, h.database.videoSegmentEmbeddingDao().getByFilePathInSpace(localVideo.filePath, lanSpaceId).size)
        assertEquals(1, EditionUiContribution.loadVideoMarkers(h.albumViewModel, localVideo.filePath).size)
        assertTrue(localVideo.filePath in h.database.mediaDao().searchTopPathsByFts("birthday", 10))
        assertTrue(localVideo.filePath in h.database.mediaDao().searchTopPathsByFts("Candlelight", 10))
        assertEquals(
            LanMediaUpgradeClient.STATUS_COMPLETED,
            h.database.lanUpgradeCheckpointDao().get(localVideo.filePath)!!.status,
        )
    }
}
