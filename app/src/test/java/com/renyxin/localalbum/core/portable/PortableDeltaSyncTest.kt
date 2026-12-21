package com.renyxin.localalbum.core.portable

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.ExactPagedVectorIndex
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SeekableMediaReader
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbPoolConfig
import com.renyxin.localalbum.core.storage.SmbSessionFactory
import com.renyxin.localalbum.core.storage.SmbShareKey
import com.renyxin.localalbum.core.storage.SmbShareSession
import com.renyxin.localalbum.core.storage.SmbStorageBackend
import com.renyxin.localalbum.core.storage.StorageBackend
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.core.storage.StorageFileStat
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import com.renyxin.localalbum.data.repo.SettingsRepository
import com.renyxin.localalbum.edition.EditionConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PortableDeltaSyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var db: AppDatabase
    private lateinit var prefsScope: CoroutineScope
    private lateinit var prefsStore: ExternalVolumePreferencesStore
    private lateinit var settingsStore: SettingsStore
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var registry: StorageBackendRegistry
    private lateinit var coordinator: MediaDeletionCoordinator

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val extPrefsFile = File(tempFolder.newFolder("ext_prefs"), "ext_vols.preferences_pb")
        prefsStore = ExternalVolumePreferencesStore(
            PreferenceDataStoreFactory.create(scope = prefsScope, produceFile = { extPrefsFile }),
        )
        val settingsFile = File(tempFolder.newFolder("app_settings"), "settings.preferences_pb")
        settingsStore = SettingsStore(
            PreferenceDataStoreFactory.create(scope = prefsScope, produceFile = { settingsFile }),
        )
        settingsRepo = SettingsRepository(settingsStore) {}
        registry = StorageBackendRegistry()
        coordinator = MediaDeletionCoordinator(db, profileId = "default")
    }

    @After
    fun tearDown() {
        db.close()
        prefsScope.cancel()
    }

    private class InMemoryStorageBackend(
        override val libraryId: String,
        override val channel: StorageChannel = StorageChannel.SMB,
        var writableState: Boolean = true,
    ) : StorageBackend {
        val files = LinkedHashMap<String, ByteArray>()

        override val isWritable: Boolean
            get() = writableState

        fun putText(relPath: String, text: String) {
            files[MediaLocator.normalizeRelativePath(relPath)] = text.toByteArray(StandardCharsets.UTF_8)
        }

        fun putBytes(relPath: String, data: ByteArray) {
            files[MediaLocator.normalizeRelativePath(relPath)] = data
        }

        override suspend fun exists(relPath: String): Boolean {
            val norm = StorageBackendRegistry.normalizeOptionalRelPath(relPath)
            return norm in files || files.keys.any { it.startsWith("$norm/") }
        }

        override suspend fun stat(relPath: String): StorageFileStat? {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val data = files[norm] ?: return null
            return StorageFileStat(norm, isDirectory = false, byteSize = data.size.toLong(), modifiedAtMs = 1_000L)
        }

        override suspend fun listFiles(relDir: String): List<StorageEntry> {
            val normDir = StorageBackendRegistry.normalizeOptionalRelPath(relDir)
            val prefix = if (normDir.isEmpty()) "" else "$normDir/"
            return files.entries
                .filter { it.key.startsWith(prefix) && '/' !in it.key.removePrefix(prefix) }
                .map { (k, v) ->
                    StorageEntry(
                        name = k.removePrefix(prefix),
                        relPath = k,
                        isDirectory = false,
                        byteSize = v.size.toLong(),
                        modifiedAtMs = 1_000L,
                    )
                }
                .sortedBy { it.name }
        }

        override suspend fun openInputStream(relPath: String): InputStream {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val bytes = files[norm] ?: throw FileNotFoundException(norm)
            return ByteArrayInputStream(bytes)
        }

        override suspend fun openRandomAccess(relPath: String): SeekableMediaReader {
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val bytes = files[norm] ?: throw FileNotFoundException(norm)
            return object : SeekableMediaReader {
                override val length: Long = bytes.size.toLong()
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    if (offset >= bytes.size) return -1
                    val avail = minOf(length, bytes.size - offset.toInt())
                    System.arraycopy(bytes, offset.toInt(), buffer, destOffset, avail)
                    return avail
                }
                override fun close() = Unit
            }
        }

        override suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit) {
            if (!isWritable) throw SecurityException("Read-only backend")
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val baos = ByteArrayOutputStream()
            writer(baos)
            files[norm] = baos.toByteArray()
        }

        override suspend fun appendLine(relPath: String, line: String) {
            if (!isWritable) throw SecurityException("Read-only backend")
            val norm = MediaLocator.normalizeRelativePath(relPath)
            val prev = files[norm]?.toString(StandardCharsets.UTF_8).orEmpty()
            files[norm] = (prev + line + "\n").toByteArray(StandardCharsets.UTF_8)
        }

        override suspend fun deleteFile(relPath: String): Boolean {
            if (!isWritable) throw SecurityException("Read-only backend")
            val norm = MediaLocator.normalizeRelativePath(relPath)
            return files.remove(norm) != null
        }

        override suspend fun probeWritable(): Boolean = isWritable
    }

    @Test
    fun deltaCodec_roundTripsAll18OpTypes_toleratesTruncatedTail_andDeduplicatesOpIds() {
        val all18Ops = listOf(
            PortableDeltaCodec.favoriteOp("op-01", "devA", 101L, "ext://lib/a.jpg", "mk-a", true),
            PortableDeltaCodec.trashOp("op-02", "devA", 102L, "ext://lib/b.jpg", "mk-b", true, 102L),
            PortableDeltaCodec.purgeOp("op-03", "devA", 103L, "ext://lib/b.jpg", "mk-b", 103L),
            PortableDeltaCodec.albumUpsertOp("op-04", "devA", 104L, "alb-1", "Trips", null, 0, null, 104L),
            PortableDeltaCodec.albumMoveOp("op-05", "devA", 105L, "alb-2", "alb-1"),
            PortableDeltaCodec.albumDeleteOp("op-06", "devA", 106L, "alb-3"),
            PortableDeltaCodec.albumMemberAddOp("op-07", "devA", 107L, "alb-1", "ext://lib/a.jpg", "mk-a"),
            PortableDeltaCodec.albumMemberRemoveOp("op-08", "devA", 108L, "alb-1", "ext://lib/a.jpg", "mk-a"),
            PortableDeltaCodec.tagUpsertOp("op-09", "devA", 109L, "tag-1", "Nature", "nature", "#42A5F5", true),
            PortableDeltaCodec.tagDeleteOp("op-10", "devA", 110L, "tag-2"),
            PortableDeltaCodec.tagRefAddOp("op-11", "devA", 111L, "tag-1", "ext://lib/a.jpg", "mk-a"),
            PortableDeltaCodec.tagRefRemoveOp("op-12", "devA", 112L, "tag-1", "ext://lib/a.jpg", "mk-a"),
            PortableDeltaCodec.personNameSetOp("op-13", "devA", 113L, "clu-1", "Alice"),
            PortableDeltaCodec.personTagAddOp("op-14", "devA", 114L, "clu-1", "Family", "family"),
            PortableDeltaCodec.personTagRemoveOp("op-15", "devA", 115L, "clu-1", "Family", "family"),
            PortableDeltaCodec.personHideOp("op-16", "devA", 116L, "clu-3", true),
            PortableDeltaCodec.faceMergeOp("op-17", "devA", 117L, "clu-2", "clu-1"),
            PortableDeltaCodec.faceRemoveOrReassignOp("op-18", "devA", 118L, "fk-1", "REASSIGN", "clu-1", "ext://lib/a.jpg", "mk-a"),
        )
        assertEquals(PortableDeltaCodec.SUPPORTED_OP_TYPES, all18Ops.map { it.opType }.toSet())

        // Duplicate op-01 and append truncated crash line at EOF
        val validBlock = (all18Ops + all18Ops.first()).joinToString("") {
            PortableDeltaCodec.encodeOp(it) + "\n"
        }
        val truncatedTail = """{"opId":"op-19","deviceId":"devA","timestampMs":119,"opType":"FAVORITE","pay"""
        val rawBytes = (validBlock + truncatedTail).toByteArray(StandardCharsets.UTF_8)

        val seen = LinkedHashSet<String>()
        val parsed = PortableDeltaCodec.parseNdjsonTail(rawBytes, startOffset = 0L, seenOpIds = seen)
        assertTrue(parsed.truncatedTailIgnored)
        assertEquals(validBlock.toByteArray(StandardCharsets.UTF_8).size.toLong(), parsed.consumedBytes)
        assertEquals(18, parsed.ops.size)
        assertEquals(all18Ops, parsed.ops)

        // Deterministic sort across devices
        val unsorted = listOf(
            PortableDeltaCodec.favoriteOp("op-b", "devB", 200L, "ext://lib/a.jpg", null, false),
            PortableDeltaCodec.favoriteOp("op-a", "devA", 200L, "ext://lib/a.jpg", null, true),
            PortableDeltaCodec.favoriteOp("op-early", "devC", 150L, "ext://lib/a.jpg", null, true),
        )
        val sorted = PortableDeltaCodec.sortDeterministic(unsorted)
        assertEquals(listOf("op-early", "op-a", "op-b"), sorted.map { it.opId })
    }

    @Test
    fun offlineAlbumAndTagEdits_persistWithMonotonicTimestampTombstoneAndUuidBackfill_andFlushBeforePull() = runBlocking {
        val libId = "lib-t7"
        val extPath = "ext://$libId/Photos/p1.jpg"
        val mediaKey = MediaLocator.computeMediaKey(libId, "Photos/p1.jpg", 1024L, "a".repeat(64))

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "T7",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.10",
                smbShare = "Photos",
                isOnline = false,
            ),
        )
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = extPath,
                    fileName = "p1.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 5000L,
                    modifiedAtMs = 5000L,
                    parentPath = "ext://$libId/Photos",
                    fileSize = 1024L,
                    libraryId = libId,
                    relativePath = "Photos/p1.jpg",
                    mediaKey = mediaKey,
                    isOnline = true,
                ),
            ),
        )
        // Seed pre-v37 blank-UUID album and tag rows
        val legacyAlbumId = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(name = "LegacyAlbum", albumUuid = "", createdAtMs = 10L, updatedAtMs = 10L),
        )
        val legacyTagId = db.userTagDao().insertTag(
            UserTagEntity(name = "LegacyTag", normalizedName = "legacytag", tagUuid = "", createdAtMs = 10L, updatedAtMs = 10L),
        )

        val syncEngine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = EditionConfiguration.features.editionId == "lite",
        )
        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = db.mediaDao(),
            database = db,
            faceDao = db.faceDao(),
            embeddingDao = db.embeddingDao(),
            deletionService = null,
            mediaDeletionCoordinator = coordinator,
            externalTrashPurgePort = syncEngine,
        )
        try {
            // 1. Lazy UUID backfill on touch + monotonic timestamps
            assertTrue(repo.renameCustomAlbum(legacyAlbumId, "LegacyRenamed"))
            val backfilledAlbum = db.customAlbumDao().getAlbumById(legacyAlbumId)!!
            assertEquals("alb-$legacyAlbumId", backfilledAlbum.albumUuid)
            assertTrue(backfilledAlbum.updatedAtMs > 10L)

            val touchedTag = repo.createOrGetUserTag("LegacyTag")!!
            assertEquals("tag-$legacyTagId", touchedTag.tagUuid)

            // 2. Create new album + tag with generated UUIDs, soft-delete, and verify observeVisibleAlbums + tag resurrection
            val newAlbumId = repo.createCustomAlbum("Travel")!!
            val createdAlbum = db.customAlbumDao().getAlbumById(newAlbumId)!!
            assertTrue(createdAlbum.albumUuid.isNotBlank())
            repo.addMediaToCustomAlbum(newAlbumId, listOf(extPath))
            assertTrue(newAlbumId in db.customAlbumDao().observeVisibleAlbums().first().map { it.albumId })

            repo.deleteCustomAlbum(newAlbumId)
            assertFalse(newAlbumId in db.customAlbumDao().observeVisibleAlbums().first().map { it.albumId })
            val tombstonedAlbum = db.customAlbumDao().getAlbumByIdAnyState(newAlbumId)!!
            assertTrue("deleteCustomAlbum must persist isDeleted tombstone", tombstonedAlbum.isDeleted)

            val freshTag = repo.createOrGetUserTag("Beach", colorHex = "#00BCD4", pinned = false)!!
            assertTrue(freshTag.tagUuid.isNotBlank())
            repo.deleteUserTag(freshTag.tagId)
            val tombstonedTag = db.userTagDao().getById(freshTag.tagId)!!
            assertTrue("deleteUserTag must persist isDeleted tombstone", tombstonedTag.isDeleted)

            // Re-creating a soft-deleted tag must resurrect the tombstone instead of returning isDeleted = true
            val resurrectedTag = repo.createOrGetUserTag("Beach", colorHex = "#FF9800", pinned = true)!!
            assertEquals(freshTag.tagId, resurrectedTag.tagId)
            assertFalse(resurrectedTag.isDeleted)
            assertEquals("#FF9800", resurrectedTag.colorHex)
            assertTrue(resurrectedTag.pinned)

            // 3. Offline favorite & trash -> pending_portable_deltas
            repo.toggleFavorite(extPath)
            repo.deleteMediaItems(listOf(extPath))
            repo.restoreFromTrash(listOf(extPath))
            val pendingBeforeMount = db.pendingPortableDeltaDao().getPendingForLibrary(libId, 100)
            assertTrue(pendingBeforeMount.size >= 8)
            val timestamps = pendingBeforeMount.map { it.createdAtMs }
            assertEquals(timestamps.sorted(), timestamps)

            // 4. Read-only mount retains pending_portable_deltas intact
            val roBackend = InMemoryStorageBackend(libId, writableState = false)
            val roOutcome = syncEngine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, roBackend)
            assertEquals(VolumeSyncOutcome.Synced, roOutcome)
            assertEquals(pendingBeforeMount.size, db.pendingPortableDeltaDao().countForLibrary(libId))

            // 5. Writable mount flushes pending_portable_deltas BEFORE pulling older remote delta
            val deviceId = prefsStore.getOrCreateDeviceId()
            val rwBackend = InMemoryStorageBackend(libId, writableState = true)
            // Older remote device tried to unfavorite at t=1 (earlier than local offline favorite!)
            rwBackend.putText(
                ".localalbum/deltas/remote-pc.ndjson",
                PortableDeltaCodec.encodeOp(
                    PortableDeltaCodec.favoriteOp("remote-fav-1", "remote-pc", 1L, extPath, mediaKey, false),
                ) + "\n",
            )
            val rwOutcome = syncEngine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, rwBackend)
            assertEquals(VolumeSyncOutcome.Synced, rwOutcome)
            assertEquals(0, db.pendingPortableDeltaDao().countForLibrary(libId))

            val flushedLines = rwBackend.files[".localalbum/deltas/$deviceId.ndjson"]
                ?.toString(StandardCharsets.UTF_8)
                .orEmpty()
            val flushedOps = PortableDeltaCodec.parseNdjson(flushedLines)
            assertEquals(pendingBeforeMount.size, flushedOps.size)
            // Local offline favorite=true at newer timestamp won over remote t=1 favorite=false
            assertTrue(db.mediaDao().getByFilePathLight(extPath)!!.isFavorite)
            assertFalse(db.mediaDao().getByFilePathLight(extPath)!!.isTrashed)
        } finally {
            repo.dispose()
        }
    }

    @Test
    fun snapshotOverlay_appliesPatchesWithTierGuard_andIncrementalDeltasWithCycleRejectionAndVerbatimFaceKey() = runBlocking {
        val libId = "lib-nas"
        val backend = InMemoryStorageBackend(libId, writableState = true)
        val p1 = "ext://$libId/Photos/p1.jpg"
        val p2 = "ext://$libId/Photos/p2.jpg"
        val v1 = "ext://$libId/Videos/v1.mp4"
        val mk1 = MediaLocator.computeMediaKey(libId, "Photos/p1.jpg", 2048L, "1".repeat(64))
        val mk2 = MediaLocator.computeMediaKey(libId, "Photos/p2.jpg", 3096L, "2".repeat(64))
        val mkV = MediaLocator.computeMediaKey(libId, "Videos/v1.mp4", 8192L, "3".repeat(64))
        // Verbatim canonical faceKey (intentional edge suffix simulating Python float32/64 canonical key)
        val canonicalFaceKey = "fe00112233445566778899aabbccddeeff00112233445566778899aabbccdd"
        val spaceId = "sem:testspace:v1"
        val pcVec = floatArrayOf(1f, 0f, 0f, 0f)
        val pcVecB64 = Base64.getEncoder().encodeToString(EmbeddingCodec.encodeQuantized(pcVec))
        val mobileVec = floatArrayOf(0f, 1f, 0f, 0f)
        val mobileVecB64 = Base64.getEncoder().encodeToString(EmbeddingCodec.encodeQuantized(mobileVec))

        val snapshotDir = ".localalbum/snapshots/v_1000_0001"
        val shardsMap = linkedMapOf(
            "media" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("relativePath", "Photos/p1.jpg")
                    put("mediaKey", mk1)
                    put("fileSize", 2048L)
                    put("fingerprintHead", "1".repeat(64))
                    put("modifiedAtMs", 1000L)
                    put("capturedAtMs", 1000L)
                    put("syncTier", "PC_HIGH")
                    put("ocrText", "receipt total 42")
                    put("aiLabels", JSONArray(listOf("beach", "sunset")))
                    put("mediaDomain", "photo")
                },
                JSONObject().apply {
                    put("filePath", p2)
                    put("relativePath", "Photos/p2.jpg")
                    put("mediaKey", mk2)
                    put("fileSize", 3096L)
                    put("fingerprintHead", "2".repeat(64))
                    put("modifiedAtMs", 2000L)
                    put("capturedAtMs", 2000L)
                    put("syncTier", "LOCAL")
                },
                JSONObject().apply {
                    put("filePath", v1)
                    put("relativePath", "Videos/v1.mp4")
                    put("mediaType", "VIDEO")
                    put("mediaKey", mkV)
                    put("fileSize", 8192L)
                    put("fingerprintHead", "3".repeat(64))
                    put("modifiedAtMs", 3000L)
                    put("capturedAtMs", 3000L)
                    put("syncTier", "PC_HIGH")
                },
            ),
            "faces" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("faceKey", canonicalFaceKey)
                    put("clusterUuid", "clu-alice")
                    put("clusterId", "c1")
                    put("boxLeft", 0.1255)
                    put("boxTop", 0.25)
                    put("boxRight", 0.6255)
                    put("boxBottom", 0.75)
                    put("embedding", JSONArray(listOf(0.5, 0.5, 0.0, 0.0)))
                    put("syncTier", "PC_HIGH")
                },
            ),
            "embeddings" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("mediaKey", mk1)
                    put("spaceId", spaceId)
                    put("dimension", 4)
                    put("codecId", EmbeddingCodec.CODEC_ID_SQ8)
                    put("formatVersion", 1)
                    put("modelVersion", 2)
                    put("embeddingB64", pcVecB64)
                    put("syncTier", "PC_HIGH")
                    // Intentionally omit providerId & modelId to verify safe defaults
                },
            ),
            "video_segment_embeddings" to listOf(
                JSONObject().apply {
                    put("filePath", v1)
                    put("spaceId", spaceId)
                    put("segmentIndex", 0)
                    put("startMs", 0L)
                    put("endMs", 4000L)
                    put("dimension", 4)
                    put("codecId", EmbeddingCodec.CODEC_ID_SQ8)
                    put("formatVersion", 1)
                    put("modelVersion", 2)
                    put("embeddingB64", pcVecB64)
                    put("syncTier", "PC_HIGH")
                },
            ),
            "feature_store" to listOf(
                JSONObject().apply {
                    put("filePath", v1)
                    put("pluginId", "video:timeline_markers")
                    put("featureType", "timeline_markers")
                    put("dataJson", """[{"timestampMs":1500,"kind":"ocr","label":"hello"}]""")
                    put("schemaJson", "{}")
                    put("modelVersion", 1)
                },
            ),
            "face_cluster_meta" to listOf(
                JSONObject().apply {
                    put("clusterUuid", "clu-alice")
                    put("clusterId", "c1")
                    put("status", "ACTIVE")
                },
                JSONObject().apply {
                    put("clusterUuid", "clu-bob")
                    put("clusterId", "c2")
                    put("personName", "Bob")
                    put("status", "ACTIVE")
                },
            ),
            "custom_albums" to listOf(
                JSONObject().apply {
                    put("albumUuid", "alb-root")
                    put("name", "Root")
                    put("createdAtMs", 100L)
                    put("updatedAtMs", 100L)
                },
                JSONObject().apply {
                    put("albumUuid", "alb-child")
                    put("parentUuid", "alb-root")
                    put("name", "Child")
                    put("createdAtMs", 100L)
                    put("updatedAtMs", 100L)
                },
            ),
        )

        val shardEntries = JSONArray()
        for ((tableName, rows) in shardsMap) {
            val ndjson = rows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
            val relPath = "$snapshotDir/$tableName.ndjson"
            backend.putBytes(relPath, ndjson)
            shardEntries.put(
                JSONObject().apply {
                    put("name", tableName)
                    put("relPath", relPath)
                    put("sha256", sha256Hex(ndjson))
                    put("byteSize", ndjson.size.toLong())
                    put("recordCount", rows.size)
                },
            )
        }
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_1000_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 1000L)
                put("shards", shardEntries)
            }.toString(),
        )

        // Uncompacted MOBILE_FALLBACK patch attempts to downgrade p1 (PC_HIGH) -> must be ignored for p1,
        // while upgrading p2 (LOCAL) -> accepted!
        backend.putBytes(
            ".localalbum/patches/phone_patch_1.zip",
            buildZipBytes(
                mapOf(
                    "manifest.json" to JSONObject().apply { put("createdAtMs", 2000L) }.toString().toByteArray(StandardCharsets.UTF_8),
                    "media.ndjson" to listOf(
                        JSONObject().apply {
                            put("filePath", p1)
                            put("relativePath", "Photos/p1.jpg")
                            put("mediaKey", mk1)
                            put("syncTier", "MOBILE_FALLBACK")
                            put("ocrText", "DOWNGRADED_BAD_OCR")
                        },
                        JSONObject().apply {
                            put("filePath", p2)
                            put("relativePath", "Photos/p2.jpg")
                            put("mediaKey", mk2)
                            put("syncTier", "MOBILE_FALLBACK")
                            put("ocrText", "mobile_fallback_ocr_p2")
                        },
                    ).joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8),
                    "embeddings.ndjson" to listOf(
                        JSONObject().apply {
                            put("filePath", p1)
                            put("spaceId", spaceId)
                            put("dimension", 4)
                            put("codecId", EmbeddingCodec.CODEC_ID_SQ8)
                            put("embeddingB64", mobileVecB64)
                            put("syncTier", "MOBILE_FALLBACK")
                        },
                        JSONObject().apply {
                            put("filePath", p2)
                            put("spaceId", spaceId)
                            put("dimension", 4)
                            put("codecId", EmbeddingCodec.CODEC_ID_SQ8)
                            put("embeddingB64", mobileVecB64)
                            put("syncTier", "MOBILE_FALLBACK")
                        },
                    ).joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8),
                ),
            ),
        )

        // Incremental deltas across two devices (including ALBUM_MOVE cycle attempt!)
        backend.putText(
            ".localalbum/deltas/devA.ndjson",
            listOf(
                PortableDeltaCodec.favoriteOp("d1", "devA", 100L, p1, mk1, true),
                // Cycle: move alb-root under alb-child -> must be rejected!
                PortableDeltaCodec.albumMoveOp("d2", "devA", 200L, "alb-root", "alb-child"),
                PortableDeltaCodec.personNameSetOp("d3", "devA", 300L, "clu-alice", "Alice"),
                PortableDeltaCodec.personTagAddOp("d4", "devA", 310L, "clu-alice", "Family", "family"),
                PortableDeltaCodec.personHideOp("d5", "devA", 320L, "clu-bob", true),
            ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
        )
        backend.putText(
            ".localalbum/deltas/devB.ndjson",
            listOf(
                // Older favorite=false should lose to devA? No, devB is at ts=50 < devA ts=100, so devA wins!
                PortableDeltaCodec.favoriteOp("d6", "devB", 50L, p1, mk1, false),
            ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
        )

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "NAS",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.20",
                smbShare = "NAS",
                isOnline = false,
            ),
        )

        // Prime CompactQuantizedVectorIndex cache with stale empty state to prove sync invalidates it
        val vectorIndex = CompactQuantizedVectorIndex(
            embeddingDao = db.embeddingDao(),
            fallback = ExactPagedVectorIndex(db.embeddingDao(), decode = { EmbeddingCodec.decode(it.embeddingBlob!!) }, cosineSimilarity = { _, _ -> 0f }),
        )
        assertEquals(0, vectorIndex.search(spaceId, pcVec, topK = 5, minSimilarity = 0.5f).results.size)

        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = false,
        )
        val outcome = engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(VolumeSyncOutcome.Synced, outcome)

        // Verify media, verbatim faceKey, aiLabels CSV, tier rank guard, and safe embedding defaults
        val loadedP1 = db.mediaDao().getByFilePathLight(p1)!!
        assertEquals("PC_HIGH", loadedP1.syncTier)
        assertEquals("receipt total 42", loadedP1.ocrText) // MOBILE_FALLBACK did NOT downgrade PC_HIGH!
        assertEquals("beach,sunset", loadedP1.aiLabels)
        assertTrue(loadedP1.isFavorite) // devA t=100 won over devB t=50

        val loadedP2 = db.mediaDao().getByFilePathLight(p2)!!
        assertEquals("MOBILE_FALLBACK", loadedP2.syncTier)
        assertEquals("mobile_fallback_ocr_p2", loadedP2.ocrText)

        val facesP1 = db.faceDao().getByFilePath(p1)
        assertEquals(1, facesP1.size)
        assertEquals(canonicalFaceKey, facesP1[0].faceKey)
        assertEquals("Alice", facesP1[0].personName)

        val embP1 = db.embeddingDao().getByFilePathInSpace(p1, spaceId)!!
        assertEquals("pc_scanner", embP1.providerId)
        assertEquals("PC_HIGH", embP1.syncTier)
        // CompactQuantizedVectorIndex was invalidated during sync so pcVec query finds p1 immediately!
        val searchHits = vectorIndex.search(spaceId, pcVec, topK = 5, minSimilarity = 0.5f).results
        assertEquals(listOf(p1), searchHits.map { it.filePath })

        assertEquals(1, db.videoSegmentEmbeddingDao().getByFilePathInSpace(v1, spaceId).size)
        assertNotNull(db.featureStoreDao().getByFilePathAndPlugin(v1, "video:timeline_markers"))

        // Verify ALBUM_MOVE cycle was rejected (alb-root still has parentId == null)
        val rootAlb = db.customAlbumDao().getAlbumByUuid("alb-root")!!
        val childAlb = db.customAlbumDao().getAlbumByUuid("alb-child")!!
        assertNull(rootAlb.parentId)
        assertEquals(rootAlb.albumId, childAlb.parentId)

        // Verify person tags & hide applied
        assertEquals(listOf("family"), db.faceClusterTagDao().getActiveForCluster("clu-alice").map { it.normalizedTag })
        assertEquals("HIDDEN", db.faceClusterDao().latestStatus("c2"))

        // Verify fast-path ~0.2s reconnect on unchanged manifest/patches/deltas
        db.libraryVolumeDao().setOnlineState(libId, false)
        db.mediaDao().setVolumeOnlineState(libId, false)
        val fastOutcome = engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(VolumeSyncOutcome.FastReconnected, fastOutcome)
        assertTrue(db.libraryVolumeDao().getById(libId)!!.isOnline)
    }

    @Test
    fun snapshotSeedsLwwClocks_soStaleUncompactedDeltasCannotOverwriteNewerSnapshotAlbumsOrTags() = runBlocking {
        val libId = "lib-lww-seed"
        val backend = InMemoryStorageBackend(libId, writableState = true)
        val snapshotDir = ".localalbum/snapshots/v_5000_0001"
        val shardsMap = linkedMapOf(
            "custom_albums" to listOf(
                JSONObject().apply {
                    put("albumUuid", "alb-seed-1")
                    put("name", "SnapshotAlbum")
                    put("createdAtMs", 1000L)
                    put("updatedAtMs", 5000L)
                    put("isDeleted", false)
                },
            ),
            "user_tags" to listOf(
                JSONObject().apply {
                    put("tagUuid", "tag-seed-1")
                    put("name", "SnapshotTag")
                    put("normalizedName", "snapshottag")
                    put("createdAtMs", 1000L)
                    put("updatedAtMs", 5000L)
                    put("isDeleted", false)
                },
            ),
        )
        val shardEntries = JSONArray()
        for ((tableName, rows) in shardsMap) {
            val bytes = rows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
            val relPath = "$snapshotDir/$tableName.ndjson"
            backend.putBytes(relPath, bytes)
            shardEntries.put(
                JSONObject().apply {
                    put("name", tableName)
                    put("relPath", relPath)
                    put("sha256", sha256Hex(bytes))
                    put("byteSize", bytes.size.toLong())
                    put("recordCount", rows.size)
                },
            )
        }
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_5000_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 5000L)
                put("shards", shardEntries)
            }.toString(),
        )
        // Stale uncompacted deltas at ts=1000 (< snapshot updatedAtMs=5000) try to rename/delete
        backend.putText(
            ".localalbum/deltas/stale-dev.ndjson",
            listOf(
                PortableDeltaCodec.albumUpsertOp("stale-1", "stale-dev", 1000L, "alb-seed-1", "StaleName", null, 0, null, 1000L),
                PortableDeltaCodec.albumDeleteOp("stale-2", "stale-dev", 1000L, "alb-seed-1"),
                PortableDeltaCodec.tagUpsertOp("stale-3", "stale-dev", 1000L, "tag-seed-1", "StaleTag", "staletag", null, false),
                PortableDeltaCodec.tagDeleteOp("stale-4", "stale-dev", 1000L, "tag-seed-1"),
            ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
        )

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "SeedTest",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
            ),
        )
        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = false,
        )
        val outcome = engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(VolumeSyncOutcome.Synced, outcome)

        val album = db.customAlbumDao().getAlbumByUuid("alb-seed-1")!!
        assertFalse("Stale delta delete must NOT win over newer snapshot album", album.isDeleted)
        assertEquals("SnapshotAlbum", album.name)

        val tag = db.userTagDao().getByUuid("tag-seed-1")!!
        assertFalse("Stale delta delete must NOT win over newer snapshot tag", tag.isDeleted)
        assertEquals("SnapshotTag", tag.name)
    }

    @Test
    fun liteEdition_mountSkipsAllAiTablesAndFields_whileSyncingAlbumsTagsAndCoreMedia() = runBlocking {
        val libId = "lib-lite"
        val backend = InMemoryStorageBackend(libId, writableState = true)
        val p1 = "ext://$libId/Photos/p1.jpg"
        val mk1 = MediaLocator.computeMediaKey(libId, "Photos/p1.jpg", 1000L, "4".repeat(64))
        val snapshotDir = ".localalbum/snapshots/v_2000_0001"
        val vecB64 = Base64.getEncoder().encodeToString(EmbeddingCodec.encodeQuantized(floatArrayOf(1f, 0f)))

        val shardsMap = linkedMapOf(
            "media" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("relativePath", "Photos/p1.jpg")
                    put("mediaKey", mk1)
                    put("fileSize", 1000L)
                    put("fingerprintHead", "4".repeat(64))
                    put("ocrText", "secret ocr text")
                    put("aiLabels", JSONArray(listOf("person", "indoor")))
                    put("mediaDomain", "photo")
                    put("sceneType", "indoor")
                    put("qualityScore", 0.95)
                    put("aigcPrompt", "prompt")
                    put("aigcModel", "sdxl")
                    put("faceClusterId", "c1")
                },
            ),
            "faces" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("faceKey", "f".repeat(64))
                    put("clusterUuid", "clu-1")
                    put("embedding", JSONArray(listOf(1.0, 0.0)))
                },
            ),
            "embeddings" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("spaceId", "sem:clip:v1")
                    put("dimension", 2)
                    put("embeddingB64", vecB64)
                },
            ),
            "video_segment_embeddings" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("spaceId", "sem:clip:v1")
                    put("segmentIndex", 0)
                    put("startMs", 0L)
                    put("endMs", 1000L)
                    put("dimension", 2)
                    put("embeddingB64", vecB64)
                },
            ),
            "feature_store" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("pluginId", "video:timeline_markers")
                    put("featureType", "timeline_markers")
                    put("dataJson", "[]")
                    put("schemaJson", "{}")
                },
            ),
            "analysis_state" to listOf(
                JSONObject().apply {
                    put("filePath", p1)
                    put("stageId", "core:face")
                    put("status", "done")
                },
            ),
            "face_cluster_meta" to listOf(
                JSONObject().apply {
                    put("clusterUuid", "clu-1")
                    put("clusterId", "c1")
                    put("personName", "Secret")
                },
            ),
            "face_cluster_tags" to listOf(
                JSONObject().apply {
                    put("clusterUuid", "clu-1")
                    put("tagName", "VIP")
                },
            ),
            "custom_albums" to listOf(
                JSONObject().apply {
                    put("albumUuid", "alb-lite-1")
                    put("name", "LiteAlbum")
                },
            ),
            "user_tags" to listOf(
                JSONObject().apply {
                    put("tagUuid", "tag-lite-1")
                    put("name", "LiteTag")
                },
            ),
        )

        val shardEntries = JSONArray()
        for ((tableName, rows) in shardsMap) {
            val bytes = rows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
            val relPath = "$snapshotDir/$tableName.ndjson"
            backend.putBytes(relPath, bytes)
            shardEntries.put(
                JSONObject().apply {
                    put("name", tableName)
                    put("relPath", relPath)
                    put("sha256", sha256Hex(bytes))
                    put("byteSize", bytes.size.toLong())
                    put("recordCount", rows.size)
                },
            )
        }
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_2000_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 2000L)
                put("shards", shardEntries)
            }.toString(),
        )

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "LiteT7", transportKind = LibraryVolumeEntity.TRANSPORT_SAF),
        )

        val liteEngine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = true,
        )
        val outcome = liteEngine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend)
        assertEquals(VolumeSyncOutcome.Synced, outcome)

        // Core media, albums, and tags synced
        val media = db.mediaDao().getByFilePathLight(p1)!!
        assertEquals("p1.jpg", media.fileName)
        assertNotNull(db.customAlbumDao().getAlbumByUuid("alb-lite-1"))
        assertNotNull(db.userTagDao().getByUuid("tag-lite-1"))

        // Strict lite gating: ZERO AI data imported
        assertNull(media.ocrText)
        assertNull(media.aiLabels)
        assertNull(media.mediaDomain)
        assertNull(media.sceneType)
        assertNull(media.aigcPrompt)
        assertNull(media.aigcModel)
        assertNull(media.faceClusterId)
        assertEquals(0f, media.qualityScore, 0.0001f)
        assertEquals(0, db.faceDao().getCount())
        assertEquals(0, db.embeddingDao().getCount())
        assertEquals(0, db.featureStoreDao().getAll().size)
        assertEquals(0, db.analysisStateDao().countAll())
        assertTrue(db.faceClusterTagDao().getActiveForCluster("clu-1").isEmpty())
    }

    @Test
    fun purgeExternalTrashItems_deniesReadOnlyMount_andDeletesSourceThumbsDeltaAndCoordinatorWhenWritable() = runBlocking {
        val libId = "lib-purge"
        val relPath = "Photos/trash_me.jpg"
        val extPath = "ext://$libId/$relPath"
        val mk = MediaLocator.computeMediaKey(libId, relPath, 512L, "5".repeat(64))
        val fk = "aa".repeat(32)
        val gridThumb = MediaLocator.thumbRelPath("grid", mk)
        val previewThumb = MediaLocator.thumbRelPath("preview", mk)
        val faceThumb = MediaLocator.thumbRelPath("faces", fk)

        val backend = InMemoryStorageBackend(libId, writableState = false)
        backend.putBytes(relPath, ByteArray(512) { 1 })
        backend.putBytes(gridThumb, byteArrayOf(1, 2, 3))
        backend.putBytes(previewThumb, byteArrayOf(4, 5, 6))
        backend.putBytes(faceThumb, byteArrayOf(7, 8, 9))
        registry.register(backend)

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = "PurgeVol",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                isOnline = true,
            ),
        )
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(
                    filePath = extPath,
                    fileName = "trash_me.jpg",
                    mediaType = MediaType.IMAGE,
                    capturedAtMs = 100L,
                    modifiedAtMs = 100L,
                    parentPath = "ext://$libId/Photos",
                    fileSize = 512L,
                    isTrashed = true,
                    deletedAtMs = 100L,
                    libraryId = libId,
                    relativePath = relPath,
                    mediaKey = mk,
                    isOnline = true,
                ),
            ),
        )
        db.faceDao().insertFace(
            FaceEntity(
                filePath = extPath,
                embedding = "1,0",
                boxLeft = 0.1f,
                boxTop = 0.1f,
                boxRight = 0.5f,
                boxBottom = 0.5f,
                faceKey = fk,
            ),
        )

        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
        )

        // 1. Fail-closed on read-only mount
        val roOutcome = engine.purgeExternalTrashItems(listOf(extPath))
        assertTrue(roOutcome is ExternalTrashPurgePort.PurgeOutcome.ReadOnlyDenied)
        assertEquals(listOf(extPath), (roOutcome as ExternalTrashPurgePort.PurgeOutcome.ReadOnlyDenied).deniedPaths)
        assertTrue(backend.exists(relPath))
        assertTrue(backend.exists(gridThumb))
        assertNotNull(db.mediaDao().getByFilePathLight(extPath))

        // 2. Writable mount deletes source, thumbs, appends PURGE delta, and purges Room via MediaDeletionCoordinator
        backend.writableState = true
        val rwOutcome = engine.purgeExternalTrashItems(listOf(extPath))
        assertTrue(rwOutcome is ExternalTrashPurgePort.PurgeOutcome.Completed)
        assertEquals(listOf(extPath), (rwOutcome as ExternalTrashPurgePort.PurgeOutcome.Completed).purgedPaths)
        assertFalse(backend.exists(relPath))
        assertFalse(backend.exists(gridThumb))
        assertFalse(backend.exists(previewThumb))
        assertFalse(backend.exists(faceThumb))
        assertNull(db.mediaDao().getByFilePathLight(extPath))
        assertEquals(0, db.faceDao().getCount())

        val deviceId = prefsStore.getOrCreateDeviceId()
        val deltaText = backend.files[".localalbum/deltas/$deviceId.ndjson"]!!.toString(StandardCharsets.UTF_8)
        val ops = PortableDeltaCodec.parseNdjson(deltaText)
        assertEquals(1, ops.size)
        assertEquals(PortableDeltaCodec.OP_PURGE, ops[0].opType)
        assertEquals(extPath, ops[0].payloadObject().getString("filePath"))
    }

    @Test
    fun smbWriteStreamAtomic_streamsWithoutBufferingAndRenamesAtomically() = runBlocking {
        val written = LinkedHashMap<String, ByteArray>()
        val renamed = mutableListOf<Pair<String, String>>()
        val closedStream = AtomicBoolean(false)

        val fakeSession = object : SmbShareSession {
            override val isConnected: Boolean = true
            override fun fileExists(shareRelPosix: String): Boolean = shareRelPosix in written
            override fun folderExists(shareRelPosix: String): Boolean = true
            override fun stat(shareRelPosix: String, normalizedRelPosix: String): StorageFileStat? = null
            override fun list(shareDirPosix: String, normalizedDirPosix: String): List<StorageEntry> = emptyList()
            override fun openInputStream(shareRelPosix: String): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader = throw NotImplementedError()
            override fun mkdirs(shareRelPosix: String) = Unit
            override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) {
                val out = ByteArrayOutputStream()
                writer(out)
                written[shareRelPosix] = out.toByteArray()
            }
            override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) {
                renamed += fromShareRelPosix to toShareRelPosix
                written[toShareRelPosix] = written.remove(fromShareRelPosix)!!
            }
            override fun appendLine(shareRelPosix: String, line: String) = Unit
            override fun deleteFile(shareRelPosix: String): Boolean = written.remove(shareRelPosix) != null
            override fun probeWritable(probeShareRelPosix: String): Boolean = true
            override fun close() = Unit
        }
        val pool = SmbConnectionPool(
            config = SmbPoolConfig(),
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession = fakeSession
            },
        )
        val volume = LibraryVolumeEntity(
            libraryId = "lib-smb-stream",
            alias = "SMB",
            transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
            smbHost = "192.168.1.50",
            smbShare = "Share",
        )
        val smbBackend = SmbStorageBackend(volume, pool)
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        smbBackend.writeStreamAtomic("Archive/big_video.mp4") {
            object : ByteArrayInputStream(payload) {
                override fun close() {
                    closedStream.set(true)
                    super.close()
                }
            }
        }
        assertTrue(closedStream.get())
        assertEquals(1, renamed.size)
        assertEquals("Archive/big_video.mp4", renamed[0].second)
        assertTrue(payload.contentEquals(written["Archive/big_video.mp4"]))
        pool.close()
    }

    @Test
    fun staleAlbumMoveDelta_olderThanSnapshotUpdatedAtMs_cannotOverwriteParentId() = runBlocking {
        val libId = "lib-stale-move"
        val backend = InMemoryStorageBackend(libId, writableState = true)
        val snapshotDir = ".localalbum/snapshots/v_5000_0001"
        val albumRows = listOf(
            JSONObject().apply {
                put("albumUuid", "alb-parent")
                put("parentUuid", JSONObject.NULL)
                put("name", "Parent")
                put("createdAtMs", 1000L)
                put("updatedAtMs", 5000L)
                put("isDeleted", false)
            },
            JSONObject().apply {
                put("albumUuid", "alb-child")
                put("parentUuid", "alb-parent")
                put("name", "Child")
                put("createdAtMs", 1000L)
                put("updatedAtMs", 5000L)
                put("isDeleted", false)
            },
        )
        val bytes = albumRows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
        val relPath = "$snapshotDir/custom_albums.ndjson"
        backend.putBytes(relPath, bytes)
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_5000_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 5000L)
                put(
                    "shards",
                    JSONArray().put(
                        JSONObject().apply {
                            put("name", "custom_albums")
                            put("relPath", relPath)
                            put("sha256", sha256Hex(bytes))
                            put("byteSize", bytes.size.toLong())
                            put("recordCount", albumRows.size)
                        },
                    ),
                )
            }.toString(),
        )
        // Stale OP_ALBUM_MOVE at ts=1000 (< snapshot updatedAtMs=5000) attempts to detach alb-child
        backend.putText(
            ".localalbum/deltas/stale-move-dev.ndjson",
            PortableDeltaCodec.encodeOp(
                PortableDeltaCodec.albumMoveOp("move-stale-1", "stale-move-dev", 1000L, "alb-child", null),
            ) + "\n",
        )

        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "MoveSeed", transportKind = LibraryVolumeEntity.TRANSPORT_SMB),
        )
        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = false,
        )
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        val parentAlb = db.customAlbumDao().getAlbumByUuid("alb-parent")!!
        val childAlb = db.customAlbumDao().getAlbumByUuid("alb-child")!!
        assertEquals(
            "Stale OP_ALBUM_MOVE (ts=1000) must NOT overwrite snapshot parentId (updatedAtMs=5000)",
            parentAlb.albumId,
            childAlb.parentId,
        )
    }

    @Test
    fun subsequentMountWithUnchangedSnapshot_rejectsStaleDeltasOlderThanRoomUpdatedAtMs() = runBlocking {
        val libId = "lib-mount2-lww"
        val backend = InMemoryStorageBackend(libId, writableState = true)
        val snapshotDir = ".localalbum/snapshots/v_5000_0001"
        val shardsMap = linkedMapOf(
            "custom_albums" to listOf(
                JSONObject().apply {
                    put("albumUuid", "alb-keep")
                    put("parentUuid", JSONObject.NULL)
                    put("name", "KeepAlbum")
                    put("createdAtMs", 1000L)
                    put("updatedAtMs", 5000L)
                    put("isDeleted", false)
                },
            ),
            "user_tags" to listOf(
                JSONObject().apply {
                    put("tagUuid", "tag-keep")
                    put("name", "KeepTag")
                    put("normalizedName", "keeptag")
                    put("createdAtMs", 1000L)
                    put("updatedAtMs", 5000L)
                    put("isDeleted", false)
                },
            ),
        )
        val shardEntries = JSONArray()
        for ((tableName, rows) in shardsMap) {
            val bytes = rows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
            val relPath = "$snapshotDir/$tableName.ndjson"
            backend.putBytes(relPath, bytes)
            shardEntries.put(
                JSONObject().apply {
                    put("name", tableName)
                    put("relPath", relPath)
                    put("sha256", sha256Hex(bytes))
                    put("byteSize", bytes.size.toLong())
                    put("recordCount", rows.size)
                },
            )
        }
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_5000_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 5000L)
                put("shards", shardEntries)
            }.toString(),
        )
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "Mount2Lww", transportKind = LibraryVolumeEntity.TRANSPORT_SMB),
        )
        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = false,
        )

        // Mount #1 applies snapshot at updatedAtMs=5000
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        // Mount #2: snapshot unchanged (snapshotTables == null), new stale delta file arrives with ts=1000
        backend.putText(
            ".localalbum/deltas/late-stale-dev.ndjson",
            listOf(
                PortableDeltaCodec.albumDeleteOp("late-1", "late-stale-dev", 1000L, "alb-keep"),
                PortableDeltaCodec.albumUpsertOp("late-2", "late-stale-dev", 1000L, "alb-keep", "StaleOverwrite", null, 0, null, 1000L),
                PortableDeltaCodec.tagDeleteOp("late-3", "late-stale-dev", 1000L, "tag-keep"),
                PortableDeltaCodec.tagUpsertOp("late-4", "late-stale-dev", 1000L, "tag-keep", "StaleTag", "staletag", null, false),
            ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
        )
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        val albAfter = db.customAlbumDao().getAlbumByUuid("alb-keep")!!
        assertFalse("Mount #2 stale delta must NOT delete newer Room album", albAfter.isDeleted)
        assertEquals("KeepAlbum", albAfter.name)
        assertEquals(5000L, albAfter.updatedAtMs)

        val tagAfter = db.userTagDao().getByUuid("tag-keep")!!
        assertFalse("Mount #2 stale delta must NOT delete newer Room tag", tagAfter.isDeleted)
        assertEquals("KeepTag", tagAfter.name)
        assertEquals(5000L, tagAfter.updatedAtMs)
    }

    @Test
    fun snapshotApplyTableSet_parentChildSwapOrderedChildBeforeParent_succeedsWithoutFalseCycle() = runBlocking {
        val libId = "lib-swap-cycle"
        val a2Id = db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(
                parentId = null,
                name = "A2",
                createdAtMs = 10L,
                updatedAtMs = 100L,
                albumUuid = "alb-swap-2",
            ),
        )
        db.customAlbumDao().insertAlbum(
            CustomAlbumEntity(
                parentId = a2Id,
                name = "A1",
                createdAtMs = 10L,
                updatedAtMs = 100L,
                albumUuid = "alb-swap-1",
            ),
        )

        val backend = InMemoryStorageBackend(libId, writableState = true)
        val snapshotDir = ".localalbum/snapshots/v_200_0001"
        val rows = listOf(
            JSONObject().apply {
                put("albumUuid", "alb-swap-2")
                put("parentUuid", "alb-swap-1")
                put("name", "A2")
                put("createdAtMs", 10L)
                put("updatedAtMs", 200L)
                put("isDeleted", false)
            },
            JSONObject().apply {
                put("albumUuid", "alb-swap-1")
                put("parentUuid", JSONObject.NULL)
                put("name", "A1")
                put("createdAtMs", 10L)
                put("updatedAtMs", 200L)
                put("isDeleted", false)
            },
        )
        val bytes = rows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
        val relPath = "$snapshotDir/custom_albums.ndjson"
        backend.putBytes(relPath, bytes)
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_200_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 200L)
                put(
                    "shards",
                    JSONArray().put(
                        JSONObject().apply {
                            put("name", "custom_albums")
                            put("relPath", relPath)
                            put("sha256", sha256Hex(bytes))
                            put("byteSize", bytes.size.toLong())
                            put("recordCount", rows.size)
                        },
                    ),
                )
            }.toString(),
        )
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "SwapSync", transportKind = LibraryVolumeEntity.TRANSPORT_SMB),
        )
        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = false,
        )
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        val postA1 = db.customAlbumDao().getAlbumByUuid("alb-swap-1")!!
        val postA2 = db.customAlbumDao().getAlbumByUuid("alb-swap-2")!!
        assertNull(postA1.parentId)
        assertEquals(postA1.albumId, postA2.parentId)
    }

    @Test
    fun applyTableSet_activeTagRenameCollision_preservesNewerConflict_andMigratesWhenIncomingWins() = runBlocking {
        // Case 1: Phone B has tag-1 (Alpha, ts=100) and newer active tag-2 (Beta, ts=500) attached to photoB.
        // Snapshot tries to rename tag-1 -> Beta at ts=200 (< 500) -> tag-2 and its refs must survive intact.
        val libId = "lib-snap-tag-coll"
        val photoA = "ext://$libId/Photos/a.jpg"
        val photoB = "ext://$libId/Photos/b.jpg"
        val mkA = MediaLocator.computeMediaKey(libId, "Photos/a.jpg", 100L, "a".repeat(64))
        val mkB = MediaLocator.computeMediaKey(libId, "Photos/b.jpg", 200L, "b".repeat(64))
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(photoA, "a.jpg", MediaType.IMAGE, 100L, 100L, parentPath = "ext://$libId/Photos", fileSize = 100L, libraryId = libId, relativePath = "Photos/a.jpg", mediaKey = mkA, isOnline = true),
                MediaEntity(photoB, "b.jpg", MediaType.IMAGE, 200L, 200L, parentPath = "ext://$libId/Photos", fileSize = 200L, libraryId = libId, relativePath = "Photos/b.jpg", mediaKey = mkB, isOnline = true),
            ),
        )
        val t1Id = db.userTagDao().insertTag(
            UserTagEntity(name = "Alpha", normalizedName = "alpha", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-1"),
        )
        val t2Id = db.userTagDao().insertTag(
            UserTagEntity(name = "Beta", normalizedName = "beta", createdAtMs = 20L, updatedAtMs = 500L, tagUuid = "tag-2"),
        )
        db.userTagDao().insertRefs(
            listOf(
                MediaTagRefEntity(photoA, t1Id, 100L),
                MediaTagRefEntity(photoB, t2Id, 500L),
            ),
        )

        val backend = InMemoryStorageBackend(libId, writableState = true)
        fun writeSnapshot(version: String, snapshotRows: List<JSONObject>) {
            val snapshotDir = ".localalbum/snapshots/$version"
            val tagBytes = snapshotRows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
            val mediaRows = listOf(
                JSONObject().apply {
                    put("filePath", photoA); put("relativePath", "Photos/a.jpg"); put("mediaKey", mkA)
                    put("fileSize", 100L); put("fingerprintHead", "a".repeat(64)); put("syncTier", "PC_HIGH")
                },
                JSONObject().apply {
                    put("filePath", photoB); put("relativePath", "Photos/b.jpg"); put("mediaKey", mkB)
                    put("fileSize", 200L); put("fingerprintHead", "b".repeat(64)); put("syncTier", "PC_HIGH")
                },
            )
            val mediaBytes = mediaRows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
            backend.putBytes("$snapshotDir/media.ndjson", mediaBytes)
            backend.putBytes("$snapshotDir/user_tags.ndjson", tagBytes)
            backend.putText(
                VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
                JSONObject().apply {
                    put("libraryId", libId)
                    put("snapshotVersion", version)
                    put("snapshotDir", snapshotDir)
                    put("createdAtMs", 1000L)
                    put(
                        "shards",
                        JSONArray().apply {
                            put(JSONObject().apply {
                                put("name", "media"); put("relPath", "$snapshotDir/media.ndjson")
                                put("sha256", sha256Hex(mediaBytes)); put("byteSize", mediaBytes.size.toLong()); put("recordCount", 2)
                            })
                            put(JSONObject().apply {
                                put("name", "user_tags"); put("relPath", "$snapshotDir/user_tags.ndjson")
                                put("sha256", sha256Hex(tagBytes)); put("byteSize", tagBytes.size.toLong()); put("recordCount", snapshotRows.size)
                            })
                        },
                    )
                }.toString(),
            )
        }

        writeSnapshot(
            "v_200_0001",
            listOf(
                JSONObject().apply {
                    put("tagUuid", "tag-1"); put("name", "Beta"); put("normalizedName", "beta")
                    put("createdAtMs", 10L); put("updatedAtMs", 200L); put("isDeleted", false)
                },
            ),
        )
        db.libraryVolumeDao().upsert(LibraryVolumeEntity(libraryId = libId, alias = "TagColl", transportKind = LibraryVolumeEntity.TRANSPORT_SMB))
        val engine = PortableSnapshotSyncEngine(db, registry, coordinator, prefsStore, isLite = false)
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        val postT2 = db.userTagDao().getByUuid("tag-2")
        assertNotNull("Newer active tag-2 must NOT be deleted on snapshot collision", postT2)
        assertFalse(postT2!!.isDeleted)
        assertEquals("beta", postT2.normalizedName)
        assertEquals(listOf("Beta"), db.userTagDao().getTagNamesByFilePaths(listOf(photoB)).map { it.tagName })

        // Case 2: Newer snapshot renames tag-1 -> Beta at ts=700 (> tag-2's ts=500) -> refs migrate cleanly from tag-2 -> tag-1
        writeSnapshot(
            "v_700_0002",
            listOf(
                JSONObject().apply {
                    put("tagUuid", "tag-1"); put("name", "Beta"); put("normalizedName", "beta")
                    put("createdAtMs", 10L); put("updatedAtMs", 700L); put("isDeleted", false)
                },
            ),
        )
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        val winner = db.userTagDao().getByNormalizedName("beta")!!
        assertEquals("tag-1", winner.tagUuid)
        val pairs = db.userTagDao().getTagPairsForFiles(listOf(photoA, photoB))
        assertEquals(2, pairs.size)
        assertTrue(pairs.all { it.tagId == winner.tagId })
        assertEquals(listOf("Beta"), db.userTagDao().getTagNamesByFilePaths(listOf(photoB)).map { it.tagName })
    }

    @Test
    fun deltaTagUpsert_activeTagRenameCollision_neverThrowsConstraint2067_andRespectsLww() = runBlocking {
        val libId = "lib-delta-tag-coll"
        val photoA = "ext://$libId/Photos/da.jpg"
        val photoB = "ext://$libId/Photos/db.jpg"
        val mkA = MediaLocator.computeMediaKey(libId, "Photos/da.jpg", 100L, "c".repeat(64))
        val mkB = MediaLocator.computeMediaKey(libId, "Photos/db.jpg", 200L, "d".repeat(64))
        db.mediaDao().insertAll(
            listOf(
                MediaEntity(photoA, "da.jpg", MediaType.IMAGE, 100L, 100L, parentPath = "ext://$libId/Photos", fileSize = 100L, libraryId = libId, relativePath = "Photos/da.jpg", mediaKey = mkA, isOnline = true),
                MediaEntity(photoB, "db.jpg", MediaType.IMAGE, 200L, 200L, parentPath = "ext://$libId/Photos", fileSize = 200L, libraryId = libId, relativePath = "Photos/db.jpg", mediaKey = mkB, isOnline = true),
            ),
        )
        val t1Id = db.userTagDao().insertTag(
            UserTagEntity(name = "Alpha", normalizedName = "alpha", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-1"),
        )
        val t2Id = db.userTagDao().insertTag(
            UserTagEntity(name = "Beta", normalizedName = "beta", createdAtMs = 20L, updatedAtMs = 500L, tagUuid = "tag-2"),
        )
        db.userTagDao().insertRefs(
            listOf(
                MediaTagRefEntity(photoA, t1Id, 100L),
                MediaTagRefEntity(photoB, t2Id, 500L),
            ),
        )

        val backend = InMemoryStorageBackend(libId, writableState = true)
        val snapshotDir = ".localalbum/snapshots/v_500_0001"
        val mediaRows = listOf(
            JSONObject().apply {
                put("filePath", photoA); put("relativePath", "Photos/da.jpg"); put("mediaKey", mkA)
                put("fileSize", 100L); put("fingerprintHead", "c".repeat(64)); put("syncTier", "PC_HIGH")
            },
            JSONObject().apply {
                put("filePath", photoB); put("relativePath", "Photos/db.jpg"); put("mediaKey", mkB)
                put("fileSize", 200L); put("fingerprintHead", "d".repeat(64)); put("syncTier", "PC_HIGH")
            },
        )
        val mediaBytes = mediaRows.joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
        backend.putBytes("$snapshotDir/media.ndjson", mediaBytes)
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_500_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 500L)
                put(
                    "shards",
                    JSONArray().put(
                        JSONObject().apply {
                            put("name", "media"); put("relPath", "$snapshotDir/media.ndjson")
                            put("sha256", sha256Hex(mediaBytes)); put("byteSize", mediaBytes.size.toLong()); put("recordCount", 2)
                        },
                    ),
                )
            }.toString(),
        )
        // Stale-against-conflict delta (ts=200 < tag-2 ts=500) renames tag-1 -> Beta
        backend.putText(
            ".localalbum/deltas/devA.ndjson",
            PortableDeltaCodec.encodeOp(
                PortableDeltaCodec.tagUpsertOp("op-stale-rename", "devA", 200L, "tag-1", "Beta", "beta", null, false),
            ) + "\n",
        )

        db.libraryVolumeDao().upsert(LibraryVolumeEntity(libraryId = libId, alias = "DeltaColl", transportKind = LibraryVolumeEntity.TRANSPORT_SMB))
        val engine = PortableSnapshotSyncEngine(db, registry, coordinator, prefsStore, isLite = false)

        // Must return Synced (NOT Failed with SQLiteConstraintException 2067!) and preserve tag-2 + refs
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))
        val postT2 = db.userTagDao().getByUuid("tag-2")
        assertNotNull(postT2)
        assertFalse(postT2!!.isDeleted)
        assertEquals("beta", postT2.normalizedName)
        assertEquals(listOf("Alpha"), db.userTagDao().getTagNamesByFilePaths(listOf(photoA)).map { it.tagName })
        assertEquals(listOf("Beta"), db.userTagDao().getTagNamesByFilePaths(listOf(photoB)).map { it.tagName })

        // Now newer delta (ts=900 > 500) renames tag-1 -> Beta -> must succeed and migrate tag-2's refs to tag-1
        backend.putText(
            ".localalbum/deltas/devB.ndjson",
            PortableDeltaCodec.encodeOp(
                PortableDeltaCodec.tagUpsertOp("op-newer-rename", "devB", 900L, "tag-1", "Beta", "beta", null, false),
            ) + "\n",
        )
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))
        val winner = db.userTagDao().getByNormalizedName("beta")!!
        assertEquals("tag-1", winner.tagUuid)
        val pairs = db.userTagDao().getTagPairsForFiles(listOf(photoA, photoB))
        assertEquals(2, pairs.size)
        assertTrue(pairs.all { it.tagId == winner.tagId })
        assertEquals(listOf("Beta"), db.userTagDao().getTagNamesByFilePaths(listOf(photoB)).map { it.tagName })
    }

    @Test
    fun deltaTagUpsert_distinctUuidCollidingActive_thenExistingRenamed_preservesBothTagsDistinctly() = runBlocking {
        val libId = "lib-delta-no-hijack-rename"
        db.userTagDao().insertTag(
            UserTagEntity(name = "Beta", normalizedName = "beta", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-2"),
        )
        val backend = InMemoryStorageBackend(libId, writableState = true)
        backend.putText(
            ".localalbum/deltas/devA.ndjson",
            listOf(
                PortableDeltaCodec.tagUpsertOp("op-1", "devA", 200L, "tag-3", "Beta", "beta", null, false),
                PortableDeltaCodec.tagUpsertOp("op-2", "devA", 300L, "tag-2", "Gamma", "gamma", null, false),
            ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
        )
        db.libraryVolumeDao().upsert(LibraryVolumeEntity(libraryId = libId, alias = "NoHijackRename", transportKind = LibraryVolumeEntity.TRANSPORT_SMB))
        val engine = PortableSnapshotSyncEngine(db, registry, coordinator, prefsStore, isLite = false)
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        val tag3 = db.userTagDao().getByUuid("tag-3")
        val tag2 = db.userTagDao().getByUuid("tag-2")
        assertNotNull("tag-3 (Beta) must not be destroyed by tag-2 rename", tag3)
        assertNotNull("tag-2 (Gamma) must exist distinctly", tag2)
        assertFalse(tag3!!.isDeleted)
        assertFalse(tag2!!.isDeleted)
        assertEquals("Beta", tag3.name)
        assertEquals("Gamma", tag2.name)
        assertTrue(tag3.tagId != tag2.tagId)
    }

    @Test
    fun deltaTagUpsert_distinctUuidCollidingTombstone_thenOldResurrected_preservesBothTagsDistinctly() = runBlocking {
        val libId = "lib-delta-tombstone-resurrect"
        db.userTagDao().insertTag(
            UserTagEntity(name = "Alpha", normalizedName = "alpha", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-old", isDeleted = true),
        )
        val backend = InMemoryStorageBackend(libId, writableState = true)
        backend.putText(
            ".localalbum/deltas/devA.ndjson",
            listOf(
                PortableDeltaCodec.tagUpsertOp("op-1", "devA", 200L, "tag-new", "Alpha", "alpha", null, false),
                PortableDeltaCodec.tagUpsertOp("op-2", "devA", 300L, "tag-old", "Beta", "beta", null, false),
            ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
        )
        db.libraryVolumeDao().upsert(LibraryVolumeEntity(libraryId = libId, alias = "TombResurrect", transportKind = LibraryVolumeEntity.TRANSPORT_SMB))
        val engine = PortableSnapshotSyncEngine(db, registry, coordinator, prefsStore, isLite = false)
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        val tagNew = db.userTagDao().getByUuid("tag-new")
        val tagOld = db.userTagDao().getByUuid("tag-old")
        assertNotNull("tag-new (Alpha) must not be destroyed by tag-old resurrection", tagNew)
        assertNotNull("tag-old (Beta) must exist distinctly", tagOld)
        assertFalse(tagNew!!.isDeleted)
        assertFalse(tagOld!!.isDeleted)
        assertEquals("Alpha", tagNew.name)
        assertEquals("Beta", tagOld.name)
        assertTrue(tagNew.tagId != tagOld.tagId)
    }

    @Test
    fun deltaTagUpsert_distinctUuidCollidingActive_thenNewTagDeleted_neverHijacksOrWipesExistingTagRow() = runBlocking {
        // Case A: existing tag-2 (ts=500) beats incoming tag-3 (ts=200); subsequent OP_TAG_DELETE(tag-3, ts=300) must NOT delete tag-2 or its refs
        val libA = "lib-delta-del-loser"
        val p1 = "ext://$libA/Photos/p1.jpg"
        val mk1 = MediaLocator.computeMediaKey(libA, "Photos/p1.jpg", 100L, "e".repeat(64))
        db.mediaDao().insertAll(
            listOf(MediaEntity(p1, "p1.jpg", MediaType.IMAGE, 100L, 100L, parentPath = "ext://$libA/Photos", fileSize = 100L, libraryId = libA, relativePath = "Photos/p1.jpg", mediaKey = mk1, isOnline = true)),
        )
        val t2IdA = db.userTagDao().insertTag(
            UserTagEntity(name = "Beta", normalizedName = "beta", createdAtMs = 10L, updatedAtMs = 500L, tagUuid = "tag-2"),
        )
        db.userTagDao().insertRefs(listOf(MediaTagRefEntity(p1, t2IdA, 500L)))

        val backendA = InMemoryStorageBackend(libA, writableState = true)
        backendA.putText(
            ".localalbum/deltas/devA.ndjson",
            listOf(
                PortableDeltaCodec.tagUpsertOp("op-1", "devA", 200L, "tag-3", "Beta", "beta", null, false),
                PortableDeltaCodec.tagDeleteOp("op-2", "devA", 300L, "tag-3"),
            ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
        )
        db.libraryVolumeDao().upsert(LibraryVolumeEntity(libraryId = libA, alias = "DelLoser", transportKind = LibraryVolumeEntity.TRANSPORT_SMB))
        val engine = PortableSnapshotSyncEngine(db, registry, coordinator, prefsStore, isLite = false)
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libA)!!, backendA))

        val postT2A = db.userTagDao().getByUuid("tag-2")!!
        assertFalse("Winning tag-2 must remain active", postT2A.isDeleted)
        assertEquals("Beta", postT2A.name)
        assertEquals(listOf("Beta"), db.userTagDao().getTagNamesByFilePaths(listOf(p1)).map { it.tagName })

        // Case B: incoming tag-3 (ts=200) beats existing tag-2 (ts=100); subsequent OP_TAG_DELETE(tag-3, ts=300) deletes only tag-3's own row,
        // leaving tag-2 intact under its own separate tagId row (never hijacked by tag-3)
        val freshDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        try {
            val libB = "lib-delta-del-winner"
            val t2IdB = freshDb.userTagDao().insertTag(
                UserTagEntity(name = "Beta", normalizedName = "beta", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-2"),
            )
            val backendB = InMemoryStorageBackend(libB, writableState = true)
            backendB.putText(
                ".localalbum/deltas/devA.ndjson",
                listOf(
                    PortableDeltaCodec.tagUpsertOp("op-1", "devA", 200L, "tag-3", "Beta", "beta", null, false),
                    PortableDeltaCodec.tagDeleteOp("op-2", "devA", 300L, "tag-3"),
                ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
            )
            freshDb.libraryVolumeDao().upsert(LibraryVolumeEntity(libraryId = libB, alias = "DelWinner", transportKind = LibraryVolumeEntity.TRANSPORT_SMB))
            val freshEngine = PortableSnapshotSyncEngine(freshDb, StorageBackendRegistry(), MediaDeletionCoordinator(freshDb, "full"), prefsStore, isLite = false)
            assertEquals(VolumeSyncOutcome.Synced, freshEngine.mountAndSync(freshDb.libraryVolumeDao().getById(libB)!!, backendB))

            val postT2B = freshDb.userTagDao().getByUuid("tag-2")
            val postT3B = freshDb.userTagDao().getByUuid("tag-3")
            assertNotNull("tag-2 must keep its own separate tagId row", postT2B)
            assertNotNull("tag-3 must have its own deleted tagId row", postT3B)
            assertEquals(t2IdB, postT2B!!.tagId)
            assertTrue("tag-3 and tag-2 must not share tagId", postT3B!!.tagId != postT2B.tagId)
            assertTrue(postT3B.isDeleted)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun deltaAndSnapshot_equalTimestampTieBreak_isDeterministicAndOrderIndependent() = runBlocking {
        // 1. OP_TAG_UPSERT at equal (ts=500, devA): tag-z must beat tag-a even when tag-a arrives after tag-z
        val libDelta = "lib-delta-eq-ts"
        val backendDelta = InMemoryStorageBackend(libDelta, writableState = true)
        backendDelta.putText(
            ".localalbum/deltas/devA.ndjson",
            listOf(
                PortableDeltaCodec.tagUpsertOp("op-1", "devA", 500L, "tag-z", "Beta", "beta", null, false),
                PortableDeltaCodec.tagUpsertOp("op-2", "devA", 500L, "tag-a", "Beta", "beta", null, false),
            ).joinToString("") { PortableDeltaCodec.encodeOp(it) + "\n" },
        )
        db.libraryVolumeDao().upsert(LibraryVolumeEntity(libraryId = libDelta, alias = "EqDelta", transportKind = LibraryVolumeEntity.TRANSPORT_SMB))
        val engine = PortableSnapshotSyncEngine(db, registry, coordinator, prefsStore, isLite = false)
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libDelta)!!, backendDelta))
        assertEquals("tag-z", db.userTagDao().getByNormalizedName("beta")!!.tagUuid)

        // 2. applyTableSet parity: tag-3 (Beta, ts=200) before tag-2 (Gamma, ts=300), plus equal-ts tag-1 vs tag-2 in both orders
        suspend fun runSnapshotOrder(tag1First: Boolean): Pair<String, Boolean> {
            val freshDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
                .setQueryExecutor(Runnable::run)
                .setTransactionExecutor(Runnable::run)
                .allowMainThreadQueries()
                .build()
            try {
                freshDb.userTagDao().insertTag(UserTagEntity(name = "Alpha", normalizedName = "alpha", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-1"))
                freshDb.userTagDao().insertTag(UserTagEntity(name = "OldBeta", normalizedName = "oldbeta", createdAtMs = 10L, updatedAtMs = 100L, tagUuid = "tag-existing"))
                val libSnap = "lib-snap-eq-ts-$tag1First"
                val backend = InMemoryStorageBackend(libSnap, writableState = true)
                val snapshotDir = ".localalbum/snapshots/v_600_0001"
                val eqRows = if (tag1First) {
                    listOf(
                        JSONObject().apply { put("tagUuid", "tag-1"); put("name", "Beta"); put("normalizedName", "beta"); put("createdAtMs", 10L); put("updatedAtMs", 600L); put("isDeleted", false) },
                        JSONObject().apply { put("tagUuid", "tag-2"); put("name", "Beta"); put("normalizedName", "beta"); put("createdAtMs", 20L); put("updatedAtMs", 600L); put("isDeleted", false) },
                    )
                } else {
                    listOf(
                        JSONObject().apply { put("tagUuid", "tag-2"); put("name", "Beta"); put("normalizedName", "beta"); put("createdAtMs", 20L); put("updatedAtMs", 600L); put("isDeleted", false) },
                        JSONObject().apply { put("tagUuid", "tag-1"); put("name", "Beta"); put("normalizedName", "beta"); put("createdAtMs", 10L); put("updatedAtMs", 600L); put("isDeleted", false) },
                    )
                }
                val extraRows = listOf(
                    JSONObject().apply { put("tagUuid", "tag-new3"); put("name", "OldBeta"); put("normalizedName", "oldbeta"); put("createdAtMs", 200L); put("updatedAtMs", 200L); put("isDeleted", false) },
                    JSONObject().apply { put("tagUuid", "tag-existing"); put("name", "Gamma"); put("normalizedName", "gamma"); put("createdAtMs", 10L); put("updatedAtMs", 300L); put("isDeleted", false) },
                )
                val allTagBytes = (eqRows + extraRows).joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)
                backend.putBytes("$snapshotDir/user_tags.ndjson", allTagBytes)
                backend.putText(
                    VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
                    JSONObject().apply {
                        put("libraryId", libSnap)
                        put("snapshotVersion", "v_600_0001")
                        put("snapshotDir", snapshotDir)
                        put("createdAtMs", 600L)
                        put(
                            "shards",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("name", "user_tags"); put("relPath", "$snapshotDir/user_tags.ndjson")
                                    put("sha256", sha256Hex(allTagBytes)); put("byteSize", allTagBytes.size.toLong()); put("recordCount", eqRows.size + extraRows.size)
                                },
                            ),
                        )
                    }.toString(),
                )
                freshDb.libraryVolumeDao().upsert(LibraryVolumeEntity(libraryId = libSnap, alias = "SnapEq", transportKind = LibraryVolumeEntity.TRANSPORT_SMB))
                val freshEngine = PortableSnapshotSyncEngine(freshDb, StorageBackendRegistry(), MediaDeletionCoordinator(freshDb, "full"), prefsStore, isLite = false)
                assertEquals(VolumeSyncOutcome.Synced, freshEngine.mountAndSync(freshDb.libraryVolumeDao().getById(libSnap)!!, backend))
                val eqWinner = freshDb.userTagDao().getByNormalizedName("beta")!!.tagUuid
                val bothDistinct = freshDb.userTagDao().getByUuid("tag-new3")?.name == "OldBeta" &&
                    freshDb.userTagDao().getByUuid("tag-existing")?.name == "Gamma"
                return eqWinner to bothDistinct
            } finally {
                freshDb.close()
            }
        }

        assertEquals("tag-2" to true, runSnapshotOrder(tag1First = true))
        assertEquals("tag-2" to true, runSnapshotOrder(tag1First = false))
    }

    @Test
    fun `streaming multi-shard snapshot compacts float32 to sq8 preserves multi-batch faces and applies tombstones listed last`() = runBlocking {
        val libId = "lib-stream-sq8"
        val backend = InMemoryStorageBackend(libId, writableState = false)
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "BigDisk", transportKind = LibraryVolumeEntity.TRANSPORT_SMB),
        )
        val snapshotDir = ".localalbum/snapshots/v_700_0001"
        val spaceId = "sem:stream_space_fp32"
        val photo1 = MediaLocator.toExternalPath(libId, "DCIM/p1.jpg")
        val photoTombstoned = MediaLocator.toExternalPath(libId, "DCIM/deleted.jpg")
        val vid1 = MediaLocator.toExternalPath(libId, "DCIM/v1.mp4")

        val mediaShard1 = JSONObject().apply {
            put("filePath", photo1); put("fileName", "p1.jpg"); put("relativePath", "DCIM/p1.jpg")
            put("mediaType", "IMAGE"); put("mediaKey", "mk-p1"); put("syncTier", "PC_HIGH")
        }.toString() + "\n"
        val mediaShard2 = listOf(
            JSONObject().apply {
                put("filePath", photoTombstoned); put("fileName", "deleted.jpg"); put("relativePath", "DCIM/deleted.jpg")
                put("mediaType", "IMAGE"); put("mediaKey", "mk-del"); put("syncTier", "PC_HIGH")
            },
            JSONObject().apply {
                put("filePath", vid1); put("fileName", "v1.mp4"); put("relativePath", "DCIM/v1.mp4")
                put("mediaType", "VIDEO"); put("mediaKey", "mk-v1"); put("syncTier", "PC_HIGH")
            },
        ).joinToString("") { it.toString() + "\n" }

        val facesShard1 = JSONObject().apply {
            put("filePath", photo1); put("mediaKey", "mk-p1"); put("faceKey", "fk-1")
            put("clusterUuid", "clu-a"); put("personName", "Alice"); put("boxLeft", 0.1); put("boxTop", 0.1)
            put("boxRight", 0.3); put("boxBottom", 0.3); put("embedding", "0.1,0.2"); put("syncTier", "PC_HIGH")
        }.toString() + "\n"
        val facesShard2 = JSONObject().apply {
            put("filePath", photo1); put("mediaKey", "mk-p1"); put("faceKey", "fk-2")
            put("clusterUuid", "clu-b"); put("personName", "Bob"); put("boxLeft", 0.5); put("boxTop", 0.1)
            put("boxRight", 0.7); put("boxBottom", 0.3); put("embedding", "0.3,0.4"); put("syncTier", "PC_HIGH")
        }.toString() + "\n"

        // Raw float32-le embeddingB64 with NO redundant vector array
        val photoFp32B64 = Base64.getEncoder().encodeToString(EmbeddingCodec.encode(floatArrayOf(0.95f, 0.312f, 0f, 0f)))
        val embShard1 = JSONObject().apply {
            put("filePath", photo1); put("mediaKey", "mk-p1"); put("spaceId", spaceId)
            put("providerId", "pc"); put("modelId", "xlmr"); put("modelVersion", 1); put("dimension", 4)
            put("codecId", EmbeddingCodec.CODEC_ID); put("embeddingB64", photoFp32B64); put("syncTier", "PC_HIGH")
        }.toString() + "\n"

        val seg0B64 = Base64.getEncoder().encodeToString(EmbeddingCodec.encode(floatArrayOf(0.1f, 0.995f, 0f, 0f)))
        val seg1B64 = Base64.getEncoder().encodeToString(EmbeddingCodec.encode(floatArrayOf(0.99f, 0.141f, 0f, 0f)))
        val segShard1 = JSONObject().apply {
            put("filePath", vid1); put("mediaKey", "mk-v1"); put("spaceId", spaceId)
            put("segmentIndex", 0); put("startMs", 0L); put("endMs", 4_000L)
            put("dimension", 4); put("codecId", EmbeddingCodec.CODEC_ID); put("embeddingB64", seg0B64); put("syncTier", "PC_HIGH")
        }.toString() + "\n"
        val segShard2 = JSONObject().apply {
            put("filePath", vid1); put("mediaKey", "mk-v1"); put("spaceId", spaceId)
            put("segmentIndex", 1); put("startMs", 14_000L); put("endMs", 19_000L)
            put("dimension", 4); put("codecId", EmbeddingCodec.CODEC_ID); put("embeddingB64", seg1B64); put("syncTier", "PC_HIGH")
        }.toString() + "\n"

        val tombstoneShard = JSONObject().apply { put("filePath", photoTombstoned) }.toString() + "\n"
        val ftsShard = JSONObject().apply { put("filePath", photo1); put("ftsText", "alice bob") }.toString() + "\n"

        // Note deletion_tombstones is placed LAST in manifest.shards (mirroring snapshot_writer.py)
        val shardSpecs = listOf(
            Triple("media", "$snapshotDir/media_001.ndjson", mediaShard1.toByteArray(StandardCharsets.UTF_8)) to 1,
            Triple("media", "$snapshotDir/media_002.ndjson", mediaShard2.toByteArray(StandardCharsets.UTF_8)) to 2,
            Triple("faces", "$snapshotDir/faces_001.ndjson", facesShard1.toByteArray(StandardCharsets.UTF_8)) to 1,
            Triple("faces", "$snapshotDir/faces_002.ndjson", facesShard2.toByteArray(StandardCharsets.UTF_8)) to 1,
            Triple("embeddings", "$snapshotDir/embeddings_001.ndjson", embShard1.toByteArray(StandardCharsets.UTF_8)) to 1,
            Triple("video_segment_embeddings", "$snapshotDir/video_segment_embeddings_001.ndjson", segShard1.toByteArray(StandardCharsets.UTF_8)) to 1,
            Triple("video_segment_embeddings", "$snapshotDir/video_segment_embeddings_002.ndjson", segShard2.toByteArray(StandardCharsets.UTF_8)) to 1,
            Triple("fts", "$snapshotDir/fts.ndjson", ftsShard.toByteArray(StandardCharsets.UTF_8)) to 1,
            Triple("deletion_tombstones", "$snapshotDir/deletion_tombstones.ndjson", tombstoneShard.toByteArray(StandardCharsets.UTF_8)) to 1,
        )
        val shardsArr = JSONArray()
        for ((spec, count) in shardSpecs) {
            val (name, rel, bytes) = spec
            backend.putBytes(rel, bytes)
            shardsArr.put(
                JSONObject().apply {
                    put("name", name); put("relPath", rel)
                    put("sha256", sha256Hex(bytes)); put("byteSize", bytes.size.toLong()); put("recordCount", count)
                },
            )
        }
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_700_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 700L)
                put("shards", shardsArr)
            }.toString(),
        )

        val engine = PortableSnapshotSyncEngine(db, registry, coordinator, prefsStore, isLite = false)
        assertEquals(VolumeSyncOutcome.Synced, engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend))

        assertNotNull(db.mediaDao().getByFilePathLight(photo1))
        assertNotNull(db.mediaDao().getByFilePathLight(vid1))
        assertNull("Tombstone listed last must suppress tombstoned media shard row", db.mediaDao().getByFilePathLight(photoTombstoned))

        val savedFaces = db.faceDao().getByFilePath(photo1)
        assertEquals(setOf("fk-1", "fk-2"), savedFaces.mapNotNull { it.faceKey }.toSet())

        val savedEmb = db.embeddingDao().getByFilePathInSpace(photo1, spaceId)!!
        assertEquals(EmbeddingCodec.CODEC_ID_SQ8, savedEmb.codecId)
        assertTrue(EmbeddingCodec.isQuantized(requireNotNull(savedEmb.embeddingBlob)))

        val savedSegs = db.videoSegmentEmbeddingDao().getByFilePathInSpace(vid1, spaceId)
        assertEquals(2, savedSegs.size)
        assertTrue(savedSegs.all { it.codecId == EmbeddingCodec.CODEC_ID_SQ8 && EmbeddingCodec.isQuantized(it.embeddingBlob) })

        val index = CompactQuantizedVectorIndex(
            embeddingDao = db.embeddingDao(),
            fallback = ExactPagedVectorIndex(
                db.embeddingDao(),
                decode = { EmbeddingCodec.decode(requireNotNull(it.embeddingBlob)) },
                cosineSimilarity = { a, b -> a.zip(b).sumOf { (x, y) -> (x * y).toDouble() }.toFloat() },
                videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
            ),
            videoSegmentEmbeddingDao = db.videoSegmentEmbeddingDao(),
        )
        val searchRes = index.search(spaceId, floatArrayOf(1f, 0f, 0f, 0f), topK = 5, minSimilarity = 0.2f)
        assertEquals(listOf(vid1, photo1), searchRes.results.map { it.filePath })
        assertEquals(14_000L, searchRes.results.first().bestSegmentStartMs)
    }

    @Test
    fun `streaming snapshot rolls back transaction cleanly when trailing shard sha256 fails`() = runBlocking {
        val libId = "lib-stream-rollback"
        val backend = InMemoryStorageBackend(libId, writableState = false)
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "CorruptDisk", transportKind = LibraryVolumeEntity.TRANSPORT_SMB),
        )
        val snapshotDir = ".localalbum/snapshots/v_701_0001"
        val photoPath = MediaLocator.toExternalPath(libId, "DCIM/should_rollback.jpg")
        val mediaBytes = JSONObject().apply {
            put("filePath", photoPath); put("fileName", "should_rollback.jpg")
            put("relativePath", "DCIM/should_rollback.jpg"); put("mediaType", "IMAGE")
        }.toString().plus("\n").toByteArray(StandardCharsets.UTF_8)
        val ftsBytes = JSONObject().apply {
            put("filePath", photoPath); put("ftsText", "hello")
        }.toString().plus("\n").toByteArray(StandardCharsets.UTF_8)

        backend.putBytes("$snapshotDir/media.ndjson", mediaBytes)
        backend.putBytes("$snapshotDir/fts.ndjson", ftsBytes)
        backend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_701_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 701L)
                put(
                    "shards",
                    JSONArray()
                        .put(
                            JSONObject().apply {
                                put("name", "media"); put("relPath", "$snapshotDir/media.ndjson")
                                put("sha256", sha256Hex(mediaBytes)); put("byteSize", mediaBytes.size.toLong()); put("recordCount", 1)
                            },
                        )
                        .put(
                            JSONObject().apply {
                                put("name", "fts"); put("relPath", "$snapshotDir/fts.ndjson")
                                put("sha256", "0".repeat(64)); put("byteSize", ftsBytes.size.toLong()); put("recordCount", 1)
                            },
                        ),
                )
            }.toString(),
        )

        val engine = PortableSnapshotSyncEngine(db, registry, coordinator, prefsStore, isLite = false)
        val outcome = engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, backend)
        assertTrue("Tampered trailing shard must fail closed, got=$outcome", outcome is VolumeSyncOutcome.Failed)
        assertNull("Transaction rollback must leave zero committed media rows", db.mediaDao().getByFilePathLight(photoPath))
        assertNull(db.libraryVolumeDao().getById(libId)?.lastSnapshotVersion)
    }

    @Test
    fun `progressive media commit is visible and DB writes are unblocked while AI shard is blocked on network`() = runBlocking {
        val libId = "lib-progressive"
        val baseBackend = InMemoryStorageBackend(libId, writableState = false)
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "ProgressiveDisk", transportKind = LibraryVolumeEntity.TRANSPORT_SMB),
        )
        val snapshotDir = ".localalbum/snapshots/v_800_0001"
        val spaceId = "sem:prog_space"
        val photoPath = MediaLocator.toExternalPath(libId, "DCIM/visible_early.jpg")

        val mediaBytes = JSONObject().apply {
            put("filePath", photoPath)
            put("fileName", "visible_early.jpg")
            put("relativePath", "DCIM/visible_early.jpg")
            put("mediaType", "IMAGE")
            put("mediaKey", "mk-prog-1")
            put("syncTier", "PC_HIGH")
        }.toString().plus("\n").toByteArray(StandardCharsets.UTF_8)

        val embB64 = Base64.getEncoder().encodeToString(EmbeddingCodec.encode(floatArrayOf(0.8f, 0.6f, 0f, 0f)))
        val embBytes = JSONObject().apply {
            put("filePath", photoPath)
            put("mediaKey", "mk-prog-1")
            put("spaceId", spaceId)
            put("providerId", "pc")
            put("modelId", "xlmr")
            put("modelVersion", 1)
            put("dimension", 4)
            put("codecId", EmbeddingCodec.CODEC_ID)
            put("embeddingB64", embB64)
            put("syncTier", "PC_HIGH")
        }.toString().plus("\n").toByteArray(StandardCharsets.UTF_8)

        baseBackend.putBytes("$snapshotDir/media_001.ndjson", mediaBytes)
        baseBackend.putBytes("$snapshotDir/embeddings_001.ndjson", embBytes)
        baseBackend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_800_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 800L)
                put(
                    "shards",
                    JSONArray()
                        .put(
                            JSONObject().apply {
                                put("name", "media")
                                put("relPath", "$snapshotDir/media_001.ndjson")
                                put("sha256", sha256Hex(mediaBytes))
                                put("byteSize", mediaBytes.size.toLong())
                                put("recordCount", 1)
                            },
                        )
                        .put(
                            JSONObject().apply {
                                put("name", "embeddings")
                                put("relPath", "$snapshotDir/embeddings_001.ndjson")
                                put("sha256", sha256Hex(embBytes))
                                put("byteSize", embBytes.size.toLong())
                                put("recordCount", 1)
                            },
                        ),
                )
            }.toString(),
        )

        val aiShardEntered = CompletableDeferred<Unit>()
        val releaseAiShard = CompletableDeferred<Unit>()
        val gatingBackend = object : StorageBackend by baseBackend {
            override suspend fun openInputStream(relPath: String): InputStream {
                if (relPath.endsWith("embeddings_001.ndjson")) {
                    aiShardEntered.complete(Unit)
                    releaseAiShard.await()
                }
                return baseBackend.openInputStream(relPath)
            }
        }

        val preliminaryReadyCount = java.util.concurrent.atomic.AtomicInteger(0)
        val progressEvents = CopyOnWriteArrayList<PortableSyncProgress?>()
        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = false,
            onPreliminaryMediaReady = { preliminaryReadyCount.incrementAndGet() },
            onSyncProgress = { _, p -> progressEvents.add(p) },
            stagingDirProvider = { tempFolder.newFolder("prog_stage_${System.nanoTime()}") },
        )

        val syncDeferred = async(Dispatchers.IO) {
            engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, gatingBackend)
        }

        withTimeout(3_000L) { aiShardEntered.await() }

        // While embeddings shard is blocked on network, Phase A media is already committed and visible!
        assertNotNull("Media row must be committed before AI shards finish", db.mediaDao().getByFilePathLight(photoPath))
        assertNotNull("Home snapshot row must be visible before AI shards finish", db.homeMediaSnapshotDao().getByPath(photoPath))
        assertEquals(1, preliminaryReadyCount.get())
        assertTrue(
            "Expected SYNCING_AI progress with mediaReady=true",
            progressEvents.any { it != null && it.phase == PortableSyncProgress.SyncPhase.SYNCING_AI && it.mediaReady },
        )

        // Independent Room write transaction must complete immediately without blocking on SMB download.
        withTimeout(2_000L) {
            db.withTransaction {
                db.userTagDao().insertTag(
                    UserTagEntity(
                        name = "UnblockedTag",
                        normalizedName = "unblockedtag",
                        tagUuid = "tag-unblocked",
                        createdAtMs = 10L,
                        updatedAtMs = 10L,
                    ),
                )
            }
        }
        assertNotNull(db.userTagDao().getByUuid("tag-unblocked"))

        releaseAiShard.complete(Unit)
        val outcome = withTimeout(5_000L) { syncDeferred.await() }
        assertEquals(VolumeSyncOutcome.Synced, outcome)
        assertNotNull(db.embeddingDao().getByFilePathInSpace(photoPath, spaceId))
        assertEquals("v_800_0001", db.libraryVolumeDao().getById(libId)?.lastSnapshotVersion)
        assertNull("Sync progress must be cleared on completion", progressEvents.lastOrNull())
    }

    @Test
    fun `cancelActiveSync aborts blocked shard download promptly and clears sync progress`() = runBlocking {
        val libId = "lib-cancel-shard"
        val baseBackend = InMemoryStorageBackend(libId, writableState = false)
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "SlowDisk", transportKind = LibraryVolumeEntity.TRANSPORT_SMB),
        )
        val snapshotDir = ".localalbum/snapshots/v_801_0001"
        val dummyBytes = """{"filePath":"ext://$libId/a.jpg"}"""
            .plus("\n")
            .toByteArray(StandardCharsets.UTF_8)
        baseBackend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_801_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 801L)
                put(
                    "shards",
                    JSONArray().put(
                        JSONObject().apply {
                            put("name", "media")
                            put("relPath", "$snapshotDir/media.ndjson")
                            put("sha256", sha256Hex(dummyBytes))
                            put("byteSize", dummyBytes.size.toLong())
                            put("recordCount", 1)
                        },
                    ),
                )
            }.toString(),
        )

        val readStarted = CompletableDeferred<Unit>()
        val closedLatch = CountDownLatch(1)
        val blockingBackend = object : StorageBackend by baseBackend {
            override suspend fun openInputStream(relPath: String): InputStream {
                if (relPath.endsWith("media.ndjson")) {
                    return object : InputStream() {
                        override fun read(): Int {
                            readStarted.complete(Unit)
                            closedLatch.await(10, TimeUnit.SECONDS)
                            throw IOException("stream closed on cancel")
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = read()
                        override fun close() {
                            closedLatch.countDown()
                        }
                    }
                }
                return baseBackend.openInputStream(relPath)
            }
        }

        val progressEvents = CopyOnWriteArrayList<PortableSyncProgress?>()
        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            onSyncProgress = { _, p -> progressEvents.add(p) },
        )

        val syncJob = launch(Dispatchers.IO) {
            engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, blockingBackend)
        }

        withTimeout(3_000L) { readStarted.await() }
        engine.cancelActiveSync(libId)

        withTimeout(2_000L) { syncJob.join() }
        assertTrue("Sync job must be cancelled", syncJob.isCancelled)
        assertNull("Sync progress must be cleared after cancel", progressEvents.lastOrNull())
        assertNull(db.libraryVolumeDao().getById(libId)?.lastSnapshotVersion)
    }

    @Test
    fun `phase B prefetches multiple shards concurrently while applying them in canonical order and cleaning staging files`() = runBlocking {
        val libId = "lib-parallel-prefetch"
        val baseBackend = InMemoryStorageBackend(libId, writableState = false)
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(libraryId = libId, alias = "FastNAS", transportKind = LibraryVolumeEntity.TRANSPORT_SMB),
        )
        val snapshotDir = ".localalbum/snapshots/v_900_0001"
        val spaceId = "sem:parallel_space"
        val photo1 = MediaLocator.toExternalPath(libId, "DCIM/p1.jpg")
        val photo2 = MediaLocator.toExternalPath(libId, "DCIM/p2.jpg")

        val mediaBytes = listOf(
            JSONObject().apply {
                put("filePath", photo1); put("fileName", "p1.jpg"); put("relativePath", "DCIM/p1.jpg")
                put("mediaType", "IMAGE"); put("mediaKey", "mk-par-1"); put("syncTier", "PC_HIGH")
            },
            JSONObject().apply {
                put("filePath", photo2); put("fileName", "p2.jpg"); put("relativePath", "DCIM/p2.jpg")
                put("mediaType", "IMAGE"); put("mediaKey", "mk-par-2"); put("syncTier", "PC_HIGH")
            },
        ).joinToString("") { it.toString() + "\n" }.toByteArray(StandardCharsets.UTF_8)

        // Pad both Phase B shards past 256 KB so they exercise disk staging + parallel cleanup.
        val facePadding = "x".repeat(300 * 1024)
        val facesBytes = JSONObject().apply {
            put("filePath", photo1); put("mediaKey", "mk-par-1"); put("faceKey", "fk-par-1")
            put("clusterUuid", "clu-par"); put("personName", "Carol")
            put("boxLeft", 0.1); put("boxTop", 0.1); put("boxRight", 0.3); put("boxBottom", 0.3)
            put("embedding", "0.1,0.2"); put("syncTier", "PC_HIGH"); put("_pad", facePadding)
        }.toString().plus("\n").toByteArray(StandardCharsets.UTF_8)

        val embB64 = Base64.getEncoder().encodeToString(EmbeddingCodec.encode(floatArrayOf(0.6f, 0.8f, 0f, 0f)))
        val embPadding = "y".repeat(300 * 1024)
        val embBytes = JSONObject().apply {
            put("filePath", photo2); put("mediaKey", "mk-par-2"); put("spaceId", spaceId)
            put("providerId", "pc"); put("modelId", "xlmr"); put("modelVersion", 1); put("dimension", 4)
            put("codecId", EmbeddingCodec.CODEC_ID); put("embeddingB64", embB64)
            put("syncTier", "PC_HIGH"); put("_pad", embPadding)
        }.toString().plus("\n").toByteArray(StandardCharsets.UTF_8)

        baseBackend.putBytes("$snapshotDir/media_001.ndjson", mediaBytes)
        baseBackend.putBytes("$snapshotDir/faces_001.ndjson", facesBytes)
        baseBackend.putBytes("$snapshotDir/embeddings_001.ndjson", embBytes)
        baseBackend.putText(
            VolumeMountMonitor.MANIFEST_CURRENT_JSON_REL,
            JSONObject().apply {
                put("libraryId", libId)
                put("snapshotVersion", "v_900_0001")
                put("snapshotDir", snapshotDir)
                put("createdAtMs", 900L)
                put(
                    "shards",
                    JSONArray()
                        .put(
                            JSONObject().apply {
                                put("name", "media"); put("relPath", "$snapshotDir/media_001.ndjson")
                                put("sha256", sha256Hex(mediaBytes)); put("byteSize", mediaBytes.size.toLong()); put("recordCount", 2)
                            },
                        )
                        .put(
                            JSONObject().apply {
                                put("name", "faces"); put("relPath", "$snapshotDir/faces_001.ndjson")
                                put("sha256", sha256Hex(facesBytes)); put("byteSize", facesBytes.size.toLong()); put("recordCount", 1)
                            },
                        )
                        .put(
                            JSONObject().apply {
                                put("name", "embeddings"); put("relPath", "$snapshotDir/embeddings_001.ndjson")
                                put("sha256", sha256Hex(embBytes)); put("byteSize", embBytes.size.toLong()); put("recordCount", 1)
                            },
                        ),
                )
            }.toString(),
        )

        // Barrier proves BOTH Phase B shards enter openInputStream concurrently (serial would deadlock & timeout).
        val bothPhaseBEntered = CountDownLatch(2)
        val parallelBackend = object : StorageBackend by baseBackend {
            override suspend fun openInputStream(relPath: String): InputStream {
                if (relPath.endsWith("faces_001.ndjson") || relPath.endsWith("embeddings_001.ndjson")) {
                    bothPhaseBEntered.countDown()
                    assertTrue(
                        "Expected Phase B shards to prefetch concurrently",
                        bothPhaseBEntered.await(5, TimeUnit.SECONDS),
                    )
                }
                return baseBackend.openInputStream(relPath)
            }
        }

        val stagingDir = tempFolder.newFolder("parallel_stage_${System.nanoTime()}")
        val engine = PortableSnapshotSyncEngine(
            database = db,
            storageBackendRegistry = registry,
            mediaDeletionCoordinator = coordinator,
            prefsStore = prefsStore,
            isLite = false,
            stagingDirProvider = { stagingDir },
        )

        val outcome = withTimeout(10_000L) {
            engine.mountAndSync(db.libraryVolumeDao().getById(libId)!!, parallelBackend)
        }
        assertEquals(VolumeSyncOutcome.Synced, outcome)
        assertEquals(listOf("fk-par-1"), db.faceDao().getByFilePath(photo1).mapNotNull { it.faceKey })
        assertNotNull(db.embeddingDao().getByFilePathInSpace(photo2, spaceId))
        assertEquals("v_900_0001", db.libraryVolumeDao().getById(libId)?.lastSnapshotVersion)

        val leftovers = stagingDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("Expected zero leftover staging .tmp files, found=$leftovers", leftovers.isEmpty())
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
