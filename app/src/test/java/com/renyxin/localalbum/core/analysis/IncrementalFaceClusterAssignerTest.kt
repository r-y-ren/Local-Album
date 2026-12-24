package com.renyxin.localalbum.core.analysis

import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterPrototypeEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MaintenanceRunEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class IncrementalFaceClusterAssignerTest {

    private class InMemoryFaceStore {
        val faces = LinkedHashMap<Long, FaceEntity>()
        val mediaPrimaryCluster = LinkedHashMap<String, String?>()

        fun addFace(
            faceId: Long,
            filePath: String,
            embedding: String,
            boxLeft: Float = 0.1f,
            boxTop: Float = 0.1f,
            boxRight: Float = 0.5f,
            boxBottom: Float = 0.5f,
            clusterId: String? = null,
            personName: String? = null,
        ) {
            faces[faceId] = FaceEntity(
                faceId = faceId,
                filePath = filePath,
                boxLeft = boxLeft,
                boxTop = boxTop,
                boxRight = boxRight,
                boxBottom = boxBottom,
                embedding = embedding,
                clusterId = clusterId,
                personName = personName,
            )
        }

        fun createFaceDaoMock(): FaceDao {
            return Mockito.mock(FaceDao::class.java) { inv ->
                when (inv.method.name) {
                    "getByFilePaths" -> {
                        @Suppress("UNCHECKED_CAST")
                        val paths = (inv.getArgument<List<String>>(0)).toSet()
                        faces.values.filter { it.filePath in paths }
                    }
                    "updateClusterIds" -> {
                        @Suppress("UNCHECKED_CAST")
                        val faceIds = inv.getArgument<List<Long>>(0)
                        val clusterId = inv.getArgument<String>(1)
                        faceIds.forEach { id ->
                            faces[id]?.let { existing ->
                                faces[id] = existing.copy(clusterId = clusterId)
                            }
                        }
                        Unit
                    }
                    else -> null
                }
            }
        }

        fun createMediaDaoMock(): MediaDao {
            return Mockito.mock(MediaDao::class.java) { inv ->
                when (inv.method.name) {
                    "setFaceClusterId" -> {
                        val path = inv.getArgument<String>(0)
                        val clusterId = inv.getArgument<String?>(1)
                        mediaPrimaryCluster[path] = clusterId
                        Unit
                    }
                    else -> null
                }
            }
        }
    }

    internal class InMemoryFaceClusterDao(
        private val facesStore: MutableMap<Long, FaceEntity>? = null,
    ) : FaceClusterDao() {
        val runs = LinkedHashMap<Pair<String, Long>, MaintenanceRunEntity>()
        val prototypes = LinkedHashMap<Triple<Long, String, Int>, FaceClusterPrototypeEntity>()
        val metas = LinkedHashMap<Pair<Long, String>, FaceClusterMetaEntity>()

        override suspend fun insertRun(run: MaintenanceRunEntity) {
            val key = run.taskType to run.generation
            if (key in runs) {
                throw IllegalStateException("PRIMARY KEY constraint failed for $key")
            }
            runs[key] = run
        }

        override suspend fun maxGeneration(taskType: String): Long =
            runs.values.filter { it.taskType == taskType }.maxOfOrNull { it.generation } ?: 0L

        override suspend fun resumableRun(taskType: String): MaintenanceRunEntity? =
            runs.values
                .filter { it.taskType == taskType && (it.status == MaintenanceRunEntity.STATUS_RUNNING || it.status == MaintenanceRunEntity.STATUS_FINALIZING) }
                .maxByOrNull { it.generation }

        override suspend fun activeRun(taskType: String): MaintenanceRunEntity? =
            runs.values
                .filter { it.taskType == taskType && it.isActive }
                .maxByOrNull { it.generation }

        override suspend fun generationScopedPrototypesAfter(
            generation: Long,
            providerScope: String,
            modelScope: String,
            afterClusterId: String,
            afterPrototypeIndex: Int,
            limit: Int,
        ): List<FaceClusterPrototypeEntity> = emptyList()

        override suspend fun activePrototypesAfter(
            providerScope: String,
            modelScope: String,
            afterClusterId: String,
            afterPrototypeIndex: Int,
            limit: Int,
            taskType: String,
        ): List<FaceClusterPrototypeEntity> {
            val activeGen = activeRun(taskType)?.generation ?: return emptyList()
            return prototypes.values
                .filter {
                    it.generation == activeGen &&
                        it.providerScope == providerScope &&
                        it.modelScope == modelScope &&
                        (it.clusterId > afterClusterId || (it.clusterId == afterClusterId && it.prototypeIndex > afterPrototypeIndex))
                }
                .sortedWith(compareBy<FaceClusterPrototypeEntity> { it.clusterId }.thenBy { it.prototypeIndex })
                .take(limit)
        }

        override suspend fun generationPrototypesAfter(
            generation: Long,
            afterClusterId: String,
            afterPrototypeIndex: Int,
            limit: Int,
        ): List<FaceClusterPrototypeEntity> =
            prototypes.values
                .filter {
                    it.generation == generation &&
                        (it.clusterId > afterClusterId || (it.clusterId == afterClusterId && it.prototypeIndex > afterPrototypeIndex))
                }
                .sortedWith(compareBy<FaceClusterPrototypeEntity> { it.clusterId }.thenBy { it.prototypeIndex })
                .take(limit)

        override suspend fun prototypesForCluster(
            generation: Long,
            clusterId: String,
            limit: Int,
        ): List<FaceClusterPrototypeEntity> =
            prototypes.values
                .filter { it.generation == generation && it.clusterId == clusterId }
                .sortedBy { it.prototypeIndex }
                .take(limit)

        override suspend fun upsertPrototype(prototype: FaceClusterPrototypeEntity) {
            prototypes[Triple(prototype.generation, prototype.clusterId, prototype.prototypeIndex)] = prototype
        }

        override suspend fun upsertPrototypes(prototypes: List<FaceClusterPrototypeEntity>) {
            prototypes.forEach { upsertPrototype(it) }
        }

        override suspend fun upsertMeta(meta: FaceClusterMetaEntity) {
            metas[meta.generation to meta.clusterId] = meta
        }

        override suspend fun getMeta(generation: Long, clusterId: String): FaceClusterMetaEntity? =
            metas[generation to clusterId]

        override suspend fun latestPersonName(clusterId: String): String? =
            metas.values
                .filter { it.clusterId == clusterId && it.personName != null }
                .maxByOrNull { it.generation }
                ?.personName

        override suspend fun latestFacePersonName(clusterId: String): String? =
            facesStore?.values
                ?.firstOrNull { it.clusterId == clusterId && !it.personName.isNullOrBlank() }
                ?.personName

        override suspend fun latestStatus(clusterId: String): String? =
            metas.values
                .filter { it.clusterId == clusterId }
                .maxByOrNull { it.generation }
                ?.status

        override suspend fun latestClusterUuid(clusterId: String): String? =
            metas.values
                .filter { it.clusterId == clusterId && !it.clusterUuid.isNullOrBlank() }
                .maxByOrNull { it.generation }
                ?.clusterUuid

        override suspend fun backfillClusterUuidInMeta(clusterId: String, clusterUuid: String, now: Long): Int {
            var count = 0
            metas.entries.toList().forEach { (key, value) ->
                if (value.clusterId == clusterId && value.clusterUuid.isNullOrBlank()) {
                    metas[key] = value.copy(clusterUuid = clusterUuid, updatedAt = now)
                    count++
                }
            }
            return count
        }

        override suspend fun backfillClusterUuidInFaces(clusterId: String, clusterUuid: String): Int {
            var count = 0
            facesStore?.entries?.toList()?.forEach { (id, face) ->
                if (face.clusterId == clusterId && face.clusterUuid.isNullOrBlank()) {
                    facesStore[id] = face.copy(clusterUuid = clusterUuid)
                    count++
                }
            }
            return count
        }

        override suspend fun updateNameInAllGenerations(clusterId: String, name: String?, now: Long): Int {
            var count = 0
            metas.entries.toList().forEach { (key, value) ->
                if (value.clusterId == clusterId) {
                    val uuid = value.clusterUuid?.takeIf { it.isNotBlank() } ?: defaultClusterUuid(clusterId)
                    metas[key] = value.copy(personName = name, clusterUuid = uuid, updatedAt = now)
                    count++
                }
            }
            return count
        }

        override suspend fun updateStatusInAllGenerations(clusterId: String, status: String, now: Long): Int {
            var count = 0
            metas.entries.toList().forEach { (key, value) ->
                if (value.clusterId == clusterId) {
                    val uuid = value.clusterUuid?.takeIf { it.isNotBlank() } ?: defaultClusterUuid(clusterId)
                    metas[key] = value.copy(status = status, clusterUuid = uuid, updatedAt = now)
                    count++
                }
            }
            return count
        }

        override suspend fun updateLegacyFaceNames(clusterId: String, name: String?) {
            facesStore?.entries?.toList()?.forEach { (id, face) ->
                if (face.clusterId == clusterId) {
                    facesStore[id] = face.copy(personName = name)
                }
            }
        }

        override suspend fun deletePrototypesForCluster(clusterId: String) {
            prototypes.entries.removeIf { it.value.clusterId == clusterId }
        }

        override suspend fun deleteMetaForCluster(clusterId: String) {
            metas.entries.removeIf { it.value.clusterId == clusterId }
        }

        override suspend fun advanceCursor(
            generation: Long,
            cursorFaceId: String,
            scanned: Int,
            eligible: Int,
            failed: Int,
            now: Long,
            taskType: String,
        ): Int {
            val key = taskType to generation
            val existing = runs[key] ?: return 0
            if (existing.status != MaintenanceRunEntity.STATUS_RUNNING) return 0
            runs[key] = existing.copy(
                cursorPath = cursorFaceId,
                scannedCount = existing.scannedCount + scanned,
                eligibleCount = existing.eligibleCount + eligible,
                failedCount = existing.failedCount + failed,
                updatedAt = now,
                error = null,
            )
            return 1
        }

        override suspend fun markFinalizing(generation: Long, now: Long, taskType: String): Int {
            val key = taskType to generation
            val existing = runs[key] ?: return 0
            if (existing.status != MaintenanceRunEntity.STATUS_RUNNING) return 0
            runs[key] = existing.copy(status = MaintenanceRunEntity.STATUS_FINALIZING, updatedAt = now)
            return 1
        }

        override suspend fun markFailed(generation: Long, error: String, now: Long, taskType: String): Int {
            val key = taskType to generation
            val existing = runs[key] ?: return 0
            if (existing.status != MaintenanceRunEntity.STATUS_RUNNING && existing.status != MaintenanceRunEntity.STATUS_FINALIZING) {
                return 0
            }
            runs[key] = existing.copy(status = MaintenanceRunEntity.STATUS_FAILED, error = error, updatedAt = now)
            return 1
        }

        override suspend fun deactivateOtherActive(taskType: String, activeGeneration: Long) {
            runs.entries.toList().forEach { (key, run) ->
                if (run.taskType == taskType && run.isActive && run.generation != activeGeneration) {
                    runs[key] = run.copy(isActive = false)
                }
            }
        }

        override suspend fun activate(generation: Long, now: Long, taskType: String): Int {
            val key = taskType to generation
            val existing = runs[key] ?: return 0
            if (existing.status != MaintenanceRunEntity.STATUS_FINALIZING) return 0
            runs[key] = existing.copy(
                status = MaintenanceRunEntity.STATUS_COMPLETED,
                isActive = true,
                error = null,
                updatedAt = now,
                completedAt = now,
            )
            return 1
        }
    }

    private val clusterer = FaceClusterer()

    private fun aliceVec(jitter: Float = 0f): String =
        clusterer.serializeEmbedding(floatArrayOf(1f, jitter, 0f, 0f))

    private fun bobVec(jitter: Float = 0f): String =
        clusterer.serializeEmbedding(floatArrayOf(0f, 1f, jitter, 0f))

    private fun charlieVec(jitter: Float = 0f): String =
        clusterer.serializeEmbedding(floatArrayOf(0f, 0f, 1f, jitter))

    private fun daveVec(jitter: Float = 0f): String =
        clusterer.serializeEmbedding(floatArrayOf(0f, 0f, jitter, 1f))

    private fun createAssigner(
        store: InMemoryFaceStore,
        clusterDao: InMemoryFaceClusterDao,
    ): IncrementalFaceClusterAssigner = IncrementalFaceClusterAssigner(
        mediaDao = store.createMediaDaoMock(),
        faceDao = store.createFaceDaoMock(),
        faceClusterDao = clusterDao,
        providerScope = "model:insightface",
        modelScope = "dim:4",
        faceClusterer = clusterer,
    )

    @Test
    fun `fresh install three 24-photo batches produce zero cluster fragmentation`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        val assigner = createAssigner(store, clusterDao)

        var faceId = 1L
        val batches = (1..3).map { batchIdx ->
            (0 until 24).map { i ->
                val path = "/dcim/b${batchIdx}_p$i.jpg"
                val isAlice = i % 2 == 0
                val jitter = ((batchIdx * 24 + i) % 5) * 0.005f
                store.addFace(faceId++, path, if (isAlice) aliceVec(jitter) else bobVec(jitter))
                path
            }
        }

        batches.forEach { batch -> assigner.assign(batch) }

        val activeRun = requireNotNull(clusterDao.activeRun())
        assertEquals(1L, activeRun.generation)
        assertEquals(MaintenanceRunEntity.STATUS_COMPLETED, activeRun.status)
        assertTrue(activeRun.isActive)

        val aliceClusters = store.faces.values.filter { it.faceId % 2 == 1L }.map { it.clusterId }.toSet()
        val bobClusters = store.faces.values.filter { it.faceId % 2 == 0L }.map { it.clusterId }.toSet()
        assertEquals("All 36 Alice photos across 3 batches must share 1 cluster", 1, aliceClusters.size)
        assertEquals("All 36 Bob photos across 3 batches must share 1 cluster", 1, bobClusters.size)
        val aliceCid = requireNotNull(aliceClusters.single())
        val bobCid = requireNotNull(bobClusters.single())
        assertNotEquals(aliceCid, bobCid)

        assertNotNull(clusterDao.getMeta(1L, aliceCid))
        assertNotNull(clusterDao.getMeta(1L, bobCid))
        assertTrue(clusterDao.prototypesForCluster(1L, aliceCid, 3).isNotEmpty())
        assertTrue(clusterDao.prototypesForCluster(1L, bobCid, 3).isNotEmpty())
    }

    @Test
    fun `singleton noise face in batch 1 persists prototype and matches batch 2`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        val assigner = createAssigner(store, clusterDao)

        store.addFace(1L, "/dcim/charlie_1.jpg", charlieVec(0f))
        assigner.assign(listOf("/dcim/charlie_1.jpg"))

        val cid1 = requireNotNull(store.faces[1L]?.clusterId)
        assertNotNull(clusterDao.getMeta(1L, cid1))
        assertEquals(1, clusterDao.prototypesForCluster(1L, cid1, 3).size)

        store.addFace(2L, "/dcim/charlie_2.jpg", charlieVec(0.01f))
        assigner.assign(listOf("/dcim/charlie_2.jpg"))

        assertEquals(cid1, store.faces[2L]?.clusterId)
    }

    @Test
    fun `new cluster in active generation persists prototype and meta for subsequent batch`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        val assigner = createAssigner(store, clusterDao)

        store.addFace(1L, "/dcim/alice_1.jpg", aliceVec())
        assigner.assign(listOf("/dcim/alice_1.jpg"))

        store.addFace(2L, "/dcim/dave_1.jpg", daveVec(0f))
        assigner.assign(listOf("/dcim/dave_1.jpg"))
        val daveCid = requireNotNull(store.faces[2L]?.clusterId)
        assertNotNull(clusterDao.getMeta(1L, daveCid))

        store.addFace(3L, "/dcim/dave_2.jpg", daveVec(0.01f))
        assigner.assign(listOf("/dcim/dave_2.jpg"))
        assertEquals(daveCid, store.faces[3L]?.clusterId)
    }

    @Test
    fun `multi-face group photo assigns distinct face clusterIds and largest face as primary media clusterId`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        val assigner = createAssigner(store, clusterDao)

        // Large Alice face (0.5x0.5 = 0.25) and smaller Bob face (0.2x0.2 = 0.04) in one group photo
        store.addFace(1L, "/dcim/group.jpg", aliceVec(), 0.1f, 0.1f, 0.6f, 0.6f)
        store.addFace(2L, "/dcim/group.jpg", bobVec(), 0.7f, 0.2f, 0.9f, 0.4f)

        assigner.assign(listOf("/dcim/group.jpg"))

        val aliceCid = requireNotNull(store.faces[1L]?.clusterId)
        val bobCid = requireNotNull(store.faces[2L]?.clusterId)
        assertNotEquals(aliceCid, bobCid)
        assertEquals(aliceCid, store.mediaPrimaryCluster["/dcim/group.jpg"])
    }

    @Test
    fun `bootstrap recovers cleanly after failed prior maintenance run without PK collision`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        clusterDao.insertRun(
            MaintenanceRunEntity(
                taskType = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
                generation = 1L,
                status = MaintenanceRunEntity.STATUS_FAILED,
                isActive = false,
            ),
        )
        val assigner = createAssigner(store, clusterDao)

        store.addFace(1L, "/dcim/alice_1.jpg", aliceVec())
        assigner.assign(listOf("/dcim/alice_1.jpg"))

        val activeRun = requireNotNull(clusterDao.activeRun())
        assertEquals(2L, activeRun.generation)
        assertEquals(MaintenanceRunEntity.STATUS_COMPLETED, activeRun.status)
        assertTrue(activeRun.isActive)
    }

    @Test
    fun `bootstrapped active generation is compatible with FaceClusterMaintenanceWorker gen 2 publish`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        val assigner = createAssigner(store, clusterDao)

        store.addFace(1L, "/dcim/alice_1.jpg", aliceVec())
        assigner.assign(listOf("/dcim/alice_1.jpg"))

        // Maintenance worker checks resumableRun() -> must be null because gen 1 is COMPLETED
        assertNull(clusterDao.resumableRun())
        assertEquals(1L, clusterDao.maxGeneration(MaintenanceRunEntity.TASK_FACE_PROTOTYPES))

        // Maintenance builds gen 2 while gen 1 stays active
        clusterDao.insertRun(
            MaintenanceRunEntity(
                taskType = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
                generation = 2L,
                status = MaintenanceRunEntity.STATUS_RUNNING,
                isActive = false,
            ),
        )
        assertEquals(1L, clusterDao.activeRun()?.generation)
        assertEquals(1, clusterDao.markFinalizing(2L, 200L))
        assertTrue(clusterDao.publish(2L, 300L))
        assertEquals(2L, clusterDao.activeRun()?.generation)
        assertEquals(false, clusterDao.runs[MaintenanceRunEntity.TASK_FACE_PROTOTYPES to 1L]?.isActive)
    }

    @Test
    fun `single assign call exceeding 500 paths bootstraps chunk 1 and matches in chunk 2`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        val assigner = createAssigner(store, clusterDao)

        val paths = (1..520).map { idx ->
            val path = "/dcim/bulk_$idx.jpg"
            store.addFace(idx.toLong(), path, aliceVec((idx % 3) * 0.002f))
            path
        }

        assigner.assign(paths)

        val clusterIds = store.faces.values.map { it.clusterId }.toSet()
        assertEquals("All 520 faces across both chunks must unify into 1 cluster", 1, clusterIds.size)
        assertEquals(1L, clusterDao.activeRun()?.generation)
    }

    @Test
    fun `zero-norm and corrupted faces are skipped without creating an empty generation`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        val assigner = createAssigner(store, clusterDao)

        store.addFace(1L, "/dcim/zero.jpg", "0.0,0.0,0.0,0.0")
        store.addFace(2L, "/dcim/corrupt.jpg", "NaN,0.1,0.2,0.3")
        assigner.assign(listOf("/dcim/zero.jpg", "/dcim/corrupt.jpg"))

        assertNull("Invalid-only batch must not bootstrap an empty active generation", clusterDao.activeRun())
        assertNull(store.faces[1L]?.clusterId)
        assertNull(store.faces[2L]?.clusterId)

        // Mixed batch assigns valid face and skips invalid face
        store.addFace(3L, "/dcim/valid.jpg", aliceVec())
        assigner.assign(listOf("/dcim/zero.jpg", "/dcim/valid.jpg"))

        assertEquals(1L, clusterDao.activeRun()?.generation)
        assertNull(store.faces[1L]?.clusterId)
        assertNotNull(store.faces[3L]?.clusterId)
    }

    @Test
    fun `pre-existing gen 0 metadata name and hidden status are preserved when ensureClusterMeta runs on gen 1`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)

        // Simulate pre-bootstrap rename & hide at gen 0, and active gen 1 prototype for same cluster
        val clusterId = "cluster-pre-existing"
        clusterDao.setPersonName(clusterId, "妈妈", now = 100L)
        clusterDao.setClusterStatus(clusterId, FaceClusterMetaEntity.STATUS_HIDDEN, now = 110L)

        // Create active gen 1 with a prototype for clusterId but no gen 1 meta yet
        val gen1 = clusterDao.ensureActiveGeneration(now = 200L)
        clusterDao.upsertPrototype(
            FaceClusterPrototypeEntity(
                generation = gen1,
                clusterId = clusterId,
                prototypeIndex = 0,
                embedding = aliceVec(),
                sampleCount = 1L,
                providerScope = "model:insightface",
                modelScope = "dim:4",
            ),
        )

        val assigner = createAssigner(store, clusterDao)
        store.addFace(1L, "/dcim/mom.jpg", aliceVec(0.01f))
        assigner.assign(listOf("/dcim/mom.jpg"))

        assertEquals(clusterId, store.faces[1L]?.clusterId)
        val gen1Meta = requireNotNull(clusterDao.getMeta(gen1, clusterId))
        assertEquals("妈妈", gen1Meta.personName)
        assertEquals(FaceClusterMetaEntity.STATUS_HIDDEN, gen1Meta.status)
    }

    @Test
    fun `two identical small valid embeddings in batch 1 unify into one single cluster`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)
        val assigner = createAssigner(store, clusterDao)

        val smallSerialized = "0.000500,0.000000,0.000000,0.000000"
        store.addFace(1L, "/dcim/small_1.jpg", smallSerialized)
        store.addFace(2L, "/dcim/small_2.jpg", smallSerialized)

        assigner.assign(listOf("/dcim/small_1.jpg", "/dcim/small_2.jpg"))

        val cid1 = requireNotNull(store.faces[1L]?.clusterId)
        val cid2 = requireNotNull(store.faces[2L]?.clusterId)
        assertEquals("Two identical small valid faces in batch 1 must share 1 cluster", cid1, cid2)
        assertEquals(1, clusterDao.prototypesForCluster(1L, cid1, 3).size)
    }

    @Test
    fun `assignFaces clusters unclustered 512d external faces into isolated portable scope`() = runBlocking {
        val store = InMemoryFaceStore()
        val clusterDao = InMemoryFaceClusterDao(store.faces)

        fun vec512(hotIndex: Int): String = FloatArray(512) { idx ->
            if (idx == hotIndex) 1.0f else 0.0f
        }.joinToString(",")

        val extPath1 = "ext://pc-lib/2026/a1.jpg"
        val extPath2 = "ext://pc-lib/2026/a2.jpg"
        val extPathOther = "ext://pc-lib/2026/b1.jpg"
        store.addFace(101L, extPath1, vec512(0))
        store.addFace(102L, extPath2, vec512(0))
        store.addFace(103L, extPathOther, vec512(1))
        val f1 = store.faces.getValue(101L)
        val f2 = store.faces.getValue(102L)
        val f3 = store.faces.getValue(103L)

        val assigner = IncrementalFaceClusterAssigner(
            mediaDao = store.createMediaDaoMock(),
            faceDao = store.createFaceDaoMock(),
            faceClusterDao = clusterDao,
            providerScope = "portable:face",
            modelScope = "dim:512",
        )
        val result = assigner.assignFaces(listOf(f1, f2, f3))

        assertEquals(2, result.matchedClusterCount)
        val cid1 = requireNotNull(store.faces[101L]?.clusterId)
        val cid2 = requireNotNull(store.faces[102L]?.clusterId)
        val cid3 = requireNotNull(store.faces[103L]?.clusterId)
        assertEquals(cid1, cid2)
        assertTrue(cid1 != cid3)
        assertEquals(cid1, store.mediaPrimaryCluster[extPath1])
        assertEquals(cid3, store.mediaPrimaryCluster[extPathOther])
        val proto = clusterDao.activePrototypesAfter("portable:face", "dim:512", "", -1, 10)
        assertEquals(2, proto.size)
        assertTrue(proto.all { it.providerScope == "portable:face" && it.modelScope == "dim:512" })
    }
}
