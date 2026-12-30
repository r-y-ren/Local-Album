package com.renyxin.localalbum.data.db

import android.app.Application
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.index.HybridIndexer
import com.renyxin.localalbum.core.model.DirectoryMediaQuery
import com.renyxin.localalbum.core.model.DirectoryMediaQueryMapper
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.recommendation.SemanticClusterRecommender
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.thumbnail.SourceVersionCodec
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.backup.DatabaseImporter
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.AnalysisTaskEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.EnhancementOutboxEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.ScanRunEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterGenerationEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterMemberEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailCacheEntryEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailTaskEntity
import com.renyxin.localalbum.data.db.dao.PendingThumbnailPublish
import com.renyxin.localalbum.data.db.dao.ThumbnailPublicationResult
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class OnlineVisibilityAndTrashExclusionDaoTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `offlineVolumeItems_hiddenFromTimelineHomeSnapshotDirectoriesAggregatesTrashAndAlbums_withoutPurge`() = runTest {
        val localActive = makeMedia("/storage/emulated/0/DCIM/local.jpg", capturedAtMs = 2000L, libraryId = null, isOnline = true)
        val localTrash = makeMedia("/storage/emulated/0/DCIM/local_trash.jpg", capturedAtMs = 1500L, isTrashed = true, deletedAtMs = 100L)
        val extActive = makeMedia(
            "ext://lib-t7/Photos/ext.jpg",
            parentPath = "ext://lib-t7/Photos",
            capturedAtMs = 3000L,
            libraryId = "lib-t7",
            relativePath = "Photos/ext.jpg",
            mediaKey = "mk-ext-1",
            isOnline = true,
        )
        val extTrash = makeMedia(
            "ext://lib-t7/Photos/ext_trash.jpg",
            parentPath = "ext://lib-t7/Photos",
            capturedAtMs = 1200L,
            isTrashed = true,
            deletedAtMs = 100L,
            libraryId = "lib-t7",
            relativePath = "Photos/ext_trash.jpg",
            mediaKey = "mk-ext-2",
            isOnline = true,
        )
        db.mediaDao().insertAll(listOf(localActive, localTrash, extActive, extTrash))
        db.faceDao().insertFaces(
            listOf(
                FaceEntity(faceId = 1L, filePath = localActive.filePath, clusterId = "c_local", embedding = "1,0", boxLeft = 0f, boxTop = 0f, boxRight = 0.5f, boxBottom = 0.5f),
                FaceEntity(faceId = 2L, filePath = extActive.filePath, clusterId = "c_ext", embedding = "0,1", boxLeft = 0f, boxTop = 0f, boxRight = 0.5f, boxBottom = 0.5f),
            ),
        )
        val extOnlyAlbumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "External Only", albumUuid = "alb-ext"))
        val mixedAlbumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "Mixed Album", albumUuid = "alb-mix"))
        val emptyLocalAlbumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "Empty Local", albumUuid = "alb-empty"))
        db.customAlbumDao().insertMembers(
            listOf(
                CustomAlbumMediaEntity(extOnlyAlbumId, extActive.filePath),
                CustomAlbumMediaEntity(mixedAlbumId, extActive.filePath),
                CustomAlbumMediaEntity(mixedAlbumId, localActive.filePath),
            ),
        )

        db.libraryPipelineDao().ensureInitialized(
            hasCanonicalMedia = true,
            hasPublishedSnapshot = true,
            publishedGeneration = 1L,
        )
        db.homeMediaSnapshotDao().replaceFromCanonical(1L)
        db.albumSnapshotDao().rebuildFromDirectorySummaries(db.mediaDao().getDirectorySummaries(), version = 1L, updatedAtMs = 1000L)

        // Online: both local and external visible
        assertEquals(2, db.mediaDao().getCount())
        assertEquals(2, db.homeMediaSnapshotDao().count())
        assertEquals(2, db.albumSnapshotDao().getDirectories().size)

        // Disconnect lib-t7 -> setVolumeOnlineState(false)
        db.mediaDao().setVolumeOnlineState("lib-t7", false)

        // Canonical count == home snapshot count invariant preserved
        assertEquals(1, db.mediaDao().getCount())
        assertEquals(1, db.homeMediaSnapshotDao().count())
        assertEquals(1, db.homeMediaSnapshotDao().distinctPublishedGenerationCount())

        val homePage = db.homeMediaSnapshotDao().pagingSource()
            .load(PagingSource.LoadParams.Refresh(null, 50, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf(localActive.filePath), homePage.data.map { it.filePath })

        val dirSpec = DirectoryMediaQueryMapper.paging(DirectoryMediaQuery(directoryPath = "ext://lib-t7/Photos"))
        val dirPage = db.mediaDao().directoryPagingSource(SimpleSQLiteQuery(dirSpec.sql, dirSpec.args.toTypedArray()))
            .load(PagingSource.LoadParams.Refresh(null, 50, false)) as PagingSource.LoadResult.Page
        assertTrue(dirPage.data.isEmpty())

        assertEquals(listOf("/storage/emulated/0/DCIM"), db.mediaDao().getDirectorySummaries().map { it.parentPath })
        assertEquals(listOf("/storage/emulated/0/DCIM"), db.albumSnapshotDao().getDirectories().map { it.directoryPath })
        assertEquals(1, db.mediaDao().getMonthBuckets().sumOf { it.cnt })
        assertEquals(1, db.mediaDao().observeMediaDomainCounts().first().sumOf { it.cnt })
        assertEquals(1, db.mediaDao().getTotalCountFlow().first())

        val trashPage = db.mediaDao().trashPagingSource()
            .load(PagingSource.LoadParams.Refresh(null, 50, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf(localTrash.filePath), trashPage.data.map { it.filePath })
        assertEquals(1, db.mediaDao().getTrashedCountFlow().first())
        assertEquals(listOf(localTrash.filePath), db.mediaDao().getTrashedPathsAfter("", 50))

        assertEquals(listOf("c_local"), db.faceDao().getClusterSummaries().map { it.clusterId })
        assertEquals(1, db.faceDao().getStatsFlow().first().clusterCount)

        val visibleAlbums = db.customAlbumDao().observeVisibleAlbums().first().map { it.albumId }
        assertFalse(extOnlyAlbumId in visibleAlbums)
        assertTrue(mixedAlbumId in visibleAlbums)
        assertTrue(emptyLocalAlbumId in visibleAlbums)
        val directStats = db.customAlbumDao().observeDirectStats().first().associateBy { it.albumId }
        assertEquals(1, directStats[mixedAlbumId]?.directMediaCount)

        // Canonical rows for lib-t7 remain intact for fast reconnect
        assertNotNull(db.mediaDao().getByFilePathLight(extActive.filePath))
        assertNotNull(db.mediaDao().getByFilePathLight(extTrash.filePath))
    }

    @Test
    fun `getPathsOutsideGeneration_neverReturnsExternalLibraryRows`() = runTest {
        val localOld = makeMedia("/storage/emulated/0/DCIM/old_local.jpg", libraryId = null, scanGeneration = 1L)
        val extOld = makeMedia("ext://lib-t7/old_ext.jpg", parentPath = "ext://lib-t7", libraryId = "lib-t7", scanGeneration = 1L)
        db.mediaDao().insertAll(listOf(localOld, extOld))

        val orphaned = db.mediaDao().getPathsOutsideGeneration(generation = 2L, limit = 100)
        assertEquals(listOf(localOld.filePath), orphaned)
    }

    @Test
    fun `trashCleanup_strictlyExcludesExternalItemsOlderThan30Days`() = runTest {
        val localExpired = makeMedia("/storage/emulated/0/DCIM/old_trash.jpg", isTrashed = true, deletedAtMs = 1L, libraryId = null)
        val extExpired = makeMedia("ext://lib-t7/old_ext_trash.jpg", parentPath = "ext://lib-t7", isTrashed = true, deletedAtMs = 1L, libraryId = "lib-t7")
        db.mediaDao().insertAll(listOf(localExpired, extExpired))

        val expired = db.mediaDao().getExpiredTrashPathsAfter(before = 1_000_000_000L, afterPath = "", limit = 100)
        assertEquals(listOf(localExpired.filePath), expired)
    }

    @Test
    fun `databaseImporter_v3RestoreForcesExternalMediaOffline`() = runTest {
        val local = makeMedia("/storage/emulated/0/DCIM/local.jpg", libraryId = null, isOnline = true)
        val ext = makeMedia("ext://lib-t7/ext.jpg", parentPath = "ext://lib-t7", libraryId = "lib-t7", isOnline = true)
        db.mediaDao().insertAll(listOf(local, ext))

        DatabaseImporter(mediaDao = db.mediaDao(), database = db)
            .publishImportedBaselineAndRequireValidation(db.openHelper.writableDatabase, now = 5000L)

        val restoredLocal = db.mediaDao().getByFilePathLight(local.filePath)
        val restoredExt = db.mediaDao().getByFilePathLight(ext.filePath)
        assertTrue(restoredLocal!!.isOnline)
        assertFalse(restoredExt!!.isOnline)
        assertEquals(1, db.homeMediaSnapshotDao().count())
        assertNotNull(db.homeMediaSnapshotDao().getByPath(local.filePath))
        assertNull(db.homeMediaSnapshotDao().getByPath(ext.filePath))
    }

    @Test
    fun `embeddingDao_retainsMultipleSpacesPerFilePath_andCompositeCursorPaginatesAcrossPageBoundary`() = runTest {
        val p1 = "/storage/emulated/0/DCIM/a.jpg"
        val p2 = "/storage/emulated/0/DCIM/b.jpg"
        val extOffline = "ext://lib-t7/c.jpg"
        db.mediaDao().insertAll(
            listOf(
                makeMedia(p1, isOnline = true),
                makeMedia(p2, isOnline = true),
                makeMedia(extOffline, parentPath = "ext://lib-t7", libraryId = "lib-t7", isOnline = false),
            ),
        )
        val blob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f))
        val spaceA = "imported:semantic:siglip2"
        val spaceB = "semantic:builtin:eva02"
        db.embeddingDao().insertEmbeddings(
            listOf(
                MediaEmbedding(p1, "", 1, embeddingBlob = blob, dimension = 2, spaceId = spaceA),
                MediaEmbedding(p1, "", 1, embeddingBlob = blob, dimension = 2, spaceId = spaceB),
                MediaEmbedding(p2, "", 1, embeddingBlob = blob, dimension = 2, spaceId = spaceA),
                MediaEmbedding(extOffline, "", 1, embeddingBlob = blob, dimension = 2, spaceId = spaceA),
            ),
        )

        // Composite cursor page size 2 splits (p1, spaceA) & (p1, spaceB) across boundary!
        val page1 = db.embeddingDao().getPagedAfterComposite(null, null, 2)
        assertEquals(listOf(p1 to spaceA, p1 to spaceB), page1.map { it.filePath to it.spaceId })
        val page2 = db.embeddingDao().getPagedAfterComposite(page1.last().filePath, page1.last().spaceId, 2)
        assertEquals(listOf(p2 to spaceA, extOffline to spaceA), page2.map { it.filePath to it.spaceId })

        // Online space queries hide offline external rows
        assertEquals(listOf(spaceA, spaceB), db.embeddingDao().getDistinctSpaces())
        assertEquals(listOf(p2), db.embeddingDao().getMissingEmbeddingsInSpace(spaceB, 10))

        // Delete only spaceA on p1 -> spaceB survives
        db.embeddingDao().deleteByFilePathsInSpace(listOf(p1), spaceA)
        assertNull(db.embeddingDao().getByFilePathInSpace(p1, spaceA))
        assertNotNull(db.embeddingDao().getByFilePathInSpace(p1, spaceB))
    }

    @Test
    fun `faceClusterDao_setPersonNameAndStatusInitializeClusterUuid`() = runTest {
        db.faceDao().insertFace(
            FaceEntity(
                faceId = 1L,
                filePath = "/storage/emulated/0/DCIM/face.jpg",
                clusterId = "c_new",
                embedding = "1,0",
                boxLeft = 0f,
                boxTop = 0f,
                boxRight = 0.5f,
                boxBottom = 0.5f,
            ),
        )
        db.faceClusterDao().setPersonName("c_new", "Alice", now = 100L)
        val metaAfterRename = db.faceClusterDao().getMeta(0L, "c_new")
        assertNotNull(metaAfterRename)
        assertEquals("clu-c_new", metaAfterRename!!.clusterUuid)
        assertEquals("clu-c_new", db.faceDao().getByFilePath("/storage/emulated/0/DCIM/face.jpg").single().clusterUuid)

        db.faceDao().insertFace(
            FaceEntity(
                faceId = 2L,
                filePath = "/storage/emulated/0/DCIM/face2.jpg",
                clusterId = "c_hide",
                embedding = "0,1",
                boxLeft = 0f,
                boxTop = 0f,
                boxRight = 0.5f,
                boxBottom = 0.5f,
            ),
        )
        db.faceClusterDao().setClusterStatus("c_hide", FaceClusterMetaEntity.STATUS_HIDDEN, now = 200L)
        val metaAfterHide = db.faceClusterDao().getMeta(0L, "c_hide")
        assertNotNull(metaAfterHide)
        assertEquals("clu-c_hide", metaAfterHide!!.clusterUuid)
        assertEquals(FaceClusterMetaEntity.STATUS_HIDDEN, metaAfterHide.status)
    }

    @Test
    fun `syncFtsRowsFromMainTable_indexesFaceClusterTagsByClusterUuidAndExcludesDeletedOrHidden`() = runTest {
        val visiblePhoto = makeMedia("/storage/emulated/0/DCIM/visible.jpg")
        val hiddenPhoto = makeMedia("/storage/emulated/0/DCIM/hidden.jpg")
        db.mediaDao().insertAll(listOf(visiblePhoto, hiddenPhoto))

        db.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    faceId = 1L,
                    filePath = visiblePhoto.filePath,
                    clusterId = "c_vis",
                    embedding = "1,0",
                    boxLeft = 0f,
                    boxTop = 0f,
                    boxRight = 0.4f,
                    boxBottom = 0.4f,
                    clusterUuid = "clu-c_vis",
                ),
                FaceEntity(
                    faceId = 2L,
                    filePath = hiddenPhoto.filePath,
                    clusterId = "c_hid",
                    embedding = "0,1",
                    boxLeft = 0f,
                    boxTop = 0f,
                    boxRight = 0.4f,
                    boxBottom = 0.4f,
                    clusterUuid = "clu-c_hid",
                ),
            ),
        )
        db.faceClusterDao().setPersonName("c_vis", "Bob", now = 100L)
        db.faceClusterDao().setClusterStatus("c_hid", FaceClusterMetaEntity.STATUS_HIDDEN, now = 100L)
        db.faceClusterTagDao().upsertAll(
            listOf(
                FaceClusterTagEntity("clu-c_vis", "family", "Family", isDeleted = false),
                FaceClusterTagEntity("clu-c_vis", "oldnick", "OldNick", isDeleted = true),
                FaceClusterTagEntity("clu-c_hid", "secret", "SecretTag", isDeleted = false),
            ),
        )

        val deletedTagId = db.userTagDao().insertTag(UserTagEntity(name = "DeletedTag", normalizedName = "deletedtag", tagUuid = "tag-del", isDeleted = true))
        val activeTagId = db.userTagDao().insertTag(UserTagEntity(name = "ActiveTag", normalizedName = "activetag", tagUuid = "tag-act", isDeleted = false))
        db.userTagDao().insertRefs(
            listOf(
                MediaTagRefEntity(visiblePhoto.filePath, deletedTagId),
                MediaTagRefEntity(visiblePhoto.filePath, activeTagId),
            ),
        )

        db.mediaDao().syncFtsRowsFromMainTable(listOf(visiblePhoto.filePath, hiddenPhoto.filePath))

        val ftsByPath = db.mediaDao().getAllFtsEntries().associateBy { it.filePath }
        val visFts = ftsByPath.getValue(visiblePhoto.filePath)
        val hidFts = ftsByPath.getValue(hiddenPhoto.filePath)
        assertTrue(visFts.ocrText?.contains("Family") == true)
        assertTrue(visFts.ocrText?.contains("ActiveTag") == true)
        assertFalse(visFts.ocrText?.contains("OldNick") == true)
        assertFalse(visFts.ocrText?.contains("DeletedTag") == true)
        assertFalse(hidFts.ocrText?.contains("SecretTag") == true)
    }

    @Test
    fun `thumbnailTaskDao_excludesOfflineExternalMediaFromGapsSeedingGateAndVisibleFailures`() = runTest {
        val localPath = "/storage/emulated/0/DCIM/ready.jpg"
        val extPath = "ext://lib-t7/offline.jpg"
        val thumbPath = "/cache/ready.webp"
        val localSv = SourceVersionCodec.encode(2000L, 1024L, null)
        val extSv = SourceVersionCodec.encode(3000L, 1024L, null)

        db.mediaDao().insertAll(
            listOf(
                makeMedia(localPath, capturedAtMs = 2000L, thumbnailPath = thumbPath, isOnline = true),
                makeMedia(
                    extPath,
                    parentPath = "ext://lib-t7",
                    capturedAtMs = 3000L,
                    libraryId = "lib-t7",
                    relativePath = "offline.jpg",
                    mediaKey = "mk-off-1",
                    isOnline = false,
                    thumbnailPath = null,
                ),
            ),
        )
        db.thumbnailCacheDao().upsert(
            ThumbnailCacheEntryEntity(
                filePath = localPath,
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                sourceVersion = localSv,
                path = thumbPath,
                byteSize = 512L,
                lastAccessAt = 1000L,
                createdAt = 1000L,
                mediaType = MediaType.IMAGE.name,
                formatVersion = ThumbnailIdentity.CURRENT_FORMAT_VERSION,
                state = ThumbnailCacheEntryEntity.STATE_READY,
            ),
        )
        db.libraryPipelineDao().ensureInitialized(hasCanonicalMedia = true, hasPublishedSnapshot = true, publishedGeneration = 1L)
        db.homeMediaSnapshotDao().replaceFromCanonical(1L)

        assertEquals(1, db.thumbnailTaskDao().countVisibleGridMedia())
        assertEquals(0, db.thumbnailTaskDao().countCurrentGridGaps())

        val scanId = "scan-thumb-repair"
        db.scanRunDao().insert(ScanRunEntity(scanId = scanId, generation = 1L, scanType = ScanRunEntity.TYPE_THUMBNAIL_REPAIR))
        val gateTotal = db.thumbnailTaskDao().seedAllGrid(scanId = scanId, priority = 0, now = 5000L)
        assertEquals(1, gateTotal)
        assertNull(
            db.thumbnailTaskDao().getByIdentityExact(
                filePath = extPath,
                mediaType = MediaType.IMAGE.name,
                sourceVersion = extSv,
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                formatVersion = ThumbnailIdentity.CURRENT_FORMAT_VERSION,
            ),
        )
        assertEquals(1, db.thumbnailTaskDao().thumbnailGateSnapshot(scanId).total)

        val interactiveResult = db.thumbnailTaskDao().enqueueInteractive(
            listOf(
                ThumbnailTaskEntity(
                    filePath = extPath,
                    sizeClass = ThumbnailIdentity.SIZE_GRID,
                    sourceVersion = extSv,
                    mediaType = MediaType.IMAGE.name,
                    scanId = null,
                    createdAt = 5100L,
                    updatedAt = 5100L,
                ),
            ),
        )
        assertEquals(0, interactiveResult.accepted)
        assertFalse(interactiveResult.shouldWake)

        // Seed FAILED rows for both local and offline external
        db.openHelper.writableDatabase.execSQL(
            """INSERT OR REPLACE INTO thumbnail_tasks(
                filePath, sizeClass, sourceVersion, mediaType, formatVersion, priority, status,
                attemptCount, nextRetryAt, leaseUntil, leaseToken, lastError, createdAt, updatedAt, scanId
            ) VALUES
            ('$localPath', 'grid', '$localSv', 'IMAGE', ${ThumbnailIdentity.CURRENT_FORMAT_VERSION}, 0, 'FAILED', 3, 0, 0, NULL, 'decode_error', 6000, 6000, NULL),
            ('$extPath', 'grid', '$extSv', 'IMAGE', ${ThumbnailIdentity.CURRENT_FORMAT_VERSION}, 0, 'FAILED', 3, 0, 0, NULL, 'file_not_found', 6100, 6100, NULL)""",
        )

        assertEquals(1, db.thumbnailTaskDao().countFailed())
        assertEquals(1, db.thumbnailTaskDao().observeFailedCount().first())
        assertEquals(listOf(localPath), db.thumbnailTaskDao().observeVisibleFailures(50).first().map { it.filePath })
        val retryResult = db.thumbnailTaskDao().retryAllFailedInteractive(priority = 10, now = 7000L)
        assertEquals(1, retryResult.accepted)
        assertEquals(
            ThumbnailTaskEntity.STATUS_FAILED,
            db.thumbnailTaskDao().getByIdentityExact(extPath, MediaType.IMAGE.name, extSv, ThumbnailIdentity.SIZE_GRID, ThumbnailIdentity.CURRENT_FORMAT_VERSION)!!.status,
        )

        // Re-mount lib-t7: online external media MUST remain excluded from local thumbnail queue, counts, and failures
        db.mediaDao().setVolumeOnlineState("lib-t7", true)
        assertEquals(1, db.thumbnailTaskDao().countVisibleGridMedia())
        assertEquals(0, db.thumbnailTaskDao().countCurrentGridGaps())
        assertEquals(1, db.thumbnailTaskDao().seedAllGrid(scanId = scanId, priority = 0, now = 8000L))
        assertEquals(1, db.thumbnailTaskDao().thumbnailGateSnapshot(scanId).total)
        val onlineExtInteractive = db.thumbnailTaskDao().enqueueInteractive(
            listOf(
                ThumbnailTaskEntity(
                    filePath = extPath,
                    sizeClass = ThumbnailIdentity.SIZE_GRID,
                    sourceVersion = extSv,
                    mediaType = MediaType.IMAGE.name,
                    scanId = null,
                    createdAt = 8100L,
                    updatedAt = 8100L,
                ),
            ),
        )
        assertEquals(0, onlineExtInteractive.accepted)
        assertFalse(onlineExtInteractive.shouldWake)
        assertEquals(0, db.thumbnailTaskDao().countFailed())
        assertEquals(0, db.thumbnailTaskDao().observeFailedCount().first())
        assertTrue(db.thumbnailTaskDao().observeVisibleFailures(50).first().isEmpty())
    }

    @Test
    fun `thumbnailTaskDao_excludesOnlineExternalMediaFromGateOutboxAndRecoversStaleExtTasks`() = runTest {
        val localImg = "/storage/emulated/0/DCIM/local_only.jpg"
        val extOnlineImg = "ext://lib-online/remote.jpg"
        val localSv = SourceVersionCodec.encode(2000L, 1024L, null)
        val extSv = SourceVersionCodec.encode(3000L, 1024L, null)

        db.mediaDao().insertAll(
            listOf(
                makeMedia(localImg, capturedAtMs = 2000L, libraryId = null, isOnline = true),
                makeMedia(
                    extOnlineImg,
                    parentPath = "ext://lib-online",
                    capturedAtMs = 3000L,
                    libraryId = "lib-online",
                    relativePath = "remote.jpg",
                    mediaKey = "mk-on-ext",
                    isOnline = true,
                ),
            ),
        )

        // 1. THUMBNAIL_REPAIR / FULL / RECONCILIATION gate counts only local media
        val repairScanId = "scan-repair-local-only"
        db.scanRunDao().insert(ScanRunEntity(scanId = repairScanId, generation = 1L, scanType = ScanRunEntity.TYPE_THUMBNAIL_REPAIR))
        assertEquals(1, db.thumbnailTaskDao().countVisibleGridMedia())
        assertEquals(1, db.thumbnailTaskDao().seedAllGrid(scanId = repairScanId, priority = 0, now = 5000L))
        val fullScanId = "scan-full-local-only"
        db.scanRunDao().insert(ScanRunEntity(scanId = fullScanId, generation = 2L, scanType = ScanRunEntity.TYPE_FULL))
        assertEquals(1, db.thumbnailTaskDao().thumbnailGateSnapshot(fullScanId).total)
        val repairGateBefore = db.thumbnailTaskDao().thumbnailGateSnapshot(repairScanId)
        assertEquals(1, repairGateBefore.total)
        assertEquals(0, repairGateBefore.terminal)
        assertEquals(0, repairGateBefore.repairable)

        // Completing the single local task converges the gate completely despite online external media
        db.libraryPipelineDao().ensureInitialized(hasCanonicalMedia = true, hasPublishedSnapshot = false, publishedGeneration = 0L, now = 5000L)
        db.libraryPipelineDao().transition(
            from = setOf(com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.UNINITIALIZED),
            to = com.renyxin.localalbum.data.db.entity.LibraryPipelineStage.REBUILD_THUMBNAILS,
            activeRunId = repairScanId,
            candidateGeneration = 1L,
            now = 5000L,
        )
        val claimed = db.thumbnailTaskDao().claimAutomaticBatch(now = 5100L, limit = 10, leaseToken = "process:t|l1", leaseDurationMs = 60_000L, scanId = repairScanId)
        assertEquals(listOf(localImg), claimed.map { it.filePath })
        assertEquals(1, db.thumbnailTaskDao().markDone(claimed.single().taskId, "process:t|l1", now = 5200L))
        val repairGateAfter = db.thumbnailTaskDao().thumbnailGateSnapshot(repairScanId)
        assertEquals(1, repairGateAfter.total)
        assertEquals(1, repairGateAfter.terminal)
        assertEquals(0, repairGateAfter.remaining)
        assertEquals(0, repairGateAfter.repairable)

        // 2. INCREMENTAL outbox seeding and gate ignore online external media
        val incScanId = "scan-inc-local-only"
        db.scanRunDao().insert(ScanRunEntity(scanId = incScanId, generation = 3L, scanType = ScanRunEntity.TYPE_INCREMENTAL))
        db.enhancementOutboxDao().enqueueAll(
            listOf(
                com.renyxin.localalbum.data.db.entity.EnhancementOutboxEntity(
                    scanId = incScanId,
                    profileId = "default",
                    filePath = localImg,
                    sourceVersion = localSv,
                    mediaType = MediaType.IMAGE.name,
                    pipelineScope = "scope",
                    enqueueThumbnail = true,
                    enqueueAnalysis = false,
                    parentPath = "/storage/emulated/0/DCIM",
                    createdAt = 5300L,
                    updatedAt = 5300L,
                ),
                com.renyxin.localalbum.data.db.entity.EnhancementOutboxEntity(
                    scanId = incScanId,
                    profileId = "default",
                    filePath = extOnlineImg,
                    sourceVersion = extSv,
                    mediaType = MediaType.IMAGE.name,
                    pipelineScope = "scope",
                    enqueueThumbnail = true,
                    enqueueAnalysis = false,
                    parentPath = "ext://lib-online",
                    createdAt = 5300L,
                    updatedAt = 5300L,
                ),
            ),
        )
        assertEquals(1, db.thumbnailTaskDao().seedGridFromOutbox(scanId = incScanId, priority = 0, now = 5400L))
        val incGate = db.thumbnailTaskDao().thumbnailGateSnapshot(incScanId)
        assertEquals(1, incGate.total)
        assertEquals(1, incGate.terminal)
        assertEquals(0, incGate.remaining)
        assertEquals(0, incGate.repairable)
        assertNull(
            db.thumbnailTaskDao().getByIdentityExact(
                filePath = extOnlineImg,
                mediaType = MediaType.IMAGE.name,
                sourceVersion = extSv,
                sizeClass = ThumbnailIdentity.SIZE_GRID,
                formatVersion = ThumbnailIdentity.CURRENT_FORMAT_VERSION,
            ),
        )

        // 3. recoverThumbnailProcessBoundary supersedes legacy PENDING/RUNNING/FAILED ext:// rows
        val extPending = "ext://lib-online/legacy_pending.jpg"
        val extFailed = "ext://lib-online/legacy_failed.jpg"
        db.openHelper.writableDatabase.execSQL(
            """INSERT OR REPLACE INTO thumbnail_tasks(
                filePath, sizeClass, sourceVersion, mediaType, formatVersion, priority, status,
                attemptCount, nextRetryAt, leaseUntil, leaseToken, lastError, createdAt, updatedAt, scanId
            ) VALUES
            ('$extPending', 'grid', '$extSv', 'IMAGE', ${ThumbnailIdentity.CURRENT_FORMAT_VERSION}, 0, 'PENDING', 0, 0, 0, NULL, NULL, 6000, 6000, NULL),
            ('$extFailed', 'grid', '$extSv', 'IMAGE', ${ThumbnailIdentity.CURRENT_FORMAT_VERSION}, 0, 'FAILED', 3, 0, 0, NULL, 'err', 6100, 6100, NULL)""",
        )
        val recovered = db.thumbnailTaskDao().recoverThumbnailProcessBoundary(processEpoch = "epoch-new", now = 7000L)
        assertTrue("Expected recovered count >= 2, got $recovered", recovered >= 2)
        assertEquals(
            ThumbnailTaskEntity.STATUS_SUPERSEDED,
            db.thumbnailTaskDao().getByIdentityExact(extPending, MediaType.IMAGE.name, extSv, ThumbnailIdentity.SIZE_GRID, ThumbnailIdentity.CURRENT_FORMAT_VERSION)!!.status,
        )
        assertEquals(
            ThumbnailTaskEntity.STATUS_SUPERSEDED,
            db.thumbnailTaskDao().getByIdentityExact(extFailed, MediaType.IMAGE.name, extSv, ThumbnailIdentity.SIZE_GRID, ThumbnailIdentity.CURRENT_FORMAT_VERSION)!!.status,
        )
    }

    @Test
    fun `analysisTaskDao_and_hybridIndexer_excludeExternalMediaFromReanalysisAndOfflineFailures`() = runTest {
        val localImg = "/storage/emulated/0/DCIM/local.jpg"
        val localVid = "/storage/emulated/0/DCIM/local.mp4"
        val extOnImg = "ext://lib-t8/on.jpg"
        val extOnVid = "ext://lib-t8/on.mp4"
        val extOffImg = "ext://lib-t7/off.jpg"
        val extOffVid = "ext://lib-t7/off.mp4"
        db.mediaDao().insertAll(
            listOf(
                makeMedia(localImg, capturedAtMs = 1000L, mediaType = MediaType.IMAGE, libraryId = null, isOnline = true),
                makeMedia(localVid, capturedAtMs = 1000L, mediaType = MediaType.VIDEO, libraryId = null, isOnline = true),
                makeMedia(extOnImg, parentPath = "ext://lib-t8", capturedAtMs = 1000L, mediaType = MediaType.IMAGE, libraryId = "lib-t8", relativePath = "on.jpg", mediaKey = "mk-on-i", isOnline = true),
                makeMedia(extOnVid, parentPath = "ext://lib-t8", capturedAtMs = 1000L, mediaType = MediaType.VIDEO, libraryId = "lib-t8", relativePath = "on.mp4", mediaKey = "mk-on-v", isOnline = true),
                makeMedia(extOffImg, parentPath = "ext://lib-t7", capturedAtMs = 1000L, mediaType = MediaType.IMAGE, libraryId = "lib-t7", relativePath = "off.jpg", mediaKey = "mk-off-i", isOnline = false),
                makeMedia(extOffVid, parentPath = "ext://lib-t7", capturedAtMs = 1000L, mediaType = MediaType.VIDEO, libraryId = "lib-t7", relativePath = "off.mp4", mediaKey = "mk-off-v", isOnline = false),
            ),
        )

        val scope = "stage:${AnalysisStage.STAGE_SEMANTIC}:v1"
        val runResult = db.analysisTaskDao().preparePipelineRunScopeForMediaTypes(
            scope = scope,
            scanId = "scan-a1",
            mediaTypes = listOf("IMAGE", "VIDEO"),
            priority = 0,
            now = 2000L,
        )
        assertEquals(2, runResult.inserted)

        val indexer = HybridIndexer(
            context = ApplicationProvider.getApplicationContext(),
            profileId = "test",
            mediaDao = db.mediaDao(),
            database = db,
            analysisTaskDao = db.analysisTaskDao(),
        )
        val reanalysed = indexer.prepareUserReanalysisScope(
            dao = db.analysisTaskDao(),
            stageId = AnalysisStage.STAGE_SEMANTIC,
            scope = scope,
            now = 3000L,
        )
        assertEquals(2, reanalysed.reset)
        assertEquals(0, reanalysed.inserted)

        val seededPaths = mutableListOf<String>()
        db.openHelper.readableDatabase.query("SELECT filePath FROM analysis_tasks ORDER BY filePath ASC").use { c ->
            while (c.moveToNext()) seededPaths += c.getString(0)
        }
        assertEquals(listOf(localImg, localVid).sorted(), seededPaths)

        // Insert FAILED rows for localImg and extOffImg
        db.openHelper.writableDatabase.execSQL("DELETE FROM analysis_tasks")
        db.analysisTaskDao().enqueueAll(
            listOf(
                AnalysisTaskEntity(
                    filePath = localImg,
                    sourceVersion = "1000:1024",
                    pipelineScope = scope,
                    status = AnalysisTaskEntity.STATUS_FAILED,
                    attemptCount = 3,
                    lastError = "oom",
                    createdAt = 4000L,
                    updatedAt = 4000L,
                ),
                AnalysisTaskEntity(
                    filePath = extOffImg,
                    sourceVersion = "1000:1024",
                    pipelineScope = scope,
                    status = AnalysisTaskEntity.STATUS_FAILED,
                    attemptCount = 3,
                    lastError = "missing",
                    createdAt = 4100L,
                    updatedAt = 4100L,
                ),
            ),
        )
        assertEquals(1, db.analysisTaskDao().countFailed())
        assertEquals(1, db.analysisTaskDao().observeFailedCount().first())
        assertEquals(1, db.analysisTaskDao().countFailedForScopes(listOf(scope)))
        assertEquals(listOf(localImg), db.analysisTaskDao().observeVisibleFailures(50).first().map { it.filePath })
        assertEquals(1, db.analysisTaskDao().retryFailedAsUserForScopes(listOf(scope), now = 5000L))
    }

    @Test
    fun `enhancementOutboxDao_excludesOfflineExternalFailuresFromCountsRetriesAndVisibleList`() = runTest {
        val localPath = "/storage/emulated/0/DCIM/outbox_local.jpg"
        val extOffPath = "ext://lib-t7/outbox_off.jpg"
        db.mediaDao().insertAll(
            listOf(
                makeMedia(localPath, capturedAtMs = 1000L, isOnline = true),
                makeMedia(extOffPath, parentPath = "ext://lib-t7", capturedAtMs = 1000L, libraryId = "lib-t7", relativePath = "outbox_off.jpg", mediaKey = "mk-ob", isOnline = false),
            ),
        )
        db.enhancementOutboxDao().enqueueAll(
            listOf(
                EnhancementOutboxEntity(
                    scanId = "scan-ob",
                    profileId = "full",
                    filePath = localPath,
                    sourceVersion = "1000:1024",
                    mediaType = "IMAGE",
                    pipelineScope = "core:v1",
                    enqueueAnalysis = true,
                    enqueueThumbnail = true,
                    parentPath = "/storage/emulated/0/DCIM",
                    status = EnhancementOutboxEntity.STATUS_FAILED,
                    attemptCount = 3,
                    lastError = "err_local",
                    createdAt = 1000L,
                    updatedAt = 1000L,
                ),
                EnhancementOutboxEntity(
                    scanId = "scan-ob",
                    profileId = "full",
                    filePath = extOffPath,
                    sourceVersion = "1000:1024",
                    mediaType = "IMAGE",
                    pipelineScope = "core:v1",
                    enqueueAnalysis = true,
                    enqueueThumbnail = true,
                    parentPath = "ext://lib-t7",
                    status = EnhancementOutboxEntity.STATUS_FAILED,
                    attemptCount = 3,
                    lastError = "err_ext",
                    createdAt = 1100L,
                    updatedAt = 1100L,
                ),
            ),
        )
        assertEquals(1, db.enhancementOutboxDao().countFailed())
        assertEquals(1, db.enhancementOutboxDao().observeFailedCount().first())
        assertEquals(listOf(localPath), db.enhancementOutboxDao().observeVisibleFailures(50).first().map { it.filePath })
        assertEquals(listOf(localPath), db.enhancementOutboxDao().getFailedForUserRetry(50).map { it.filePath })

        db.mediaDao().setVolumeOnlineState("lib-t7", true)
        assertEquals(2, db.enhancementOutboxDao().observeFailedCount().first())
        assertEquals(setOf(localPath, extOffPath), db.enhancementOutboxDao().observeVisibleFailures(50).first().map { it.filePath }.toSet())
    }

    @Test
    fun `featureStoreDao_excludesOfflineAndExternalItemsFromMissingAndAggregateQueries`() = runTest {
        val localPath = "/storage/emulated/0/DCIM/feat_local.jpg"
        val extOn = "ext://lib-t8/feat_on.jpg"
        val extOff = "ext://lib-t7/feat_off.jpg"
        val standalonePath = "/standalone/only.jpg"
        db.mediaDao().insertAll(
            listOf(
                makeMedia(localPath, isOnline = true),
                makeMedia(extOn, parentPath = "ext://lib-t8", libraryId = "lib-t8", relativePath = "feat_on.jpg", mediaKey = "mk-f1", isOnline = true),
                makeMedia(extOff, parentPath = "ext://lib-t7", libraryId = "lib-t7", relativePath = "feat_off.jpg", mediaKey = "mk-f2", isOnline = false),
            ),
        )
        assertEquals(listOf(localPath), db.featureStoreDao().getMissingFeatures("plugin:x", 50))

        db.featureStoreDao().insertAll(
            listOf(
                FeatureStoreEntity(filePath = localPath, pluginId = "plugin:x", featureType = "embedding", dataJson = "[]", schemaJson = "{}", modelVersion = 1),
                FeatureStoreEntity(filePath = extOff, pluginId = "plugin:x", featureType = "embedding", dataJson = "[]", schemaJson = "{}", modelVersion = 1),
                FeatureStoreEntity(filePath = standalonePath, pluginId = "plugin:x", featureType = "embedding", dataJson = "[]", schemaJson = "{}", modelVersion = 1),
            ),
        )
        assertEquals(setOf(localPath, standalonePath), db.featureStoreDao().getByPlugin("plugin:x").map { it.filePath }.toSet())
        assertEquals(2, db.featureStoreDao().getCountByPlugin("plugin:x"))
        assertEquals(setOf(localPath, standalonePath), db.featureStoreDao().getStaleFeatures("plugin:x", 2).toSet())
    }

    @Test
    fun `userTagDao_albumHierarchy_albumSnapshot_and_reOnlineRestoration`() = runTest {
        val localActive = makeMedia("/storage/emulated/0/DCIM/local.jpg", capturedAtMs = 2000L, libraryId = null, isOnline = true)
        val localTrash = makeMedia("/storage/emulated/0/DCIM/local_trash.jpg", capturedAtMs = 1500L, isTrashed = true, deletedAtMs = 100L)
        val extActive = makeMedia(
            "ext://lib-t7/Photos/ext.jpg",
            parentPath = "ext://lib-t7/Photos",
            capturedAtMs = 3000L,
            libraryId = "lib-t7",
            relativePath = "Photos/ext.jpg",
            mediaKey = "mk-ext-1",
            isOnline = true,
        )
        val extTrashedOnly = makeMedia(
            "ext://lib-t7/TrashedOnly/gone.jpg",
            parentPath = "ext://lib-t7/TrashedOnly",
            capturedAtMs = 1000L,
            isTrashed = true,
            deletedAtMs = 100L,
            libraryId = "lib-t7",
            relativePath = "TrashedOnly/gone.jpg",
            mediaKey = "mk-ext-t",
            isOnline = true,
        )
        db.mediaDao().insertAll(listOf(localActive, localTrash, extActive, extTrashedOnly))

        val extOnlyTagId = db.userTagDao().insertTag(UserTagEntity(name = "ExtOnly", normalizedName = "extonly", tagUuid = "tag-ext"))
        val mixedTagId = db.userTagDao().insertTag(UserTagEntity(name = "Mixed", normalizedName = "mixed", tagUuid = "tag-mix"))
        val emptyLocalTagId = db.userTagDao().insertTag(UserTagEntity(name = "EmptyLocal", normalizedName = "emptylocal", tagUuid = "tag-empty"))
        val deletedTagId = db.userTagDao().insertTag(UserTagEntity(name = "Deleted", normalizedName = "deleted", tagUuid = "tag-del", isDeleted = true))
        db.userTagDao().insertRefs(
            listOf(
                MediaTagRefEntity(extActive.filePath, extOnlyTagId),
                MediaTagRefEntity(localActive.filePath, mixedTagId),
                MediaTagRefEntity(extActive.filePath, mixedTagId),
                MediaTagRefEntity(localTrash.filePath, mixedTagId),
                MediaTagRefEntity(localActive.filePath, deletedTagId),
            ),
        )

        val extOnlyAlbumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "Ext Only Album", albumUuid = "alb-ext"))
        val deletedAlbumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "Deleted Album", albumUuid = "alb-del", isDeleted = true))
        val parentAlbumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "Parent", albumUuid = "alb-parent"))
        val childAlbumId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(parentId = parentAlbumId, name = "Child", albumUuid = "alb-child"))
        db.customAlbumDao().insertMembers(
            listOf(
                CustomAlbumMediaEntity(extOnlyAlbumId, extActive.filePath),
                CustomAlbumMediaEntity(deletedAlbumId, localActive.filePath),
                CustomAlbumMediaEntity(childAlbumId, extActive.filePath),
                CustomAlbumMediaEntity(childAlbumId, localActive.filePath),
                CustomAlbumMediaEntity(childAlbumId, localTrash.filePath),
            ),
        )

        db.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity("/storage/emulated/0/DCIM", 1, 2000L, null, localActive.filePath, 1L),
                AlbumSnapshotDirectoryEntity("ext://lib-t7/Photos", 1, 3000L, null, extActive.filePath, 1L),
                AlbumSnapshotDirectoryEntity("ext://lib-t7/TrashedOnly", 1, 1000L, null, extTrashedOnly.filePath, 1L),
            ),
            version = 1L,
            updatedAtMs = 1000L,
        )

        // Disconnect lib-t7
        db.mediaDao().setVolumeOnlineState("lib-t7", false)

        val observedTags = db.userTagDao().observeTagsWithCounts().first().associateBy { it.tagId }
        val queriedTags = db.userTagDao().getTagsWithCounts().associateBy { it.tagId }
        assertFalse(extOnlyTagId in observedTags)
        assertFalse(deletedTagId in observedTags)
        assertEquals(1, observedTags[mixedTagId]?.mediaCount)
        assertEquals(0, observedTags[emptyLocalTagId]?.mediaCount)
        assertEquals(observedTags.keys, queriedTags.keys)
        assertEquals(1, queriedTags[mixedTagId]?.mediaCount)

        val visibleAlbums = db.customAlbumDao().observeVisibleAlbums().first().map { it.albumId }
        val allAlbums = db.customAlbumDao().observeAllAlbums().first().map { it.albumId }
        val directStats = db.customAlbumDao().observeDirectStats().first().associateBy { it.albumId }
        assertFalse(deletedAlbumId in visibleAlbums)
        assertFalse(deletedAlbumId in allAlbums)
        assertFalse(deletedAlbumId in directStats)
        assertFalse(extOnlyAlbumId in visibleAlbums)

        val subtree = db.customAlbumDao().observeSubtreeCounts().first().associateBy { it.albumId }
        assertEquals(1, subtree[parentAlbumId]?.totalMediaCount)
        assertEquals(1, subtree[childAlbumId]?.totalMediaCount)
        val albumPage = db.customAlbumDao().mediaPagingSourceForAlbums(listOf(parentAlbumId, childAlbumId))
            .load(PagingSource.LoadParams.Refresh(null, 50, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf(localActive.filePath), albumPage.data.map { it.filePath })

        // TrashedOnly dir is excluded even when online
        assertEquals(listOf("/storage/emulated/0/DCIM"), db.albumSnapshotDao().getDirectories().map { it.directoryPath })

        // Re-online lib-t7 restores extOnlyAlbum, extOnlyTag, and ext://lib-t7/Photos without snapshot rebuild,
        // while TrashedOnly remains hidden
        db.mediaDao().setVolumeOnlineState("lib-t7", true)
        assertTrue(extOnlyAlbumId in db.customAlbumDao().observeVisibleAlbums().first().map { it.albumId })
        assertTrue(extOnlyTagId in db.userTagDao().observeTagsWithCounts().first().map { it.tagId })
        assertEquals(
            setOf("/storage/emulated/0/DCIM", "ext://lib-t7/Photos"),
            db.albumSnapshotDao().getDirectories().map { it.directoryPath }.toSet(),
        )
    }

    @Test
    fun `faceDao_fullVisibilityMatrix_faceClusterPagingSource_and_videoSegmentEmbeddingDao`() = runTest {
        val localActive = makeMedia("/storage/emulated/0/DCIM/local.jpg", capturedAtMs = 3000L, isOnline = true)
        val localTrash = makeMedia("/storage/emulated/0/DCIM/trash.jpg", capturedAtMs = 2000L, isTrashed = true, deletedAtMs = 100L)
        val extOffline = makeMedia(
            "ext://lib-t7/ext.jpg",
            parentPath = "ext://lib-t7",
            capturedAtMs = 4000L,
            libraryId = "lib-t7",
            relativePath = "ext.jpg",
            mediaKey = "mk-fv",
            isOnline = false,
        )
        val localVid = makeMedia("/storage/emulated/0/DCIM/v1.mp4", mediaType = MediaType.VIDEO, isOnline = true)
        val extOffVid = makeMedia("ext://lib-t7/v2.mp4", parentPath = "ext://lib-t7", mediaType = MediaType.VIDEO, libraryId = "lib-t7", relativePath = "v2.mp4", mediaKey = "mk-vv", isOnline = false)
        val trashedVid = makeMedia("/storage/emulated/0/DCIM/v3.mp4", mediaType = MediaType.VIDEO, isTrashed = true, deletedAtMs = 100L)
        db.mediaDao().insertAll(listOf(localActive, localTrash, extOffline, localVid, extOffVid, trashedVid))

        db.faceDao().insertFaces(
            listOf(
                FaceEntity(faceId = 1L, filePath = localActive.filePath, clusterId = "c_local", embedding = "1,0", boxLeft = 0f, boxTop = 0f, boxRight = 0.4f, boxBottom = 0.4f),
                FaceEntity(faceId = 2L, filePath = extOffline.filePath, clusterId = "c_ext", embedding = "0,1", boxLeft = 0f, boxTop = 0f, boxRight = 0.4f, boxBottom = 0.4f),
                FaceEntity(faceId = 3L, filePath = localActive.filePath, clusterId = "c_shared", embedding = "1,0", boxLeft = 0.5f, boxTop = 0f, boxRight = 0.9f, boxBottom = 0.4f),
                FaceEntity(faceId = 4L, filePath = extOffline.filePath, clusterId = "c_shared", embedding = "1,0", boxLeft = 0.5f, boxTop = 0f, boxRight = 0.9f, boxBottom = 0.4f),
                FaceEntity(faceId = 5L, filePath = localTrash.filePath, clusterId = "c_shared", embedding = "1,0", boxLeft = 0.5f, boxTop = 0f, boxRight = 0.9f, boxBottom = 0.4f),
                FaceEntity(faceId = 6L, filePath = localTrash.filePath, clusterId = "c_trash", embedding = "0,1", boxLeft = 0f, boxTop = 0f, boxRight = 0.4f, boxBottom = 0.4f),
                FaceEntity(faceId = 7L, filePath = extOffline.filePath, clusterId = "c_hid_ext", embedding = "0,1", boxLeft = 0f, boxTop = 0f, boxRight = 0.4f, boxBottom = 0.4f),
            ),
        )
        db.faceClusterDao().setClusterStatus("c_hid_ext", FaceClusterMetaEntity.STATUS_HIDDEN, now = 100L)

        assertEquals(setOf("c_local", "c_shared"), db.faceDao().getClusterSummariesFlow().first().map { it.clusterId }.toSet())
        assertEquals(listOf(3L), db.faceDao().getByCluster("c_shared").map { it.faceId })
        assertEquals(listOf(3L), db.faceDao().getByClusterFlow("c_shared").first().map { it.faceId })
        assertEquals(setOf("c_local", "c_shared"), db.faceDao().getClusterIds().toSet())
        assertEquals(2, db.faceDao().getClusteredCount())
        assertEquals(2, db.faceDao().getClusterCount())
        assertTrue(db.faceDao().getHiddenClusterSummariesFlow().first().isEmpty())

        val facePage = db.mediaDao().faceClusterPagingSource("c_shared")
            .load(PagingSource.LoadParams.Refresh(null, 50, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf(localActive.filePath), facePage.data.map { it.filePath })
        assertEquals(0, db.mediaDao().faceClusterOffset("c_shared", localActive.capturedAtMs, localActive.filePath))

        val blob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f))
        db.videoSegmentEmbeddingDao().insertAll(
            listOf(
                VideoSegmentEmbeddingEntity(localVid.filePath, "s_online", 0, 0L, 5000L, blob, 2),
                VideoSegmentEmbeddingEntity(extOffVid.filePath, "s_online", 0, 0L, 5000L, blob, 2),
                VideoSegmentEmbeddingEntity(trashedVid.filePath, "s_online", 0, 0L, 5000L, blob, 2),
                VideoSegmentEmbeddingEntity(extOffVid.filePath, "s_offline_only", 0, 0L, 5000L, blob, 2),
            ),
        )
        assertEquals(listOf("s_online"), db.videoSegmentEmbeddingDao().getDistinctSpaces())
        assertEquals(
            listOf(localVid.filePath),
            db.videoSegmentEmbeddingDao().getPagedAfterInSpace("s_online", null, -1, 50).map { it.filePath },
        )
    }

    @Test
    fun `semanticDao_getClusterMembers_and_recommender_excludeOfflineExternalMediaAfterDisconnect`() = runTest {
        val localItem = makeMedia("/storage/emulated/0/DCIM/sem_local.jpg", capturedAtMs = 2000L, isOnline = true)
        val extItem = makeMedia(
            "ext://lib-t7/sem_ext.jpg",
            parentPath = "ext://lib-t7",
            capturedAtMs = 3000L,
            libraryId = "lib-t7",
            relativePath = "sem_ext.jpg",
            mediaKey = "mk-sem",
            isOnline = true,
        )
        db.mediaDao().insertAll(listOf(localItem, extItem))

        val spaceId = "semantic:builtin:eva02"
        db.semanticDao().upsertIndexMeta(
            SemanticIndexMetaEntity(
                spaceId = spaceId,
                providerId = "builtin",
                modelId = "eva02",
                modelVersion = 1,
                dimension = 2,
                codecId = EmbeddingCodec.CODEC_ID_SQ8,
                formatVersion = EmbeddingCodec.FORMAT_VERSION,
                activeGeneration = 1L,
                isActive = true,
                status = SemanticIndexMetaEntity.STATUS_READY,
                vectorCount = 2L,
                indexedCount = 2L,
                deletedCount = 0L,
                indexKind = SemanticIndexMetaEntity.INDEX_EXACT,
                builtAt = 1000L,
                updatedAt = 1000L,
            ),
        )
        val gen = SemanticClusterGenerationEntity(
            spaceId = spaceId,
            generation = 1L,
            status = "BUILDING",
            isActive = false,
            sampleLimit = 100,
            sampledCount = 2,
            clusterCount = 1,
            createdAt = 1000L,
            completedAt = 0L,
        )
        val cluster = SemanticClusterMetaEntity(
            spaceId = spaceId,
            generation = 1L,
            clusterId = "sc_0",
            status = "READY",
            centroidBlob = EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f)),
            memberCount = 2,
            score = 0.9,
            title = "Nature",
            createdAt = 1000L,
        )
        val members = listOf(
            SemanticClusterMemberEntity(spaceId, 1L, "sc_0", 0, extItem.filePath),
            SemanticClusterMemberEntity(spaceId, 1L, "sc_0", 1, localItem.filePath),
        )
        assertTrue(db.semanticDao().replaceAndPublishClusters(gen, listOf(cluster), members, now = 1500L))

        assertEquals(
            listOf(extItem.filePath, localItem.filePath),
            db.semanticDao().getClusterMembers(spaceId, 1L, "sc_0", 10).map { it.filePath },
        )

        // Disconnect lib-t7
        db.mediaDao().setVolumeOnlineState("lib-t7", false)

        assertEquals(
            listOf(localItem.filePath),
            db.semanticDao().getClusterMembers(spaceId, 1L, "sc_0", 10).map { it.filePath },
        )
        val recommender = SemanticClusterRecommender(
            embeddingDao = db.embeddingDao(),
            mediaDao = db.mediaDao(),
            semanticDao = db.semanticDao(),
            minClusterSize = 1,
        )
        val recs = recommender.generate()
        assertEquals(1, recs.size)
        assertEquals(listOf(localItem.filePath), recs.single().mediaItems.map { it.filePath })
    }

    @Test
    fun `publishGeneratedThumbnailsBatch commits valid items and handles lease loss and superseded`() = runTest {
        val m1 = makeMedia("/storage/emulated/0/DCIM/nas-batch/p1.jpg", capturedAtMs = 1_000L)
        val m2 = makeMedia("/storage/emulated/0/DCIM/nas-batch/p2.jpg", capturedAtMs = 2_000L)
        val m3 = makeMedia("/storage/emulated/0/DCIM/nas-batch/p3.jpg", capturedAtMs = 3_000L)
        db.mediaDao().insertAll(listOf(m1, m2, m3))

        val now = 10_000L
        fun taskFor(media: MediaEntity): ThumbnailTaskEntity {
            val id = ThumbnailIdentity.create(
                path = media.filePath,
                mediaType = media.mediaType.name,
                modifiedAtMs = media.modifiedAtMs,
                fileSize = media.fileSize,
                fingerprintHead = media.fingerprintHead,
                sizeClass = ThumbnailIdentity.SIZE_GRID,
            )
            return ThumbnailTaskEntity(
                filePath = id.canonicalPath,
                mediaType = id.mediaType,
                sourceVersion = id.sourceVersion,
                sizeClass = id.sizeClass,
                formatVersion = id.formatVersion,
                priority = 100,
                createdAt = now,
                updatedAt = now,
            )
        }

        val dao = db.thumbnailTaskDao()
        dao.enqueueInteractive(listOf(taskFor(m1), taskFor(m2), taskFor(m3)))
        val leaseToken = "process:test|lease-1"
        val claimed = dao.claimInteractiveBatch(now = now, limit = 10, leaseToken = leaseToken, leaseDurationMs = 60_000L)
        assertEquals(3, claimed.size)

        // Mutate m3 modifiedAtMs so its sourceVersion is stale/superseded
        db.mediaDao().insertAll(listOf(m3.copy(modifiedAtMs = 99_999L)))

        val byPath = claimed.associateBy { it.filePath }
        val t1 = byPath.getValue(m1.filePath)
        val t2 = byPath.getValue(m2.filePath)
        val t3 = byPath.getValue(m3.filePath)
        val pubTime = 12_000L

        fun entryFor(task: ThumbnailTaskEntity, path: String) = ThumbnailCacheEntryEntity(
            filePath = task.filePath,
            mediaType = task.mediaType,
            sourceVersion = task.sourceVersion,
            sizeClass = task.sizeClass,
            formatVersion = task.formatVersion,
            path = path,
            byteSize = 512L,
            lastAccessAt = pubTime,
            createdAt = pubTime,
        )

        val results = dao.publishGeneratedThumbnailsBatch(
            items = listOf(
                PendingThumbnailPublish(t1, leaseToken, entryFor(t1, "/cache/t1.webp")),
                PendingThumbnailPublish(t2, "wrong-lease", entryFor(t2, "/cache/t2.webp")),
                PendingThumbnailPublish(t3, leaseToken, entryFor(t3, "/cache/t3.webp")),
            ),
            now = pubTime,
        )

        assertEquals(
            listOf(
                ThumbnailPublicationResult.PUBLISHED,
                ThumbnailPublicationResult.LEASE_LOST,
                ThumbnailPublicationResult.SUPERSEDED,
            ),
            results,
        )
        assertEquals("/cache/t1.webp", db.mediaDao().getByFilePathLight(m1.filePath)?.thumbnailPath)
        assertNull(db.mediaDao().getByFilePathLight(m2.filePath)?.thumbnailPath)
        assertEquals(ThumbnailTaskEntity.STATUS_DONE, dao.getById(t1.taskId)?.status)
        assertEquals(ThumbnailTaskEntity.STATUS_RUNNING, dao.getById(t2.taskId)?.status)
        assertEquals(ThumbnailTaskEntity.STATUS_SUPERSEDED, dao.getById(t3.taskId)?.status)
    }

    private fun makeMedia(
        filePath: String,
        parentPath: String = filePath.substringBeforeLast('/', ""),
        capturedAtMs: Long = 1000L,
        mediaType: MediaType = MediaType.IMAGE,
        thumbnailPath: String? = null,
        isTrashed: Boolean = false,
        deletedAtMs: Long = 0L,
        isCorrupted: Boolean = false,
        libraryId: String? = null,
        relativePath: String? = null,
        mediaKey: String? = null,
        isOnline: Boolean = true,
        scanGeneration: Long = 1L,
    ) = MediaEntity(
        filePath = filePath,
        fileName = filePath.substringAfterLast('/'),
        mediaType = mediaType,
        capturedAtMs = capturedAtMs,
        modifiedAtMs = capturedAtMs,
        indexedAtMs = capturedAtMs,
        parentPath = parentPath,
        fileSize = 1024L,
        thumbnailPath = thumbnailPath,
        isTrashed = isTrashed,
        deletedAtMs = deletedAtMs,
        isCorrupted = isCorrupted,
        mediaDomain = "photo",
        scanGeneration = scanGeneration,
        libraryId = libraryId,
        relativePath = relativePath,
        mediaKey = mediaKey,
        isOnline = isOnline,
    )
}
