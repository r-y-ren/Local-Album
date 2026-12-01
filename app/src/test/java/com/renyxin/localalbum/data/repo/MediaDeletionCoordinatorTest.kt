package com.renyxin.localalbum.data.repo

import android.app.Application
import android.database.Cursor
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.dao.CustomAlbumDao
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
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
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class MediaDeletionCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var faceThumbDir: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val cacheDir = tempFolder.newFolder("cache")
        faceThumbDir = File(cacheDir, "face_thumbs").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `isSafeDeletableFaceThumb validates cache face_thumbs pattern and rejects unsafe paths and symlinks`() {
        val validThumb = File(faceThumbDir, "face_0123456789abcdef_0.jpg").apply { writeBytes(byteArrayOf(1)) }
        val otherDir = tempFolder.newFolder("custom_face_dir")
        val explicitThumb = File(otherDir, "face_fedcba9876543210_12.webp").apply { writeBytes(byteArrayOf(1)) }
        val realUserPhoto = File(tempFolder.root, "user_photo.jpg").apply { writeBytes(byteArrayOf(2)) }
        val symlinkThumb = File(faceThumbDir, "face_0123456789abcdef_9.jpg")
        Files.createSymbolicLink(symlinkThumb.toPath(), realUserPhoto.toPath())

        // Valid default cache/face_thumbs path
        assertTrue(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = validThumb.absolutePath,
                faceFilePath = "/storage/emulated/0/DCIM/a.jpg",
                allowedFaceThumbDir = null,
            ),
        )
        // Valid explicit allowedFaceThumbDir path
        assertTrue(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = explicitThumb.absolutePath,
                faceFilePath = "/storage/emulated/0/DCIM/a.jpg",
                allowedFaceThumbDir = otherDir,
            ),
        )
        // Reject when thumbPath == faceFilePath (FaceStage fallback)
        assertFalse(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = validThumb.absolutePath,
                faceFilePath = validThumb.absolutePath,
                allowedFaceThumbDir = faceThumbDir,
            ),
        )
        // Reject external storage paths even with cache/face_thumbs segments
        assertFalse(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = "/storage/emulated/0/cache/face_thumbs/face_0123456789abcdef_0.jpg",
                faceFilePath = "/storage/emulated/0/DCIM/a.jpg",
                allowedFaceThumbDir = null,
            ),
        )
        assertFalse(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = "/sdcard/cache/face_thumbs/face_0123456789abcdef_0.jpg",
                faceFilePath = "/sdcard/DCIM/a.jpg",
                allowedFaceThumbDir = null,
            ),
        )
        assertFalse(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = "/mnt/media_rw/cache/face_thumbs/face_0123456789abcdef_0.jpg",
                faceFilePath = "/mnt/media_rw/a.jpg",
                allowedFaceThumbDir = null,
            ),
        )
        // Reject non-matching filename
        assertFalse(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = File(faceThumbDir, "IMG_001.jpg").absolutePath,
                faceFilePath = "/storage/emulated/0/DCIM/a.jpg",
                allowedFaceThumbDir = faceThumbDir,
            ),
        )
        // Reject path traversal
        assertFalse(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = "${faceThumbDir.absolutePath}/../face_thumbs/face_0123456789abcdef_0.jpg",
                faceFilePath = "/storage/emulated/0/DCIM/a.jpg",
                allowedFaceThumbDir = faceThumbDir,
            ),
        )
        // Reject symlink on disk
        assertFalse(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = symlinkThumb.absolutePath,
                faceFilePath = "/storage/emulated/0/DCIM/a.jpg",
                allowedFaceThumbDir = faceThumbDir,
            ),
        )
        // Reject relative paths even when matching cache/face_thumbs structure with allowedFaceThumbDir == null
        assertFalse(
            MediaDeletionCoordinator.isSafeDeletableFaceThumb(
                thumbPath = "cache/face_thumbs/face_0123456789abcdef_0.jpg",
                faceFilePath = "/storage/emulated/0/DCIM/a.jpg",
                allowedFaceThumbDir = null,
            ),
        )
    }

    @Test
    fun `deleteFaceThumbFiles deletes valid avatars and refuses symlinks and user photos`() {
        val validAvatar = File(faceThumbDir, "face_0123456789abcdef_1.jpg").apply { writeBytes(byteArrayOf(1)) }
        val userPhoto = File(tempFolder.root, "IMG_keep.jpg").apply { writeBytes(byteArrayOf(2)) }
        val symlinkAvatar = File(faceThumbDir, "face_0123456789abcdef_2.jpg")
        Files.createSymbolicLink(symlinkAvatar.toPath(), userPhoto.toPath())

        val coordinator = MediaDeletionCoordinator(db, profileId = "full", faceThumbDir = faceThumbDir)
        coordinator.deleteFaceThumbFiles(listOf(validAvatar.absolutePath, userPhoto.absolutePath, symlinkAvatar.absolutePath))

        assertFalse(validAvatar.exists())
        assertTrue(userPhoto.exists())
        assertTrue(Files.isSymbolicLink(symlinkAvatar.toPath()))
    }

    @Test
    fun `clearStaleCustomAlbumCovers chunks queries above 300 paths`() = runTest {
        val mockDb = mock(AppDatabase::class.java)
        val mockOpenHelper = mock(SupportSQLiteOpenHelper::class.java)
        val mockSqlite = mock(SupportSQLiteDatabase::class.java)
        val mockAlbumDao = mock(CustomAlbumDao::class.java)
        val mockCursor = mock(Cursor::class.java)

        `when`(mockDb.openHelper).thenReturn(mockOpenHelper)
        `when`(mockOpenHelper.writableDatabase).thenReturn(mockSqlite)
        `when`(mockDb.customAlbumDao()).thenReturn(mockAlbumDao)
        `when`(mockSqlite.query(anyString(), any(Array<Any>::class.java) ?: emptyArray())).thenReturn(mockCursor)
        `when`(mockCursor.moveToNext()).thenReturn(true, false, false, false)
        `when`(mockCursor.getLong(0)).thenReturn(42L)

        val coordinator = MediaDeletionCoordinator(mockDb, profileId = "full")
        val paths = (1..650).map { "/photos/p_$it.jpg" }
        coordinator.clearStaleCustomAlbumCovers(paths, now = 9999L)

        // 650 paths -> 3 chunks (300, 300, 50)
        verify(mockSqlite, times(3)).query(anyString(), any(Array<Any>::class.java) ?: emptyArray())
        verify(mockAlbumDao, times(1)).updateCover(42L, null, 9999L)
    }

    @Test
    fun `purge clears stale custom_albums coverPath and deletes face_thumbs only without touching original photos`() = runTest {
        val photoFile = File(tempFolder.root, "DCIM_photo.jpg").apply { writeBytes(byteArrayOf(9, 9)) }
        val avatarFile = File(faceThumbDir, "face_abcdef0123456789_0.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
        val path = photoFile.absolutePath

        db.mediaDao().insertAll(listOf(sampleMedia(path)))
        val albumId = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(name = "Trips", coverPath = path, createdAtMs = 100L, updatedAtMs = 100L),
        )
        db.customAlbumDao().insertMembers(listOf(CustomAlbumMediaEntity(albumId, path, addedAtMs = 111L)))
        val tagId = db.userTagDao().insertTag(
            UserTagEntity(name = "旅行", normalizedName = "旅行", createdAtMs = 100L, updatedAtMs = 100L),
        )
        db.userTagDao().insertRefs(listOf(MediaTagRefEntity(path, tagId, createdAtMs = 222L)))
        // Face 1 has cropped avatar in cache/face_thumbs; Face 2 falls back to original photo path
        db.faceDao().insertFaces(
            listOf(
                FaceEntity(filePath = path, embedding = "0.1,0.2", boxLeft = 0f, boxTop = 0f, boxRight = 1f, boxBottom = 1f, thumbnailPath = avatarFile.absolutePath),
                FaceEntity(filePath = path, embedding = "0.3,0.4", boxLeft = 0f, boxTop = 0f, boxRight = 1f, boxBottom = 1f, thumbnailPath = path),
            ),
        )

        val coordinator = MediaDeletionCoordinator(db, profileId = "full", faceThumbDir = faceThumbDir)
        coordinator.purge(listOf(path), removeFromHomeSnapshot = true)

        assertNull(db.customAlbumDao().getAlbumById(albumId)?.coverPath)
        assertTrue(db.customAlbumDao().getMembershipsForFiles(listOf(path)).isEmpty())
        assertTrue(db.userTagDao().getTagPairsForFiles(listOf(path)).isEmpty())
        assertTrue(db.faceDao().getByFilePath(path).isEmpty())
        assertFalse("Cropped face avatar should be deleted", avatarFile.exists())
        assertTrue("Original photo referenced by FaceStage fallback must never be deleted", photoFile.exists())
    }

    @Test
    fun `replacePaths preserves user org and timestamps on in-place edit and rebuilds FTS with tags`() = runTest {
        val path = "/storage/emulated/0/DCIM/edit_me.jpg"
        val avatarFile = File(faceThumbDir, "face_1111222233334444_0.jpg").apply { writeBytes(byteArrayOf(5)) }

        db.mediaDao().insertAll(listOf(sampleMedia(path)))
        val albumId = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(name = "Favorites", coverPath = path, createdAtMs = 100L, updatedAtMs = 555L),
        )
        db.customAlbumDao().insertMembers(listOf(CustomAlbumMediaEntity(albumId, path, addedAtMs = 777L)))
        val tagId = db.userTagDao().insertTag(
            UserTagEntity(name = "日落", normalizedName = "日落", createdAtMs = 100L, updatedAtMs = 100L),
        )
        db.userTagDao().insertRefs(listOf(MediaTagRefEntity(path, tagId, createdAtMs = 888L)))
        db.faceDao().insertFaces(
            listOf(
                FaceEntity(filePath = path, embedding = "0.1", boxLeft = 0f, boxTop = 0f, boxRight = 1f, boxBottom = 1f, thumbnailPath = avatarFile.absolutePath),
            ),
        )

        val coordinator = MediaDeletionCoordinator(db, profileId = "full", faceThumbDir = faceThumbDir)
        var restoredBeforeReplacement = false
        var avatarStillAliveDuringTxn = false

        coordinator.replacePaths(
            oldPaths = listOf(path),
            deleteSourceReferences = false,
            pathMigrations = mapOf(path to path),
        ) {
            // Verify user org is ALREADY restored BEFORE writeReplacement runs
            restoredBeforeReplacement = db.customAlbumDao().getMembershipsForFiles(listOf(path)).size == 1 &&
                db.userTagDao().getTagPairsForFiles(listOf(path)).size == 1 &&
                db.customAlbumDao().getAlbumById(albumId)?.coverPath == path
            // Verify physical face_thumbs deletion waits until AFTER transaction commit
            avatarStillAliveDuringTxn = avatarFile.exists()

            val updated = sampleMedia(path).copy(fileSize = 9999L, modifiedAtMs = 2_000_000L)
            db.mediaDao().insertAll(listOf(updated))
            db.mediaDao().rebuildFtsRowsFromEntities(listOf(updated))
        }

        assertTrue("User org must be restored before writeReplacement", restoredBeforeReplacement)
        assertTrue("face_thumbs deletion must happen strictly after transaction commit", avatarStillAliveDuringTxn)
        assertFalse("face_thumbs file must be deleted after commit", avatarFile.exists())

        // Exact timestamps preserved in SQLite
        db.openHelper.readableDatabase.query(
            "SELECT addedAtMs FROM custom_album_media WHERE albumId = ? AND filePath = ?",
            arrayOf<Any>(albumId, path),
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(777L, c.getLong(0))
        }
        db.openHelper.readableDatabase.query(
            "SELECT createdAtMs FROM media_tag_refs WHERE filePath = ? AND tagId = ?",
            arrayOf<Any>(path, tagId),
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(888L, c.getLong(0))
        }
        assertEquals(555L, db.customAlbumDao().getAlbumById(albumId)?.updatedAtMs)

        // FTS row rebuilt inside writeReplacement contains preserved tag "日落"
        val fts = db.mediaDao().getAllFtsEntries().single { it.filePath == path }
        assertTrue("Expected FTS ocrText to contain restored tag", fts.ocrText?.contains("日落") == true)
    }

    @Test
    fun `replacePaths handles chained moves pure deletes and batches above 300 paths cleanly`() = runTest {
        val pathA = "/storage/emulated/0/DCIM/A.jpg"
        val pathB = "/storage/emulated/0/DCIM/B.jpg"
        val pathC = "/storage/emulated/0/DCIM/C.jpg"
        val pathDeleted = "/storage/emulated/0/DCIM/deleted.jpg"

        db.mediaDao().insertAll(listOf(sampleMedia(pathA), sampleMedia(pathB), sampleMedia(pathDeleted)))
        val albumA = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "AlbumA", coverPath = pathA, updatedAtMs = 10L))
        val albumB = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "AlbumB", coverPath = pathB, updatedAtMs = 20L))
        val albumDel = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "AlbumDel", coverPath = pathDeleted, updatedAtMs = 30L))
        db.customAlbumDao().insertMembers(
            listOf(
                CustomAlbumMediaEntity(albumA, pathA, addedAtMs = 100L),
                CustomAlbumMediaEntity(albumB, pathB, addedAtMs = 200L),
                CustomAlbumMediaEntity(albumDel, pathDeleted, addedAtMs = 300L),
            ),
        )
        val tagA = db.userTagDao().insertTag(UserTagEntity(name = "TagA", normalizedName = "taga"))
        val tagB = db.userTagDao().insertTag(UserTagEntity(name = "TagB", normalizedName = "tagb"))
        val tagDel = db.userTagDao().insertTag(UserTagEntity(name = "TagDel", normalizedName = "tagdel"))
        db.userTagDao().insertRefs(
            listOf(
                MediaTagRefEntity(pathA, tagA, createdAtMs = 101L),
                MediaTagRefEntity(pathB, tagB, createdAtMs = 202L),
                MediaTagRefEntity(pathDeleted, tagDel, createdAtMs = 303L),
            ),
        )

        val coordinator = MediaDeletionCoordinator(db, profileId = "full")
        // Chained move A -> B, B -> C, and pure delete pathDeleted in one atomic batch
        coordinator.replacePaths(
            oldPaths = listOf(pathA, pathB, pathDeleted),
            deleteSourceReferences = false,
            pathMigrations = mapOf(pathA to pathB, pathB to pathC),
        ) {
            val replacement = listOf(sampleMedia(pathB), sampleMedia(pathC))
            db.mediaDao().insertAll(replacement)
            db.mediaDao().rebuildFtsRowsFromEntities(replacement)
        }

        // A's album/tag/cover moved to B
        assertEquals(listOf(albumA), db.customAlbumDao().getMembershipsForFiles(listOf(pathB)).map { it.albumId })
        assertEquals(listOf(tagA), db.userTagDao().getTagPairsForFiles(listOf(pathB)).map { it.tagId })
        assertEquals(pathB, db.customAlbumDao().getAlbumById(albumA)?.coverPath)

        // B's album/tag/cover moved to C (no clobber!)
        assertEquals(listOf(albumB), db.customAlbumDao().getMembershipsForFiles(listOf(pathC)).map { it.albumId })
        assertEquals(listOf(tagB), db.userTagDao().getTagPairsForFiles(listOf(pathC)).map { it.tagId })
        assertEquals(pathC, db.customAlbumDao().getAlbumById(albumB)?.coverPath)

        // Pure deleted path is gone from memberships, tags, and cover
        assertTrue(db.customAlbumDao().getMembershipsForFiles(listOf(pathDeleted)).isEmpty())
        assertTrue(db.userTagDao().getTagPairsForFiles(listOf(pathDeleted)).isEmpty())
        assertNull(db.customAlbumDao().getAlbumById(albumDel)?.coverPath)

        // Large batch (>300 paths) chunking verification
        val oldBulk = (1..350).map { "/bulk/old_$it.jpg" }
        val newBulk = (1..350).map { "/bulk/new_$it.jpg" }
        val bulkAlbum = db.customAlbumDao().insertAlbum(CustomAlbumEntity(name = "Bulk"))
        db.mediaDao().insertAll(oldBulk.map(::sampleMedia))
        db.customAlbumDao().insertMembers(oldBulk.map { CustomAlbumMediaEntity(bulkAlbum, it, addedAtMs = 500L) })
        db.userTagDao().insertRefs(oldBulk.map { MediaTagRefEntity(it, tagA, createdAtMs = 600L) })

        coordinator.replacePaths(
            oldPaths = oldBulk,
            deleteSourceReferences = false,
            pathMigrations = oldBulk.zip(newBulk).toMap(),
        ) {
            db.mediaDao().insertAll(newBulk.map(::sampleMedia))
        }

        val migratedMembers = newBulk.chunked(300).flatMap { db.customAlbumDao().getMembershipsForFiles(it) }
        val migratedTags = newBulk.chunked(300).flatMap { db.userTagDao().getTagPairsForFiles(it) }
        assertEquals(350, migratedMembers.size)
        assertEquals(350, migratedTags.size)
        assertNotNull(db.mediaDao().getByFilePathLight(newBulk.last()))
    }

    private fun sampleMedia(path: String): MediaEntity = MediaEntity(
        filePath = path,
        fileName = path.substringAfterLast('/'),
        mediaType = MediaType.IMAGE,
        capturedAtMs = 1_719_129_600_000L,
        modifiedAtMs = 1_719_129_600_000L,
        indexedAtMs = 1_719_129_600_000L,
        parentPath = path.substringBeforeLast('/', ""),
        fileSize = 2048L,
        width = 1920,
        height = 1080,
        mimeType = "image/jpeg",
    )
}
