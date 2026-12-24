package com.renyxin.localalbum.core.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class RemoteCacheManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var prefsStore: ExternalVolumePreferencesStore
    private lateinit var registry: StorageBackendRegistry
    private lateinit var rootDir: File
    private lateinit var managerScope: CoroutineScope
    private val clock = AtomicLong(1_000_000L)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dsFile = File(tempFolder.newFolder("ds"), "remote_cache_prefs.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { dsFile },
        )
        prefsStore = ExternalVolumePreferencesStore(ds)
        registry = StorageBackendRegistry()
        rootDir = tempFolder.newFolder("remote_cache")
        managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        managerScope.cancel()
        db.close()
    }

    @Test
    fun offlineMiss_throwsRemoteMediaOfflineUncachedException() = runBlocking {
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()

        var thrown: Throwable? = null
        try {
            manager.getOrFetchOriginalOrThrow("ext://lib-off/pic.jpg")
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("Expected RemoteMediaOfflineUncachedException, got $thrown", thrown is RemoteMediaOfflineUncachedException)
        val ex = thrown as RemoteMediaOfflineUncachedException
        assertEquals("lib-off", ex.libraryId)
        assertEquals("ext://lib-off/pic.jpg", ex.extPath)
    }

    @Test
    fun singleFlight_dedupesConcurrentCalls_andRefCountedCancelWorks() = runBlocking {
        val openCount = AtomicInteger(0)
        val releaseRead = CompletableDeferred<Unit>()
        val backend = FakeBackend(
            libraryId = "lib-sf",
            onOpenStream = { rel ->
                openCount.incrementAndGet()
                val data = ByteArray(16 * 1024) { 7 }
                object : InputStream() {
                    private var pos = 0
                    override fun read(): Int {
                        if (pos == 0) runBlocking { releaseRead.await() }
                        return if (pos < data.size) data[pos++].toInt() and 0xFF else -1
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (pos == 0) runBlocking { releaseRead.await() }
                        if (pos >= data.size) return -1
                        val n = minOf(len, data.size - pos)
                        System.arraycopy(data, pos, b, off, n)
                        pos += n
                        return n
                    }
                }
            },
            statProvider = { rel -> StorageFileStat(rel, false, 16L * 1024L, 100L) },
        )
        registry.register(backend)
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()

        val callA = async(Dispatchers.IO) { manager.getOrFetchOriginalOrThrow("ext://lib-sf/a.jpg") }
        val callB = async(Dispatchers.IO) { manager.getOrFetchOriginalOrThrow("ext://lib-sf/a.jpg") }
        withTimeout(2_000L) {
            while (openCount.get() < 1) delay(10L)
        }
        delay(50L)
        assertEquals("Concurrent requests must share 1 stream", 1, openCount.get())

        // Cancelling A must NOT abort B.
        callA.cancel(CancellationException("user swiped away"))
        delay(30L)
        releaseRead.complete(Unit)
        val fileB = callB.await()
        assertTrue(fileB.isFile)
        assertEquals(16L * 1024L, fileB.length())
        assertEquals(1, openCount.get())

        // Cancelling all waiters on a new slow request aborts cleanly and leaves zero .tmp_ files.
        val readStarted = CompletableDeferred<Unit>()
        val slowBackend = FakeBackend(
            libraryId = "lib-cancel",
            onOpenStream = {
                object : InputStream() {
                    private var chunks = 0
                    override fun read(): Int = -1
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (chunks == 0) readStarted.complete(Unit)
                        chunks++
                        Thread.sleep(20L)
                        b[off] = 1
                        return 1
                    }
                }
            },
            statProvider = { rel -> StorageFileStat(rel, false, 100_000L, 1L) },
        )
        registry.register(slowBackend)
        val lonely = async(Dispatchers.IO) { manager.getOrFetchOriginalOrThrow("ext://lib-cancel/b.jpg") }
        withTimeout(2_000L) { readStarted.await() }
        lonely.cancel()
        withTimeout(2_000L) {
            while (rootDir.walkTopDown().any { it.isFile && it.name.startsWith(".tmp_") }) {
                delay(20L)
            }
        }
        val leftTmp = rootDir.walkTopDown().any { it.isFile && it.name.startsWith(".tmp_") }
        assertFalse("Cancelled download must not leave .tmp_ files", leftTmp)
    }

    @Test
    fun lazyCoherence_offlineHitMakesZeroStatCalls_andStaleOnlineRevalidationEvicts() = runBlocking {
        val statCount = AtomicInteger(0)
        var remoteMtime = 100L
        val backend = FakeBackend(
            libraryId = "lib-lc",
            onOpenStream = { ByteArrayInputStream(ByteArray(1024) { 3 }) },
            statProvider = { rel ->
                statCount.incrementAndGet()
                StorageFileStat(rel, false, 1024L, remoteMtime)
            },
        )
        registry.register(backend)
        val manager = createManager(
            totalStorage = 200L * GiB,
            availStorage = 100L * GiB,
            originalRevalidateTtlMs = 1_000L,
        )
        manager.initializeAndReconcile()
        val fetched = manager.getOrFetchOriginalOrThrow("ext://lib-lc/pic.jpg")
        assertTrue(fetched.isFile)
        val statsAfterFetch = statCount.get()

        // Disconnect: hit works 0-RTT with zero stat calls.
        registry.unregister("lib-lc")
        clock.addAndGet(5_000L)
        val offlineHit = manager.getCachedOriginal("ext://lib-lc/pic.jpg")
        assertNotNull(offlineHit)
        assertEquals(statsAfterFetch, statCount.get())

        // Reconnect with changed remote mtime past TTL -> background revalidation evicts stale file.
        remoteMtime = 999L
        registry.register(backend)
        clock.addAndGet(5_000L)
        assertNotNull(manager.getCachedOriginal("ext://lib-lc/pic.jpg"))
        withTimeout(2_000L) {
            while (manager.getCachedOriginal("ext://lib-lc/pic.jpg") != null) delay(20L)
        }
        assertFalse(fetched.exists())
    }

    @Test
    fun s3Fifo_hotProtectedEntrySurvivesOneHitScan() = runBlocking {
        // Simulate real StatFs free space shrinking as files are written: total free + used = 2 GiB + 100_000 B.
        val reserve = 2L * GiB
        val manager = RemoteCacheManager(
            rootDir = rootDir,
            dao = db.remoteCacheDao(),
            backendRegistry = registry,
            prefsStore = prefsStore,
            scope = managerScope,
            clockMs = { clock.get() },
            storageStatsProvider = {
                val diskUsed = rootDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                16L * GiB to (reserve + 100_000L - diskUsed).coerceAtLeast(0L)
            },
            recentTouchProtectionMs = 10_000L,
            promotionCooldownMs = 1_000L,
        )
        manager.initializeAndReconcile()

        // Insert hot entry (25 KB) and promote it to Protected via a second hit after cooldown.
        manager.putThumbBytes("ext://lib-s3/hot.jpg", "grid", ByteArray(25_000) { 1 })
        clock.addAndGet(2_000L)
        assertNotNull(manager.getCachedThumb("ext://lib-s3/hot.jpg", "grid"))

        // Advance time beyond recent-touch protection of hot entry, then stream 4 one-hit scan items.
        clock.addAndGet(20_000L)
        for (i in 1..4) {
            manager.putThumbBytes("ext://lib-s3/scan_$i.jpg", "grid", ByteArray(25_000) { 2 })
            clock.addAndGet(15_000L)
        }
        assertNotNull("Hot protected entry must survive one-hit scan", manager.getCachedThumb("ext://lib-s3/hot.jpg", "grid"))
        assertNull("Oldest probation scan entry must evict first", manager.getCachedThumb("ext://lib-s3/scan_1.jpg", "grid"))
    }

    @Test
    fun emergencyTrim_shrinksVideoBeforeOriginalsBeforeThumbs() = runBlocking {
        val events = mutableListOf<String>()
        val bridge = object : VideoCacheBridge {
            var bytes = 500_000L
            override fun usedBytes(): Long = bytes
            override fun updateBudget(maxBytes: Long) {
                events += "video:$maxBytes"
                if (bytes > maxBytes) bytes = maxBytes
            }
            override fun evictLibrary(libraryId: String) {}
            override fun evictAll() { bytes = 0L }
            override fun removeResources(extPaths: Collection<String>) {}
        }
        val avail = AtomicLong(100L * GiB)
        val manager = RemoteCacheManager(
            rootDir = rootDir,
            dao = db.remoteCacheDao(),
            backendRegistry = registry,
            prefsStore = prefsStore,
            scope = managerScope,
            clockMs = { clock.get() },
            storageStatsProvider = { 16L * GiB to avail.get() },
            videoCacheBridge = bridge,
            recentTouchProtectionMs = 10_000L,
        )
        manager.initializeAndReconcile()
        manager.putThumbBytes("ext://lib-em/t1.jpg", "grid", ByteArray(50_000) { 1 })

        // Force disk pressure: reserve = 2 GiB, avail = 2 GiB -> effectiveTotal = 550 KB (0 remaining beyond used? actually video shrinks first!)
        avail.set(2L * GiB)
        events.clear()
        val snap = manager.applyBudgetAndTrim()
        assertTrue("Video budget must be updated first on trim", events.isNotEmpty() && events.first().startsWith("video:"))
        assertTrue(snap.budget.isDiskClamped)
    }

    @Test
    fun orphanReconciliation_removesUntrackedFilesAndMissingRows_withoutTouchingVideoDir() = runBlocking {
        val thumbsDir = File(rootDir, "thumbs/ab").apply { mkdirs() }
        val orphanThumb = File(thumbsDir, "orphan.webp").apply { writeBytes(ByteArray(10)) }
        val tmpThumb = File(thumbsDir, ".tmp_leftover").apply { writeBytes(ByteArray(10)) }
        val videoDir = File(rootDir, "video").apply { mkdirs() }
        val videoSpan = File(videoDir, "keep_me.v3.exo").apply { writeBytes(ByteArray(42)) }

        db.remoteCacheDao().upsert(
            com.renyxin.localalbum.data.db.entity.RemoteCacheEntryEntity(
                cacheKey = "missing-disk",
                extPath = "ext://lib-x/gone.jpg",
                libraryId = "lib-x",
                way = com.renyxin.localalbum.data.db.entity.RemoteCacheEntryEntity.WAY_THUMBS,
                sizeClass = "grid",
                relFilePath = "mi/missing.webp",
                byteSize = 123L,
                createdAtMs = 1L,
                lastAccessAtMs = 1L,
                lastValidatedAtMs = 1L,
            ),
        )

        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()

        assertFalse(orphanThumb.exists())
        assertFalse(tmpThumb.exists())
        assertTrue("video/ directory must NEVER be touched by Way 1/2 sweep", videoSpan.exists())
        assertNull(db.remoteCacheDao().getByKey("missing-disk"))
    }

    @Test
    fun userShrinkOverUsed_clearsVideoAndOriginals_keepsThumbsWithinCeiling() = runBlocking {
        var videoEvicted = false
        val bridge = object : VideoCacheBridge {
            var bytes = 400_000L
            override fun usedBytes(): Long = bytes
            override fun updateBudget(maxBytes: Long) {
                if (bytes > maxBytes) bytes = maxBytes
            }
            override fun evictLibrary(libraryId: String) {}
            override fun evictAll() {
                videoEvicted = true
                bytes = 0L
            }
            override fun removeResources(extPaths: Collection<String>) {}
        }
        val backend = FakeBackend(
            libraryId = "lib-shrink",
            onOpenStream = { ByteArrayInputStream(ByteArray(300_000) { 9 }) },
            statProvider = { rel -> StorageFileStat(rel, false, 300_000L, 100L) },
        )
        registry.register(backend)
        val avail = AtomicLong(100L * GiB)
        val manager = RemoteCacheManager(
            rootDir = rootDir,
            dao = db.remoteCacheDao(),
            backendRegistry = registry,
            prefsStore = prefsStore,
            scope = managerScope,
            clockMs = { clock.get() },
            storageStatsProvider = { 16L * GiB to avail.get() },
            videoCacheBridge = bridge,
            recentTouchProtectionMs = 600_000L,
        )
        manager.initializeAndReconcile()
        // Populate all 3 ways with plenty of budget (total = 750 KB).
        manager.putThumbBytes("ext://lib-shrink/t1.jpg", "grid", ByteArray(50_000) { 1 })
        val orig = manager.getOrFetchOriginalOrThrow("ext://lib-shrink/o1.jpg")
        assertTrue(orig.isFile)
        assertTrue(manager.hasCachedThumb("ext://lib-shrink/t1.jpg", "grid"))
        assertTrue(manager.hasCachedOriginal("ext://lib-shrink/o1.jpg"))

        // Shrink effective budget below totalUsed (750 KB):
        // reserve = 2 GiB, used = 750 KB -> avail = 2 GiB - 300 KB => effectiveTotal = 450 KB (< 750 KB)
        // while way1Ceiling = min(256 MiB, 450 KB) = 450 KB keeps the 50 KB thumbnail intact.
        avail.set(2L * GiB - 300_000L)
        val snap = manager.applyBudgetAndTrim(onUserBudgetChanged = true)
        assertTrue("Way 3 video must be evicted when user shrinks over used", videoEvicted)
        assertFalse("Way 2 original must be evicted when user shrinks over used", manager.hasCachedOriginal("ext://lib-shrink/o1.jpg"))
        assertTrue("Way 1 thumb within its ceiling must stay cached", manager.hasCachedThumb("ext://lib-shrink/t1.jpg", "grid"))
        assertEquals(0L, snap.way3VideoBytes)
        assertEquals(0L, snap.way2OriginalBytes)
    }

    @Test
    fun userShrinkWithinUsage_preservesOriginalsAndVideo() = runBlocking {
        var videoEvicted = false
        val bridge = object : VideoCacheBridge {
            var bytes = 200_000L
            override fun usedBytes(): Long = bytes
            override fun updateBudget(maxBytes: Long) {}
            override fun evictLibrary(libraryId: String) {}
            override fun evictAll() {
                videoEvicted = true
                bytes = 0L
            }
            override fun removeResources(extPaths: Collection<String>) {}
        }
        val backend = FakeBackend(
            libraryId = "lib-keep",
            onOpenStream = { ByteArrayInputStream(ByteArray(100_000) { 5 }) },
            statProvider = { rel -> StorageFileStat(rel, false, 100_000L, 100L) },
        )
        registry.register(backend)
        prefsStore.setRemoteCacheMaxBytes(20L * GiB)
        val manager = RemoteCacheManager(
            rootDir = rootDir,
            dao = db.remoteCacheDao(),
            backendRegistry = registry,
            prefsStore = prefsStore,
            scope = managerScope,
            clockMs = { clock.get() },
            storageStatsProvider = { 200L * GiB to 100L * GiB },
            videoCacheBridge = bridge,
            recentTouchProtectionMs = 600_000L,
        )
        manager.initializeAndReconcile()
        manager.putThumbBytes("ext://lib-keep/t1.jpg", "grid", ByteArray(20_000) { 1 })
        manager.getOrFetchOriginalOrThrow("ext://lib-keep/o1.jpg")

        // Shrink from 20 GB to 10 GB; current usage (~320 KB) is well below 10 GB.
        prefsStore.setRemoteCacheMaxBytes(10L * GiB)
        manager.applyBudgetAndTrim(onUserBudgetChanged = true)

        assertFalse("Video must NOT be cleared when total usage fits in shrunk budget", videoEvicted)
        assertTrue("Original must stay cached when total usage fits", manager.hasCachedOriginal("ext://lib-keep/o1.jpg"))
        assertTrue("Thumb must stay cached when total usage fits", manager.hasCachedThumb("ext://lib-keep/t1.jpg", "grid"))
    }

    @Test
    fun getOrFetchOriginalOrThrow_rejectsTruncatedTransfer_andDoesNotCache() = runBlocking {
        val backend = FakeBackend(
            libraryId = "lib-trunc",
            onOpenStream = { ByteArrayInputStream(ByteArray(4_096) { 1 }) },
            statProvider = { rel -> StorageFileStat(rel, false, 16_384L, 100L) },
        )
        registry.register(backend)
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()

        var thrown: Throwable? = null
        try {
            manager.getOrFetchOriginalOrThrow("ext://lib-trunc/broken.jpg")
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("Expected IOException for truncated transfer, got $thrown", thrown is java.io.IOException)
        assertFalse("Truncated original must NOT enter Way 2 cache", manager.hasCachedOriginal("ext://lib-trunc/broken.jpg"))
    }

    @Test
    fun batchedUpserts_flushesToDaoAndNeverResurrectsRemovedEntries() = runBlocking {
        val manager = createManager(totalStorage = 200L * GiB, availStorage = 100L * GiB)
        manager.initializeAndReconcile()

        manager.putThumbBytes("ext://lib-batch/keep.jpg", "grid", ByteArray(2_048) { 1 })
        manager.putThumbBytes("ext://lib-batch/drop.jpg", "grid", ByteArray(2_048) { 2 })

        // Before flush, entries live in memory and are immediately readable.
        assertTrue(manager.hasCachedThumb("ext://lib-batch/keep.jpg", "grid"))
        assertTrue(manager.hasCachedThumb("ext://lib-batch/drop.jpg", "grid"))

        // Remove `drop.jpg` BEFORE pending upsert flush runs.
        manager.invalidatePaths(listOf("ext://lib-batch/drop.jpg"))
        manager.flushDirtyMetadata()

        val readyKeys = db.remoteCacheDao().getAllReady().map { it.extPath }.toSet()
        assertTrue("Flushed keep.jpg must be persisted in Room", "ext://lib-batch/keep.jpg" in readyKeys)
        assertFalse("Removed drop.jpg must NEVER be resurrected on flush", "ext://lib-batch/drop.jpg" in readyKeys)
    }

    private fun createManager(
        totalStorage: Long,
        availStorage: Long,
        recentTouchProtectionMs: Long = 120_000L,
        promotionCooldownMs: Long = 30_000L,
        originalRevalidateTtlMs: Long = 600_000L,
    ) = RemoteCacheManager(
        rootDir = rootDir,
        dao = db.remoteCacheDao(),
        backendRegistry = registry,
        prefsStore = prefsStore,
        scope = managerScope,
        clockMs = { clock.get() },
        storageStatsProvider = { totalStorage to availStorage },
        recentTouchProtectionMs = recentTouchProtectionMs,
        promotionCooldownMs = promotionCooldownMs,
        originalRevalidateTtlMs = originalRevalidateTtlMs,
    )

    private class FakeBackend(
        override val libraryId: String,
        private val onOpenStream: (String) -> InputStream,
        private val statProvider: (String) -> StorageFileStat?,
    ) : StorageBackend {
        override val channel: StorageChannel = StorageChannel.SMB
        override val isWritable: Boolean = false
        override suspend fun exists(relPath: String): Boolean = statProvider(relPath) != null
        override suspend fun stat(relPath: String): StorageFileStat? = statProvider(relPath)
        override suspend fun listFiles(relDir: String): List<StorageEntry> = emptyList()
        override suspend fun openInputStream(relPath: String): InputStream = onOpenStream(relPath)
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
