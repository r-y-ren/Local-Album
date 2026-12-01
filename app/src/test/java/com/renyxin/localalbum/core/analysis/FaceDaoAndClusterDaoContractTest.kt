package com.renyxin.localalbum.core.analysis

import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MaintenanceRunEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceDaoAndClusterDaoContractTest {

    @Test
    fun `setPersonName upserts face_cluster_meta at gen 0 when absent before maintenance`() = runBlocking {
        val faces = LinkedHashMap<Long, FaceEntity>()
        faces[1L] = FaceEntity(
            faceId = 1L,
            filePath = "/dcim/a.jpg",
            boxLeft = 0.1f,
            boxTop = 0.1f,
            boxRight = 0.5f,
            boxBottom = 0.5f,
            embedding = "1,0,0,0",
            clusterId = "c1",
            personName = null,
        )
        val dao = IncrementalFaceClusterAssignerTest.InMemoryFaceClusterDao(faces)

        dao.setPersonName("c1", "妈妈", now = 1000L)

        val meta = requireNotNull(dao.getMeta(0L, "c1"))
        assertEquals("妈妈", meta.personName)
        assertEquals(FaceClusterMetaEntity.STATUS_ACTIVE, meta.status)
        assertEquals("manual", meta.providerScope)
        assertEquals("manual", meta.modelScope)
        assertEquals(1000L, meta.createdAt)
        assertEquals(1000L, meta.updatedAt)
        assertEquals("妈妈", dao.latestPersonName("c1"))
        assertEquals("妈妈", faces[1L]?.personName)
    }

    @Test
    fun `setPersonName upserts at active generation when activeRun exists`() = runBlocking {
        val dao = IncrementalFaceClusterAssignerTest.InMemoryFaceClusterDao()
        dao.insertRun(
            MaintenanceRunEntity(
                taskType = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
                generation = 2L,
                status = MaintenanceRunEntity.STATUS_COMPLETED,
                isActive = true,
            ),
        )

        dao.setPersonName("c2", "爸爸", now = 2000L)

        val meta = requireNotNull(dao.getMeta(2L, "c2"))
        assertEquals("爸爸", meta.personName)
        assertNull(dao.getMeta(0L, "c2"))
    }

    @Test
    fun `setPersonName updates all existing generations without clobbering status scopes or createdAt`() = runBlocking {
        val dao = IncrementalFaceClusterAssignerTest.InMemoryFaceClusterDao()
        dao.upsertMeta(
            FaceClusterMetaEntity(
                generation = 1L,
                clusterId = "c3",
                personName = "旧名",
                status = FaceClusterMetaEntity.STATUS_HIDDEN,
                providerScope = "model:insightface",
                modelScope = "dim:512",
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )
        dao.upsertMeta(
            FaceClusterMetaEntity(
                generation = 2L,
                clusterId = "c3",
                personName = "旧名",
                status = FaceClusterMetaEntity.STATUS_HIDDEN,
                providerScope = "model:insightface",
                modelScope = "dim:512",
                createdAt = 150L,
                updatedAt = 150L,
            ),
        )

        dao.setPersonName("c3", "新名", now = 500L)

        val m1 = requireNotNull(dao.getMeta(1L, "c3"))
        val m2 = requireNotNull(dao.getMeta(2L, "c3"))
        assertEquals("新名", m1.personName)
        assertEquals("新名", m2.personName)
        assertEquals(FaceClusterMetaEntity.STATUS_HIDDEN, m1.status)
        assertEquals("model:insightface", m1.providerScope)
        assertEquals("dim:512", m1.modelScope)
        assertEquals(100L, m1.createdAt)
        assertEquals(500L, m1.updatedAt)
        assertEquals(150L, m2.createdAt)
        assertEquals(500L, m2.updatedAt)
    }

    @Test
    fun `setPersonName with null does not create dummy row when absent and clears all generations when present`() = runBlocking {
        val faces = LinkedHashMap<Long, FaceEntity>()
        faces[1L] = FaceEntity(
            faceId = 1L,
            filePath = "/dcim/a.jpg",
            boxLeft = 0f,
            boxTop = 0f,
            boxRight = 1f,
            boxBottom = 1f,
            embedding = "1,0",
            clusterId = "c_absent",
            personName = "旧脸名",
        )
        val dao = IncrementalFaceClusterAssignerTest.InMemoryFaceClusterDao(faces)

        dao.setPersonName("c_absent", null, now = 300L)
        assertTrue(dao.metas.isEmpty())
        assertNull(faces[1L]?.personName)

        dao.setPersonName("c_present", "朋友", now = 400L)
        assertNotNull(dao.getMeta(0L, "c_present"))
        dao.setPersonName("c_present", null, now = 500L)
        assertNull(dao.getMeta(0L, "c_present")?.personName)
        assertNull(dao.latestPersonName("c_present"))
    }

    @Test
    fun `ensureActiveGeneration returns existing active generation or atomically creates next`() = runBlocking {
        val dao = IncrementalFaceClusterAssignerTest.InMemoryFaceClusterDao()

        val g1 = dao.ensureActiveGeneration(now = 100L)
        assertEquals(1L, g1)
        assertEquals(1L, dao.ensureActiveGeneration(now = 200L))
        assertEquals(1, dao.runs.size)
        val run = requireNotNull(dao.activeRun())
        assertEquals(MaintenanceRunEntity.STATUS_COMPLETED, run.status)
        assertTrue(run.isActive)
    }

    @Test
    fun `publish failure preserves existing active generation instead of leaving zero active runs`() = runBlocking {
        val dao = IncrementalFaceClusterAssignerTest.InMemoryFaceClusterDao()
        val g1 = dao.ensureActiveGeneration(now = 100L)
        assertEquals(1L, g1)

        // Generation 2 is still RUNNING (not FINALIZING) -> publish must fail and keep gen 1 active
        dao.insertRun(
            MaintenanceRunEntity(
                taskType = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
                generation = 2L,
                status = MaintenanceRunEntity.STATUS_RUNNING,
                isActive = false,
            ),
        )
        assertFalse(dao.publish(2L, now = 200L))
        assertEquals(1L, dao.activeRun()?.generation)

        // Missing generation -> publish fails and keeps gen 1 active
        assertFalse(dao.publish(99L, now = 250L))
        assertEquals(1L, dao.activeRun()?.generation)

        // Once FINALIZING, publish succeeds and deactivates gen 1
        assertEquals(1, dao.markFinalizing(2L, now = 300L))
        assertTrue(dao.publish(2L, now = 400L))
        assertEquals(2L, dao.activeRun()?.generation)
        assertFalse(dao.runs[MaintenanceRunEntity.TASK_FACE_PROTOTYPES to 1L]?.isActive == true)
    }

    @Test
    fun `FaceDao SQL queries exclude trashed media items in outer query and representative subqueries and clear personName`() {
        val summaryMethods = listOf(
            "getClusterSummaries",
            "getClusterSummariesFlow",
            "getHiddenClusterSummariesFlow",
        )
        for (methodName in summaryMethods) {
            val sql = normalizeSql(queryAnnotationValue(methodName))
            assertTrue(
                "$methodName must join media_items with isTrashed = 0 on outer faces f1: $sql",
                sql.contains("INNER JOIN media_items m ON m.filePath = f1.filePath AND m.isTrashed = 0"),
            )
            val subqueryJoinCount = Regex("INNER JOIN media_items m2 ON m2\\.filePath = f2\\.filePath AND m2\\.isTrashed = 0")
                .findAll(sql)
                .count()
            assertEquals(
                "$methodName must filter trashed media in BOTH representativeThumb and representativeFilePath subqueries: $sql",
                2,
                subqueryJoinCount,
            )
            assertTrue(
                "$methodName must use deterministic representative tie-breaker: $sql",
                sql.contains("f2.detectedAtMs DESC, f2.faceId ASC LIMIT 1"),
            )
            assertTrue(
                "$methodName must use deterministic outer cluster tie-breaker: $sql",
                sql.contains("ORDER BY faceCount DESC, f1.clusterId ASC"),
            )
        }

        val statsSql = normalizeSql(queryAnnotationValue("getStatsFlow"))
        assertTrue(
            "getStatsFlow must exclude trashed media items via INNER JOIN: $statsSql",
            statsSql.contains("INNER JOIN media_items m ON m.filePath = f.filePath AND m.isTrashed = 0"),
        )

        val removeSql = normalizeSql(queryAnnotationValue("removePhotoFromCluster"))
        assertTrue(
            "removePhotoFromCluster must clear both clusterId and personName: $removeSql",
            removeSql.contains("SET clusterId = NULL, personName = NULL"),
        )
    }

    private val faceDaoSource: String by lazy {
        val root = generateSequence(java.io.File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { cur ->
            cur.parentFile?.takeUnless { it == cur }
        }.firstOrNull { java.io.File(it, "app/src/main/java").isDirectory }
            ?: error("Unable to locate app/src/main/java from ${System.getProperty("user.dir")}")
        java.io.File(root, "app/src/main/java/com/renyxin/localalbum/data/db/dao/FaceDao.kt").readText()
    }

    private fun queryAnnotationValue(methodName: String): String {
        val methodRegex = Regex("(?:suspend\\s+)?fun\\s+$methodName\\s*\\(")
        val methodMatch = methodRegex.find(faceDaoSource)
            ?: error("Method $methodName not found in FaceDao.kt")
        val beforeMethod = faceDaoSource.substring(0, methodMatch.range.first)
        val queryStart = beforeMethod.lastIndexOf("@Query")
        if (queryStart < 0) {
            error("Method $methodName has no preceding @Query annotation in FaceDao.kt")
        }
        val queryChunk = beforeMethod.substring(queryStart)
        val q3 = "\"\"\""
        Regex("@Query\\s*\\(\\s*$q3(.*?)$q3\\s*\\)", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(queryChunk)
            ?.let { return it.groupValues[1] }
        Regex("@Query\\s*\\(\\s*\"([^\"]*)\"\\s*\\)", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(queryChunk)
            ?.let { return it.groupValues[1] }
        error("Unable to parse @Query string for $methodName in FaceDao.kt")
    }

    private fun normalizeSql(sql: String): String =
        sql.trim().replace(Regex("\\s+"), " ")
}
