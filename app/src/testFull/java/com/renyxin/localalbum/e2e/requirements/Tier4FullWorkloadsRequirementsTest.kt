package com.renyxin.localalbum.e2e.requirements

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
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
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.portable.ExternalMobileFallbackScanner
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLeaseStatus
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.FtsQueryBuilder
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.storage.LocalStorageBackend
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.worker.LanUpgradeWorker
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeLanUpgradeServer
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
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

/**
 * Tier 4 (Real-World Multi-Feature Application Scenarios) Full-Only E2E Requirement Tests.
 * Covers S4-01, S4-04, S4-05, S4-11, S4-12 (5 scenarios).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier4FullWorkloadsRequirementsTest {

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

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun s4_01_pcIndexedT7SafMount_chineseQueryViaTextCompanionRrf_viewerV2InitialSeekAndMarkerChips() {
        val (_, companionRegistry) = RequirementsFullFixtures.createTestCompanionRegistry(
            tempFolder = tempFolder,
            embeddingDim = 4,
            queryVectorProvider = { _, _ -> floatArrayOf(0f, 1f, 0f, 0f) },
        )
        val siglipZip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("s401_siglip2.zip"),
            providerId = "imported:semantic:s401_siglip2",
            modelId = "siglip2-base",
            displayName = "T7 SigLIP2",
            tokenizerType = "sentencepiece",
            embeddingDim = 4,
            maxSeqLen = 16,
            pooling = "eos",
            skipEnglishTranslation = true,
            outputRank = 3,
            useSpModelFile = true,
        )
        val siglipSpace = runBlocking { companionRegistry.registerFromZip(siglipZip).getOrThrow().spaceId }

        val h = createHarness(
            SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = companionRegistry),
        )
        val evaSpace = SemanticVectorSpace.from(h.fakeSemanticProvider).spaceId
        val libId = "s401-t7"
        val photoRel = "Trips/beach_sunset.jpg"
        val videoRel = "Trips/fireworks.mp4"
        val extPhotoPath = MediaLocator.toExternalPath(libId, photoRel)
        val extVideoPath = MediaLocator.toExternalPath(libId, videoRel)
        val evaQueryVec = FloatArray(64) { if (it == 0) 1f else 0f }
        val orthogonalVec = FloatArray(64) { if (it == 1) 1f else 0f }

        lateinit var localPhoto: com.renyxin.localalbum.data.db.entity.MediaEntity
        runBlocking {
            localPhoto = h.seeder.seedPhoto("DCIM/local_harbor.jpg")
            h.seedDeterministicSemanticCorpus(
                mediaToVector = mapOf(localPhoto to evaQueryVec),
                queryToVector = mapOf("海边日落" to evaQueryVec),
            )

            val t7Backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
            PortableLibraryFixtures.populateLibrary(
                backend = t7Backend,
                alias = "Samsung T7",
                snapshotVersion = "v_s401",
                media = listOf(
                    PortableLibraryFixtures.MediaSeed(photoRel, capturedAtMs = 6_000L),
                    PortableLibraryFixtures.MediaSeed(videoRel, mediaType = "VIDEO", durationMs = 60_000L, capturedAtMs = 7_000L),
                ),
                embeddings = listOf(
                    PortableLibraryFixtures.EmbeddingSeed(photoRel, siglipSpace, floatArrayOf(0f, 1f, 0f, 0f)),
                ),
                videoSegments = listOf(
                    PortableLibraryFixtures.VideoSegmentSeed(videoRel, evaSpace, 0, 0L, 5_000L, orthogonalVec),
                    PortableLibraryFixtures.VideoSegmentSeed(videoRel, evaSpace, 1, 24_000L, 30_000L, evaQueryVec),
                ),
                featureStore = listOf(
                    PortableLibraryFixtures.FeatureStoreSeed(
                        mediaRelPath = videoRel,
                        dataJson = RequirementsFullFixtures.buildMarkersArrayJson(
                            Triple(12_000L, "face", "小明"),
                            Triple(24_000L, "vlm", "烟花绽放"),
                        ),
                    ),
                ),
            )
            val candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/s401", "Samsung T7")
            val probeMeta = h.portableLibraryProbe.probe(t7Backend, candidate) as PortableLibraryProbe.ProbeResult.ExistingLibrary
            assertEquals(libId, probeMeta.metadata.libraryId)
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = candidate,
                backend = t7Backend,
                metadata = probeMeta.metadata,
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, t7Backend)
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.selectMainTab(composeRule, "搜索")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNode(isToggleable()).performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNode(hasSetTextAction()).performTextInput("海边日落")
        ComposeE2eUtils.waitUntilCondition(
            composeRule = composeRule,
            description = "multi-space RRF results contain local EVA02, T7 SigLIP2, and T7 video",
        ) {
            val paths = h.albumRepository.semanticSearchResults.value.map { it.mediaItem.filePath }.toSet()
            localPhoto.filePath in paths && extPhotoPath in paths && extVideoPath in paths
        }

        val videoHit = h.albumRepository.semanticSearchResults.value.first { it.mediaItem.filePath == extVideoPath }
        assertEquals(24_000L, videoHit.initialSeekMs)

        val encoded = encodeScreen(Screen.MediaViewer(extVideoPath, MediaQueryContext.Single, Screen.Search, videoHit.initialSeekMs))!!
        val decoded = decodeScreen(encoded) as Screen.MediaViewer
        assertEquals(24_000L, decoded.initialSeekMs)

        // Tap the video search result ("1:00" duration badge) inside LocalAlbumApp -> navigates via viewer-v2 & renders marker chips
        ComposeE2eUtils.waitUntilText(composeRule, "1:00").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "0:12 · 小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "0:24 · 烟花绽放").assertIsDisplayed()
        composeRule.onNodeWithText("0:12 · 小明").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)
    }

    @Test
    fun s4_04_facesScreenRenameAndTagsAndRemoveFace_pcIouUpgradeAndOfflineCompanionSearch() {
        val (_, companionRegistry) = RequirementsFullFixtures.createTestCompanionRegistry(
            tempFolder = tempFolder,
            embeddingDim = 4,
            queryVectorProvider = { _, _ -> floatArrayOf(1f, 0f, 0f, 0f) },
        )
        val compZip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("s404_comp.zip"),
            providerId = "imported:semantic:s404_comp",
            modelId = "siglip2-s404",
            embeddingDim = 4,
            skipEnglishTranslation = true,
        )
        val compSpace = runBlocking { companionRegistry.registerFromZip(compZip).getOrThrow().spaceId }

        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = companionRegistry))
        val libId = "s404-t7"
        val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
        val rel = "Trips/family.jpg"
        val extPath = MediaLocator.toExternalPath(libId, rel)
        val cidMing = "c_ming"
        val uuidMing = "clu-$cidMing"
        val cidStranger = "c_stranger"
        val uuidStranger = "clu-$cidStranger"
        lateinit var strangerFaceKey: String

        runBlocking {
            val built = PortableLibraryFixtures.populateLibrary(
                backend = backend,
                alias = "T7 Family",
                snapshotVersion = "v1",
                media = listOf(PortableLibraryFixtures.MediaSeed(rel, faceClusterId = cidMing)),
                faces = listOf(
                    PortableLibraryFixtures.FaceSeed(
                        mediaRelPath = rel,
                        clusterId = cidMing,
                        clusterUuid = uuidMing,
                        boxLeft = 0.0f,
                        boxTop = 0.0f,
                        boxRight = 0.75f,
                        boxBottom = 0.5f,
                        withFaceThumb = false,
                    ),
                    PortableLibraryFixtures.FaceSeed(
                        mediaRelPath = rel,
                        clusterId = cidStranger,
                        clusterUuid = uuidStranger,
                        boxLeft = 0.0f,
                        boxTop = 0.5f,
                        boxRight = 0.5f,
                        boxBottom = 1.0f,
                        withFaceThumb = false,
                    ),
                ),
                embeddings = listOf(
                    PortableLibraryFixtures.EmbeddingSeed(rel, compSpace, floatArrayOf(1f, 0f, 0f, 0f)),
                ),
            )
            strangerFaceKey = built.faceKeysByMediaRelPath.getValue(rel)[1]
            h.albumRepository.claimOrMergePortableCandidate(
                candidate = PortableLibraryProbe.ProbeCandidate.Saf("content://t7/s404", "T7 Family"),
                backend = backend,
                metadata = PortableLibraryProbe.LibraryMetadata(libId, "T7 Family"),
            )
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "人物 c_ming").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名").assertIsDisplayed()

        val inputs = composeRule.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        inputs[0].performTextClearance()
        inputs[0].performTextInput("小明")
        inputs[1].performTextInput("家人")
        composeRule.onNodeWithText("添加").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("家人") and hasAnyAncestor(isDialog()))
        inputs[1].performTextInput("弟弟")
        composeRule.onNodeWithText("添加").performClick()
        ComposeE2eUtils.waitUntilExists(composeRule, hasText("弟弟") and hasAnyAncestor(isDialog()))
        composeRule.onNodeWithText("确定").performClick()

        ComposeE2eUtils.waitUntilText(composeRule, "小明").assertIsDisplayed()

        runBlocking {
            // Remove stranger face from cluster (REMOVE_FACE delta)
            h.albumRepository.removePhotoFromFaceCluster(cidStranger, extPath)

            val deviceId = h.externalVolumePreferencesStore.getOrCreateDeviceId()
            ComposeE2eUtils.waitUntilCondition(composeRule, description = "face deltas flushed") {
                val ops = PortableDeltaCodec.parseNdjson(backend.getText(".localalbum/deltas/$deviceId.ndjson").orEmpty())
                ops.any { it.opType == PortableDeltaCodec.OP_PERSON_NAME_SET } &&
                    ops.any { it.opType == PortableDeltaCodec.OP_PERSON_TAG_ADD } &&
                    ops.any { it.opType == PortableDeltaCodec.OP_FACE_REMOVE_OR_REASSIGN }
            }

            // Simulate PC face model upgrade v2 inheriting Ming via IoU == 0.5 and keeping stranger unclustered
            val newCidMing = "c_pc_ming_v2"
            val newUuidMing = "clu-pc-ming-v2"
            val deltaLen = backend.getBytes(".localalbum/deltas/$deviceId.ndjson")!!.size.toLong()
            PortableLibraryFixtures.populateLibrary(
                backend = backend,
                alias = "T7 Family",
                snapshotVersion = "v2_face_model",
                media = listOf(PortableLibraryFixtures.MediaSeed(rel, faceClusterId = newCidMing, syncTier = "PC_HIGH")),
                faces = listOf(
                    PortableLibraryFixtures.FaceSeed(
                        mediaRelPath = rel,
                        clusterId = newCidMing,
                        clusterUuid = newUuidMing,
                        personName = "小明",
                        identityTags = listOf("家人", "弟弟"),
                        boxLeft = 0.25f,
                        boxTop = 0.0f,
                        boxRight = 1.0f,
                        boxBottom = 0.5f,
                        syncTier = "PC_HIGH",
                        withFaceThumb = false,
                    ),
                    PortableLibraryFixtures.FaceSeed(
                        mediaRelPath = rel,
                        clusterId = cidStranger,
                        clusterUuid = uuidStranger,
                        boxLeft = 0.0f,
                        boxTop = 0.5f,
                        boxRight = 0.5f,
                        boxBottom = 1.0f,
                        faceKeyOverride = strangerFaceKey,
                        syncTier = "PC_HIGH",
                        withFaceThumb = false,
                    ),
                ),
                embeddings = listOf(
                    PortableLibraryFixtures.EmbeddingSeed(rel, compSpace, floatArrayOf(1f, 0f, 0f, 0f)),
                ),
                // Keep compactedDeltaOffsets before REMOVE_FACE op or verify replay removes stranger face
                compactedDeltaOffsets = mapOf(deviceId to 0L),
            )
            // Rewrite delta stream containing ONLY the REMOVE_FACE tombstone (already compacted name/tag into v2 snapshot)
            val removeOp = PortableDeltaCodec.faceRemoveOrReassignOp(
                opId = "op-rm-stranger",
                deviceId = deviceId,
                timestampMs = 999_999L,
                faceKey = strangerFaceKey,
                action = "REMOVE",
                filePath = extPath,
            )
            PortableLibraryFixtures.writeDeviceDeltas(backend, deviceId, listOf(removeOp))
            h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, backend)

            assertEquals("小明", h.database.faceClusterDao().latestPersonName(newCidMing))
            assertEquals(setOf("家人", "弟弟"), h.database.faceClusterTagDao().getActiveForCluster(newUuidMing).map { it.tagName }.toSet())
            val strangerRow = h.database.faceDao().getByFilePath(extPath).first { it.faceKey == strangerFaceKey }
            assertNull("Removed face must stay unclustered after PC upgrade", strangerRow.clusterId)

            // Offline search for "弟弟" via FTS & offline companion query embedding
            assertTrue(extPath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("弟弟", KeywordSearchProfile.FULL), 10))
            assertNotNull(companionRegistry.embedQuery(compSpace, "小明"))
        }
    }

    @Test
    fun s4_05_lanFullMediaUpgrade_wifiDropMidVideoUpload_batch1PcHighAndIouInheritance_resumeViaCheckpoint() = runBlocking {
        val (_, companionRegistry) = RequirementsFullFixtures.createTestCompanionRegistry(tempFolder, embeddingDim = 4)
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = companionRegistry))
        val server = createServer()

        val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
            targetFile = tempFolder.newFile("s405_comp.zip"),
            providerId = "imported:semantic:s405",
            modelId = "siglip2-s405",
            embeddingDim = 4,
        )
        val lanSpace = SemanticVectorSpace("imported:semantic:s405", "siglip2-s405", 1, 4).spaceId
        server.activeSpaceId = lanSpace
        server.registerTextPackage(lanSpace, zip.readBytes())

        val photoFile = File(h.mediaFactory.tempRoot, "a_s405_photo.jpg").apply {
            RequirementsFullFixtures.writeJpeg(this, color = Color.BLUE)
        }
        val videoFile = File(h.mediaFactory.tempRoot, "b_s405_video.mp4").apply {
            writeBytes(ByteArray(1100) { (it % 241).toByte() })
        }
        val mPhoto = RequirementsFullFixtures.insertLocalMedia(h.database, photoFile, MediaType.IMAGE)
        val mVideo = RequirementsFullFixtures.insertLocalMedia(h.database, videoFile, MediaType.VIDEO, durationMs = 25_000L)

        val codec = FaceClusterer()
        h.database.faceClusterDao().ensureActiveGeneration(1000L)
        h.database.faceClusterDao().upsertMetaWithClusterUuid(
            FaceClusterMetaEntity(1L, "c_alice", "Alice", FaceClusterMetaEntity.STATUS_ACTIVE, "local", "local", clusterUuid = "clu-alice"),
        )
        h.database.faceClusterTagDao().upsert(FaceClusterTagEntity("clu-alice", "家人", "家人"))
        h.database.faceDao().insertFace(
            FaceEntity(
                filePath = mPhoto.filePath,
                clusterId = "c_alice",
                clusterUuid = "clu-alice",
                personName = "Alice",
                embedding = codec.serializeEmbedding(floatArrayOf(1f, 0f, 0f, 0f)),
                boxLeft = 0.0f,
                boxTop = 0.0f,
                boxRight = 0.75f,
                boxBottom = 0.5f,
            ),
        )

        server.imageUpgradeHandler = {
            JSONObject().apply {
                put("embeddings", JSONArray())
                put("aiLabels", JSONArray(listOf("park")))
                put("faces", JSONArray().put(RequirementsFullFixtures.faceJson(0.25, 0.0, 1.0, 0.5, listOf(1.0, 0.0, 0.0, 0.0))))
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
                            put("startMs", 4_000L)
                            put("endMs", 12_000L)
                            put("spaceId", lanSpace)
                            put("vector", JSONArray(listOf(0.0, 1.0, 0.0, 0.0)))
                            put("dimension", 4)
                            put("codecId", "float32-le")
                            put("formatVersion", 1)
                            put("modelVersion", 1)
                            put("syncTier", "PC_HIGH")
                        },
                    ),
                )
                put("asrText", "Birthday toast")
                put("ocrText", "CAFE_88")
                put("vlmSummary", "Warm cafe celebration")
                put(
                    "featureStore",
                    JSONArray().put(
                        JSONObject().apply {
                            put("pluginId", VideoTimelineMarker.PLUGIN_ID_TIMELINE_MARKERS)
                            put("featureType", "timeline_markers")
                            put("dataJson", RequirementsFullFixtures.buildMarkersArrayJson(Triple(4_000L, "asr", "Birthday toast")))
                            put("schemaJson", "{}")
                            put("modelVersion", 1)
                        },
                    ),
                )
                put("aiLabels", JSONArray(listOf("cafe")))
                put("syncTier", "PC_HIGH")
            }
        }

        // Request 1 = /capabilities, 2 = /text_package.zip, 3 = /upgrade/image, 4 = /upgrade/video/upload chunk 0 (503 drop)
        server.injectFailureOnRequestIndex(oneBasedIndex = 4, statusCode = 503, detail = "Wi-Fi drop")

        val client = LanMediaUpgradeClient(h.context, h.database, companionRegistry, chunkSizeBytes = 400)
        LanUpgradeWorker.testClientProvider = { client }

        val run1 = client.upgradePendingBatch(server.baseUrl, maxItems = 10)
        assertEquals(1, run1.upgradedCount)
        assertEquals(1, run1.failedCount)
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(mPhoto.filePath)!!.syncTier)
        val inheritedFace = h.database.faceDao().getByFilePath(mPhoto.filePath).single()
        assertEquals("Alice", h.database.faceClusterDao().latestPersonName(inheritedFace.clusterId!!))
        val newUuid = h.database.faceClusterDao().latestClusterUuid(inheritedFace.clusterId!!)!!
        assertEquals(listOf("家人"), h.database.faceClusterTagDao().getActiveForCluster(newUuid).map { it.tagName })
        assertEquals(LanMediaUpgradeClient.STATUS_FAILED, h.database.lanUpgradeCheckpointDao().get(mVideo.filePath)!!.status)

        server.expireAllUploadSessions()
        server.clearFailureInjections()

        val worker = TestListenableWorkerBuilder<LanUpgradeWorker>(h.context)
            .setInputData(workDataOf(LanUpgradeWorker.KEY_SERVER_BASE_URL to server.baseUrl, LanUpgradeWorker.KEY_MAX_ITEMS_PER_BATCH to 10))
            .build()
        assertTrue(worker.doWork() is androidx.work.ListenableWorker.Result.Success)
        assertEquals(1, server.recordedRequests.count { it.path == "/api/lan/v1/upgrade/image" })
        assertEquals("PC_HIGH", h.database.mediaDao().getByFilePathLight(mVideo.filePath)!!.syncTier)
        assertEquals(1, EditionUiContribution.loadVideoMarkers(h.albumViewModel, mVideo.filePath).size)
        assertTrue(mVideo.filePath in h.database.mediaDao().searchTopPathsByFts("Birthday", 10))
    }

    @Test
    fun s4_11_unindexedUsbDir_mobileFallbackBlockedByActiveLease_succeedsWhenIdle_thenPcPromotesToPcHigh() = runBlocking {
        val h = createHarness()
        val libId = "s411-usb"
        val usbRoot = tempFolder.newFolder("s411_usb_root")
        val imgFile = RequirementsFullFixtures.writeJpeg(File(usbRoot, "DCIM/trail.jpg"), color = Color.GREEN)
        val fpHead = imgFile.inputStream().use { MediaLocator.computeFingerprintHead(it) }
        val relPath = "DCIM/trail.jpg"
        val mediaKey = MediaLocator.computeMediaKey(libId, relPath, imgFile.length(), fpHead)
        val extPath = MediaLocator.toExternalPath(libId, relPath)

        val localBackend = LocalStorageBackend(libId, usbRoot, initialWritable = true)
        h.storageBackendRegistry.register(localBackend)
        val probeOutcome = h.portableLibraryProbe.probe(
            localBackend,
            PortableLibraryProbe.ProbeCandidate.Local(usbRoot.absolutePath, "Unindexed USB"),
        )
        assertTrue(probeOutcome is PortableLibraryProbe.ProbeResult.UnindexedDirectory)

        val volume = LibraryVolumeEntity(
            libraryId = libId,
            alias = "Unindexed USB",
            transportKind = LibraryVolumeEntity.TRANSPORT_LOCAL,
            localRootPath = usbRoot.absolutePath,
            isOnline = true,
            lastSnapshotVersion = null,
        )
        h.database.libraryVolumeDao().upsert(volume)

        // 1. Active PC lease blocks mobile fallback
        val leaseFile = File(usbRoot, PortableLibraryProbe.SCAN_LEASE_JSON_REL).apply { parentFile!!.mkdirs() }
        leaseFile.writeText(
            """{"ownerDeviceId":"pc-1","ownerName":"PC","heartbeatAtMs":49000,"leaseExpiresAtMs":100000,"processedCount":1,"totalCount":5}""",
        )
        val scanner = ExternalMobileFallbackScanner(
            context = h.context,
            database = h.database,
            storageBackendRegistry = h.storageBackendRegistry,
            capabilityRegistry = RequirementsFullFixtures.createFakeFallbackCapabilities(ocrText = "TRAIL_SIGN"),
            prefsStore = h.externalVolumePreferencesStore,
            syncEngineSupplier = { h.portableSnapshotSyncEngine },
            clockMs = { 50_000L },
        )
        val blocked = scanner.runManualFallback(libId)
        assertFalse(blocked.success)
        assertTrue(blocked.skippedActiveLease)

        // 2. Lease expires/deleted -> mobile fallback writes MOBILE_FALLBACK patch + WebP thumbs
        leaseFile.delete()
        val ok = scanner.runManualFallback(libId)
        assertTrue(ok.success)
        assertEquals("MOBILE_FALLBACK", h.database.mediaDao().getByFilePathLight(extPath)!!.syncTier)
        assertFalse(File(usbRoot, ".localalbum/snapshots").exists())

        // 3. PC later scans and writes PC_HIGH snapshot (compacting the mobile fallback patch) -> promotes MOBILE_FALLBACK -> PC_HIGH
        val patchName = ok.patchRelPath!!.substringAfterLast('/')
        val pcBackend = FakeStorageBackend(libId, StorageChannel.LOCAL, writable = true)
        PortableLibraryFixtures.populateLibrary(
            backend = pcBackend,
            alias = "Unindexed USB",
            snapshotVersion = "v_pc_promoted",
            media = listOf(
                PortableLibraryFixtures.MediaSeed(
                    relPath = relPath,
                    bytes = imgFile.readBytes(),
                    ocrText = "PC_HIGH_TRAIL_SIGN",
                    syncTier = "PC_HIGH",
                ),
            ),
            compactedPatches = listOf(patchName),
        )
        h.storageBackendRegistry.register(pcBackend)
        h.portableSnapshotSyncEngine.mountAndSync(h.database.libraryVolumeDao().getById(libId)!!, pcBackend)

        val promoted = h.database.mediaDao().getByFilePathLight(extPath)!!
        assertEquals("PC_HIGH", promoted.syncTier)
        assertEquals("PC_HIGH_TRAIL_SIGN", promoted.ocrText)
    }

    @Test
    fun s4_12_modelPackageV2SecurityRejections_andFourSpaceLruEvictionAndTrimMemoryWithoutDisplacingEva02() = runBlocking {
        val modelsRoot = tempFolder.newFolder("s412_models")
        val stagingRoot = tempFolder.newFolder("s412_staging")
        val closed = mutableListOf<String>()
        val factory = object : TextCompanionRegistry.CompanionSessionFactory {
            override fun openSession(spaceId: String, textModelFile: File) =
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
        val h = createHarness(SimulatedUserAppHarness.HarnessConfig(textCompanionLookupOverride = registry))

        // 1. Adversarial v2 security rejections
        val adversarialZips = listOf(
            ModelImportTestFixtures.createZipSlipPackage(tempFolder.newFile("adv_slip.zip")),
            ModelImportTestFixtures.createSymlinkZipPackage(tempFolder.newFile("adv_sym.zip")),
            ModelImportTestFixtures.createCustomOpOnnxZipPackage(tempFolder.newFile("adv_custom_op.zip")),
            ModelImportTestFixtures.createExternalDataZipPackage(tempFolder.newFile("adv_ext_data.zip")),
            ModelImportTestFixtures.writeZipEntries(
                tempFolder.newFile("adv_non_semantic.zip"),
                linkedMapOf(
                    "manifest.json" to JSONObject(
                        ModelImportTestFixtures.v2CompanionManifestJson(providerId = "imported:scene:bad_comp"),
                    ).apply { put("slotId", "scene") }.toString().toByteArray(StandardCharsets.UTF_8),
                    "text_model.onnx" to ModelImportTestFixtures.buildMultiInputTextOnnxBytes(
                        inputSpecs = listOf("input_ids" to ModelImportTestFixtures.OnnxElemType.INT64),
                    ),
                    "tokenizer.json" to ModelImportTestFixtures.minimalTokenizerJson().toByteArray(StandardCharsets.UTF_8),
                ),
            ),
        )
        adversarialZips.forEach { badZip ->
            val res = registry.registerFromZip(badZip)
            assertTrue("Adversarial zip ${badZip.name} must fail closed", res.isFailure)
        }
        assertTrue(registry.activeCompanionSpaces().isEmpty())

        // 2. Register 4 valid spaces -> LruCache(3) + onTrimMemory eviction without displacing EVA02-CLIP
        val spaces = (1..4).map { idx ->
            val zip = RequirementsFullFixtures.buildCompanionZipForSpace(
                targetFile = tempFolder.newFile("s412_valid_$idx.zip"),
                providerId = "imported:semantic:s412_$idx",
                modelId = "s412-m-$idx",
                embeddingDim = 4,
            )
            registry.registerFromZip(zip).getOrThrow().spaceId
        }
        assertEquals(4, registry.activeCompanionSpaces().size)

        spaces.take(3).forEach { assertNotNull(registry.embedQuery(it, "hello")) }
        assertEquals(3, registry.cachedSpaceKeys().size)
        assertNotNull(registry.embedQuery(spaces[3], "hello"))
        assertEquals(listOf(spaces[0]), closed)
        assertEquals(setOf(spaces[1], spaces[2], spaces[3]), registry.cachedSpaceKeys())

        registry.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        assertTrue(registry.cachedSpaceKeys().isEmpty())
        assertEquals(4, closed.size)

        // CapabilityRegistryV2 "semantic" slot never displaced
        assertEquals(
            h.fakeSemanticProvider.providerId,
            h.capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")?.providerId,
        )
    }
}
