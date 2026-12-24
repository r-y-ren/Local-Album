package com.renyxin.localalbum.data.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.DirectoryMediaQuery
import com.renyxin.localalbum.core.model.DirectoryMediaQueryMapper
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class OfflineCachedBrowseDaoTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun includeOfflineExternal_showsKeepOfflineVolume_hidesClearOnDisconnectVolume_acrossQueries() = runBlocking {
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = "lib-keep",
                alias = "Keep",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                clearThumbsOnDisconnect = false,
                isOnline = false,
            ),
        )
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = "lib-wipe",
                alias = "Wipe",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                clearThumbsOnDisconnect = true,
                isOnline = false,
            ),
        )

        val local = MediaEntity(
            filePath = "/local/a.jpg", fileName = "a.jpg", mediaType = MediaType.IMAGE,
            capturedAtMs = 3000L, modifiedAtMs = 3000L, parentPath = "/local",
            isFavorite = true, isOnline = true,
        )
        val keepOff = MediaEntity(
            filePath = "ext://lib-keep/Trip/k.jpg", fileName = "k.jpg", mediaType = MediaType.IMAGE,
            capturedAtMs = 2000L, modifiedAtMs = 2000L, parentPath = "ext://lib-keep/Trip",
            libraryId = "lib-keep", isFavorite = true, isOnline = false,
        )
        val wipeOff = MediaEntity(
            filePath = "ext://lib-wipe/Trip/w.jpg", fileName = "w.jpg", mediaType = MediaType.IMAGE,
            capturedAtMs = 1000L, modifiedAtMs = 1000L, parentPath = "ext://lib-wipe/Trip",
            libraryId = "lib-wipe", isFavorite = true, isOnline = false,
        )
        db.mediaDao().insertAll(listOf(local, keepOff, wipeOff))
        db.homeMediaSnapshotDao().replaceFromCanonical(1L)
        db.homeMediaSnapshotDao().backfillExternalLibrary("lib-keep")
        db.homeMediaSnapshotDao().backfillExternalLibrary("lib-wipe")
        db.mediaDao().setVolumeOnlineState("lib-keep", false)
        db.mediaDao().setVolumeOnlineState("lib-wipe", false)

        // Total & favorite counts
        assertEquals(1, db.mediaDao().getTotalCountFlow(includeOfflineExternal = false).first())
        assertEquals(2, db.mediaDao().getTotalCountFlow(includeOfflineExternal = true).first())
        assertEquals(1, db.mediaDao().getFavoriteCountFlow(includeOfflineExternal = false).first())
        assertEquals(2, db.mediaDao().getFavoriteCountFlow(includeOfflineExternal = true).first())

        // Album snapshot directories
        db.albumSnapshotDao().replaceSnapshot(
            entries = listOf(
                AlbumSnapshotDirectoryEntity("ext://lib-keep/Trip", 1, 2000L, null, keepOff.filePath, 1L),
                AlbumSnapshotDirectoryEntity("ext://lib-wipe/Trip", 1, 1000L, null, wipeOff.filePath, 1L),
            ),
            version = 1L,
            updatedAtMs = 1L,
        )
        assertTrue(db.albumSnapshotDao().getDirectories(includeOfflineExternal = false).isEmpty())
        assertEquals(
            listOf("ext://lib-keep/Trip"),
            db.albumSnapshotDao().getDirectories(includeOfflineExternal = true).map { it.directoryPath },
        )

        // CustomAlbum visible & direct stats
        val albKeepId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "AlbKeep"))
        val albWipeId = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "AlbWipe"))
        db.customAlbumDao().insertMembers(
            listOf(
                CustomAlbumMediaEntity(albKeepId, keepOff.filePath),
                CustomAlbumMediaEntity(albWipeId, wipeOff.filePath),
            ),
        )
        assertTrue(db.customAlbumDao().observeVisibleAlbums(includeOfflineExternal = false).first().isEmpty())
        assertEquals(
            listOf("AlbKeep"),
            db.customAlbumDao().observeVisibleAlbums(includeOfflineExternal = true).first().map { it.name },
        )
        assertEquals(
            listOf(albKeepId to 1),
            db.customAlbumDao().observeDirectStats(includeOfflineExternal = true).first().map { it.albumId to it.directMediaCount },
        )

        // DirectoryMediaQueryMapper SQL check
        val qKeep = DirectoryMediaQueryMapper.paging(
            DirectoryMediaQuery(directoryPath = "ext://lib-keep/Trip", includeOfflineExternal = true),
        )
        val qWipe = DirectoryMediaQueryMapper.paging(
            DirectoryMediaQuery(directoryPath = "ext://lib-wipe/Trip", includeOfflineExternal = true),
        )
        assertTrue(qKeep.sql.contains("v.libraryId = m.libraryId"))
        // Execute via raw query count equivalent
        val keepSql = qKeep.sql.replace("SELECT *", "SELECT COUNT(*)")
        val wipeSql = qWipe.sql.replace("SELECT *", "SELECT COUNT(*)")
        assertEquals(1, db.mediaDao().directoryOffset(SimpleSQLiteQuery(keepSql, qKeep.args.toTypedArray())))
        assertEquals(0, db.mediaDao().directoryOffset(SimpleSQLiteQuery(wipeSql, qWipe.args.toTypedArray())))
    }
}
