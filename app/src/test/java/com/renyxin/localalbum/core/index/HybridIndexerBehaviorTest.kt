package com.renyxin.localalbum.core.index

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline
import com.renyxin.localalbum.core.thumbnail.SourceVersionCodec
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.dao.AlbumSnapshotDao
import com.renyxin.localalbum.data.db.dao.AnalysisStateDao
import com.renyxin.localalbum.data.db.dao.AnalysisTaskDao
import com.renyxin.localalbum.data.db.dao.DeletionTombstoneDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotMetaEntity
import com.renyxin.localalbum.data.db.entity.AnalysisStateEntity
import com.renyxin.localalbum.data.db.entity.AnalysisTaskEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity
import com.renyxin.localalbum.data.db.entity.MediaChangeEventEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaStoreReferenceEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.repo.DeletionFailurePolicy
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import com.renyxin.localalbum.data.source.MediaSource
import com.renyxin.localalbum.data.source.MediaStoreLookupStatus
import com.renyxin.localalbum.data.source.ResolvedMediaStoreItem
import com.renyxin.localalbum.data.worker.AnalysisResumePrefs
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.spy
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class HybridIndexerBehaviorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `requestStageRerun clears analysis_state for target stage only and seeds images plus videos for video stages without superseding images`() = runTest {
        val pipeline = mock(PluginAnalysisPipeline::class.java)
        val semanticScope = "stage:core:semantic:v3"
        val ocrScope = "stage:core:ocr:v1"
        `when`(pipeline.stageTaskScopes).thenReturn(
            mapOf(
                AnalysisStage.STAGE_SEMANTIC to semanticScope,
                AnalysisStage.STAGE_OCR to ocrScope,
            ),
        )
        `when`(pipeline.claimablePipelineScopes).thenReturn(emptyList())

        val imgPath = "/storage/emulated/0/DCIM/img.jpg"
        val vidPath = "/storage/emulated/0/DCIM/vid.mp4"
        val trashedVidPath = "/storage/emulated/0/DCIM/trashed.mp4"
        db.mediaDao().insertAll(
            listOf(
                sampleMedia(imgPath, MediaType.IMAGE, modifiedAtMs = 1000L, fileSize = 500L),
                sampleMedia(vidPath, MediaType.VIDEO, modifiedAtMs = 2000L, fileSize = 900L),
                sampleMedia(trashedVidPath, MediaType.VIDEO, modifiedAtMs = 3000L, fileSize = 100L, isTrashed = true),
            ),
        )
        // Seed existing analysis_state checkpoints for both stages
        db.analysisStateDao().upsertAll(
            listOf(
                AnalysisStateEntity(filePath = imgPath, stageId = AnalysisStage.STAGE_SEMANTIC, status = AnalysisStateEntity.STATUS_DONE, modelVersion = 3),
                AnalysisStateEntity(filePath = vidPath, stageId = AnalysisStage.STAGE_SEMANTIC, status = AnalysisStateEntity.STATUS_DONE, modelVersion = 3),
                AnalysisStateEntity(filePath = imgPath, stageId = AnalysisStage.STAGE_OCR, status = AnalysisStateEntity.STATUS_DONE, modelVersion = 1),
            ),
        )
        // Seed existing DONE tasks for both IMAGE and VIDEO on semanticScope
        db.analysisTaskDao().enqueueAll(
            listOf(
                AnalysisTaskEntity(filePath = imgPath, sourceVersion = "1000:500", pipelineScope = semanticScope, status = AnalysisTaskEntity.STATUS_DONE),
                AnalysisTaskEntity(filePath = vidPath, sourceVersion = "2000:900", pipelineScope = semanticScope, status = AnalysisTaskEntity.STATUS_DONE),
            ),
        )

        val indexer = HybridIndexer(
            context = context,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            pluginPipeline = pipeline,
            analysisStateDao = db.analysisStateDao(),
            analysisTaskDao = db.analysisTaskDao(),
        )

        // 1. Verify VIDEO_ANALYSIS_STAGE_IDS parity
        assertEquals(
            setOf(AnalysisStage.STAGE_SEMANTIC, AnalysisStage.STAGE_SCENE, AnalysisStage.STAGE_FACE),
            HybridIndexer.VIDEO_ANALYSIS_STAGE_IDS,
        )

        // 2. Stage rerun on video-capable stage (core:semantic)
        val semanticRunnable = indexer.requestStageRerun(AnalysisStage.STAGE_SEMANTIC)
        assertEquals(2, semanticRunnable)
        // Target stage checkpoints cleared; OCR checkpoint untouched!
        assertEquals(0, db.analysisStateDao().getDonePathsInBatch(AnalysisStage.STAGE_SEMANTIC, 3, listOf(imgPath, vidPath)).size)
        assertEquals(listOf(imgPath), db.analysisStateDao().getDonePathsInBatch(AnalysisStage.STAGE_OCR, 1, listOf(imgPath)))

        // Both IMAGE and non-trashed VIDEO tasks are PENDING (IMAGE was NOT superseded!)
        val semanticStatuses = queryTaskStatuses(semanticScope)
        assertEquals(AnalysisTaskEntity.STATUS_PENDING, semanticStatuses[imgPath])
        assertEquals(AnalysisTaskEntity.STATUS_PENDING, semanticStatuses[vidPath])
        assertFalse(trashedVidPath in semanticStatuses)

        // 3. Stage rerun on image-only stage (core:ocr) does NOT seed videos
        val ocrRunnable = indexer.requestStageRerun(AnalysisStage.STAGE_OCR)
        assertEquals(1, ocrRunnable)
        assertEquals(0, db.analysisStateDao().getDonePathsInBatch(AnalysisStage.STAGE_OCR, 1, listOf(imgPath)).size)
        val ocrStatuses = queryTaskStatuses(ocrScope)
        assertEquals(AnalysisTaskEntity.STATUS_PENDING, ocrStatuses[imgPath])
        assertFalse(vidPath in ocrStatuses)

        // 4. Unknown stageId is ignored without mutating analysis_state
        db.analysisStateDao().upsertAll(
            listOf(AnalysisStateEntity(filePath = imgPath, stageId = AnalysisStage.STAGE_OCR, status = AnalysisStateEntity.STATUS_DONE, modelVersion = 1)),
        )
        assertEquals(0, indexer.requestStageRerun("unknown:stage"))
        assertEquals(listOf(imgPath), db.analysisStateDao().getDonePathsInBatch(AnalysisStage.STAGE_OCR, 1, listOf(imgPath)))
    }

    @Test
    fun `requestStageRerun database-null fallback still clears target analysis_state`() = runTest {
        val pipeline = mock(PluginAnalysisPipeline::class.java)
        val stateDao = mock(AnalysisStateDao::class.java)
        `when`(pipeline.stageTaskScopes).thenReturn(
            mapOf(AnalysisStage.STAGE_SEMANTIC to "scope-sem", AnalysisStage.STAGE_OCR to "scope-ocr"),
        )
        db.analysisTaskDao().enqueueAll(
            listOf(
                AnalysisTaskEntity(filePath = "/p/a.jpg", sourceVersion = "1:1", pipelineScope = "scope-sem", status = AnalysisTaskEntity.STATUS_DONE),
                AnalysisTaskEntity(filePath = "/p/b.jpg", sourceVersion = "1:1", pipelineScope = "scope-sem", status = AnalysisTaskEntity.STATUS_DONE),
            ),
        )

        val indexer = HybridIndexer(
            context = context,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = null,
            pluginPipeline = pipeline,
            analysisStateDao = stateDao,
            analysisTaskDao = db.analysisTaskDao(),
        )

        assertEquals(2, indexer.requestStageRerun(AnalysisStage.STAGE_SEMANTIC))
        verify(stateDao, times(1)).deleteByStage(AnalysisStage.STAGE_SEMANTIC)
        verify(stateDao, never()).deleteAll()
        verify(stateDao, never()).deleteByStage(AnalysisStage.STAGE_OCR)
    }

    @Test
    fun `sourceVersion clamps negative modifiedAtMs and fileSize to zero`() {
        val indexer = HybridIndexer(
            context = context,
            profileId = "full",
            mediaDao = db.mediaDao(),
        )
        val negativeEntity = sampleMedia("/p/neg.jpg", MediaType.IMAGE, modifiedAtMs = -500L, fileSize = -12L)
        val version = indexer.sourceVersion(negativeEntity)
        assertEquals(
            com.renyxin.localalbum.core.thumbnail.SourceVersionCodec.encode(0L, 0L, null),
            version,
        )
    }

    @Test
    fun `incrementalScan chunks deletionTombstoneDao lookups above 500 and preserves user org across delta move`() = runTest {
        val rootDir = tempFolder.newFolder("delta_root")
        val total = 500
        val oldPaths = (1..total).map { "${rootDir.canonicalPath}/old_$it.jpg" }
        val newPaths = (1..total).map { "${rootDir.canonicalPath}/new_$it.jpg" }

        // Seed existing media + custom album + user tag on first item + MediaStore references + change events
        db.mediaDao().insertAll(oldPaths.map { sampleMedia(it, MediaType.IMAGE) })
        val albumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "MovedAlbum", coverPath = oldPaths.first()))
        db.customAlbumDao().insertMembers(listOf(CustomAlbumMediaEntity(albumId, oldPaths.first(), addedAtMs = 333L)))
        val tagId = db.userTagDao().insertTag(UserTagEntity(name = "移动测试", normalizedName = "移动测试"))
        db.userTagDao().insertRefs(listOf(MediaTagRefEntity(oldPaths.first(), tagId, createdAtMs = 444L)))

        val refs = (1..total).map { idx ->
            val id = MediaStoreIdentity("external", MediaType.IMAGE, idx.toLong())
            MediaStoreReferenceEntity(
                stableKey = id.stableKey("full"),
                profileId = "full",
                volumeName = "external",
                mediaType = MediaType.IMAGE.name,
                mediaStoreId = idx.toLong(),
                contentUri = id.canonicalContentUri(),
                filePath = oldPaths[idx - 1],
                sourceVersion = "1000:500",
                observedAtMs = 1_000L,
                scanGeneration = 1L,
            )
        }
        db.mediaChangeDao().upsertReferences(refs)
        val events = (1..total).map { idx ->
            val id = MediaStoreIdentity("external", MediaType.IMAGE, idx.toLong())
            MediaChangeEventEntity(
                eventKey = id.stableKey("full"),
                profileId = "full",
                eventType = MediaChangeEventEntity.TYPE_MEDIA,
                volumeName = "external",
                mediaType = MediaType.IMAGE.name,
                mediaStoreId = idx.toLong(),
                contentUri = id.canonicalContentUri(),
                firstObservedAtMs = 2_000L,
                observedAtMs = 2_000L,
            )
        }
        db.mediaChangeDao().recordAll(events)

        val mockMediaSource = mock(MediaSource::class.java)
        `when`(
            mockMediaSource.resolveMediaStoreItems(
                identities = anyCollection(),
                rootPaths = anyList(),
                allowNomedia = anyBoolean(),
                ignorePatterns = anyList(),
                cache = any(),
                scanCache = any(),
            ),
        ).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val chunk = invocation.getArgument<Collection<MediaStoreIdentity>>(0)
            chunk.map { id ->
                val idx = id.mediaStoreId.toInt()
                val newPath = newPaths[idx - 1]
                ResolvedMediaStoreItem(
                    identity = id,
                    contentUri = id.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = newPath,
                    mediaItem = MediaItem(
                        id = "id-$idx",
                        filePath = newPath,
                        fileName = "new_$idx.jpg",
                        type = MediaType.IMAGE,
                        capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
                        modifiedAt = Instant.ofEpochMilli(1_719_129_605_000L),
                        fileSize = 2048L,
                        width = 1920,
                        height = 1080,
                        mimeType = "image/jpeg",
                    ),
                )
            }
        }

        val recordingTombstoneDao = RecordingChunkTombstoneDao()
        val coordinator = MediaDeletionCoordinator(db, profileId = "full")
        val indexer = HybridIndexer(
            context = context,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            mediaSource = mockMediaSource,
            scanRunDao = db.scanRunDao(),
            scanStagingDao = db.scanStagingDao(),
            mediaChangeDao = db.mediaChangeDao(),
            deletionTombstoneDao = recordingTombstoneDao,
            mediaDeletionCoordinator = coordinator,
        )

        val result = indexer.incrementalScan(roots = listOf(rootDir.canonicalPath))

        assertEquals(total, result.updated)
        // 500 oldPaths + 500 newPaths = 1000 distinct candidatePaths (> SQLite 999 limit!)
        // Batch lookup chunks into [500, 500] with zero redundant N+1 per-path queries.
        assertEquals(listOf(500, 500), recordingTombstoneDao.getByPathsSizes)
        assertTrue(
            "Expected all tombstone chunks <= 500, got ${recordingTombstoneDao.getByPathsSizes}",
            recordingTombstoneDao.getByPathsSizes.all { it <= 500 },
        )

        // User organization (album membership, tag ref, coverPath, and FTS tag token) preserved on moved path!
        val movedFirst = newPaths.first()
        assertEquals(listOf(albumId), db.customAlbumDao().getMembershipsForFiles(listOf(movedFirst)).map { it.albumId })
        assertEquals(listOf(tagId), db.userTagDao().getTagPairsForFiles(listOf(movedFirst)).map { it.tagId })
        assertEquals(movedFirst, db.customAlbumDao().getAlbumById(albumId)?.coverPath)
        val fts = db.mediaDao().getAllFtsEntries().single { it.filePath == movedFirst }
        assertTrue("Expected migrated tag in FTS", fts.ocrText?.contains("移动") == true)
    }

    @Test
    fun `AlbumSnapshotDao patchSnapshot chunks deleteDirectories at SQL_CHUNK_SIZE 500`() = runTest {
        val deleteChunkSizes = mutableListOf<Int>()
        val dao = object : AlbumSnapshotDao() {
            override suspend fun getDirectories(includeOfflineExternal: Boolean): List<AlbumSnapshotDirectoryEntity> = emptyList()
            override suspend fun getMeta(): AlbumSnapshotMetaEntity? = null
            override suspend fun deleteDirectories(directoryPaths: List<String>) {
                deleteChunkSizes += directoryPaths.size
            }
            override suspend fun clearDirectories() {}
            override suspend fun insertDirectories(entries: List<AlbumSnapshotDirectoryEntity>) {}
            override suspend fun putMeta(meta: AlbumSnapshotMetaEntity) {}
        }

        val paths = (1..1250).map { "/dir/$it" } + listOf("/dir/1", "/dir/500")
        dao.patchSnapshot(paths, emptyList(), version = 1L, updatedAtMs = 100L)

        assertEquals(listOf(500, 500, 250), deleteChunkSizes)
    }

    @Test
    fun `DeletionTombstoneDao chunks getByPaths clearForRestore and claimDue leaseKeys at 500`() = runTest {
        val dao = RecordingChunkTombstoneDao()
        val paths = (1..1250).map { "/p/$it.jpg" } + listOf("/p/1.jpg")

        assertTrue(dao.getByPaths(emptyList()).isEmpty())
        assertEquals(0, dao.clearForRestore(emptyList()))
        assertTrue(dao.getByPathsSizes.isEmpty())
        assertTrue(dao.clearForRestoreSizes.isEmpty())

        dao.getByPaths(paths)
        assertEquals(listOf(500, 500, 250), dao.getByPathsSizes)

        val cleared = dao.clearForRestore(paths)
        assertEquals(listOf(500, 500, 250), dao.clearForRestoreSizes)
        assertEquals(1250, cleared)

        dao.dueKeysResult = (1..1250).map { "key_$it" }
        dao.claimDue(now = 1_000L, limit = 1500, leaseMs = 60_000L, leaseToken = "tok-1")
        assertEquals(listOf(500, 500, 250), dao.leaseKeysSizes)
    }

    @Test
    fun `MediaContentObserver handles concurrent onChange and markUnregistered safely without throwing or emitting after unregister`() {
        val emissionsAfterUnregister = AtomicInteger(0)
        val unregisteredFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val observer = MediaContentObserver(onChanges = {
            if (unregisteredFlag.get()) {
                emissionsAfterUnregister.incrementAndGet()
            }
        })
        observer.markRegistered()

        val failure = AtomicReference<Throwable?>(null)
        val started = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val writer = pool.submit {
                started.countDown()
                try {
                    for (i in 0 until 2000) {
                        observer.onChange(false, Uri.parse("content://media/external/images/media/$i"), 0)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            unregisteredFlag.set(true)
            observer.markUnregistered()
            writer.get(10, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }

        assertEquals(null, failure.get())
        assertFalse(observer.isRegistered())
        // Subsequent changes after markUnregistered must never trigger callbacks even past MAX_UNIQUE_KEYS
        val before = emissionsAfterUnregister.get()
        for (i in 0 until MediaContentObserver.MAX_UNIQUE_KEYS + 50) {
            observer.onChange(false, Uri.parse("content://media/external/images/media/after_$i"), 0)
        }
        assertEquals(before, emissionsAfterUnregister.get())
    }

    @Test
    fun `registerContentObserver cleans up observer and allows retry when ContentResolver throws`() {
        val mockContext = mock(Context::class.java)
        val mockResolver = mock(ContentResolver::class.java)
        `when`(mockContext.contentResolver).thenReturn(mockResolver)
        doThrow(SecurityException("denied"))
            .`when`(mockResolver)
            .registerContentObserver(any(Uri::class.java) ?: Uri.EMPTY, eq(true), any())

        val indexer = HybridIndexer(
            context = mockContext,
            profileId = "full",
            mediaDao = db.mediaDao(),
        )

        var threw = false
        try {
            indexer.registerContentObserver { }
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue(threw)
        verify(mockResolver, times(1)).unregisterContentObserver(any())

        // After cleanup, a subsequent registration attempt succeeds cleanly
        doAnswer { Unit }
            .`when`(mockResolver)
            .registerContentObserver(any(Uri::class.java) ?: Uri.EMPTY, eq(true), any())
        indexer.registerContentObserver { }
        indexer.unregisterContentObserver()
    }

    @Test
    fun `incrementalScan delete oldId and insert newId at same path preserves media user org and FTS`() = runTest {
        val rootDir = tempFolder.newFolder("reuse_1a")
        val photoFile = File(rootDir, "photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) }
        val p = photoFile.canonicalPath
        val baseItem = MediaItem(
            id = "same-path",
            filePath = p,
            fileName = "photo.jpg",
            type = MediaType.IMAGE,
            capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
            modifiedAt = Instant.ofEpochMilli(1_719_129_605_000L),
            fileSize = 8L,
            width = 1920,
            height = 1080,
            mimeType = "image/jpeg",
        )
        val mockMediaSource = mock(MediaSource::class.java)
        val coordinator = MediaDeletionCoordinator(db, profileId = "full")
        val indexer = HybridIndexer(
            context = context,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            mediaSource = mockMediaSource,
            scanRunDao = db.scanRunDao(),
            scanStagingDao = db.scanStagingDao(),
            mediaChangeDao = db.mediaChangeDao(),
            deletionTombstoneDao = db.deletionTombstoneDao(),
            mediaDeletionCoordinator = coordinator,
        )

        // Seed existing media with exact matching fingerprint/metadata + custom album + tag + cover + FTS
        val seededEntity = with(indexer) { baseItem.toEntity() }.copy(isFavorite = true)
        db.mediaDao().insertAll(listOf(seededEntity))
        val albumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "KeepAlbum", coverPath = p))
        db.customAlbumDao().insertMembers(listOf(CustomAlbumMediaEntity(albumId, p, addedAtMs = 111L)))
        val tagId = db.userTagDao().insertTag(UserTagEntity(name = "保留标签", normalizedName = "保留标签"))
        db.userTagDao().insertRefs(listOf(MediaTagRefEntity(p, tagId, createdAtMs = 222L)))
        db.mediaDao().rebuildFtsRowsFromEntities(listOf(seededEntity))

        val oldId = MediaStoreIdentity("external", MediaType.IMAGE, 100L)
        val newId = MediaStoreIdentity("external", MediaType.IMAGE, 200L)
        db.mediaChangeDao().upsertReferences(
            listOf(
                MediaStoreReferenceEntity(
                    stableKey = oldId.stableKey("full"),
                    profileId = "full",
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = 100L,
                    contentUri = oldId.canonicalContentUri(),
                    filePath = p,
                    sourceVersion = indexer.sourceVersion(seededEntity),
                    observedAtMs = 1_000L,
                    scanGeneration = 1L,
                ),
            ),
        )
        db.mediaChangeDao().recordAll(
            listOf(oldId, newId).map { id ->
                MediaChangeEventEntity(
                    eventKey = id.stableKey("full"),
                    profileId = "full",
                    eventType = MediaChangeEventEntity.TYPE_MEDIA,
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = id.mediaStoreId,
                    contentUri = id.canonicalContentUri(),
                    firstObservedAtMs = 2_000L,
                    observedAtMs = 2_000L,
                )
            },
        )
        // oldId is absent from MediaStore (deleted); newId is INCLUDED at the exact same path with identical metadata
        `when`(
            mockMediaSource.resolveMediaStoreItems(
                identities = anyCollection(),
                rootPaths = anyList(),
                allowNomedia = anyBoolean(),
                ignorePatterns = anyList(),
                cache = any(),
                scanCache = any(),
            ),
        ).thenReturn(
            listOf(
                ResolvedMediaStoreItem(
                    identity = newId,
                    contentUri = newId.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = p,
                    mediaItem = baseItem,
                ),
            ),
        )

        val result = indexer.incrementalScan(roots = listOf(rootDir.canonicalPath))
        assertEquals(0, result.deleted)
        assertEquals(0, result.inserted)
        assertEquals(0, result.updated)
        val retained = db.mediaDao().getByFilePathLight(p)
        assertNotNull("Live photo at P must not be deleted on same-batch ID replacement", retained)
        assertTrue(retained!!.isFavorite)
        assertEquals(listOf(albumId), db.customAlbumDao().getMembershipsForFiles(listOf(p)).map { it.albumId })
        assertEquals(listOf(tagId), db.userTagDao().getTagPairsForFiles(listOf(p)).map { it.tagId })
        assertEquals(p, db.customAlbumDao().getAlbumById(albumId)?.coverPath)
        val fts = db.mediaDao().getAllFtsEntries().single { it.filePath == p }
        assertTrue(fts.ocrText?.contains("保留") == true)
        assertTrue(db.mediaChangeDao().getReferences(listOf(oldId.stableKey("full"))).isEmpty())
        assertEquals(p, db.mediaChangeDao().getReferences(listOf(newId.stableKey("full"))).single().filePath)

        // Subcase 1A-ii: same-batch ID replacement WITH changed metadata updates in-place and preserves user org
        val newId2 = MediaStoreIdentity("external", MediaType.IMAGE, 300L)
        db.mediaChangeDao().recordAll(
            listOf(newId, newId2).map { id ->
                MediaChangeEventEntity(
                    eventKey = id.stableKey("full"),
                    profileId = "full",
                    eventType = MediaChangeEventEntity.TYPE_MEDIA,
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = id.mediaStoreId,
                    contentUri = id.canonicalContentUri(),
                    firstObservedAtMs = 3_000L,
                    observedAtMs = 3_000L,
                )
            },
        )
        `when`(
            mockMediaSource.resolveMediaStoreItems(
                identities = anyCollection(),
                rootPaths = anyList(),
                allowNomedia = anyBoolean(),
                ignorePatterns = anyList(),
                cache = any(),
                scanCache = any(),
            ),
        ).thenReturn(
            listOf(
                ResolvedMediaStoreItem(
                    identity = newId2,
                    contentUri = newId2.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = p,
                    mediaItem = baseItem.copy(fileSize = 9999L),
                ),
            ),
        )

        val result2 = indexer.incrementalScan(roots = listOf(rootDir.canonicalPath))
        assertEquals(0, result2.deleted)
        assertEquals(1, result2.updated)
        val updated = db.mediaDao().getByFilePathLight(p)
        assertNotNull(updated)
        assertEquals(9999L, updated!!.fileSize)
        assertTrue(updated.isFavorite)
        assertEquals(listOf(albumId), db.customAlbumDao().getMembershipsForFiles(listOf(p)).map { it.albumId })
        assertEquals(listOf(tagId), db.userTagDao().getTagPairsForFiles(listOf(p)).map { it.tagId })
        assertEquals(p, db.customAlbumDao().getAlbumById(albumId)?.coverPath)
    }

    @Test
    fun `incrementalScan move id1 A to B plus create new id2 at A preserves oldA on B without polluting new A`() = runTest {
        val rootDir = tempFolder.newFolder("move_create_1b")
        val fileA = File(rootDir, "A.jpg").apply { writeBytes(byteArrayOf(10, 20, 30, 40)) }
        val fileB = File(rootDir, "B.jpg").apply { writeBytes(byteArrayOf(10, 20, 30, 40)) }
        val pathA = fileA.canonicalPath
        val pathB = fileB.canonicalPath

        val oldItemA = MediaItem(
            id = "a-old",
            filePath = pathA,
            fileName = "A.jpg",
            type = MediaType.IMAGE,
            capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
            modifiedAt = Instant.ofEpochMilli(1_719_129_605_000L),
            fileSize = 4L,
            width = 1920,
            height = 1080,
            mimeType = "image/jpeg",
        )
        val mockMediaSource = mock(MediaSource::class.java)
        val coordinator = MediaDeletionCoordinator(db, profileId = "full")
        val indexer = HybridIndexer(
            context = context,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            mediaSource = mockMediaSource,
            scanRunDao = db.scanRunDao(),
            scanStagingDao = db.scanStagingDao(),
            mediaChangeDao = db.mediaChangeDao(),
            deletionTombstoneDao = db.deletionTombstoneDao(),
            mediaDeletionCoordinator = coordinator,
        )

        val entityOldA = with(indexer) { oldItemA.toEntity() }.copy(isFavorite = true)
        db.mediaDao().insertAll(listOf(entityOldA))
        val albumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "MoveAlbum", coverPath = pathA))
        db.customAlbumDao().insertMembers(listOf(CustomAlbumMediaEntity(albumId, pathA, addedAtMs = 333L)))
        val tagId = db.userTagDao().insertTag(UserTagEntity(name = "迁出标签", normalizedName = "迁出标签"))
        db.userTagDao().insertRefs(listOf(MediaTagRefEntity(pathA, tagId, createdAtMs = 444L)))
        db.mediaDao().rebuildFtsRowsFromEntities(listOf(entityOldA))

        val id1 = MediaStoreIdentity("external", MediaType.IMAGE, 1L)
        val id2 = MediaStoreIdentity("external", MediaType.IMAGE, 2L)
        db.mediaChangeDao().upsertReferences(
            listOf(
                MediaStoreReferenceEntity(
                    stableKey = id1.stableKey("full"),
                    profileId = "full",
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = 1L,
                    contentUri = id1.canonicalContentUri(),
                    filePath = pathA,
                    sourceVersion = indexer.sourceVersion(entityOldA),
                    observedAtMs = 1_000L,
                    scanGeneration = 1L,
                ),
            ),
        )
        db.mediaChangeDao().recordAll(
            listOf(id1, id2).map { id ->
                MediaChangeEventEntity(
                    eventKey = id.stableKey("full"),
                    profileId = "full",
                    eventType = MediaChangeEventEntity.TYPE_MEDIA,
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = id.mediaStoreId,
                    contentUri = id.canonicalContentUri(),
                    firstObservedAtMs = 2_000L,
                    observedAtMs = 2_000L,
                )
            },
        )
        // id1 moves A -> B; id2 is a brand-new file created at vacated path A (even with identical metadata!)
        `when`(
            mockMediaSource.resolveMediaStoreItems(
                identities = anyCollection(),
                rootPaths = anyList(),
                allowNomedia = anyBoolean(),
                ignorePatterns = anyList(),
                cache = any(),
                scanCache = any(),
            ),
        ).thenReturn(
            listOf(
                ResolvedMediaStoreItem(
                    identity = id1,
                    contentUri = id1.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = pathB,
                    mediaItem = oldItemA.copy(id = "moved-b", filePath = pathB, fileName = "B.jpg"),
                ),
                ResolvedMediaStoreItem(
                    identity = id2,
                    contentUri = id2.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = pathA,
                    mediaItem = oldItemA.copy(id = "brand-new-a"),
                ),
            ),
        )

        val result = indexer.incrementalScan(roots = listOf(rootDir.canonicalPath))
        assertEquals(1, result.updated)
        assertEquals(1, result.inserted)
        assertEquals(0, result.deleted)

        val movedB = db.mediaDao().getByFilePathLight(pathB)
        val newA = db.mediaDao().getByFilePathLight(pathA)
        assertNotNull("Moved photo B must exist", movedB)
        assertNotNull("Brand-new photo A must exist even with identical metadata", newA)
        assertTrue("Moved B must keep oldA favorite", movedB!!.isFavorite)
        assertFalse("Brand-new A must not steal oldA favorite", newA!!.isFavorite)
        assertFalse(newA.isTrashed)

        assertEquals(listOf(albumId), db.customAlbumDao().getMembershipsForFiles(listOf(pathB)).map { it.albumId })
        assertTrue(db.customAlbumDao().getMembershipsForFiles(listOf(pathA)).isEmpty())
        assertEquals(listOf(tagId), db.userTagDao().getTagPairsForFiles(listOf(pathB)).map { it.tagId })
        assertTrue(db.userTagDao().getTagPairsForFiles(listOf(pathA)).isEmpty())
        assertEquals(pathB, db.customAlbumDao().getAlbumById(albumId)?.coverPath)

        val ftsByPath = db.mediaDao().getAllFtsEntries().associateBy { it.filePath }
        assertTrue(ftsByPath[pathB]?.ocrText?.contains("迁出") == true)
        assertFalse(ftsByPath[pathA]?.ocrText?.contains("迁出") == true)
    }

    @Test
    fun `incrementalScan swap A and B migrates tombstones atomically without bouncing back`() = runTest {
        val rootDir = tempFolder.newFolder("swap_tombstone_1c")
        val pathA = File(rootDir, "A.jpg").apply { writeBytes(byteArrayOf(1, 1)) }.canonicalPath
        val pathB = File(rootDir, "B.jpg").apply { writeBytes(byteArrayOf(2, 2)) }.canonicalPath

        val mockMediaSource = mock(MediaSource::class.java)
        val coordinator = MediaDeletionCoordinator(db, profileId = "full")
        val indexer = HybridIndexer(
            context = context,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            mediaSource = mockMediaSource,
            scanRunDao = db.scanRunDao(),
            scanStagingDao = db.scanStagingDao(),
            mediaChangeDao = db.mediaChangeDao(),
            deletionTombstoneDao = db.deletionTombstoneDao(),
            mediaDeletionCoordinator = coordinator,
        )

        val entityA = sampleMedia(pathA, MediaType.IMAGE, modifiedAtMs = 1_000L, fileSize = 2L, isTrashed = true)
            .copy(deletedAtMs = 555_555L)
        val entityB = sampleMedia(pathB, MediaType.IMAGE, modifiedAtMs = 2_000L, fileSize = 2L, isTrashed = false)
        db.mediaDao().insertAll(listOf(entityA, entityB))
        db.deletionTombstoneDao().upsert(
            DeletionTombstoneEntity(
                pathKey = DeletionFailurePolicy.pathKey(pathA),
                filePath = pathA,
                operation = DeletionTombstoneEntity.OP_USER_PERMANENT,
                state = DeletionTombstoneEntity.STATE_PENDING,
                sourceVersion = indexer.sourceVersion(entityA),
                deletedAtMs = 555_555L,
                createdAt = 100L,
                updatedAt = 100L,
            ),
        )
        val id1 = MediaStoreIdentity("external", MediaType.IMAGE, 11L)
        val id2 = MediaStoreIdentity("external", MediaType.IMAGE, 22L)
        db.mediaChangeDao().upsertReferences(
            listOf(
                MediaStoreReferenceEntity(
                    stableKey = id1.stableKey("full"),
                    profileId = "full",
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = 11L,
                    contentUri = id1.canonicalContentUri(),
                    filePath = pathA,
                    sourceVersion = indexer.sourceVersion(entityA),
                    observedAtMs = 1_000L,
                    scanGeneration = 1L,
                ),
                MediaStoreReferenceEntity(
                    stableKey = id2.stableKey("full"),
                    profileId = "full",
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = 22L,
                    contentUri = id2.canonicalContentUri(),
                    filePath = pathB,
                    sourceVersion = indexer.sourceVersion(entityB),
                    observedAtMs = 1_000L,
                    scanGeneration = 1L,
                ),
            ),
        )
        db.mediaChangeDao().recordAll(
            listOf(id1, id2).map { id ->
                MediaChangeEventEntity(
                    eventKey = id.stableKey("full"),
                    profileId = "full",
                    eventType = MediaChangeEventEntity.TYPE_MEDIA,
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = id.mediaStoreId,
                    contentUri = id.canonicalContentUri(),
                    firstObservedAtMs = 2_000L,
                    observedAtMs = 2_000L,
                )
            },
        )
        // Swap: id1 moves A -> B, id2 moves B -> A
        `when`(
            mockMediaSource.resolveMediaStoreItems(
                identities = anyCollection(),
                rootPaths = anyList(),
                allowNomedia = anyBoolean(),
                ignorePatterns = anyList(),
                cache = any(),
                scanCache = any(),
            ),
        ).thenReturn(
            listOf(
                ResolvedMediaStoreItem(
                    identity = id1,
                    contentUri = id1.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = pathB,
                    mediaItem = MediaItem(
                        id = "swap-1",
                        filePath = pathB,
                        fileName = "B.jpg",
                        type = MediaType.IMAGE,
                        capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
                        modifiedAt = Instant.ofEpochMilli(1_000L),
                        fileSize = 2L,
                        width = 1920,
                        height = 1080,
                        mimeType = "image/jpeg",
                    ),
                ),
                ResolvedMediaStoreItem(
                    identity = id2,
                    contentUri = id2.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = pathA,
                    mediaItem = MediaItem(
                        id = "swap-2",
                        filePath = pathA,
                        fileName = "A.jpg",
                        type = MediaType.IMAGE,
                        capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
                        modifiedAt = Instant.ofEpochMilli(2_000L),
                        fileSize = 2L,
                        width = 1920,
                        height = 1080,
                        mimeType = "image/jpeg",
                    ),
                ),
            ),
        )

        indexer.incrementalScan(roots = listOf(rootDir.canonicalPath))

        assertTrue("Tombstone must leave A", db.deletionTombstoneDao().getByPaths(listOf(pathA)).isEmpty())
        val movedTombstone = db.deletionTombstoneDao().getByPaths(listOf(pathB)).single()
        assertEquals(555_555L, movedTombstone.deletedAtMs)
        assertEquals(DeletionFailurePolicy.pathKey(pathB), movedTombstone.pathKey)

        val mediaA = db.mediaDao().getByFilePathLight(pathA)!!
        val mediaB = db.mediaDao().getByFilePathLight(pathB)!!
        assertFalse("Swapped non-trashed item at A must stay active", mediaA.isTrashed)
        assertEquals(0L, mediaA.deletedAtMs)
        assertTrue("Swapped trashed item at B must stay trashed", mediaB.isTrashed)
        assertEquals(555_555L, mediaB.deletedAtMs)

        // Part 2: 2-tombstone swap (A has 999_999L, B has 555_555L) swaps both cleanly, then chain B -> C / A -> B
        db.deletionTombstoneDao().upsert(
            DeletionTombstoneEntity(
                pathKey = DeletionFailurePolicy.pathKey(pathA),
                filePath = pathA,
                operation = DeletionTombstoneEntity.OP_USER_PERMANENT,
                state = DeletionTombstoneEntity.STATE_PENDING,
                sourceVersion = indexer.sourceVersion(mediaA),
                deletedAtMs = 999_999L,
                createdAt = 200L,
                updatedAt = 200L,
            ),
        )
        db.mediaChangeDao().recordAll(
            listOf(id1, id2).map { id ->
                MediaChangeEventEntity(
                    eventKey = id.stableKey("full"),
                    profileId = "full",
                    eventType = MediaChangeEventEntity.TYPE_MEDIA,
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = id.mediaStoreId,
                    contentUri = id.canonicalContentUri(),
                    firstObservedAtMs = 3_000L,
                    observedAtMs = 3_000L,
                )
            },
        )
        // Currently id1 is at B (555_555L) and id2 is at A (999_999L); swap back id1 -> A, id2 -> B
        `when`(
            mockMediaSource.resolveMediaStoreItems(
                identities = anyCollection(),
                rootPaths = anyList(),
                allowNomedia = anyBoolean(),
                ignorePatterns = anyList(),
                cache = any(),
                scanCache = any(),
            ),
        ).thenReturn(
            listOf(
                ResolvedMediaStoreItem(
                    identity = id1,
                    contentUri = id1.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = pathA,
                    mediaItem = MediaItem(
                        id = "swap-back-1",
                        filePath = pathA,
                        fileName = "A.jpg",
                        type = MediaType.IMAGE,
                        capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
                        modifiedAt = Instant.ofEpochMilli(1_000L),
                        fileSize = 2L,
                        width = 1920,
                        height = 1080,
                        mimeType = "image/jpeg",
                    ),
                ),
                ResolvedMediaStoreItem(
                    identity = id2,
                    contentUri = id2.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = pathB,
                    mediaItem = MediaItem(
                        id = "swap-back-2",
                        filePath = pathB,
                        fileName = "B.jpg",
                        type = MediaType.IMAGE,
                        capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
                        modifiedAt = Instant.ofEpochMilli(2_000L),
                        fileSize = 2L,
                        width = 1920,
                        height = 1080,
                        mimeType = "image/jpeg",
                    ),
                ),
            ),
        )
        indexer.incrementalScan(roots = listOf(rootDir.canonicalPath))
        assertEquals(555_555L, db.deletionTombstoneDao().getByPaths(listOf(pathA)).single().deletedAtMs)
        assertEquals(999_999L, db.deletionTombstoneDao().getByPaths(listOf(pathB)).single().deletedAtMs)

        // Part 3: Chain move id1: A -> B (555_555L), id2: B -> C (999_999L)
        val pathC = File(rootDir, "C.jpg").apply { writeBytes(byteArrayOf(3, 3)) }.canonicalPath
        db.mediaChangeDao().recordAll(
            listOf(id1, id2).map { id ->
                MediaChangeEventEntity(
                    eventKey = id.stableKey("full"),
                    profileId = "full",
                    eventType = MediaChangeEventEntity.TYPE_MEDIA,
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = id.mediaStoreId,
                    contentUri = id.canonicalContentUri(),
                    firstObservedAtMs = 4_000L,
                    observedAtMs = 4_000L,
                )
            },
        )
        `when`(
            mockMediaSource.resolveMediaStoreItems(
                identities = anyCollection(),
                rootPaths = anyList(),
                allowNomedia = anyBoolean(),
                ignorePatterns = anyList(),
                cache = any(),
                scanCache = any(),
            ),
        ).thenReturn(
            listOf(
                ResolvedMediaStoreItem(
                    identity = id1,
                    contentUri = id1.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = pathB,
                    mediaItem = MediaItem(
                        id = "chain-1",
                        filePath = pathB,
                        fileName = "B.jpg",
                        type = MediaType.IMAGE,
                        capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
                        modifiedAt = Instant.ofEpochMilli(1_000L),
                        fileSize = 2L,
                        width = 1920,
                        height = 1080,
                        mimeType = "image/jpeg",
                    ),
                ),
                ResolvedMediaStoreItem(
                    identity = id2,
                    contentUri = id2.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = pathC,
                    mediaItem = MediaItem(
                        id = "chain-2",
                        filePath = pathC,
                        fileName = "C.jpg",
                        type = MediaType.IMAGE,
                        capturedAt = Instant.ofEpochMilli(1_719_129_600_000L),
                        modifiedAt = Instant.ofEpochMilli(2_000L),
                        fileSize = 2L,
                        width = 1920,
                        height = 1080,
                        mimeType = "image/jpeg",
                    ),
                ),
            ),
        )
        indexer.incrementalScan(roots = listOf(rootDir.canonicalPath))
        assertTrue(db.deletionTombstoneDao().getByPaths(listOf(pathA)).isEmpty())
        assertEquals(555_555L, db.deletionTombstoneDao().getByPaths(listOf(pathB)).single().deletedAtMs)
        assertEquals(999_999L, db.deletionTombstoneDao().getByPaths(listOf(pathC)).single().deletedAtMs)
    }

    @Test
    fun `discoverMediaStoreChanges avoids false churn on sub-second sourceVersion vs whole-second MediaStore DATE_MODIFIED`() = runTest {
        val rootDir = tempFolder.newFolder("discover_subsec")
        val photoFile = File(rootDir, "photo.jpg").apply { writeBytes(ByteArray(16) { it.toByte() }) }
        val canonicalPath = photoFile.canonicalPath
        val mediaId = MediaStoreIdentity("external", MediaType.IMAGE, 42L)

        // Persisted reference has millisecond-precision mtime (1719129605_456 ms) from commitDeltaBatch
        db.mediaChangeDao().upsertReferences(
            listOf(
                MediaStoreReferenceEntity(
                    stableKey = mediaId.stableKey("full"),
                    profileId = "full",
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = 42L,
                    contentUri = mediaId.canonicalContentUri(),
                    filePath = canonicalPath,
                    sourceVersion = SourceVersionCodec.encode(1_719_129_605_456L, 16L, "abcd1234"),
                    observedAtMs = 1_000L,
                    scanGeneration = 1L,
                ),
            ),
        )

        var currentDateModifiedSec = 1_719_129_605L
        var currentSize = 16L
        val mockResolver = mock(ContentResolver::class.java)
        `when`(
            mockResolver.query(
                any(Uri::class.java) ?: Uri.EMPTY,
                any(),
                any(),
                any(),
                any(),
            ),
        ).thenAnswer { invocation ->
            val uri = invocation.getArgument<Uri>(0)
            if (uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                imageCursor(
                    id = 42L,
                    path = canonicalPath,
                    name = "photo.jpg",
                    dateTakenMs = 1_719_129_600_000L,
                    dateModifiedSec = currentDateModifiedSec,
                    size = currentSize,
                )
            } else {
                emptyVideoCursor()
            }
        }
        val wrappedContext = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver = mockResolver
        }
        val spyMediaSource = spy(MediaSource(wrappedContext))
        `when`(
            spyMediaSource.resolveMediaStoreItems(
                identities = anyCollection(),
                rootPaths = anyList(),
                allowNomedia = anyBoolean(),
                ignorePatterns = anyList(),
                cache = any(),
                scanCache = any(),
            ),
        ).thenReturn(
            listOf(
                ResolvedMediaStoreItem(
                    identity = mediaId,
                    contentUri = mediaId.canonicalContentUri(),
                    status = MediaStoreLookupStatus.INCLUDED,
                    filePath = canonicalPath,
                ),
            ),
        )
        val indexer = HybridIndexer(
            context = wrappedContext,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            mediaSource = spyMediaSource,
            mediaChangeDao = db.mediaChangeDao(),
        )

        // 1. Same whole second + same size -> 0 false changes journaled!
        val unchanged = indexer.discoverMediaStoreChanges(roots = listOf(rootDir.canonicalPath))
        assertEquals(1, unchanged.observed)
        assertEquals(0, unchanged.journaled)
        assertFalse(unchanged.hasChanges)

        // 2. Modified in next second -> real change IS journaled!
        currentDateModifiedSec = 1_719_129_606L
        val nextSec = indexer.discoverMediaStoreChanges(roots = listOf(rootDir.canonicalPath))
        assertEquals(1, nextSec.observed)
        assertEquals(1, nextSec.journaled)
        assertTrue(nextSec.hasChanges)

        // 3. Same second but size changed -> real change IS journaled!
        currentDateModifiedSec = 1_719_129_605L
        currentSize = 32L
        val sizeChanged = indexer.discoverMediaStoreChanges(roots = listOf(rootDir.canonicalPath))
        assertEquals(1, sizeChanged.observed)
        assertEquals(1, sizeChanged.journaled)
        assertTrue(sizeChanged.hasChanges)
    }

    @Test
    fun `requestStageRerun for empty target stage keeps AnalysisWorker enqueued when another stage has runnable tasks`() = runTest {
        val pipeline = mock(PluginAnalysisPipeline::class.java)
        val semanticScope = "stage:core:semantic:v3"
        val ocrScope = "stage:core:ocr:v1"
        `when`(pipeline.stageTaskScopes).thenReturn(
            mapOf(
                AnalysisStage.STAGE_SEMANTIC to semanticScope,
                AnalysisStage.STAGE_OCR to ocrScope,
            ),
        )
        `when`(pipeline.claimableTaskScopes).thenReturn(listOf(semanticScope, ocrScope))
        `when`(pipeline.claimablePipelineScopes).thenReturn(emptyList())

        // Video-only library: core:semantic has 1 runnable task, core:ocr (image-only) has 0
        db.mediaDao().insertAll(
            listOf(sampleMedia("/storage/emulated/0/DCIM/only_video.mp4", MediaType.VIDEO, modifiedAtMs = 2000L, fileSize = 900L)),
        )
        val indexer = HybridIndexer(
            context = context,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            pluginPipeline = pipeline,
            analysisStateDao = db.analysisStateDao(),
            analysisTaskDao = db.analysisTaskDao(),
        )

        val semRunnable = indexer.requestStageRerun(AnalysisStage.STAGE_SEMANTIC)
        assertEquals(1, semRunnable)
        val workManager = WorkManager.getInstance(context)
        val beforeInfos = workManager.getWorkInfosForUniqueWork("analysis_task_queue").get()
        assertTrue(beforeInfos.any { it.state == WorkInfo.State.ENQUEUED })
        assertTrue(AnalysisResumePrefs.isPending(context))

        // Triggering image-only OCR rerun returns 0, yet must NOT cancel pending semantic work!
        val ocrRunnable = indexer.requestStageRerun(AnalysisStage.STAGE_OCR)
        assertEquals(0, ocrRunnable)
        val afterInfos = workManager.getWorkInfosForUniqueWork("analysis_task_queue").get()
        assertTrue(
            "Expected analysis_task_queue to stay ENQUEUED for pending semantic tasks, got ${afterInfos.map { it.state }}",
            afterInfos.any { it.state == WorkInfo.State.ENQUEUED },
        )
        assertTrue("AnalysisResumePrefs.isPending must stay true", AnalysisResumePrefs.isPending(context))
        assertEquals(1, db.analysisTaskDao().countRunnable(semanticScope))
    }

    @Test
    fun `reconciliationScan preserves isTrashed and deletedAtMs when migrating an externally moved soft-trashed photo`() = runTest {
        val rootDir = tempFolder.newFolder("recon_soft_trash")
        val oldPath = "${rootDir.canonicalPath}/old_trashed.gif"
        val movedFile = File(rootDir, "moved_trashed.gif").apply {
            writeBytes(byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61))
        }
        val newPath = movedFile.canonicalPath
        val mediaId = MediaStoreIdentity("external", MediaType.IMAGE, 77L)

        // Soft-trashed photo (isTrashed = true, deletedAtMs = 777_777L) with NO tombstone row
        val oldEntity = sampleMedia(oldPath, MediaType.IMAGE, modifiedAtMs = 1_000L, fileSize = 6L, isTrashed = true)
            .copy(isFavorite = true, deletedAtMs = 777_777L, scanGeneration = 1L)
        db.mediaDao().insertAll(listOf(oldEntity))
        db.mediaChangeDao().upsertReferences(
            listOf(
                MediaStoreReferenceEntity(
                    stableKey = mediaId.stableKey("full"),
                    profileId = "full",
                    volumeName = "external",
                    mediaType = MediaType.IMAGE.name,
                    mediaStoreId = 77L,
                    contentUri = mediaId.canonicalContentUri(),
                    filePath = oldPath,
                    sourceVersion = SourceVersionCodec.encode(1_000L, 6L, null),
                    observedAtMs = 1_000L,
                    scanGeneration = 1L,
                ),
            ),
        )

        val mockResolver = mock(ContentResolver::class.java)
        `when`(
            mockResolver.query(
                any(Uri::class.java) ?: Uri.EMPTY,
                any(),
                any(),
                any(),
                any(),
            ),
        ).thenAnswer { invocation ->
            val uri = invocation.getArgument<Uri>(0)
            if (uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                imageCursor(
                    id = 77L,
                    path = newPath,
                    name = movedFile.name,
                    dateTakenMs = 1_719_129_600_000L,
                    dateModifiedSec = movedFile.lastModified() / 1_000L,
                    size = movedFile.length(),
                )
            } else {
                emptyVideoCursor()
            }
        }
        val wrappedContext = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver = mockResolver
        }
        val coordinator = MediaDeletionCoordinator(db, profileId = "full")
        val indexer = HybridIndexer(
            context = wrappedContext,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            mediaSource = MediaSource(wrappedContext),
            scanRunDao = db.scanRunDao(),
            scanStagingDao = db.scanStagingDao(),
            mediaChangeDao = db.mediaChangeDao(),
            deletionTombstoneDao = db.deletionTombstoneDao(),
            mediaDeletionCoordinator = coordinator,
        )

        indexer.reconciliationScan(roots = listOf(rootDir.canonicalPath))

        assertNull("Old orphaned path must be removed", db.mediaDao().getByFilePathLight(oldPath))
        val moved = db.mediaDao().getByFilePathLight(newPath)
        assertNotNull("Moved photo must exist at new path", moved)
        assertTrue("Favorite must be preserved across staging move", moved!!.isFavorite)
        assertTrue("Soft-trash flag must be preserved across staging move", moved.isTrashed)
        assertEquals(777_777L, moved.deletedAtMs)
    }

    @Test
    fun `buildMediaStoreRootSelection builds LIKE clauses for normal roots and falls back on wildcards`() {
        val (sel, args) = HybridIndexer.buildMediaStoreRootSelection(
            roots = listOf("/storage/emulated/0/DCIM/"),
            normalizedRoots = listOf("/storage/emulated/0/DCIM"),
        )
        assertEquals("${MediaStore.MediaColumns.DATA} LIKE ?", sel)
        assertEquals(listOf("/storage/emulated/0/DCIM/%"), args?.toList())

        val (multiSel, multiArgs) = HybridIndexer.buildMediaStoreRootSelection(
            roots = listOf("/sdcard/DCIM", "/storage/emulated/0/Pictures"),
            normalizedRoots = listOf("/storage/emulated/0/DCIM", "/storage/emulated/0/Pictures"),
        )
        assertEquals(
            "${MediaStore.MediaColumns.DATA} LIKE ? OR ${MediaStore.MediaColumns.DATA} LIKE ? OR ${MediaStore.MediaColumns.DATA} LIKE ?",
            multiSel,
        )
        assertEquals(
            listOf("/sdcard/DCIM/%", "/storage/emulated/0/Pictures/%", "/storage/emulated/0/DCIM/%"),
            multiArgs?.toList(),
        )

        val (underscoreSel, underscoreArgs) = HybridIndexer.buildMediaStoreRootSelection(
            roots = listOf("/storage/emulated/0/My_Photos"),
            normalizedRoots = listOf("/storage/emulated/0/My_Photos"),
        )
        assertEquals("${MediaStore.MediaColumns.DATA} LIKE ?", underscoreSel)
        assertEquals(listOf("/storage/emulated/0/My_Photos/%"), underscoreArgs?.toList())

        val (wildcardSel, wildcardArgs) = HybridIndexer.buildMediaStoreRootSelection(
            roots = listOf("/storage/emulated/0/100%_Photos"),
            normalizedRoots = listOf("/storage/emulated/0/100%_Photos"),
        )
        assertNull(wildcardSel)
        assertNull(wildcardArgs)
    }

    @Test
    fun `reconciliationScan falls back to unfiltered MediaStore query when ROM rejects DATA LIKE selection`() = runTest {
        val rootDir = File(context.cacheDir, "ms-fallback-${System.nanoTime()}").apply { mkdirs() }
        val photo = File(rootDir, "sample.jpg").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)) }
        val canonicalPhoto = photo.canonicalPath

        val mockResolver = mock(ContentResolver::class.java)
        var filteredAttempts = 0
        `when`(
            mockResolver.query(
                any(Uri::class.java) ?: Uri.EMPTY,
                any(),
                any(),
                any(),
                any(),
            ),
        ).thenAnswer { invocation ->
            val uri = invocation.getArgument<Uri>(0)
            val selection = invocation.getArgument<String?>(2)
            if (selection != null) {
                filteredAttempts++
                throw IllegalArgumentException("Unsupported DATA LIKE filter on mock ROM")
            }
            if (uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                imageCursor(
                    id = 88L,
                    path = canonicalPhoto,
                    name = photo.name,
                    dateTakenMs = 1_719_129_600_000L,
                    dateModifiedSec = photo.lastModified() / 1_000L,
                    size = photo.length(),
                )
            } else {
                emptyVideoCursor()
            }
        }
        val wrappedContext = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver = mockResolver
        }
        val indexer = HybridIndexer(
            context = wrappedContext,
            profileId = "full",
            mediaDao = db.mediaDao(),
            database = db,
            mediaSource = MediaSource(wrappedContext),
            scanRunDao = db.scanRunDao(),
            scanStagingDao = db.scanStagingDao(),
            mediaChangeDao = db.mediaChangeDao(),
            deletionTombstoneDao = db.deletionTombstoneDao(),
            mediaDeletionCoordinator = MediaDeletionCoordinator(db, profileId = "full"),
        )

        indexer.reconciliationScan(roots = listOf(rootDir.canonicalPath))

        assertTrue("Expected filtered query to be attempted first", filteredAttempts >= 1)
        assertNotNull("Fallback scan must still index photo", db.mediaDao().getByFilePathLight(canonicalPhoto))
    }

    @Test
    fun `ScanRunCache prefetchFingerprints populates cache concurrently for all valid files`() = runTest {
        val dir = File(context.cacheDir, "fp-prefetch-${System.nanoTime()}").apply { mkdirs() }
        val files = (1..8).map { i ->
            File(dir, "f$i.jpg").apply { writeBytes(ByteArray(128) { (it + i).toByte() }) }
        }
        val cache = ScanRunCache()
        cache.prefetchFingerprints(files.map { it.absolutePath }, parallelism = 4)

        val hashes = files.map { cache.fingerprintHead(it.absolutePath) }
        assertTrue(hashes.all { !it.isNullOrBlank() })
        assertEquals(8, hashes.toSet().size)
    }

    private fun imageCursor(
        id: Long,
        path: String,
        name: String,
        dateTakenMs: Long,
        dateModifiedSec: Long,
        size: Long,
    ): MatrixCursor = MatrixCursor(
        arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.Images.Media.ORIENTATION,
        ),
    ).apply {
        addRow(arrayOf(id, path, name, dateTakenMs, dateModifiedSec, size, "image/jpeg", 100, 100, 0))
    }

    private fun emptyVideoCursor(): MatrixCursor = MatrixCursor(
        arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.Video.Media.DURATION,
        ),
    )

    private fun queryTaskStatuses(scope: String): Map<String, String> = buildMap {
        db.openHelper.readableDatabase.query(
            "SELECT filePath, status FROM analysis_tasks WHERE pipelineScope = ?",
            arrayOf(scope),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                put(cursor.getString(0), cursor.getString(1))
            }
        }
    }

    private fun sampleMedia(
        path: String,
        type: MediaType,
        modifiedAtMs: Long = 1000L,
        fileSize: Long = 500L,
        isTrashed: Boolean = false,
    ): MediaEntity = MediaEntity(
        filePath = path,
        fileName = path.substringAfterLast('/'),
        mediaType = type,
        capturedAtMs = 1_719_129_600_000L,
        modifiedAtMs = modifiedAtMs,
        indexedAtMs = 1_719_129_600_000L,
        parentPath = path.substringBeforeLast('/', ""),
        fileSize = fileSize,
        isTrashed = isTrashed,
        width = 1920,
        height = 1080,
        mimeType = if (type == MediaType.VIDEO) "video/mp4" else "image/jpeg",
    )

    private class RecordingChunkTombstoneDao : DeletionTombstoneDao() {
        val getByPathsSizes = mutableListOf<Int>()
        val clearForRestoreSizes = mutableListOf<Int>()
        val leaseKeysSizes = mutableListOf<Int>()
        var dueKeysResult: List<String> = emptyList()

        override suspend fun upsert(item: DeletionTombstoneEntity) {}
        override suspend fun upsertAll(items: List<DeletionTombstoneEntity>) {}
        override suspend fun getByPathsChunk(paths: List<String>): List<DeletionTombstoneEntity> {
            getByPathsSizes += paths.size
            return emptyList()
        }
        override suspend fun getByKey(pathKey: String): DeletionTombstoneEntity? = null
        override suspend fun deleteByKeys(pathKeys: List<String>): Int = 0
        override suspend fun clearForRestoreChunk(paths: List<String>): Int {
            clearForRestoreSizes += paths.size
            return paths.size
        }
        override suspend fun markCompleted(pathKey: String, now: Long): Int = 1
        override suspend fun markFailed(
            pathKey: String,
            state: String,
            nextRetryAt: Long,
            errorType: String,
            errorCode: String?,
            errorMessage: String,
            now: Long,
        ): Int = 1
        override suspend fun releaseExpiredLeases(now: Long): Int = 0
        override suspend fun dueKeys(now: Long, limit: Int): List<String> = dueKeysResult
        override suspend fun leaseKeys(keys: List<String>, now: Long, leaseUntil: Long, leaseToken: String): Int {
            leaseKeysSizes += keys.size
            return keys.size
        }
        override suspend fun leasedByToken(leaseToken: String): List<DeletionTombstoneEntity> = emptyList()
    }
}
