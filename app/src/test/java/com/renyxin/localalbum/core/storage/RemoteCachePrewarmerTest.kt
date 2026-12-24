package com.renyxin.localalbum.core.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class RemoteCachePrewarmerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var prefsStore: ExternalVolumePreferencesStore
    private lateinit var registry: StorageBackendRegistry
    private lateinit var rootDir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dsFile = File(tempFolder.newFolder("ds"), "prewarm_prefs.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { dsFile },
        )
        prefsStore = ExternalVolumePreferencesStore(ds)
        registry = StorageBackendRegistry()
        rootDir = tempFolder.newFolder("remote_cache")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    @Test
    fun warmLibrary_populatesFacesThenGridThumbsThenOriginalsInOrder() = runBlocking {
        val libId = "lib-order"
        val mediaKey = "a1b2c3d4e5f60718"
        val faceRel = ".localalbum/thumbs/faces/aa/bb/face_1.webp"
        val gridRel = MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, mediaKey)
        val photoExt = "ext://$libId/DCIM/photo1.jpg"
        val events = CopyOnWriteArrayList<String>()

        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = photoExt,
                    fileName = "photo1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    parentPath = "ext://$libId/DCIM",
                    fileSize = 20_000L,
                    isFavorite = true,
                    libraryId = libId,
                    relativePath = "DCIM/photo1.jpg",
                    mediaKey = mediaKey,
                    isOnline = true,
                ),
            ),
        )
        db.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    filePath = photoExt,
                    clusterId = "c1",
                    personName = "Alice",
                    embedding = "1,0",
                    boxLeft = 0f,
                    boxTop = 0f,
                    boxRight = 1f,
                    boxBottom = 1f,
                    thumbnailPath = faceRel,
                    detectedAtMs = 1_000L,
                    faceKey = "face_1",
                ),
            ),
        )

        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SMB,
                files = mapOf(
                    faceRel to ByteArray(512) { 1 },
                    gridRel to ByteArray(1024) { 2 },
                    "DCIM/photo1.jpg" to ByteArray(20_000) { 3 },
                ),
                onRead = { rel ->
                    when (rel) {
                        faceRel -> events += "face"
                        gridRel -> events += "grid"
                        "DCIM/photo1.jpg" -> events += "original"
                    }
                },
            ),
        )

        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            scope = scope,
            isUnmeteredNetwork = { true },
            itemPacingDelayMs = 0L,
        )

        prewarmer.warmLibrary(libId)

        assertEquals(listOf("face", "grid", "original"), events)
        assertTrue(manager.hasCachedThumb("ext://$libId/$faceRel", MediaCoilModel.SIZE_FACES))
        assertTrue(manager.hasCachedThumb(photoExt, ThumbnailIdentity.SIZE_GRID))
        assertTrue(manager.hasCachedOriginal(photoExt))
    }

    @Test
    fun warmLibrary_smbMeteredNetwork_skipsOriginals_whileCachingFacesAndThumbs() = runBlocking {
        val libId = "lib-metered"
        val mediaKey = "0011223344556677"
        val faceRel = ".localalbum/thumbs/faces/00/11/face_m.webp"
        val gridRel = MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, mediaKey)
        val photoExt = "ext://$libId/DCIM/m1.jpg"

        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = photoExt,
                    fileName = "m1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    parentPath = "ext://$libId/DCIM",
                    fileSize = 10_000L,
                    libraryId = libId,
                    relativePath = "DCIM/m1.jpg",
                    mediaKey = mediaKey,
                    isOnline = true,
                ),
            ),
        )
        db.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    filePath = photoExt,
                    clusterId = "c1",
                    personName = "Bob",
                    embedding = "1,0",
                    boxLeft = 0f,
                    boxTop = 0f,
                    boxRight = 1f,
                    boxBottom = 1f,
                    thumbnailPath = faceRel,
                    detectedAtMs = 1_000L,
                    faceKey = "face_m",
                ),
            ),
        )

        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SMB,
                files = mapOf(
                    faceRel to ByteArray(512) { 1 },
                    gridRel to ByteArray(1024) { 2 },
                    "DCIM/m1.jpg" to ByteArray(10_000) { 3 },
                ),
            ),
        )

        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            scope = scope,
            isUnmeteredNetwork = { false },
            itemPacingDelayMs = 0L,
        )

        prewarmer.warmLibrary(libId)

        assertTrue(manager.hasCachedThumb("ext://$libId/$faceRel", MediaCoilModel.SIZE_FACES))
        assertTrue(manager.hasCachedThumb(photoExt, ThumbnailIdentity.SIZE_GRID))
        assertFalse("Metered SMB must NOT prewarm originals", manager.hasCachedOriginal(photoExt))
    }

    @Test
    fun warmLibrary_stopsAt85PercentWatermark() = runBlocking {
        val libId = "lib-wm"
        // 10 items * 30 KB = 300 KB total; effectiveTotal = 100 KB -> 85% watermark = 85 KB.
        // After the first 4-way parallel chunk (120 KB >= 85 KB), subsequent chunks must NOT run.
        val items = (1..10).map { i ->
            val key = String.format("%016x", i)
            MediaEntity(
                filePath = "ext://$libId/p$i.jpg",
                fileName = "p$i.jpg",
                mediaType = MediaType.IMAGE,
                capturedAtMs = (20 - i).toLong(),
                modifiedAtMs = 1L,
                parentPath = "ext://$libId",
                fileSize = 10_000L,
                libraryId = libId,
                relativePath = "p$i.jpg",
                mediaKey = key,
                isOnline = true,
            )
        }
        db.mediaDao().insertAll(items)
        val files = items.associate { item ->
            MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, item.mediaKey!!) to ByteArray(30_000) { 2 }
        }
        registry.register(FakeBackend(libraryId = libId, channel = StorageChannel.SAF, files = files))

        val manager = RemoteCacheManager(
            rootDir = rootDir,
            dao = db.remoteCacheDao(),
            backendRegistry = registry,
            prefsStore = prefsStore,
            scope = scope,
            storageStatsProvider = { 16L * GiB to 2L * GiB + 100_000L },
        )
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            scope = scope,
            isUnmeteredNetwork = { true },
            itemPacingDelayMs = 0L,
        )

        prewarmer.warmLibrary(libId)

        val cachedCount = items.count { manager.hasCachedThumb(it.filePath, ThumbnailIdentity.SIZE_GRID) }
        assertTrue(
            "Expected watermark to stop prewarm before filling all 10 items, got $cachedCount",
            cachedCount in 1..RemoteCachePrewarmer.PREWARM_THUMB_CONCURRENCY,
        )
    }

    @Test
    fun cancelLibrary_stopsInFlightWarmup() = runBlocking {
        val libId = "lib-cancel"
        val items = (1..5).map { i ->
            val key = String.format("%016x", 100 + i)
            MediaEntity(
                filePath = "ext://$libId/c$i.jpg",
                fileName = "c$i.jpg",
                mediaType = MediaType.IMAGE,
                capturedAtMs = i.toLong(),
                modifiedAtMs = 1L,
                parentPath = "ext://$libId",
                fileSize = 1_000L,
                libraryId = libId,
                relativePath = "c$i.jpg",
                mediaKey = key,
                isOnline = true,
            )
        }
        db.mediaDao().insertAll(items)
        val files = items.associate { item ->
            MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, item.mediaKey!!) to ByteArray(1_024) { 1 }
        }
        val reads = AtomicBoolean(false)
        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SAF,
                files = files,
                onRead = { reads.set(true) },
            ),
        )
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            scope = scope,
            isUnmeteredNetwork = { true },
            itemPacingDelayMs = 200L,
        )

        prewarmer.scheduleWarmup(libId)
        delay(60L)
        prewarmer.cancelLibrary(libId)
        delay(300L)

        val cached = items.count { manager.hasCachedThumb(it.filePath, ThumbnailIdentity.SIZE_GRID) }
        assertTrue("Warmup should stop early after cancel, cached=$cached", cached < items.size)
        assertFalse(prewarmer.state.value.isPrewarming)
    }

    @Test
    fun warmLibrary_absentGridThumbDir_skipsPerItemRemoteThumbReads() = runBlocking {
        val libId = "lib-no-grid-dir"
        val items = (1..3).map { i ->
            val key = String.format("%016x", 200 + i)
            MediaEntity(
                filePath = "ext://$libId/raw$i.jpg",
                fileName = "raw$i.jpg",
                mediaType = MediaType.IMAGE,
                capturedAtMs = i.toLong(),
                modifiedAtMs = 1L,
                parentPath = "ext://$libId",
                fileSize = 1_000L,
                libraryId = libId,
                relativePath = "raw$i.jpg",
                mediaKey = key,
                isOnline = true,
            )
        }
        db.mediaDao().insertAll(items)
        val thumbReadAttempts = CopyOnWriteArrayList<String>()
        val fallbackCalls = CopyOnWriteArrayList<String>()
        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SMB,
                files = items.associate { "raw${it.fileName.removePrefix("raw")}" to ByteArray(1_000) { 1 } },
                onRead = { rel ->
                    if (rel.startsWith(".localalbum/thumbs/grid/")) {
                        thumbReadAttempts += rel
                    }
                },
            ),
        )
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            scope = scope,
            isUnmeteredNetwork = { false },
            fallbackImageThumbFetcher = { _, row ->
                fallbackCalls += row.filePath
                true
            },
            itemPacingDelayMs = 0L,
        )

        prewarmer.warmLibrary(libId)

        assertTrue("Absent .localalbum/thumbs/grid dir must skip per-item reads, got $thumbReadAttempts", thumbReadAttempts.isEmpty())
        assertEquals(3, fallbackCalls.size)
    }

    @Test
    fun warmLibrary_fallbackDecode_doesNotPromoteOriginalWhenWay2AtWatermark() = runBlocking {
        val libId = "lib-wm-orig"
        val photoExt = "ext://$libId/p1.jpg"
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = photoExt,
                    fileName = "p1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1L,
                    modifiedAtMs = 1L,
                    parentPath = "ext://$libId",
                    fileSize = 2_000L,
                    libraryId = libId,
                    relativePath = "p1.jpg",
                    mediaKey = "0123456789abcdef",
                    isOnline = true,
                ),
            ),
        )
        val fakeImageBytes = ByteArray(2_000) { 7 }
        val tmpSrc = File(tempFolder.root, "src_promote_test.bin").apply { writeBytes(fakeImageBytes) }
        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SAF,
                files = mapOf("p1.jpg" to fakeImageBytes),
            ),
        )
        // Force Way 2 ceiling to 0 (effectiveTotal = 100 KB -> way1Ceiling = 100 KB -> way2Ceiling = 0 B)
        val manager = RemoteCacheManager(
            rootDir = rootDir,
            dao = db.remoteCacheDao(),
            backendRegistry = registry,
            prefsStore = prefsStore,
            scope = scope,
            storageStatsProvider = { 16L * GiB to 2L * GiB + 100_000L },
        )
        manager.initializeAndReconcile()
        val promoted = manager.promoteOriginalFile(photoExt, tmpSrc, respectWatermark = true)
        assertFalse("Original must NOT be promoted when Way 2 is at watermark", promoted != null)
        assertFalse(manager.hasCachedOriginal(photoExt))
    }

    @Test
    fun scheduleWarmup_deduplicatesConcurrentCalls_withoutOrphaningJobs() = runBlocking {
        val libId = "lib-dedupe"
        val items = (1..5).map { i ->
            val key = String.format("%016x", 300 + i)
            MediaEntity(
                filePath = "ext://$libId/d$i.jpg",
                fileName = "d$i.jpg",
                mediaType = MediaType.IMAGE,
                capturedAtMs = i.toLong(),
                modifiedAtMs = 1L,
                parentPath = "ext://$libId",
                fileSize = 1_000L,
                libraryId = libId,
                relativePath = "d$i.jpg",
                mediaKey = key,
                isOnline = true,
            )
        }
        db.mediaDao().insertAll(items)
        val files = items.associate { item ->
            MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, item.mediaKey!!) to ByteArray(512) { 1 }
        }
        val readCount = java.util.concurrent.atomic.AtomicInteger(0)
        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SAF,
                files = files,
                onRead = { readCount.incrementAndGet() },
            ),
        )
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            scope = scope,
            isUnmeteredNetwork = { true },
            itemPacingDelayMs = 120L,
        )

        repeat(6) { prewarmer.scheduleWarmup(libId, forceRestart = false) }
        delay(50L)
        assertEquals("Concurrent scheduleWarmup must keep exactly 1 active job", 1, prewarmer.activeJobCountForTest())
        prewarmer.cancelLibrary(libId)
        delay(200L)
        assertEquals(0, prewarmer.activeJobCountForTest())
    }

    @Test
    fun warmLibrary_losslessPaginationAcrossIdenticalTimestamps() = runBlocking {
        val libId = "lib-ties"
        val tieTs = 5_000L
        val tieCount = RemoteCachePrewarmer.PAGE_SIZE + 5
        val olderCount = 3
        val tieItems = (1..tieCount).map { i ->
            val key = String.format("%016x", 1_000 + i)
            MediaEntity(
                filePath = "ext://$libId/tie_$i.jpg",
                fileName = "tie_$i.jpg",
                mediaType = MediaType.IMAGE,
                capturedAtMs = tieTs,
                modifiedAtMs = 1L,
                parentPath = "ext://$libId",
                fileSize = 1_000L,
                libraryId = libId,
                relativePath = "tie_$i.jpg",
                mediaKey = key,
                isOnline = true,
            )
        }
        val olderItems = (1..olderCount).map { i ->
            val key = String.format("%016x", 2_000 + i)
            MediaEntity(
                filePath = "ext://$libId/old_$i.jpg",
                fileName = "old_$i.jpg",
                mediaType = MediaType.IMAGE,
                capturedAtMs = 4_000L - i,
                modifiedAtMs = 1L,
                parentPath = "ext://$libId",
                fileSize = 1_000L,
                libraryId = libId,
                relativePath = "old_$i.jpg",
                mediaKey = key,
                isOnline = true,
            )
        }
        val allItems = tieItems + olderItems
        db.mediaDao().insertAll(allItems)
        val files = allItems.associate { item ->
            MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, item.mediaKey!!) to ByteArray(256) { 3 }
        }
        registry.register(FakeBackend(libraryId = libId, channel = StorageChannel.SAF, files = files))
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            scope = scope,
            isUnmeteredNetwork = { true },
            itemPacingDelayMs = 0L,
        )

        prewarmer.warmLibrary(libId)

        val cachedCount = allItems.count { manager.hasCachedThumb(it.filePath, ThumbnailIdentity.SIZE_GRID) }
        assertEquals("All items across timestamp ties must be prewarmed without loss", allItems.size, cachedCount)
        assertEquals("warmLibrary must flush pending upserts durably", allItems.size, db.remoteCacheDao().getAllReady().size)
    }

    @Test
    fun warmLibrary_reusesCachedWay2Original_withoutNetworkReads() = runBlocking {
        val libId = "lib-reuse-orig"
        val photoExt = "ext://$libId/cached.jpg"
        val bmp = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.BLUE)
        val jpegFile = File(tempFolder.root, "cached_orig.jpg")
        java.io.FileOutputStream(jpegFile).use { out ->
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
        }
        bmp.recycle()

        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = photoExt,
                    fileName = "cached.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    parentPath = "ext://$libId",
                    fileSize = jpegFile.length(),
                    libraryId = libId,
                    relativePath = "cached.jpg",
                    mediaKey = "abcdef0123456789",
                    isOnline = true,
                ),
            ),
        )
        val networkReads = java.util.concurrent.atomic.AtomicInteger(0)
        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SMB,
                files = mapOf("cached.jpg" to jpegFile.readBytes()),
                onRead = { networkReads.incrementAndGet() },
            ),
        )
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()
        val promoted = manager.promoteOriginalFile(photoExt, jpegFile, remoteSize = jpegFile.length(), respectWatermark = false)
        assertTrue("Expected original to be promoted into Way 2", promoted != null)

        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            scope = scope,
            isUnmeteredNetwork = { false },
            itemPacingDelayMs = 0L,
        )

        prewarmer.warmLibrary(libId)

        assertEquals("Reusing Way 2 local original must perform 0 network reads", 0, networkReads.get())
        assertTrue("Grid thumb must be generated locally from Way 2 original", manager.hasCachedThumb(photoExt, ThumbnailIdentity.SIZE_GRID))
    }

    @Test
    fun albumRepository_requestThumbnails_routesExternalAwayFromScheduler() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settingsRepo = com.renyxin.localalbum.data.repo.SettingsRepository(
            store = com.renyxin.localalbum.data.prefs.SettingsStore(context),
            onScanScopeChanged = {},
        )
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()
        val extCached = "ext://lib-route/cached.jpg"
        val extMiss = "ext://lib-route/miss.jpg"
        val localPath = "/storage/emulated/0/DCIM/local.jpg"
        val savedThumb = manager.putThumbBytes(extCached, ThumbnailIdentity.SIZE_GRID, ByteArray(256) { 5 })
        assertTrue(savedThumb != null)

        val enqueuedPaths = CopyOnWriteArrayList<String>()
        val scheduler = com.renyxin.localalbum.data.repo.ThumbnailScheduler(
            enqueueInteractive = { tasks ->
                enqueuedPaths.addAll(tasks.map { it.filePath })
                com.renyxin.localalbum.data.db.dao.InteractiveThumbnailEnqueueResult(tasks.size, false, 1L)
            },
            reactivateInfrastructureDone = { path, _, _, _, _, _, _, _ ->
                enqueuedPaths.add("reactivate:$path")
                com.renyxin.localalbum.data.db.dao.InteractiveThumbnailEnqueueResult(0, false, 1L)
            },
            findExact = { _, _, _, _, _ -> null },
            touchReady = { _, _, _, _, _, _, _ -> },
            kickDispatcher = {},
        )
        val repo = com.renyxin.localalbum.data.repo.AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            thumbnailScheduler = scheduler,
            remoteCacheManager = manager,
        )
        fun item(path: String) = com.renyxin.localalbum.core.model.MediaItem(
            id = path,
            filePath = path,
            fileName = path.substringAfterLast('/'),
            type = MediaType.IMAGE,
            capturedAt = java.time.Instant.ofEpochMilli(1_000L),
            modifiedAt = java.time.Instant.ofEpochMilli(1_000L),
            fileSize = 1_000L,
        )

        val results = repo.requestThumbnails(
            listOf(
                com.renyxin.localalbum.data.repo.ThumbnailRequest(item(extCached), ThumbnailIdentity.SIZE_GRID, 10),
                com.renyxin.localalbum.data.repo.ThumbnailRequest(item(extMiss), ThumbnailIdentity.SIZE_GRID, 10),
                com.renyxin.localalbum.data.repo.ThumbnailRequest(item(localPath), ThumbnailIdentity.SIZE_GRID, 10),
            ),
        )
        assertEquals(savedThumb!!.absolutePath, results[0])
        assertEquals(null, results[1])
        assertEquals(null, results[2])
        assertTrue("External paths must never hit ThumbnailScheduler: $enqueuedPaths", enqueuedPaths.none { it.contains("ext://") })
        assertTrue("Local item must still be forwarded to ThumbnailScheduler: $enqueuedPaths", enqueuedPaths.contains(localPath))
        assertEquals(null, repo.requestThumbnail(item(extMiss), ThumbnailIdentity.SIZE_GRID, 10))
        assertTrue("Single requestThumbnail for ext:// miss must not hit ThumbnailScheduler", enqueuedPaths.none { it.contains("ext://") })
    }

    @Test
    fun warmLibrary_syncsPacksBeforeLooseAndOriginals_andSkipsLooseReadsForPackedKeys() = runBlocking {
        val libId = "lib-pack-first"
        val mediaKey = "a1b2c3d4e5f60718"
        val photoExt = "ext://$libId/DCIM/packed.jpg"
        val gridRel = MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, mediaKey)
        val gridBlob = ByteArray(512) { 4 }

        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = photoExt,
                    fileName = "packed.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1_000L,
                    parentPath = "ext://$libId/DCIM",
                    fileSize = 5_000L,
                    libraryId = libId,
                    relativePath = "DCIM/packed.jpg",
                    mediaKey = mediaKey,
                    isOnline = true,
                ),
            ),
        )

        val packOut = java.io.ByteArrayOutputStream().apply {
            write(ThumbPackStore.PACK_MAGIC)
            write(gridBlob)
        }.toByteArray()
        val idxBytes = "# LATI 1\n$mediaKey\t8\t${gridBlob.size}\n".toByteArray(Charsets.UTF_8)
        val packRel = ".localalbum/thumbs/packs/grid_l1_0001.tpack"
        val idxRel = ".localalbum/thumbs/packs/grid_l1_0001.tidx"
        fun sha256(b: ByteArray) =
            java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_1_0001",
            createdAtMs = 1L,
            packs = listOf(
                ThumbPackSpec(
                    packId = "grid_l1_0001",
                    kind = "grid",
                    packRelPath = packRel,
                    packSha256 = sha256(packOut),
                    packBytes = packOut.size.toLong(),
                    idxRelPath = idxRel,
                    idxSha256 = sha256(idxBytes),
                    idxBytes = idxBytes.size.toLong(),
                    entryCount = 1,
                    newestCapturedAtMs = 1_000L,
                ),
            ),
        )
        val events = CopyOnWriteArrayList<String>()
        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SMB,
                files = mapOf(
                    ThumbPackStore.MANIFEST_REL to manifest.toJson().toByteArray(Charsets.UTF_8),
                    packRel to packOut,
                    idxRel to idxBytes,
                    gridRel to gridBlob,
                    "DCIM/packed.jpg" to ByteArray(5_000) { 9 },
                ),
                onRead = { rel ->
                    when {
                        rel.endsWith(".tpack") -> events += "pack"
                        rel == gridRel -> events += "loose_grid"
                        rel == "DCIM/packed.jpg" -> events += "original"
                    }
                },
            ),
        )

        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        val packStore = ThumbPackStore(File(rootDir, "packs"))
        packStore.initialize()
        manager.attachThumbPackBridge(packStore)
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            thumbPackStore = packStore,
            scope = scope,
            isUnmeteredNetwork = { true },
            itemPacingDelayMs = 0L,
        )

        prewarmer.warmLibrary(libId)

        assertEquals("Pack must sync before originals, with ZERO loose grid reads", listOf("pack", "original"), events)
        assertTrue(packStore.hasLocalThumb(libId, "grid", mediaKey))
        assertTrue(manager.hasCachedOriginal(photoExt))
    }

    @Test
    fun warmLibrary_secondRunWithSamePackVersion_skipsResidualLooseThumbScan() = runBlocking {
        val libId = "lib-skip-res"
        val packedKey = "a".repeat(64)
        val missingKey = "b".repeat(64)
        val gridBlob = ByteArray(512) { 5 }
        val missingRel = MediaLocator.thumbRelPath(ThumbnailIdentity.SIZE_GRID, missingKey)
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = "ext://$libId/DCIM/packed.jpg",
                    fileName = "packed.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 2_000L,
                    modifiedAtMs = 1L,
                    parentPath = "ext://$libId/DCIM",
                    fileSize = 4_000L,
                    libraryId = libId,
                    relativePath = "DCIM/packed.jpg",
                    mediaKey = packedKey,
                    isOnline = true,
                ),
                MediaEntity(
                    filePath = "ext://$libId/DCIM/unpacked.jpg",
                    fileName = "unpacked.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 1_000L,
                    modifiedAtMs = 1L,
                    parentPath = "ext://$libId/DCIM",
                    fileSize = 4_000L,
                    libraryId = libId,
                    relativePath = "DCIM/unpacked.jpg",
                    mediaKey = missingKey,
                    isOnline = true,
                ),
            ),
        )
        val packOut = java.io.ByteArrayOutputStream().apply {
            write(ThumbPackStore.PACK_MAGIC)
            write(gridBlob)
        }.toByteArray()
        val idxBytes = "# LATI 1\n$packedKey\t8\t${gridBlob.size}\n".toByteArray(Charsets.UTF_8)
        fun sha256(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        val packRel = ".localalbum/thumbs/packs/grid_l1_0001.tpack"
        val idxRel = ".localalbum/thumbs/packs/grid_l1_0001.tidx"
        val manifest = ThumbPackManifest(
            libraryId = libId,
            packVersion = "p_skip_0001",
            createdAtMs = 1L,
            packs = listOf(
                ThumbPackSpec(
                    packId = "grid_l1_0001",
                    kind = "grid",
                    packRelPath = packRel,
                    packSha256 = sha256(packOut),
                    packBytes = packOut.size.toLong(),
                    idxRelPath = idxRel,
                    idxSha256 = sha256(idxBytes),
                    idxBytes = idxBytes.size.toLong(),
                    entryCount = 1,
                    newestCapturedAtMs = 2_000L,
                ),
            ),
        )
        val looseReads = java.util.concurrent.atomic.AtomicInteger(0)
        registry.register(
            FakeBackend(
                libraryId = libId,
                channel = StorageChannel.SMB,
                files = mapOf(
                    ThumbPackStore.MANIFEST_REL to manifest.toJson().toByteArray(Charsets.UTF_8),
                    packRel to packOut,
                    idxRel to idxBytes,
                    missingRel to ByteArray(256) { 3 },
                ),
                onRead = { rel ->
                    if (rel == missingRel) looseReads.incrementAndGet()
                },
            ),
        )
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        val packStore = ThumbPackStore(File(rootDir, "packs_skip"))
        packStore.initialize()
        manager.attachThumbPackBridge(packStore)
        manager.initializeAndReconcile()
        val prewarmer = RemoteCachePrewarmer(
            mediaDao = db.mediaDao(),
            faceDao = db.faceDao(),
            volumeDao = db.libraryVolumeDao(),
            backendRegistry = registry,
            remoteCacheManager = manager,
            remoteVideoCache = null,
            thumbPackStore = packStore,
            scope = scope,
            isUnmeteredNetwork = { false },
            itemPacingDelayMs = 0L,
        )

        prewarmer.warmLibrary(libId)
        assertEquals(1, looseReads.get())
        // Evict the loose entry so a second residual scan WOULD re-read missingRel if not skipped.
        manager.invalidatePaths(listOf("ext://$libId/DCIM/unpacked.jpg"))
        prewarmer.warmLibrary(libId)
        assertEquals("Unchanged packVersion must skip redundant residual scan", 1, looseReads.get())
    }

    private fun createManager(totalStorage: Long, availStorage: Long) = RemoteCacheManager(
        rootDir = rootDir,
        dao = db.remoteCacheDao(),
        backendRegistry = registry,
        prefsStore = prefsStore,
        scope = scope,
        storageStatsProvider = { totalStorage to availStorage },
    )

    private class FakeBackend(
        override val libraryId: String,
        override val channel: StorageChannel,
        private val files: Map<String, ByteArray>,
        private val onRead: (String) -> Unit = {},
    ) : StorageBackend {
        override val isWritable: Boolean = false
        override suspend fun exists(relPath: String): Boolean {
            val norm = relPath.trimEnd('/')
            return norm in files || files.keys.any { it.startsWith("$norm/") }
        }
        override suspend fun stat(relPath: String): StorageFileStat? =
            files[relPath]?.let { StorageFileStat(relPath, false, it.size.toLong(), 100L) }
        override suspend fun listFiles(relDir: String): List<StorageEntry> = emptyList()
        override suspend fun openInputStream(relPath: String): InputStream {
            val bytes = files[relPath] ?: throw java.io.FileNotFoundException(relPath)
            onRead(relPath)
            return ByteArrayInputStream(bytes)
        }
        override suspend fun openRandomAccess(relPath: String): SeekableMediaReader = error("unused")
        override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) = error("unused")
        override suspend fun appendLine(relPath: String, line: String) = error("unused")
        override suspend fun deleteFile(relPath: String): Boolean = false
        override suspend fun probeWritable(): Boolean = false
    }

    companion object {
        private const val GiB = 1024L * 1024L * 1024L
    }
}
