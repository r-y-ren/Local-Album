package com.renyxin.localalbum.core.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import coil.decode.DataSource
import coil.fetch.SourceResult
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class PortableMediaCoilFetcherCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var registry: StorageBackendRegistry
    private lateinit var manager: RemoteCacheManager
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        PortableMediaCoilFetcher.clearAllNegativeCache()
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        registry = StorageBackendRegistry()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds"), "coil_prefs.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(scope = scope, produceFile = { dsFile })
        val prefs = ExternalVolumePreferencesStore(ds)
        manager = RemoteCacheManager(
            rootDir = tempFolder.newFolder("remote_cache"),
            dao = db.remoteCacheDao(),
            backendRegistry = registry,
            prefsStore = prefs,
            scope = scope,
            storageStatsProvider = { 256L * 1024 * 1024 * 1024 to 128L * 1024 * 1024 * 1024 },
        )
        runBlocking { manager.initializeAndReconcile() }
    }

    @After
    fun tearDown() {
        PortableMediaCoilFetcher.clearAllNegativeCache()
        scope.cancel()
        db.close()
    }

    @Test
    fun offlineL2Hit_servesDiskWithoutTouchingBackend_andOfflineMissThrowsTypedException() = runBlocking {
        val extHit = "ext://lib-c/hit.jpg"
        val extMiss = "ext://lib-c/miss.jpg"
        manager.putThumbBytes(extHit, ThumbnailIdentity.SIZE_GRID, ByteArray(128) { 9 })

        val hitFetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest(extHit, ThumbnailIdentity.SIZE_GRID),
            backendRegistryProvider = { registry },
            mediaKeyLookup = { null },
            remoteCacheManagerProvider = { manager },
        )
        val hitRes = hitFetcher.fetch() as SourceResult
        assertEquals(DataSource.DISK, hitRes.dataSource)

        val missFetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest(extMiss, ThumbnailIdentity.SIZE_GRID),
            backendRegistryProvider = { registry },
            mediaKeyLookup = { null },
            remoteCacheManagerProvider = { manager },
        )
        var thrown: Throwable? = null
        try {
            missFetcher.fetch()
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is RemoteMediaOfflineUncachedException)
    }

    @Test
    fun negativeThumbCache_suppressesRepeatRemoteThumbLookups_andFallbackPromotesOriginal() = runBlocking {
        val jpegBytes = createSampleJpeg()
        val thumbAttempts = AtomicInteger(0)
        val extPath = "ext://lib-fb/photo.jpg"
        val mediaKey = "a".repeat(32)
        val backend = object : StorageBackend {
            override val libraryId = "lib-fb"
            override val channel = StorageChannel.SMB
            override val isWritable = false
            override suspend fun exists(relPath: String) = relPath == "photo.jpg"
            override suspend fun stat(relPath: String) =
                if (relPath == "photo.jpg") StorageFileStat(relPath, false, jpegBytes.size.toLong(), 10L) else null
            override suspend fun listFiles(relDir: String) = emptyList<StorageEntry>()
            override suspend fun openInputStream(relPath: String): InputStream {
                if (relPath.startsWith(".localalbum/thumbs/")) {
                    thumbAttempts.incrementAndGet()
                    throw FileNotFoundException(relPath)
                }
                return ByteArrayInputStream(jpegBytes)
            }
            override suspend fun openRandomAccess(relPath: String) = error("unused")
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
            override suspend fun appendLine(relPath: String, line: String) = error("unused")
            override suspend fun deleteFile(relPath: String) = false
            override suspend fun probeWritable() = false
        }
        registry.register(backend)

        val fetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest(extPath, ThumbnailIdentity.SIZE_GRID, mediaKey = mediaKey),
            backendRegistryProvider = { registry },
            mediaKeyLookup = { mediaKey },
            remoteCacheManagerProvider = { manager },
        )
        val first = fetcher.fetch() as SourceResult
        assertEquals(DataSource.NETWORK, first.dataSource)
        assertEquals(1, thumbAttempts.get())
        assertNotNull("Fallback must persist Way 1 thumb", manager.getCachedThumb(extPath, ThumbnailIdentity.SIZE_GRID))
        assertNotNull("Fallback must promote Way 2 original", manager.getCachedOriginal(extPath))

        // Second request for another missing path with same mediaKey skips remote thumb RPC while negative cached.
        val fetcher2 = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest("ext://lib-fb/photo_dup.jpg", ThumbnailIdentity.SIZE_GRID, mediaKey = mediaKey),
            backendRegistryProvider = { registry },
            mediaKeyLookup = { mediaKey },
            remoteCacheManagerProvider = { manager },
        )
        fetcher2.fetch()
        assertEquals("Negative cache must suppress repeat thumb ENOENT", 1, thumbAttempts.get())
    }

    @Test
    fun countCurrentGridGaps_excludesExternalMedia() = runBlocking {
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = "ext://lib-ext/a.jpg",
                    fileName = "a.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1L,
                    modifiedAtMs = 1L,
                    parentPath = "ext://lib-ext",
                    libraryId = "lib-ext",
                    isOnline = true,
                ),
                MediaEntity(
                    filePath = "/storage/emulated/0/DCIM/local.jpg",
                    fileName = "local.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 2L,
                    modifiedAtMs = 2L,
                    parentPath = "/storage/emulated/0/DCIM",
                    libraryId = null,
                    isOnline = true,
                ),
            ),
        )
        assertEquals(1, db.thumbnailTaskDao().countCurrentGridGaps())
    }

    @Test
    fun sizePreview_fallsBackToThumbPackGrid_forOfflineImageAndVideoPoster() = runBlocking {
        val libId = "lib-prev-pack"
        val imgKey = "3".repeat(64)
        val vidKey = "4".repeat(64)
        val imgBlob = validWebpPayload(300, 11)
        val vidBlob = validWebpPayload(400, 22)

        val packOut = ByteArrayOutputStream().apply {
            write(ThumbPackStore.PACK_MAGIC)
            write(imgBlob)
            write(vidBlob)
        }.toByteArray()
        val idxBytes = (
            "# LATI 1\n" +
                "$imgKey\t8\t${imgBlob.size}\n" +
                "$vidKey\t${8 + imgBlob.size}\t${vidBlob.size}\n"
            ).toByteArray(Charsets.UTF_8)
        fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(b).joinToString("") { "%02x".format(it) }
        val packRel = ".localalbum/thumbs/packs/grid_l1_0001.tpack"
        val idxRel = ".localalbum/thumbs/packs/grid_l1_0001.tidx"
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_prev_0001",
            createdAtMs = 1L,
            packs = listOf(
                ThumbPackSpec(
                    packId = "grid_l1_0001",
                    kind = "grid",
                    packRelPath = packRel,
                    packSha256 = sha(packOut),
                    packBytes = packOut.size.toLong(),
                    idxRelPath = idxRel,
                    idxSha256 = sha(idxBytes),
                    idxBytes = idxBytes.size.toLong(),
                    entryCount = 2,
                ),
            ),
        )
        val files = mapOf(
            ThumbPackStore.MANIFEST_REL to manifest.toJson().toByteArray(Charsets.UTF_8),
            packRel to packOut,
            idxRel to idxBytes,
        )
        val backend = object : StorageBackend {
            override val libraryId = libId
            override val channel = StorageChannel.SMB
            override val isWritable = false
            override suspend fun exists(relPath: String) = relPath in files
            override suspend fun stat(relPath: String) = files[relPath]?.let { StorageFileStat(relPath, false, it.size.toLong(), 1L) }
            override suspend fun listFiles(relDir: String) = emptyList<StorageEntry>()
            override suspend fun openInputStream(relPath: String): InputStream =
                ByteArrayInputStream(files[relPath] ?: throw FileNotFoundException(relPath))
            override suspend fun openRandomAccess(relPath: String) = error("unused")
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
            override suspend fun appendLine(relPath: String, line: String) = error("unused")
            override suspend fun deleteFile(relPath: String) = false
            override suspend fun probeWritable() = false
        }
        val packStore = ThumbPackStore(tempFolder.newFolder("prev_packs"))
        packStore.initialize()
        packStore.syncLibraryPacks(libId, backend, maxWay1Bytes = 10L * 1024L * 1024L)

        // Offline registry (no backend registered).
        val offlineRegistry = StorageBackendRegistry()
        val imgFetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest("ext://$libId/photo.jpg", ThumbnailIdentity.SIZE_PREVIEW, mediaKey = imgKey),
            backendRegistryProvider = { offlineRegistry },
            mediaKeyLookup = { imgKey },
            remoteCacheManagerProvider = { manager },
            thumbPackStoreProvider = { packStore },
        )
        val imgResult = imgFetcher.fetch() as SourceResult
        assertEquals(DataSource.DISK, imgResult.dataSource)
        org.junit.Assert.assertArrayEquals(imgBlob, imgResult.source.source().readByteArray())

        val vidFetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest("ext://$libId/video.mp4", ThumbnailIdentity.SIZE_PREVIEW, mediaKey = vidKey),
            backendRegistryProvider = { offlineRegistry },
            mediaKeyLookup = { vidKey },
            remoteCacheManagerProvider = { manager },
            thumbPackStoreProvider = { packStore },
        )
        val vidResult = vidFetcher.fetch() as SourceResult
        assertEquals(DataSource.DISK, vidResult.dataSource)
        org.junit.Assert.assertArrayEquals(vidBlob, vidResult.source.source().readByteArray())
    }

    @Test
    fun thumbPackStep0_succeedsWhileRemoteCacheManagerInitStillPending() = runBlocking {
        val libId = "lib-no-block"
        val key = "5".repeat(64)
        val webpBlob = validWebpPayload(256, 33)
        val packStore = createSyncedPackStore("noblock_packs", libId, "grid", key, webpBlob)

        val dsFile = File(tempFolder.newFolder("ds_noblock"), "prefs.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(scope = scope, produceFile = { dsFile })
        val prefs = ExternalVolumePreferencesStore(ds)
        val uninitializedManager = RemoteCacheManager(
            rootDir = tempFolder.newFolder("uninit_remote_cache"),
            dao = db.remoteCacheDao(),
            backendRegistry = registry,
            prefsStore = prefs,
            scope = scope,
            storageStatsProvider = { 256L * 1024 * 1024 * 1024 to 128L * 1024 * 1024 * 1024 },
            waitForInitialize = true,
        )

        val offlineRegistry = StorageBackendRegistry()
        val fetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest("ext://$libId/fast.jpg", ThumbnailIdentity.SIZE_GRID, mediaKey = key),
            backendRegistryProvider = { offlineRegistry },
            mediaKeyLookup = { key },
            remoteCacheManagerProvider = { uninitializedManager },
            thumbPackStoreProvider = { packStore },
        )
        val res = kotlinx.coroutines.withTimeout(1_000L) {
            fetcher.fetch() as SourceResult
        }
        assertEquals(DataSource.DISK, res.dataSource)
        org.junit.Assert.assertArrayEquals(webpBlob, res.source.source().readByteArray())
    }

    @Test
    fun thumbPackStep0_rejectsCorruptNonImageSliceAndFallsThrough() = runBlocking {
        val libId = "lib-corrupt"
        val key = "6".repeat(64)
        val corruptBlob = ByteArray(128) { 0x42 }
        val packStore = createSyncedPackStore("corrupt_packs", libId, "grid", key, corruptBlob)

        val offlineRegistry = StorageBackendRegistry()
        val fetcher = PortableMediaCoilFetcher(
            context = context,
            data = PortableMediaRequest("ext://$libId/bad.jpg", ThumbnailIdentity.SIZE_GRID, mediaKey = key),
            backendRegistryProvider = { offlineRegistry },
            mediaKeyLookup = { key },
            remoteCacheManagerProvider = { manager },
            thumbPackStoreProvider = { packStore },
        )
        val failed = runCatching { fetcher.fetch() }.exceptionOrNull()
        assertTrue(
            "Corrupt pack slice should be skipped and fall through to offline miss, got $failed",
            failed is RemoteMediaOfflineUncachedException,
        )
    }

    private fun validWebpPayload(size: Int, fill: Byte): ByteArray {
        val out = ByteArray(size.coerceAtLeast(16)) { fill }
        val header = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.US_ASCII)
        System.arraycopy(header, 0, out, 0, header.size)
        return out
    }

    private suspend fun createSyncedPackStore(
        folderName: String,
        libId: String,
        kind: String,
        key: String,
        blob: ByteArray,
    ): ThumbPackStore {
        val packOut = ByteArrayOutputStream().apply {
            write(ThumbPackStore.PACK_MAGIC)
            write(blob)
        }.toByteArray()
        val idxBytes = "# LATI 1\n$key\t8\t${blob.size}\n".toByteArray(Charsets.UTF_8)
        fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(b).joinToString("") { "%02x".format(it) }
        val packRel = ".localalbum/thumbs/packs/${kind}_l1_0001.tpack"
        val idxRel = ".localalbum/thumbs/packs/${kind}_l1_0001.tidx"
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_${folderName}_0001",
            createdAtMs = 1L,
            packs = listOf(
                ThumbPackSpec(
                    packId = "${kind}_l1_0001",
                    kind = kind,
                    packRelPath = packRel,
                    packSha256 = sha(packOut),
                    packBytes = packOut.size.toLong(),
                    idxRelPath = idxRel,
                    idxSha256 = sha(idxBytes),
                    idxBytes = idxBytes.size.toLong(),
                    entryCount = 1,
                ),
            ),
        )
        val files = mapOf(
            ThumbPackStore.MANIFEST_REL to manifest.toJson().toByteArray(Charsets.UTF_8),
            packRel to packOut,
            idxRel to idxBytes,
        )
        val backend = object : StorageBackend {
            override val libraryId = libId
            override val channel = StorageChannel.SMB
            override val isWritable = false
            override suspend fun exists(relPath: String) = relPath in files
            override suspend fun stat(relPath: String) = files[relPath]?.let { StorageFileStat(relPath, false, it.size.toLong(), 1L) }
            override suspend fun listFiles(relDir: String) = emptyList<StorageEntry>()
            override suspend fun openInputStream(relPath: String): InputStream =
                ByteArrayInputStream(files[relPath] ?: throw FileNotFoundException(relPath))
            override suspend fun openRandomAccess(relPath: String) = error("unused")
            override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
            override suspend fun appendLine(relPath: String, line: String) = error("unused")
            override suspend fun deleteFile(relPath: String) = false
            override suspend fun probeWritable() = false
        }
        val store = ThumbPackStore(tempFolder.newFolder(folderName))
        store.initialize()
        store.syncLibraryPacks(libId, backend, maxWay1Bytes = 10L * 1024L * 1024L)
        return store
    }

    private fun createSampleJpeg(): ByteArray {
        val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLUE)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
