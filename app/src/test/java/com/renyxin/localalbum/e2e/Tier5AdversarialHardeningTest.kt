package com.renyxin.localalbum.e2e

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.AppContainer
import com.renyxin.localalbum.core.portable.PortableDeltaCodec
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.VolumeMountMonitor
import com.renyxin.localalbum.core.portable.VolumeSyncOutcome
import com.renyxin.localalbum.core.search.FtsQueryBuilder
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SafStorageBackend
import com.renyxin.localalbum.core.storage.SeekableMediaReader
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbCredentialStore
import com.renyxin.localalbum.core.storage.SmbPoolConfig
import com.renyxin.localalbum.core.storage.SmbSessionFactory
import com.renyxin.localalbum.core.storage.SmbShareKey
import com.renyxin.localalbum.core.storage.SmbShareSession
import com.renyxin.localalbum.core.storage.StorageChannel
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.core.storage.StorageFileStat
import com.renyxin.localalbum.data.backup.PortableArchiveImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.e2e.harness.ComposeE2eUtils
import com.renyxin.localalbum.e2e.harness.FakeStorageBackend
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import com.renyxin.localalbum.edition.EditionConfiguration
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [ComposeE2eUtils.E2E_ROBOLECTRIC_SDK],
    application = Application::class,
    qualifiers = ComposeE2eUtils.PHONE_QUALIFIERS,
)
class Tier5AdversarialHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val harnesses = mutableListOf<SimulatedUserAppHarness>()

    private fun createHarness(): SimulatedUserAppHarness =
        SimulatedUserAppHarness().also { harnesses += it }

    @After
    fun tearDown() {
        harnesses.asReversed().forEach { runCatching { it.close() } }
        harnesses.clear()
        runCatching { ShadowLooper.idleMainLooper() }
    }

    // =========================================================================
    // Gap 1: Uncompacted patch media preserved across snapshot advances
    // =========================================================================

    @Test
    fun gap1_syncEngine_preservesUncompactedPatchMediaAndMetadata_whenNewerSnapshotOmitsPatchAndMedia() =
        runBlocking {
            val h = createHarness()
            val libId = "lib-t5-gap1"
            val isLite = EditionConfiguration.features.editionId == "lite"

            h.database.libraryPipelineDao().ensureInitialized(
                hasCanonicalMedia = true,
                hasPublishedSnapshot = true,
                publishedGeneration = 1L,
            )

            val baseSeed = PortableLibraryFixtures.MediaSeed(
                relPath = "Trips/base.jpg",
                bytes = "base-photo-bytes-001".toByteArray(StandardCharsets.UTF_8),
                capturedAtMs = 1_700_000_100_000L,
                ocrText = if (isLite) null else "Mountain Base",
                aiLabels = if (isLite) emptyList() else listOf("mountain", "sky"),
            )
            val patchSeed = PortableLibraryFixtures.MediaSeed(
                relPath = "ColdArchive/patch_only.jpg",
                bytes = "patch-photo-bytes-002".toByteArray(StandardCharsets.UTF_8),
                capturedAtMs = 1_700_000_200_000L,
                syncTier = "MOBILE_FALLBACK",
                ocrText = if (isLite) null else "Receipt Archive Token",
                aiLabels = if (isLite) emptyList() else listOf("receipt", "archive"),
                isFavorite = true,
            )

            val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
            PortableLibraryFixtures.populateLibrary(
                backend = backend,
                alias = "T7 Portable",
                snapshotVersion = "v_001",
                media = listOf(baseSeed),
            )
            val patchExtPath = patchSeed.extPath(libId)
            val patchMediaKey = patchSeed.mediaKey(libId)
            backend.putBytes(patchSeed.relPath, patchSeed.bytes, modifiedAtMs = patchSeed.modifiedAtMs)
            val patchTables = mapOf(
                "media" to listOf(
                    JSONObject().apply {
                        put("filePath", patchExtPath)
                        put("relativePath", patchSeed.relPath)
                        put("fileName", "patch_only.jpg")
                        put("mediaType", "IMAGE")
                        put("mediaKey", patchMediaKey)
                        put("fileSize", patchSeed.bytes.size.toLong())
                        put("fingerprintHead", patchSeed.fingerprintHead)
                        put("capturedAtMs", patchSeed.capturedAtMs)
                        put("modifiedAtMs", patchSeed.modifiedAtMs)
                        put("syncTier", patchSeed.syncTier)
                        put("isFavorite", true)
                        if (!isLite) {
                            put("ocrText", "Receipt Archive Token")
                            put("aiLabels", JSONArray(listOf("receipt", "archive")))
                        }
                    },
                ),
                "custom_albums" to listOf(
                    JSONObject().apply {
                        put("albumUuid", "alb-patch-1")
                        put("name", "ColdArchiveAlbum")
                        put("createdAtMs", 1_000L)
                        put("updatedAtMs", 2_000L)
                        put("isDeleted", false)
                    },
                ),
                "custom_album_media" to listOf(
                    JSONObject().apply {
                        put("albumUuid", "alb-patch-1")
                        put("filePath", patchExtPath)
                        put("mediaKey", patchMediaKey)
                        put("addedAtMs", 2_000L)
                    },
                ),
                "user_tags" to listOf(
                    JSONObject().apply {
                        put("tagUuid", "tag-patch-1")
                        put("name", "ImportantArchive")
                        put("normalizedName", "importantarchive")
                        put("createdAtMs", 1_000L)
                        put("updatedAtMs", 2_000L)
                        put("isDeleted", false)
                    },
                ),
                "media_tag_refs" to listOf(
                    JSONObject().apply {
                        put("tagUuid", "tag-patch-1")
                        put("filePath", patchExtPath)
                        put("mediaKey", patchMediaKey)
                        put("createdAtMs", 2_000L)
                    },
                ),
            )
            PortableLibraryFixtures.writePatchZip(
                backend = backend,
                patchFilename = "and-1_p1.zip",
                tables = patchTables,
                createdAtMs = 5_000L,
            )

            val vol = h.portableLibraryProbe.claimOrMergeVolume(
                backend = backend,
                candidate = PortableLibraryProbe.ProbeCandidate.Saf(
                    treeUri = "content://com.android.externalstorage.documents/tree/T7%3AGap1",
                    displayName = "T7",
                ),
            )

            // Sync 1: snapshot v_001 + uncompacted patch and-1_p1.zip
            val outcome1 = h.portableSnapshotSyncEngine.syncOnMount(vol, backend)
            assertEquals(VolumeSyncOutcome.Synced, outcome1)

            val baseExtPath = baseSeed.extPath(libId)
            assertNotNull(h.database.mediaDao().getByFilePathLight(baseExtPath))
            assertNotNull(h.database.mediaDao().getByFilePathLight(patchExtPath))

            // Sync 2: publish newer snapshot v_002 that omits p1 from compactedPatches AND omits patch_only.jpg
            val v2MediaRow = JSONObject().apply {
                put("filePath", baseExtPath)
                put("relativePath", baseSeed.relPath)
                put("fileName", "base.jpg")
                put("mediaType", "IMAGE")
                put("mediaKey", baseSeed.mediaKey(libId))
                put("fileSize", baseSeed.bytes.size.toLong())
                put("fingerprintHead", baseSeed.fingerprintHead)
                put("capturedAtMs", baseSeed.capturedAtMs)
                put("modifiedAtMs", baseSeed.modifiedAtMs)
                put("syncTier", baseSeed.syncTier)
                if (!isLite) {
                    put("ocrText", "Mountain Base")
                    put("aiLabels", JSONArray(listOf("mountain", "sky")))
                }
            }
            PortableLibraryFixtures.writeSnapshot(
                backend = backend,
                snapshotVersion = "v_002",
                tables = mapOf("media" to listOf(v2MediaRow)),
                createdAtMs = 10_000L,
                compactedPatches = emptyList(),
            )

            val updatedVol = h.database.libraryVolumeDao().getById(libId)!!
            val outcome2 = h.portableSnapshotSyncEngine.syncOnMount(updatedVol, backend)
            assertEquals(VolumeSyncOutcome.Synced, outcome2)

            // Verify patch_only.jpg SURVIVES across media_items, home_media_snapshot, FTS, album & tag
            val survived = h.database.mediaDao().getByFilePathLight(patchExtPath)
            assertNotNull("Uncompacted patch media must NOT be purged on snapshot advance", survived)
            assertTrue(survived!!.isOnline)
            assertTrue(survived.isFavorite)
            assertEquals("MOBILE_FALLBACK", survived.syncTier)
            if (!isLite) {
                assertEquals("Receipt Archive Token", survived.ocrText)
            }

            // Home snapshot check
            val homeRow = h.database.homeMediaSnapshotDao().getByPath(patchExtPath)
            assertNotNull("patch_only.jpg must remain in home_media_snapshot", homeRow)
            assertTrue(homeRow!!.isOnline)

            // FTS check
            val ftsQuery = FtsQueryBuilder.build("patch_only", EditionConfiguration.features.keywordSearchProfile)!!
            val ftsHits = h.database.mediaDao().searchTopPathsByFts(
                ftsQuery = ftsQuery,
                limit = 20,
            )
            assertTrue("patch_only.jpg must remain searchable in media_items_fts", patchExtPath in ftsHits)

            // Custom album & tag preservation check
            val album = h.database.customAlbumDao().getAlbumByUuid("alb-patch-1")
            assertNotNull(album)
            val memberships = h.database.customAlbumDao().getMembershipsForFiles(listOf(patchExtPath))
            assertTrue(memberships.any { it.albumId == album!!.albumId && it.filePath == patchExtPath })
            val tag = h.database.userTagDao().getByNormalizedName("importantarchive")
            assertNotNull(tag)
            assertTrue(patchExtPath in h.database.userTagDao().getFilePathsByTagIdAfter(tag!!.tagId, null, 20))

            // Explicit tombstone in a later uncompacted patch MUST still purge patch_only.jpg
            val tombstoneBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry("manifest.json"))
                    zos.write("""{"createdAtMs":12000,"spaces":[]}""".toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("deletion_tombstones.ndjson"))
                    zos.write(
                        """{"filePath":"$patchExtPath","relativePath":"${patchSeed.relPath}"}"""
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            backend.putBytes(".localalbum/patches/and-1_p2_tombstone.zip", tombstoneBytes)
            val volAfterV2 = h.database.libraryVolumeDao().getById(libId)!!
            val outcome3 = h.portableSnapshotSyncEngine.syncOnMount(volAfterV2, backend)
            assertEquals(VolumeSyncOutcome.Synced, outcome3)
            assertEquals(
                "Explicit tombstone in patch MUST purge the uncompacted-patch item",
                null,
                h.database.mediaDao().getByFilePathLight(patchExtPath),
            )
        }

    // =========================================================================
    // Gap 2: SafStorageBackend.writeAtomic preserves committed bytes on rename fail
    // =========================================================================

    @Test
    fun gap2_safWriteAtomic_preservesOriginalBytesAndCleansStaging_whenRenameDocumentFails() =
        runBlocking {
            val baseCtx = ApplicationProvider.getApplicationContext<Application>()
            val authority = "com.renyxin.localalbum.test.saf.gap2"
            val context = createSafGrantedContext(baseCtx, authority)
            val rootDir = tempFolder.newFolder("saf_root_gap2")
            val metaDir = File(rootDir, ".localalbum").apply { mkdirs() }
            val originalContent = """{"snapshotVersion":"v_committed_1"}"""
            File(metaDir, "manifest.current.json").writeText(originalContent, StandardCharsets.UTF_8)

            val provider = FakeSafDocumentsProvider(authority, rootDir)
            val info = ProviderInfo().apply {
                this.authority = authority
                this.exported = true
                this.grantUriPermissions = true
                this.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
                this.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            }
            ShadowContentResolver.registerProviderInternal(
                authority,
                provider.asRobolectricContentProvider(context, info),
            )

            val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root:")
            val backend = SafStorageBackend(
                context = context,
                libraryId = "saf-gap2-lib",
                treeUri = treeUri,
                initialWritable = true,
            )

            // Mode A: fail ALL renameDocument calls (backup rename fails -> original untouched)
            provider.failAllRenames = true
            var threwAll = false
            try {
                backend.writeAtomic(".localalbum/manifest.current.json") { out ->
                    out.write("""{"snapshotVersion":"v_new_should_fail"}""".toByteArray(StandardCharsets.UTF_8))
                }
            } catch (_: IOException) {
                threwAll = true
            }
            assertTrue("Expected IOException when rename fails (Mode A)", threwAll)
            assertEquals(
                originalContent,
                File(metaDir, "manifest.current.json").readText(StandardCharsets.UTF_8),
            )
            assertEquals(listOf("manifest.current.json"), metaDir.list()?.toList().orEmpty().sorted())

            // Mode B: backup rename succeeds (.bak_*), staging rename (.tmp_* -> target) FAILS -> backup restored!
            provider.failAllRenames = false
            provider.failStagingRenameToTarget = "manifest.current.json"
            var threwStaging = false
            try {
                backend.writeAtomic(".localalbum/manifest.current.json") { out ->
                    out.write("""{"snapshotVersion":"v_new_should_rollback"}""".toByteArray(StandardCharsets.UTF_8))
                }
            } catch (_: IOException) {
                threwStaging = true
            }
            assertTrue("Expected IOException when staging rename fails (Mode B)", threwStaging)
            assertTrue(File(metaDir, "manifest.current.json").isFile)
            assertEquals(
                originalContent,
                File(metaDir, "manifest.current.json").readText(StandardCharsets.UTF_8),
            )
            assertEquals(
                "Staging and backup files must be cleaned up / restored cleanly",
                listOf("manifest.current.json"),
                metaDir.list()?.toList().orEmpty().sorted(),
            )

            // Mode C: normal atomic replace succeeds and cleans up .bak_*
            provider.failStagingRenameToTarget = null
            val updatedContent = """{"snapshotVersion":"v_committed_2"}"""
            backend.writeAtomic(".localalbum/manifest.current.json") { out ->
                out.write(updatedContent.toByteArray(StandardCharsets.UTF_8))
            }
            assertEquals(
                updatedContent,
                File(metaDir, "manifest.current.json").readText(StandardCharsets.UTF_8),
            )
            assertEquals(listOf("manifest.current.json"), metaDir.list()?.toList().orEmpty().sorted())
        }

    // =========================================================================
    // Gap 3b: PortableArchiveImporter zip-bomb, entry-flood, and symlink guards
    // =========================================================================

    @Test
    fun gap3_portableArchiveImporter_rejectsHighRatioBomb_entryFlood_andSymlink() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val targetDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(Runnable::run)
            .setTransactionExecutor(Runnable::run)
            .allowMainThreadQueries()
            .build()
        try {
            val importer = PortableArchiveImporter(targetDb, isLite = false)

            // 1. High-ratio (>200x) NDJSON zip bomb (~3 MiB uncompressed in <15 KiB ZIP)
            val paddedLine = (
                """{"filePath":"/storage/emulated/0/DCIM/bomb.jpg","fileName":"bomb.jpg"}""" +
                    " ".repeat(2048) + "\n"
                ).toByteArray(StandardCharsets.UTF_8)
            val bombBaos = ByteArrayOutputStream()
            ZipOutputStream(bombBaos).use { zos ->
                zos.putNextEntry(ZipEntry("snapshots/media.ndjson"))
                repeat(1500) {
                    zos.write(paddedLine)
                }
                zos.closeEntry()
            }
            val bombBytes = bombBaos.toByteArray()
            assertTrue("Expected compact zip bomb < 32 KiB, got ${bombBytes.size}", bombBytes.size < 32 * 1024)
            val bombRes = importer.mergeFromStream(ByteArrayInputStream(bombBytes))
            assertFalse("High-ratio zip bomb must be rejected", bombRes.success)
            assertEquals(0, targetDb.mediaDao().getCount())

            // 2. Multi-entry under-1MiB-each bomb (5 shards * 600 KiB = 3 MiB vs <15 KiB compressed)
            val multiBaos = ByteArrayOutputStream()
            val shardBytes = (" ".repeat(600 * 1024)).toByteArray(StandardCharsets.UTF_8)
            ZipOutputStream(multiBaos).use { zos ->
                for (idx in 0 until 5) {
                    zos.putNextEntry(ZipEntry("snapshots/media_${"%03d".format(idx)}.ndjson"))
                    zos.write(shardBytes)
                    zos.closeEntry()
                }
            }
            val multiRes = importer.mergeFromStream(ByteArrayInputStream(multiBaos.toByteArray()))
            assertFalse("Multi-entry cumulative ratio zip bomb must be rejected", multiRes.success)
            assertEquals(0, targetDb.mediaDao().getCount())

            // 3. Entry-count flood (> 4096 entries)
            val floodBaos = ByteArrayOutputStream()
            ZipOutputStream(floodBaos).use { zos ->
                for (i in 0 until 4105) {
                    zos.putNextEntry(ZipEntry("extra/e_$i.txt"))
                    zos.write(byteArrayOf(0x20))
                    zos.closeEntry()
                }
            }
            val floodRes = importer.mergeFromStream(ByteArrayInputStream(floodBaos.toByteArray()))
            assertFalse("Entry-count flood archive must be rejected", floodRes.success)

            // 4. Central Directory S_IFLNK symlink entry must be rejected before commit
            val symlinkZip = buildZipWithUnixSymlinkEntry(
                mediaJsonLine = """{"filePath":"/storage/emulated/0/DCIM/real.jpg","fileName":"real.jpg"}""",
                symlinkEntryName = "snapshots/evil_link",
                symlinkTarget = "/etc/passwd",
            )
            val symRes = importer.mergeFromStream(ByteArrayInputStream(symlinkZip))
            assertFalse("Archive containing Central Directory S_IFLNK symlink must be rejected", symRes.success)
            assertTrue(
                "Expected symlink rejection message, got ${symRes.errorMessage}",
                symRes.errorMessage?.contains("symlink", ignoreCase = true) == true,
            )
            assertEquals(0, targetDb.mediaDao().getCount())

            // 5. Cycle 2 Gap 2: EOCD Zip64 sentinel spoof (totalEntries = 0xFFFF / cdSize = 0xFFFFFFFF) must NOT bypass S_IFLNK check
            val spoofTotalZip = spoofEocdFields(symlinkZip, totalEntries = 0xFFFF)
            val spoofTotalRes = importer.mergeFromStream(ByteArrayInputStream(spoofTotalZip))
            assertFalse("EOCD totalEntries=0xFFFF spoof must be rejected", spoofTotalRes.success)
            assertEquals(0, targetDb.mediaDao().getCount())

            val spoofCdSizeZip = spoofEocdFields(symlinkZip, cdSize = 0xFFFFFFFF.toInt())
            val spoofCdSizeRes = importer.mergeFromStream(ByteArrayInputStream(spoofCdSizeZip))
            assertFalse("EOCD cdSize=0xFFFFFFFF spoof must be rejected", spoofCdSizeRes.success)
            assertEquals(0, targetDb.mediaDao().getCount())

            // 6. Cycle 2 Gap 2: Missing EOCD / truncated ZIP must fail closed
            val truncatedZip = symlinkZip.copyOf(symlinkZip.size - 22)
            val truncatedRes = importer.mergeFromStream(ByteArrayInputStream(truncatedZip))
            assertFalse("Truncated ZIP missing EOCD must be rejected", truncatedRes.success)
            assertEquals(0, targetDb.mediaDao().getCount())
        } finally {
            targetDb.close()
        }
    }

    // =========================================================================
    // Cycle 2 Gap 1: PortableSnapshotSyncEngine patch zip-bomb, bounds & symlink hardening
    // =========================================================================

    @Test
    fun cycle2Gap1_syncEngine_rejectsPatchZipBombs_entryFlood_manifestCap_unsafeNames_andSymlink_whileMultiShardSyncs() =
        runBlocking {
            val h = createHarness()
            val libId = "lib-t5-c2-gap1"
            val isLite = EditionConfiguration.features.editionId == "lite"

            val baseSeed = PortableLibraryFixtures.MediaSeed(
                relPath = "Trips/base.jpg",
                bytes = "base-c2-bytes".toByteArray(StandardCharsets.UTF_8),
                capturedAtMs = 1_700_000_100_000L,
            )
            val backend = FakeStorageBackend(libId, StorageChannel.SAF, writable = true)
            PortableLibraryFixtures.populateLibrary(
                backend = backend,
                alias = "T7 C2",
                snapshotVersion = "v_001",
                media = listOf(baseSeed),
            )
            val vol = h.portableLibraryProbe.claimOrMergeVolume(
                backend = backend,
                candidate = PortableLibraryProbe.ProbeCandidate.Saf(
                    treeUri = "content://com.android.externalstorage.documents/tree/T7%3AC2Gap1",
                    displayName = "T7",
                ),
            )
            assertEquals(VolumeSyncOutcome.Synced, h.portableSnapshotSyncEngine.syncOnMount(vol, backend))
            assertEquals(1, h.database.mediaDao().getCount())

            fun syncMalformedPatch(patchRelPath: String, bytes: ByteArray, label: String) {
                backend.putBytes(patchRelPath, bytes)
                val outcome = runBlocking {
                    val curVol = h.database.libraryVolumeDao().getById(libId)!!
                    h.portableSnapshotSyncEngine.syncOnMount(curVol, backend)
                }
                assertTrue("$label must fail sync with VolumeSyncOutcome.Failed, got $outcome", outcome is VolumeSyncOutcome.Failed)
                assertEquals("$label must NOT mutate Room DB", 1, runBlocking { h.database.mediaDao().getCount() })
                backend.delete(patchRelPath)
            }

            // A. High-ratio single-entry NDJSON patch zip bomb (~3 MiB uncompressed in <32 KiB compressed)
            val bombSeed = PortableLibraryFixtures.MediaSeed(
                relPath = "Evil/bomb.jpg",
                bytes = "bomb-bytes".toByteArray(StandardCharsets.UTF_8),
                capturedAtMs = 1_700_000_200_000L,
            )
            val bombLine = (
                """{"filePath":"${bombSeed.extPath(libId)}","relativePath":"${bombSeed.relPath}","fileName":"bomb.jpg","mediaType":"IMAGE","mediaKey":"${bombSeed.mediaKey(libId)}","fileSize":10,"fingerprintHead":"${bombSeed.fingerprintHead}","capturedAtMs":1700000200000,"modifiedAtMs":1700000200000,"syncTier":"MOBILE_FALLBACK"}""" +
                    " ".repeat(2048) + "\n"
                ).toByteArray(StandardCharsets.UTF_8)
            val ratioBombBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry("manifest.json"))
                    zos.write("""{"createdAtMs":5000}""".toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("media.ndjson"))
                    repeat(1500) { zos.write(bombLine) }
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            assertTrue(ratioBombBytes.size < 32 * 1024)
            syncMalformedPatch(".localalbum/patches/evil_ratio.zip", ratioBombBytes, "High-ratio patch zip bomb")

            // B. Multi-entry under-1MiB-each patch zip bomb (5 shards * 600 KiB = 3 MiB in <32 KiB compressed)
            val multiBombShard = (" ".repeat(600 * 1024)).toByteArray(StandardCharsets.UTF_8)
            val multiBombBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    for (idx in 0 until 5) {
                        zos.putNextEntry(ZipEntry("media_${"%03d".format(idx)}.ndjson"))
                        zos.write(multiBombShard)
                        zos.closeEntry()
                    }
                }
                baos.toByteArray()
            }
            syncMalformedPatch(".localalbum/patches/evil_multi.zip", multiBombBytes, "Multi-entry patch zip bomb")

            // C. Skipped non-table entry hiding a zip bomb (~3 MiB)
            val skippedBombBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry("extra/junk.txt"))
                    zos.write(("A".repeat(3 * 1024 * 1024)).toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            syncMalformedPatch(".localalbum/patches/evil_skipped.zip", skippedBombBytes, "Skipped non-table entry bomb")

            // D. Entry-count flood (> 512 entries)
            val floodBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    for (i in 0 until 520) {
                        zos.putNextEntry(ZipEntry("extra/e_$i.txt"))
                        zos.write(byteArrayOf(0x20))
                        zos.closeEntry()
                    }
                }
                baos.toByteArray()
            }
            syncMalformedPatch(".localalbum/patches/evil_flood.zip", floodBytes, "Patch entry flood (>512)")

            // E. manifest.json exceeding 4 MiB cap (incompressible-ish padding so ratio stays <50x)
            val largeManifestPad = ByteArray(4 * 1024 * 1024 + 512) { idx -> ('a'.code + (idx % 23)).toByte() }
            val hugeManifestBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.setLevel(0)
                    zos.putNextEntry(ZipEntry("manifest.json"))
                    zos.write("""{"createdAtMs":5000,"pad":""".toByteArray(StandardCharsets.UTF_8))
                    zos.write('"'.code)
                    zos.write(largeManifestPad)
                    zos.write("\"}".toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            syncMalformedPatch(".localalbum/patches/evil_manifest.zip", hugeManifestBytes, "Oversized manifest.json (>4 MiB)")

            // F. Central Directory S_IFLNK symlink patch (both normal EOCD and spoofed totalEntries=0xFFFF)
            val patchMediaLine =
                """{"filePath":"${bombSeed.extPath(libId)}","relativePath":"${bombSeed.relPath}","fileName":"bomb.jpg","mediaType":"IMAGE","mediaKey":"${bombSeed.mediaKey(libId)}","fileSize":10,"fingerprintHead":"${bombSeed.fingerprintHead}","capturedAtMs":1700000200000,"modifiedAtMs":1700000200000,"syncTier":"MOBILE_FALLBACK"}"""
            val symlinkPatch = buildZipWithUnixSymlinkEntry(
                mediaJsonLine = patchMediaLine,
                symlinkEntryName = "evil_link",
                symlinkTarget = "/etc/passwd",
                mediaEntryName = "media.ndjson",
            )
            syncMalformedPatch(".localalbum/patches/evil_symlink.zip", symlinkPatch, "S_IFLNK symlink patch")
            syncMalformedPatch(
                ".localalbum/patches/evil_symlink_spoof.zip",
                spoofEocdFields(symlinkPatch, totalEntries = 0xFFFF),
                "S_IFLNK symlink patch with 0xFFFF EOCD spoof",
            )

            // G. Strict unsafe entry names (drive prefix, NUL), duplicate entry, & missing EOCD
            val unsafeDriveZip = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry("C:evil.ndjson"))
                    zos.write(patchMediaLine.toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            syncMalformedPatch(".localalbum/patches/evil_drive.zip", unsafeDriveZip, "Drive-prefix entry name")
            val duplicateEntryZip = buildZipWithTwoEntries(
                entry1 = Triple("media.ndjson", (patchMediaLine + "\n").toByteArray(StandardCharsets.UTF_8), 0),
                entry2 = Triple("media.ndjson", (patchMediaLine + "\n").toByteArray(StandardCharsets.UTF_8), 0),
            )
            syncMalformedPatch(".localalbum/patches/evil_dup.zip", duplicateEntryZip, "Duplicate entry name")
            syncMalformedPatch(
                ".localalbum/patches/evil_truncated.zip",
                symlinkPatch.copyOf(symlinkPatch.size - 22),
                "Truncated patch missing EOCD",
            )

            // H. Valid multi-shard patch still loads and syncs cleanly!
            val shardSeed1 = PortableLibraryFixtures.MediaSeed(
                relPath = "Trips/shard1.jpg",
                bytes = "shard1-bytes".toByteArray(StandardCharsets.UTF_8),
                capturedAtMs = 1_700_000_300_000L,
            )
            val shardSeed2 = PortableLibraryFixtures.MediaSeed(
                relPath = "Trips/shard2.jpg",
                bytes = "shard2-bytes".toByteArray(StandardCharsets.UTF_8),
                capturedAtMs = 1_700_000_400_000L,
            )
            backend.putBytes(shardSeed1.relPath, shardSeed1.bytes, modifiedAtMs = shardSeed1.modifiedAtMs)
            backend.putBytes(shardSeed2.relPath, shardSeed2.bytes, modifiedAtMs = shardSeed2.modifiedAtMs)
            fun makeMediaJson(seed: PortableLibraryFixtures.MediaSeed, name: String): String = JSONObject().apply {
                put("filePath", seed.extPath(libId))
                put("relativePath", seed.relPath)
                put("fileName", name)
                put("mediaType", "IMAGE")
                put("mediaKey", seed.mediaKey(libId))
                put("fileSize", seed.bytes.size.toLong())
                put("fingerprintHead", seed.fingerprintHead)
                put("capturedAtMs", seed.capturedAtMs)
                put("modifiedAtMs", seed.modifiedAtMs)
                put("syncTier", "PC_HIGH")
                if (!isLite) {
                    put("ocrText", "Shard OCR $name")
                }
            }.toString()

            val validMultiShardPatch = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry("manifest.json"))
                    zos.write("""{"createdAtMs":9000}""".toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("media_001.ndjson"))
                    zos.write((makeMediaJson(shardSeed1, "shard1.jpg") + "\n").toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("media_002.ndjson"))
                    zos.write((makeMediaJson(shardSeed2, "shard2.jpg") + "\n").toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            backend.putBytes(".localalbum/patches/pc_valid_multi.zip", validMultiShardPatch)
            val validOutcome = h.portableSnapshotSyncEngine.syncOnMount(
                h.database.libraryVolumeDao().getById(libId)!!,
                backend,
            )
            assertEquals(VolumeSyncOutcome.Synced, validOutcome)
            assertEquals(3, h.database.mediaDao().getCount())
            assertNotNull(h.database.mediaDao().getByFilePathLight(shardSeed1.extPath(libId)))
            assertNotNull(h.database.mediaDao().getByFilePathLight(shardSeed2.extPath(libId)))
        }

    // =========================================================================
    // Gap 6: SAF primary: root nesting & AppContainer ancestorLibraryDetector
    // =========================================================================

    @Test
    fun gap6_libraryProbe_rejectsSafPrimaryColonRootNesting_andDetectsSafAndSmbAncestors() =
        runBlocking {
            val h = createHarness()
            val probe = h.portableLibraryProbe

            // Direction 1: claim tree/primary%3A, then probe tree/primary%3APictures%2FLib
            h.database.libraryVolumeDao().upsert(
                LibraryVolumeEntity(
                    libraryId = "lib-saf-root",
                    alias = "InternalRoot",
                    transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                    safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3A",
                    isOnline = true,
                ),
            )
            val childSafBackend = FakeStorageBackend("probe-child", StorageChannel.SAF, writable = true)
            val childProbe = probe.probe(
                backend = childSafBackend,
                candidate = PortableLibraryProbe.ProbeCandidate.Saf(
                    treeUri = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FLib",
                ),
            )
            assertTrue(
                "Probing subdir under registered tree/primary%3A must be rejected, got $childProbe",
                childProbe is PortableLibraryProbe.ProbeResult.NestedRootRejected,
            )

            // Direction 2: claim tree/primary%3APictures%2FLib, then probe tree/primary%3A
            h.database.libraryVolumeDao().deleteById("lib-saf-root")
            h.database.libraryVolumeDao().upsert(
                LibraryVolumeEntity(
                    libraryId = "lib-saf-child",
                    alias = "PicsLib",
                    transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                    safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FLib",
                    isOnline = true,
                ),
            )
            val rootProbe = probe.probe(
                backend = FakeStorageBackend("probe-root", StorageChannel.SAF, writable = true),
                candidate = PortableLibraryProbe.ProbeCandidate.Saf(
                    treeUri = "content://com.android.externalstorage.documents/tree/primary%3A",
                ),
            )
            assertTrue(
                "Probing tree/primary%3A above registered subdir must be rejected, got $rootProbe",
                rootProbe is PortableLibraryProbe.ProbeResult.NestedRootRejected,
            )

            // Sibling prefix sanity check: primary:Pic vs primary:Pictures/Lib is NOT nested
            h.database.libraryVolumeDao().deleteById("lib-saf-child")
            h.database.libraryVolumeDao().upsert(
                LibraryVolumeEntity(
                    libraryId = "lib-saf-pic",
                    alias = "Pic",
                    transportKind = LibraryVolumeEntity.TRANSPORT_SAF,
                    safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3APic",
                    isOnline = true,
                ),
            )
            val siblingProbe = probe.probe(
                backend = FakeStorageBackend("probe-sib", StorageChannel.SAF, writable = true),
                candidate = PortableLibraryProbe.ProbeCandidate.Saf(
                    treeUri = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FLib",
                ),
            )
            assertTrue(
                "Sibling directory must NOT trigger NestedRootRejected, got $siblingProbe",
                siblingProbe is PortableLibraryProbe.ProbeResult.UnindexedDirectory,
            )

            // Production AppContainer wiring: SAF persisted ancestor detection via DocumentsProvider
            val baseCtx = ApplicationProvider.getApplicationContext<Application>()
            val authority = "com.renyxin.localalbum.test.saf.gap6"
            val context = createSafGrantedContext(baseCtx, authority)
            val safRootDir = tempFolder.newFolder("saf_ancestor_root")
            File(safRootDir, "Photos/.localalbum").mkdirs()
            File(safRootDir, "Photos/.localalbum/library.json").writeText(
                """{"libraryId":"ancestor-saf-1","alias":"Parent","formatVersion":1}""",
            )
            File(safRootDir, "Photos/2026/Trip").mkdirs()
            val provider = FakeSafDocumentsProvider(authority, safRootDir)
            val info = ProviderInfo().apply {
                this.authority = authority
                this.exported = true
                this.grantUriPermissions = true
                this.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
                this.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
            }
            ShadowContentResolver.registerProviderInternal(
                authority,
                provider.asRobolectricContentProvider(context, info),
            )
            val grantedAncestorUri = DocumentsContract.buildTreeDocumentUri(authority, "root:")
            context.contentResolver.takePersistableUriPermission(
                grantedAncestorUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )

            val appContainer = AppContainer(context)
            try {
                val safAncestorConflict = appContainer.portableLibraryProbe.probe(
                    backend = FakeStorageBackend("probe-saf-sub", StorageChannel.SAF, writable = true),
                    candidate = PortableLibraryProbe.ProbeCandidate.Saf(
                        treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root:Photos/2026/Trip").toString(),
                    ),
                )
                assertTrue(
                    "AppContainer's PortableLibraryProbe must detect SAF ancestor .localalbum/library.json, got $safAncestorConflict",
                    safAncestorConflict is PortableLibraryProbe.ProbeResult.NestedRootRejected,
                )
            } finally {
                appContainer.shutdown()
                ShadowLooper.idleMainLooper()
            }

            // SMB ancestor detection via createDefaultAncestorLibraryDetector + SmbConnectionPool
            val smbFiles = mapOf(
                "photos/.localalbum/library.json" to
                    """{"libraryId":"smb-ancestor-1","alias":"NasRoot","formatVersion":1}"""
                        .toByteArray(StandardCharsets.UTF_8),
            )
            val fakeSmbSession = object : SmbShareSession {
                override val isConnected: Boolean = true
                override fun fileExists(shareRelPosix: String): Boolean = shareRelPosix in smbFiles
                override fun folderExists(shareRelPosix: String): Boolean = true
                override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? = null
                override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
                override fun mkdirs(shareRelDirPosix: String) = Unit
                override fun openInputStream(shareRelPosix: String): InputStream =
                    ByteArrayInputStream(smbFiles[shareRelPosix] ?: throw FileNotFoundException(shareRelPosix))
                override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader =
                    throw UnsupportedOperationException()
                override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
                override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
                override fun appendLine(shareRelPosix: String, line: String) = Unit
                override fun deleteFile(shareRelPosix: String): Boolean = false
                override fun probeWritable(probeShareRelPosix: String): Boolean = true
                override fun close() = Unit
            }
            val smbPool = SmbConnectionPool(
                credentialStore = SmbCredentialStore(
                    storageDir = tempFolder.newFolder("gap6_smb_creds"),
                    cipherDelegate = SmbCredentialStore.InMemoryAeadCipherDelegate(),
                ),
                sessionFactory = object : SmbSessionFactory {
                    override fun openSession(
                        endpoint: SmbShareKey,
                        password: CharArray?,
                        config: SmbPoolConfig,
                    ): SmbShareSession = fakeSmbSession
                },
            )
            try {
                val smbDetectorProbe = PortableLibraryProbe(
                    database = h.database,
                    storageBackendRegistry = h.storageBackendRegistry,
                    ancestorLibraryDetector = PortableLibraryProbe.createDefaultAncestorLibraryDetector(
                        context = context,
                        smbConnectionPool = smbPool,
                    ),
                )
                val smbNested = smbDetectorProbe.probe(
                    backend = FakeStorageBackend("probe-smb-sub", StorageChannel.SMB, writable = true),
                    candidate = PortableLibraryProbe.ProbeCandidate.Smb(
                        host = "192.168.1.20",
                        port = 445,
                        share = "media",
                        subdir = "photos/2026/trip",
                        username = "nas",
                        password = "secret",
                    ),
                )
                assertTrue(
                    "SMB subdir under ancestor .localalbum/library.json must be rejected, got $smbNested",
                    smbNested is PortableLibraryProbe.ProbeResult.NestedRootRejected,
                )
            } finally {
                smbPool.close()
            }
        }

    // =========================================================================
    // Test helpers
    // =========================================================================

    private fun buildZipWithUnixSymlinkEntry(
        mediaJsonLine: String,
        symlinkEntryName: String,
        symlinkTarget: String,
        mediaEntryName: String = "snapshots/media.ndjson",
    ): ByteArray = buildZipWithTwoEntries(
        entry1 = Triple(mediaEntryName, (mediaJsonLine + "\n").toByteArray(StandardCharsets.UTF_8), 0),
        entry2 = Triple(symlinkEntryName, symlinkTarget.toByteArray(StandardCharsets.UTF_8), (0xA1FF shl 16)),
    )

    private fun buildZipWithTwoEntries(
        entry1: Triple<String, ByteArray, Int>,
        entry2: Triple<String, ByteArray, Int>,
    ): ByteArray {
        data class EntryRecord(
            val nameBytes: ByteArray,
            val data: ByteArray,
            val crc: Long,
            val localHeaderOffset: Int,
            val externalAttr: Int,
        )

        val out = ByteArrayOutputStream()
        val records = ArrayList<EntryRecord>()
        val specs = listOf(entry1, entry2)
        for ((name, data, extAttr) in specs) {
            val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
            val crc = CRC32().apply { update(data) }.value
            val offset = out.size()
            val lfh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x04034B50)
                putShort(20) // version needed
                putShort(0) // flags
                putShort(0) // STORED
                putShort(0) // time
                putShort(0) // date
                putInt(crc.toInt())
                putInt(data.size)
                putInt(data.size)
                putShort(nameBytes.size.toShort())
                putShort(0)
            }.array()
            out.write(lfh)
            out.write(nameBytes)
            out.write(data)
            records += EntryRecord(nameBytes, data, crc, offset, extAttr)
        }

        val cdOffset = out.size()
        for (rec in records) {
            val cdh = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x02014B50)
                putShort(((3 shl 8) or 20).toShort()) // Unix creator + version
                putShort(20)
                putShort(0)
                putShort(0) // STORED
                putShort(0)
                putShort(0)
                putInt(rec.crc.toInt())
                putInt(rec.data.size)
                putInt(rec.data.size)
                putShort(rec.nameBytes.size.toShort())
                putShort(0)
                putShort(0)
                putShort(0)
                putShort(0)
                putInt(rec.externalAttr)
                putInt(rec.localHeaderOffset)
            }.array()
            out.write(cdh)
            out.write(rec.nameBytes)
        }
        val cdSize = out.size() - cdOffset
        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x06054B50)
            putShort(0)
            putShort(0)
            putShort(records.size.toShort())
            putShort(records.size.toShort())
            putInt(cdSize)
            putInt(cdOffset)
            putShort(0)
        }.array()
        out.write(eocd)
        return out.toByteArray()
    }

    private fun spoofEocdFields(
        zipBytes: ByteArray,
        totalEntries: Int? = null,
        cdSize: Int? = null,
    ): ByteArray {
        val copy = zipBytes.copyOf()
        val eocdOffset = copy.size - 22
        val buf = ByteBuffer.wrap(copy, eocdOffset, 22).order(ByteOrder.LITTLE_ENDIAN)
        if (totalEntries != null) {
            buf.putShort(10, totalEntries.toShort())
        }
        if (cdSize != null) {
            buf.putInt(12, cdSize)
        }
        return copy
    }

    private fun createSafGrantedContext(baseCtx: Application, authority: String): Context {
        Shadows.shadowOf(baseCtx).grantPermissions(android.Manifest.permission.MANAGE_DOCUMENTS)
        return object : ContextWrapper(baseCtx) {
            override fun getApplicationContext(): Context = this

            override fun checkCallingOrSelfUriPermission(uri: Uri?, modeFlags: Int): Int =
                if (uri?.authority == authority) {
                    PackageManager.PERMISSION_GRANTED
                } else {
                    super.checkCallingOrSelfUriPermission(uri, modeFlags)
                }

            override fun checkCallingUriPermission(uri: Uri?, modeFlags: Int): Int =
                if (uri?.authority == authority) {
                    PackageManager.PERMISSION_GRANTED
                } else {
                    super.checkCallingUriPermission(uri, modeFlags)
                }

            override fun checkCallingOrSelfPermission(permission: String): Int =
                if (permission == android.Manifest.permission.MANAGE_DOCUMENTS) {
                    PackageManager.PERMISSION_GRANTED
                } else {
                    super.checkCallingOrSelfPermission(permission)
                }

            override fun checkCallingPermission(permission: String): Int =
                if (permission == android.Manifest.permission.MANAGE_DOCUMENTS) {
                    PackageManager.PERMISSION_GRANTED
                } else {
                    super.checkCallingPermission(permission)
                }
        }
    }

    private class FakeSafDocumentsProvider(
        private val authorityName: String,
        private val rootDir: File,
    ) : DocumentsProvider() {
        var failAllRenames: Boolean = false
        var failStagingRenameToTarget: String? = null

        override fun onCreate(): Boolean = true

        override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
            if (documentId == parentDocumentId) return true
            val prefix = if (parentDocumentId.endsWith(":")) parentDocumentId else "$parentDocumentId/"
            return documentId.startsWith(prefix)
        }

        fun asRobolectricContentProvider(context: Context, info: ProviderInfo): ContentProvider {
            attachInfo(context, info)
            val delegate = this
            val wrapper = object : ContentProvider() {
                override fun onCreate(): Boolean = true
                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor? = delegate.query(uri, projection, Bundle(), null)

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    queryArgs: Bundle?,
                    cancellationSignal: CancellationSignal?,
                ): Cursor? = delegate.query(uri, projection, queryArgs, cancellationSignal)

                override fun getType(uri: Uri): String? = delegate.getType(uri)
                override fun insert(uri: Uri, values: ContentValues?): Uri? = delegate.insert(uri, values)
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
                    delegate.delete(uri, selection, selectionArgs)

                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ): Int = delegate.update(uri, values, selection, selectionArgs)

                override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
                    delegate.openFile(uri, mode)

                override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor? =
                    delegate.openFile(uri, mode, signal)

                override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
                    delegate.call(method, arg, extras)

                override fun call(authority: String, method: String, arg: String?, extras: Bundle?): Bundle? =
                    delegate.call(authority, method, arg, extras)
            }
            wrapper.attachInfo(context, info)
            return wrapper
        }

        private fun resolveFile(documentId: String): File {
            val rel = documentId.removePrefix("root:").trimStart('/')
            return if (rel.isEmpty()) rootDir else File(rootDir, rel)
        }

        private fun toDocId(file: File): String {
            val rootCanon = rootDir.canonicalPath
            val fileCanon = file.canonicalPath
            if (fileCanon == rootCanon) return "root:"
            val rel = fileCanon.removePrefix(rootCanon).trimStart('/')
            return "root:$rel"
        }

        private fun addFileRow(cursor: MatrixCursor, file: File) {
            val docId = toDocId(file)
            val isDir = file.isDirectory
            var flags = DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                DocumentsContract.Document.FLAG_SUPPORTS_RENAME
            if (isDir) {
                flags = flags or DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
            } else {
                flags = flags or DocumentsContract.Document.FLAG_SUPPORTS_WRITE
            }
            cursor.newRow().apply {
                add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, docId)
                add(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    if (docId == "root:") "Root" else file.name,
                )
                add(
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    if (isDir) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream",
                )
                add(DocumentsContract.Document.COLUMN_FLAGS, flags)
                add(DocumentsContract.Document.COLUMN_SIZE, if (isDir) 0L else file.length())
                add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, file.lastModified())
            }
        }

        override fun queryRoots(projection: Array<out String>?): Cursor {
            val cols = projection ?: arrayOf(
                DocumentsContract.Root.COLUMN_ROOT_ID,
                DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                DocumentsContract.Root.COLUMN_TITLE,
                DocumentsContract.Root.COLUMN_FLAGS,
            )
            val cursor = MatrixCursor(cols)
            cursor.newRow().apply {
                add(DocumentsContract.Root.COLUMN_ROOT_ID, "root")
                add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, "root:")
                add(DocumentsContract.Root.COLUMN_TITLE, authorityName)
                add(
                    DocumentsContract.Root.COLUMN_FLAGS,
                    DocumentsContract.Root.FLAG_SUPPORTS_CREATE or DocumentsContract.Root.FLAG_LOCAL_ONLY,
                )
            }
            return cursor
        }

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            val file = resolveFile(documentId)
            if (!file.exists()) throw FileNotFoundException(documentId)
            val cols = projection ?: DEFAULT_DOC_PROJECTION
            return MatrixCursor(cols).also { addFileRow(it, file) }
        }

        override fun queryChildDocuments(
            parentDocumentId: String,
            projection: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val dir = resolveFile(parentDocumentId)
            if (!dir.isDirectory) throw FileNotFoundException(parentDocumentId)
            val cols = projection ?: DEFAULT_DOC_PROJECTION
            return MatrixCursor(cols).also { cursor ->
                dir.listFiles().orEmpty().sortedBy { it.name }.forEach { child ->
                    addFileRow(cursor, child)
                }
            }
        }

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            val parent = resolveFile(parentDocumentId)
            val target = File(parent, displayName)
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (!target.exists() && !target.mkdirs()) {
                    throw FileNotFoundException("Cannot create dir $displayName")
                }
            } else {
                target.parentFile?.mkdirs()
                if (!target.exists()) target.createNewFile()
            }
            return toDocId(target)
        }

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?,
        ): ParcelFileDescriptor {
            val file = resolveFile(documentId)
            val pfdMode = ParcelFileDescriptor.parseMode(mode)
            return ParcelFileDescriptor.open(file, pfdMode)
        }

        override fun renameDocument(documentId: String, displayName: String): String {
            if (failAllRenames) {
                throw IllegalStateException("Simulated SAF rename failure for $documentId -> $displayName")
            }
            val src = resolveFile(documentId)
            if (failStagingRenameToTarget != null &&
                src.name.startsWith(".tmp_") &&
                displayName == failStagingRenameToTarget
            ) {
                throw IllegalStateException("Simulated SAF staging rename failure to $displayName")
            }
            val dst = File(src.parentFile, displayName)
            if (!src.renameTo(dst)) {
                throw IllegalStateException("File.renameTo failed for $src -> $dst")
            }
            return toDocId(dst)
        }

        override fun deleteDocument(documentId: String) {
            val file = resolveFile(documentId)
            if (!file.deleteRecursively()) {
                throw FileNotFoundException("Failed to delete $documentId")
            }
        }

        companion object {
            private val DEFAULT_DOC_PROJECTION = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_FLAGS,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
        }
    }
}
