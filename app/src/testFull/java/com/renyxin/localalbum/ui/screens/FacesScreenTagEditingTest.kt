package com.renyxin.localalbum.ui.screens

import android.app.Application
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.search.FtsQueryBuilder
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.RoomLibrarySeeder
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class FacesScreenTagEditingTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var harness: FullSimulatedUserAppHarness? = null

    private fun createHarness(): FullSimulatedUserAppHarness =
        FullSimulatedUserAppHarness(SimulatedUserAppHarness.HarnessConfig()).also { harness = it }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    @Test
    fun directTapName_opensIdentityEditor_persistsTagAndName_updatesFts_andQueuesOfflineDeltas() {
        val h = createHarness()
        val extPath = "ext://vol-t7/DCIM/trip.jpg"
        val clusterId = "cluster_raw_1"
        runBlocking {
            h.database.libraryVolumeDao().upsert(
                LibraryVolumeEntity(
                    libraryId = "vol-t7",
                    alias = "T7",
                    transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                    safTreeUri = "content://com.android.externalstorage/tree/primary",
                    isOnline = false,
                ),
            )
            h.seeder.seedMedia(
                listOf(
                    MediaEntity(
                        filePath = extPath,
                        fileName = "trip.jpg",
                        mediaType = MediaType.IMAGE,
                        capturedAtMs = 1_735_689_600_000L,
                        modifiedAtMs = 1_735_689_600_000L,
                        parentPath = "ext://vol-t7/DCIM",
                        fileSize = 1024L,
                        libraryId = "vol-t7",
                        mediaKey = "mk-trip-1",
                        isOnline = true,
                        faceClusterId = clusterId,
                    ),
                ),
                withReadyThumbs = false,
            )
            // Intentionally insert face WITHOUT any face_cluster_meta row
            h.database.faceDao().insertFace(
                FaceEntity(
                    filePath = extPath,
                    clusterId = clusterId,
                    personName = null,
                    embedding = RoomLibrarySeeder.defaultFaceEmbedding(clusterId).joinToString(","),
                    boxLeft = 0.2f,
                    boxTop = 0.2f,
                    boxRight = 0.6f,
                    boxBottom = 0.6f,
                    thumbnailPath = null,
                    faceKey = "fk-trip-1",
                    clusterUuid = null,
                ),
            )
            h.seeder.commitAndPublish()
        }

        h.mountPhoneApp(composeRule)
        ComposeE2eUtils.scrollQuickAccessToKey(composeRule, "edition-primary")
        ComposeE2eUtils.waitUntilText(composeRule, "人物").performClick()

        // Card displays fallback cluster name and has no thumbnail (uses fallback icon with contentDescription)
        ComposeE2eUtils.waitUntilText(composeRule, "人物 cluste").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("人物 cluste").assertIsDisplayed()

        // Direct tap on the cluster name opens FaceIdentityEditorDialog immediately
        composeRule.onNodeWithText("人物 cluste").performClick()
        ComposeE2eUtils.waitUntilText(composeRule, "为人物命名").assertIsDisplayed()

        val textInputs = composeRule.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        // First field: personName
        textInputs[0].performTextClearance()
        textInputs[0].performTextInput("小明")
        // Second field: identity tag input
        textInputs[1].performTextInput("家人")
        ComposeE2eUtils.pumpAndSettle(composeRule)
        composeRule.onNodeWithText("添加").performClick()
        ComposeE2eUtils.pumpAndSettle(composeRule)

        // Tag chip is shown inside dialog, then confirm rename
        ComposeE2eUtils.waitUntilExists(
            composeRule,
            hasText("家人") and hasAnyAncestor(isDialog()),
        ).assertIsDisplayed()
        composeRule.onNodeWithText("确定").performClick()

        // Card updates reactively with name + identity tag chip
        ComposeE2eUtils.waitUntilText(composeRule, "小明").assertIsDisplayed()
        ComposeE2eUtils.waitUntilText(composeRule, "家人").assertIsDisplayed()

        // Verify Room persistence, FTS searchability on alias tag, and offline delta queue
        runBlocking {
            val expectedUuid = "clu-$clusterId"
            assertEquals(expectedUuid, h.database.faceClusterDao().latestClusterUuid(clusterId))
            assertEquals("小明", h.database.faceClusterDao().latestPersonName(clusterId))
            val activeTags = h.database.faceClusterTagDao().getActiveForCluster(expectedUuid)
            assertEquals(listOf("家人"), activeTags.map { it.tagName })

            val ftsHits = h.database.mediaDao().searchTopPathsByFts(
                FtsQueryBuilder.build("家人", KeywordSearchProfile.FULL),
                limit = 20,
            )
            assertTrue("FTS search on identity tag '家人' must hit $extPath", extPath in ftsHits)

            val pendingDeltas = h.database.pendingPortableDeltaDao().getPendingForLibrary("vol-t7", 50)
            assertTrue(
                "Offline external library must queue PERSON_TAG_ADD delta",
                pendingDeltas.any { op ->
                    op.opType == PortableDeltaCodec.OP_PERSON_TAG_ADD &&
                        JSONObject(op.payloadJson).optString("clusterUuid") == expectedUuid &&
                        JSONObject(op.payloadJson).optString("tagName") == "家人"
                },
            )
            assertTrue(
                "Offline external library must queue PERSON_NAME_SET delta",
                pendingDeltas.any { op ->
                    op.opType == PortableDeltaCodec.OP_PERSON_NAME_SET &&
                        JSONObject(op.payloadJson).optString("clusterUuid") == expectedUuid &&
                        JSONObject(op.payloadJson).optString("personName") == "小明"
                },
            )
        }
    }

    @Test
    fun newlyDetectedClusterWithoutMeta_initializesDeterministicUuid_supportsRemoval_andMergeMigratesTags() {
        val h = createHarness()
        runBlocking {
            val photoA = h.seeder.seedPhoto("DCIM/People/raw_a.png", color = Color.RED, faceClusterId = "raw_a")
            val photoB = h.seeder.seedPhoto("DCIM/People/raw_b.png", color = Color.BLUE, faceClusterId = "raw_b")
            // Seed faces WITHOUT face_cluster_meta rows
            h.seeder.seedFace(
                filePath = photoA.filePath,
                clusterId = "raw_a",
                personName = null,
                embedding = RoomLibrarySeeder.defaultFaceEmbedding("raw_a"),
                thumbnailPath = null,
            )
            h.seeder.seedFace(
                filePath = photoB.filePath,
                clusterId = "raw_b",
                personName = null,
                embedding = RoomLibrarySeeder.defaultFaceEmbedding("raw_b"),
                thumbnailPath = null,
            )
            h.seeder.commitAndPublish()

            // 1. Tag raw_a directly with no prior face_cluster_meta row
            assertTrue(h.albumRepository.addPersonIdentityTag("raw_a", "同事"))
            assertTrue(h.albumRepository.addPersonIdentityTag("raw_a", "老友"))
            assertEquals("clu-raw_a", h.database.faceClusterDao().latestClusterUuid("raw_a"))
            assertEquals(
                listOf("同事", "老友").sorted(),
                h.database.faceClusterTagDao().getActiveForCluster("clu-raw_a").map { it.tagName }.sorted(),
            )
            assertTrue(photoA.filePath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("同事", KeywordSearchProfile.FULL), 10))

            // 2. Remove one identity tag -> tombstone written & FTS updated
            assertTrue(h.albumRepository.removePersonIdentityTag("raw_a", "同事"))
            assertEquals(listOf("老友"), h.database.faceClusterTagDao().getActiveForCluster("clu-raw_a").map { it.tagName })
            assertFalse(photoA.filePath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("同事", KeywordSearchProfile.FULL), 10))
            assertTrue(photoA.filePath in h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("老友", KeywordSearchProfile.FULL), 10))

            // 3. setPersonName & setClusterStatus on raw_b without prior meta row -> deterministic clu-raw_b
            h.albumRepository.setPersonName("raw_b", "阿强")
            h.albumRepository.setFaceClusterHidden("raw_b", true)
            assertEquals("clu-raw_b", h.database.faceClusterDao().latestClusterUuid("raw_b"))
            assertEquals(FaceClusterMetaEntity.STATUS_HIDDEN, h.database.faceClusterDao().latestStatus("raw_b"))
            h.albumRepository.setFaceClusterHidden("raw_b", false)
            assertEquals(FaceClusterMetaEntity.STATUS_ACTIVE, h.database.faceClusterDao().latestStatus("raw_b"))

            // 4. Merge raw_a into raw_b -> active tags migrate to clu-raw_b and refresh FTS on target photos
            assertTrue(h.albumRepository.mergeFaceClusters("raw_a", "raw_b"))
            val targetTags = h.database.faceClusterTagDao().getActiveForCluster("clu-raw_b").map { it.tagName }
            assertEquals(listOf("老友"), targetTags)
            assertTrue(h.database.faceClusterTagDao().getActiveForCluster("clu-raw_a").isEmpty())
            val mergedHits = h.database.mediaDao().searchTopPathsByFts(FtsQueryBuilder.build("老友", KeywordSearchProfile.FULL), 10)
            assertTrue(photoA.filePath in mergedHits)
            assertTrue(photoB.filePath in mergedHits)

            // Reactive FaceCluster Flow exposes identityTags & clusterUuid
            val clusters = h.albumRepository.faceClusters.first()
            val merged = clusters.firstOrNull { it.clusterId == "raw_b" }
            assertNotNull(merged)
            assertEquals("clu-raw_b", merged!!.clusterUuid)
            assertEquals(listOf("老友"), merged.identityTags)
        }
    }

    @Test
    fun repeatedTagRemove_doesNotEmitDuplicateDelta_andEnsureClusterUuidPreservesLegacyPersonNameAndExistingMeta() {
        val h = createHarness()
        val extPath = "ext://vol-t7/DCIM/legacy_person.jpg"
        runBlocking {
            h.database.libraryVolumeDao().upsert(
                LibraryVolumeEntity(
                    libraryId = "vol-t7",
                    alias = "T7",
                    transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                    safTreeUri = "content://com.android.externalstorage/tree/primary",
                    isOnline = false,
                ),
            )
            h.seeder.seedMedia(
                listOf(
                    MediaEntity(
                        filePath = extPath,
                        fileName = "legacy_person.jpg",
                        mediaType = MediaType.IMAGE,
                        capturedAtMs = 1_735_689_600_000L,
                        modifiedAtMs = 1_735_689_600_000L,
                        parentPath = "ext://vol-t7/DCIM",
                        fileSize = 512L,
                        libraryId = "vol-t7",
                        mediaKey = "mk-legacy-1",
                        isOnline = true,
                        faceClusterId = "c_legacy",
                    ),
                ),
                withReadyThumbs = false,
            )
            // Legacy cluster: faces.personName is set, no face_cluster_meta row exists
            h.database.faceDao().insertFace(
                FaceEntity(
                    filePath = extPath,
                    clusterId = "c_legacy",
                    personName = "TargetPerson",
                    embedding = RoomLibrarySeeder.defaultFaceEmbedding("c_legacy").joinToString(","),
                    boxLeft = 0.1f,
                    boxTop = 0.1f,
                    boxRight = 0.5f,
                    boxBottom = 0.5f,
                    thumbnailPath = null,
                    faceKey = "fk-legacy-1",
                    clusterUuid = null,
                ),
            )
            h.database.faceClusterDao().ensureActiveGeneration(1000L)
            // Existing cluster with non-empty clusterUuid & custom provider/model/createdAt
            h.database.faceClusterDao().upsertMeta(
                FaceClusterMetaEntity(
                    generation = 1L,
                    clusterId = "c_existing",
                    personName = "ExistingPerson",
                    status = FaceClusterMetaEntity.STATUS_ACTIVE,
                    providerScope = "insightface",
                    modelScope = "buffalo_l",
                    createdAt = 12345L,
                    updatedAt = 12345L,
                    clusterUuid = "clu-existing-custom",
                ),
            )
            h.seeder.commitAndPublish()

            // 1. Tagging legacy cluster initializes meta preserving faces.personName
            assertTrue(h.albumRepository.addPersonIdentityTag("c_legacy", "亲友"))
            assertEquals("TargetPerson", h.database.faceClusterDao().latestPersonName("c_legacy"))

            // 2. First removal emits 1 PERSON_TAG_REMOVE delta; second removal returns false and emits 0 duplicates
            assertTrue(h.albumRepository.removePersonIdentityTag("c_legacy", "亲友"))
            val deltasAfterFirst = h.database.pendingPortableDeltaDao().getPendingForLibrary("vol-t7", 50)
            val removeCountAfterFirst = deltasAfterFirst.count { it.opType == PortableDeltaCodec.OP_PERSON_TAG_REMOVE }
            assertEquals(1, removeCountAfterFirst)

            assertFalse(h.albumRepository.removePersonIdentityTag("c_legacy", "亲友"))
            val deltasAfterSecond = h.database.pendingPortableDeltaDao().getPendingForLibrary("vol-t7", 50)
            assertEquals(deltasAfterFirst.size, deltasAfterSecond.size)
            assertEquals(1, deltasAfterSecond.count { it.opType == PortableDeltaCodec.OP_PERSON_TAG_REMOVE })

            // 3. ensureClusterUuid on existing meta with non-empty clusterUuid does NOT overwrite providerScope/modelScope/createdAt
            val resolvedExisting = h.database.faceClusterDao().ensureClusterUuid("c_existing", now = 99999L)
            assertEquals("clu-existing-custom", resolvedExisting)
            val meta = h.database.faceClusterDao().getMeta(1L, "c_existing")!!
            assertEquals("insightface", meta.providerScope)
            assertEquals("buffalo_l", meta.modelScope)
            assertEquals(12345L, meta.createdAt)
        }
    }
}
