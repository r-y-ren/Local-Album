package com.renyxin.localalbum.data.repo

import com.renyxin.localalbum.data.db.dao.DeletionTombstoneDao
import com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import java.nio.file.Files

class PersistentDeletionServiceTest {

    private class RecordingTombstoneDao : DeletionTombstoneDao() {
        val store = LinkedHashMap<String, DeletionTombstoneEntity>()
        val getByPathsBatchSizes = mutableListOf<Int>()
        val upsertAllBatchSizes = mutableListOf<Int>()
        val clearForRestoreBatchSizes = mutableListOf<Int>()
        val completedKeys = mutableListOf<String>()
        val failedCalls = mutableListOf<Pair<String, String>>() // pathKey to state

        override suspend fun upsert(item: DeletionTombstoneEntity) {
            store[item.pathKey] = item
        }

        override suspend fun upsertAll(items: List<DeletionTombstoneEntity>) {
            upsertAllBatchSizes += items.size
            items.forEach { store[it.pathKey] = it }
        }

        override suspend fun getByPathsChunk(paths: List<String>): List<DeletionTombstoneEntity> {
            getByPathsBatchSizes += paths.size
            val set = paths.toHashSet()
            return store.values.filter { it.filePath in set }
        }

        override suspend fun getByKey(pathKey: String): DeletionTombstoneEntity? = store[pathKey]

        override suspend fun deleteByKeys(pathKeys: List<String>): Int {
            var removed = 0
            pathKeys.forEach { if (store.remove(it) != null) removed++ }
            return removed
        }

        override suspend fun clearForRestoreChunk(paths: List<String>): Int {
            clearForRestoreBatchSizes += paths.size
            val set = paths.toHashSet()
            val toRemove = store.values.filter { it.filePath in set }.map { it.pathKey }
            toRemove.forEach { store.remove(it) }
            return toRemove.size
        }

        override suspend fun markCompleted(pathKey: String, now: Long): Int {
            completedKeys += pathKey
            store[pathKey]?.let { store[pathKey] = it.copy(state = DeletionTombstoneEntity.STATE_COMPLETED, updatedAt = now) }
            return 1
        }

        override suspend fun markFailed(
            pathKey: String,
            state: String,
            nextRetryAt: Long,
            errorType: String,
            errorCode: String?,
            errorMessage: String,
            now: Long,
        ): Int {
            failedCalls += pathKey to state
            store[pathKey]?.let {
                store[pathKey] = it.copy(
                    state = state,
                    attemptCount = it.attemptCount + 1,
                    nextRetryAt = nextRetryAt,
                    lastErrorType = errorType,
                    lastErrorCode = errorCode,
                    lastErrorMessage = errorMessage,
                    updatedAt = now,
                )
            }
            return 1
        }

        override suspend fun releaseExpiredLeases(now: Long): Int = 0
        override suspend fun dueKeys(now: Long, limit: Int): List<String> = emptyList()
        override suspend fun leaseKeys(keys: List<String>, now: Long, leaseUntil: Long, leaseToken: String): Int = 0
        override suspend fun leasedByToken(leaseToken: String): List<DeletionTombstoneEntity> = emptyList()
    }

    @Test
    fun `delete with 1250 missing paths chunks all DAO calls at 300 and purges completed`() = runTest {
        val dao = RecordingTombstoneDao()
        val coordinator = mock(MediaDeletionCoordinator::class.java)
        val service = PersistentDeletionService(dao, coordinator)
        val paths = (1..1250).map { "/nonexistent/localalbum_test_dir/missing_$it.jpg" }

        val completed = service.delete(paths, operation = "PERMANENT_DELETE")

        assertEquals(1250, completed.size)
        assertTrue(dao.getByPathsBatchSizes.isNotEmpty())
        assertTrue(dao.getByPathsBatchSizes.all { it <= MediaDeletionCoordinator.CHUNK_SIZE })
        assertEquals(listOf(300, 300, 300, 300, 50), dao.upsertAllBatchSizes)
        assertEquals(1250, dao.completedKeys.size)
        verify(coordinator).purge(completed, removeFromHomeSnapshot = true)
    }

    @Test
    fun `restore with 1250 paths chunks clearForRestore at 300 and skips empty input`() = runTest {
        val dao = RecordingTombstoneDao()
        val coordinator = mock(MediaDeletionCoordinator::class.java)
        val service = PersistentDeletionService(dao, coordinator)

        service.restore(emptyList())
        assertTrue(dao.clearForRestoreBatchSizes.isEmpty())

        val paths = (1..1250).map { "/nonexistent/localalbum_test_dir/restore_$it.jpg" }
        service.restore(paths)

        assertEquals(listOf(300, 300, 300, 300, 50), dao.clearForRestoreBatchSizes)
        verifyNoInteractions(coordinator)
    }

    @Test
    fun `mixed success and failure marks failed path exhausted at max attempts and never purges failed path`() = runTest {
        val dao = RecordingTombstoneDao()
        val coordinator = mock(MediaDeletionCoordinator::class.java)
        val service = PersistentDeletionService(dao, coordinator)

        val dir = Files.createTempDirectory("persistent-delete-fail").toFile()
        val missingPath = "/nonexistent/localalbum_test_dir/gone.jpg"
        try {
            // Seed tombstone at MAX_FAST_ATTEMPTS - 1 so next failure transitions to STATE_EXHAUSTED
            val dirKey = DeletionFailurePolicy.pathKey(dir.absolutePath)
            dao.upsert(
                DeletionTombstoneEntity(
                    pathKey = dirKey,
                    filePath = dir.absolutePath,
                    operation = "PERMANENT_DELETE",
                    sourceVersion = "1:0",
                    attemptCount = DeletionFailurePolicy.MAX_FAST_ATTEMPTS - 1,
                    deletedAtMs = 1_000L,
                    createdAt = 1_000L,
                    updatedAt = 1_000L,
                ),
            )

            val completed = service.delete(
                paths = listOf(dir.absolutePath, missingPath),
                operation = "PERMANENT_DELETE",
            )

            assertEquals(listOf(missingPath), completed)
            assertEquals(listOf(dirKey to DeletionTombstoneEntity.STATE_EXHAUSTED), dao.failedCalls)
            verify(coordinator).purge(listOf(missingPath), removeFromHomeSnapshot = true)
        } finally {
            dir.delete()
        }
    }
}
