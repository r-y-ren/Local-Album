package com.renyxin.localalbum.core.storage

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MediaLocatorAndStorageBackendTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun mediaKey_and_faceKey_matchCanonicalPythonVectors() {
        val k1 = MediaLocator.computeMediaKey("lib-1", "2026/DCIM/a.jpg", 1024L, "deadbeef")
        val k2 = MediaLocator.computeMediaKey("lib-1", "2026/DCIM//a.jpg", 1024L, "DEADBEEF")
        assertEquals(64, k1.length)
        assertEquals(k1, k2)
        assertEquals(
            sha256Hex("lib-1\u00002026/DCIM/a.jpg\u00001024\u0000deadbeef"),
            k1,
        )

        val fk = MediaLocator.computeFaceKey(k1, 0.1234f, 0.2004f, 0.4566f, 0.8999f)
        assertEquals(
            MediaLocator.computeFaceKey(k1, 0.1231f, 0.2002f, 0.4569f, 0.8996f),
            fk,
        )

        // Critical exact decimal HALF_UP quantization parity with Python protocol.py
        val fkHalf = MediaLocator.computeFaceKey(k1, 0.0005f, 0.0025f, 0.0125f, 1.5f)
        assertEquals(sha256Hex("$k1\u00001,3,13,1000"), fkHalf)
        assertEquals(
            MediaLocator.computeFaceKey(k1, 0.001f, 0.003f, 0.013f, 1.0f),
            fkHalf,
        )

        val fkDecimalParity = MediaLocator.computeFaceKey(k1, 0.0025f, 0.1235f, 0.5005f, 0.9995f)
        assertEquals(sha256Hex("$k1\u00003,124,501,1000"), fkDecimalParity)
        assertEquals(
            sha256Hex("$k1\u00000,125,501,1000"),
            MediaLocator.computeFaceKey(k1, -0.0f, 0.1245f, 0.5005f, 1.5f),
        )

        val payloadT7 = ByteArray(4096) { 'A'.code.toByte() }
        val mkT7 = MediaLocator.computeMediaKey(
            "lib-t7",
            "2026/春节/团圆.png",
            payloadT7.size.toLong(),
            MediaLocator.computeFingerprintHead(payloadT7),
        )
        assertEquals(
            "28dface80dc5dd7a0d0b7a647dc759c8903707d14559499c8a31a2204ae0cebf",
            MediaLocator.computeFaceKey(mkT7, 0.0025f, 0.1235f, 0.5005f, 0.9995f),
        )

        assertEquals(
            ".localalbum/thumbs/grid/${k1.substring(0, 2)}/${k1.substring(2, 4)}/$k1.webp",
            MediaLocator.thumbRelPath("grid", k1),
        )
        assertEquals(
            ".localalbum/thumbs/preview/${k1.substring(0, 2)}/${k1.substring(2, 4)}/$k1.webp",
            MediaLocator.thumbRelPath("preview", k1),
        )
        assertEquals(
            ".localalbum/thumbs/faces/${fk.substring(0, 2)}/${fk.substring(2, 4)}/$fk.webp",
            MediaLocator.thumbRelPath("faces", fk),
        )

        assertEquals(4096, MediaLocator.HEAD_FINGERPRINT_WINDOW_BYTES)
        val headA = ByteArray(4096) { 'a'.code.toByte() } + "trailing-1".toByteArray()
        val headB = ByteArray(4096) { 'a'.code.toByte() } + "trailing-2".toByteArray()
        assertEquals(
            MediaLocator.computeFingerprintHead(headA),
            MediaLocator.computeFingerprintHead(headB),
        )
        assertEquals(
            MediaLocator.computeFingerprintHead(headA),
            MediaLocator.computeFingerprintHead(ByteArrayInputStream(headA)),
        )
        assertEquals(
            sha256BytesHex(ByteArray(4096) { 'a'.code.toByte() }),
            MediaLocator.computeFingerprintHead(headA),
        )
    }

    @Test
    fun extScheme_neverCollidesWithLocalPaths_andRejectsTraversal() {
        val ext = MediaLocator.toExternalPath("lib-1", "2026/DCIM//a.jpg")
        assertEquals("ext://lib-1/2026/DCIM/a.jpg", ext)
        assertTrue(MediaLocator.isExternalPath(ext))
        assertEquals(
            MediaLocator.ExternalPathParts("lib-1", "2026/DCIM/a.jpg"),
            MediaLocator.parseExternalPath(ext),
        )

        assertFalse(MediaLocator.isExternalPath("/storage/emulated/0/DCIM/a.jpg"))
        assertNull(MediaLocator.parseExternalPath("/storage/emulated/0/DCIM/a.jpg"))
        assertNull(MediaLocator.parseExternalPath("ext://lib-1/../secret.jpg"))
        assertNull(MediaLocator.parseExternalPath("ext://lib-1/a\\b.jpg"))
        assertNull(MediaLocator.parseExternalPath("ext://lib-1"))

        val invalidRelPaths = listOf(
            "a\\b.jpg",
            "../secret.jpg",
            "a/../b.jpg",
            "./a.jpg",
            "",
            "   ",
            "/",
            "a\u0000b.jpg",
        )
        for (bad in invalidRelPaths) {
            assertThrowsIllegalArgument { MediaLocator.normalizeRelativePath(bad) }
        }
        for (badLib in listOf("", "   ", "a/b", "a\\b", "a..b", "a\u0000b")) {
            assertThrowsIllegalArgument { MediaLocator.validateLibraryId(badLib) }
        }
        assertThrowsIllegalArgument { MediaLocator.thumbRelPath("invalid", "abcd1234") }
        assertThrowsIllegalArgument { MediaLocator.thumbRelPath("grid", "abc") }
    }

    @Test
    fun localStorageBackend_supportsAtomicIoAndEnforcesReadOnly() = runBlocking {
        val root = tempFolder.newFolder("local-lib")
        var lastReadOnlyFlag: Boolean? = null
        val backend = LocalStorageBackend(
            libraryId = "lib-local",
            rootDir = root,
            initialWritable = true,
            onReadOnlyChanged = { lastReadOnlyFlag = it },
        )

        assertTrue(backend.probeWritable())
        assertEquals(false, lastReadOnlyFlag)
        assertTrue(backend.isWritable)

        backend.writeAtomic(".localalbum/snapshots/manifest.current.json") { out ->
            out.write("""{"v":1}""".toByteArray(Charsets.UTF_8))
        }
        backend.writeAtomic(".localalbum/snapshots/manifest.current.json") { out ->
            out.write("""{"v":2}""".toByteArray(Charsets.UTF_8))
        }
        assertTrue(backend.exists(".localalbum/snapshots/manifest.current.json"))
        val stat = backend.stat(".localalbum/snapshots/manifest.current.json")
        assertNotNull(stat)
        assertFalse(stat!!.isDirectory)
        assertEquals("""{"v":2}""", backend.openInputStream(".localalbum/snapshots/manifest.current.json").bufferedReader().use { it.readText() })

        val snapshotDir = File(root, ".localalbum/snapshots")
        assertTrue(snapshotDir.listFiles().orEmpty().none { it.name.startsWith(".tmp_") })

        backend.appendLine(".localalbum/deltas/phone.ndjson", """{"opId":"1"}""")
        backend.appendLine(".localalbum/deltas/phone.ndjson", """{"opId":"2"}""")
        val lines = backend.openInputStream(".localalbum/deltas/phone.ndjson")
            .bufferedReader().use { it.readLines() }
        assertEquals(listOf("""{"opId":"1"}""", """{"opId":"2"}"""), lines)

        val payload = ByteArray(100) { it.toByte() }
        backend.writeAtomic("2026/video.mp4") { it.write(payload) }
        backend.openRandomAccess("2026/video.mp4").use { reader ->
            assertEquals(100L, reader.length)
            val slice = ByteArray(10)
            val read = reader.readAt(50L, slice, 0, 10)
            assertEquals(10, read)
            assertArrayEquals(ByteArray(10) { (50 + it).toByte() }, slice)
            assertEquals(-1, reader.readAt(100L, slice, 0, 10))
        }

        val entries = backend.listFiles("2026")
        assertEquals(1, entries.size)
        assertEquals("2026/video.mp4", entries.first().relPath)

        assertTrue(backend.deleteFile("2026/video.mp4"))
        assertFalse(backend.deleteFile("2026/video.mp4"))

        val readOnlyBackend = LocalStorageBackend(
            libraryId = "lib-ro",
            rootDir = root,
            initialWritable = false,
        )
        assertThrowsSecurity {
            runBlocking { readOnlyBackend.writeAtomic("a.txt") { it.write(byteArrayOf(1)) } }
        }
        assertThrowsSecurity {
            runBlocking { readOnlyBackend.appendLine("a.txt", "x") }
        }
        assertThrowsSecurity {
            runBlocking { readOnlyBackend.deleteFile(".localalbum/snapshots/manifest.current.json") }
        }
    }

    @Test
    fun storageBackendRegistry_prefersLocalAndSafOverSmb() {
        val root = tempFolder.newFolder("registry-root")
        val registry = StorageBackendRegistry()
        val smb = SmbStorageBackend(
            volume = LibraryVolumeEntity(
                libraryId = "lib-1",
                alias = "NAS",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.10",
                smbShare = "Photos",
            ),
            pool = SmbConnectionPool(),
        )
        val local = LocalStorageBackend("lib-1", root)

        registry.register(smb)
        assertEquals(StorageChannel.SMB, registry.activeChannel("lib-1"))

        registry.register(local)
        assertEquals(StorageChannel.LOCAL, registry.activeChannel("lib-1"))
        assertEquals(smb, registry.getBackend("lib-1", StorageChannel.SMB))

        val resolved = registry.getForExternalPath("ext://lib-1/2026/a.jpg")
        assertNotNull(resolved)
        assertEquals(local, resolved!!.first)
        assertEquals("2026/a.jpg", resolved.second)

        registry.unregister("lib-1", StorageChannel.LOCAL)
        assertEquals(StorageChannel.SMB, registry.activeChannel("lib-1"))

        registry.unregister("lib-1")
        assertNull(registry.getBackend("lib-1"))
    }

    @Test
    fun smbCredentialStore_roundTripsAndDeletesKeyedSecret() {
        val dir = tempFolder.newFolder("smb-creds")
        val store = SmbCredentialStore(
            storageDir = dir,
            cipherDelegate = SmbCredentialStore.InMemoryAeadCipherDelegate(),
        )
        val secretText = "S3cr3t!Passw0rd#2026"
        store.putSecret("cred-nas-1", secretText.toCharArray())

        assertTrue(store.hasSecret("cred-nas-1"))
        val encryptedFiles = dir.listFiles().orEmpty().filter { it.name.endsWith(".enc") }
        assertEquals(1, encryptedFiles.size)
        val rawDiskText = encryptedFiles.first().readBytes().toString(Charsets.UTF_8)
        assertFalse(rawDiskText.contains(secretText))

        val loaded = store.getSecret("cred-nas-1")
        assertNotNull(loaded)
        assertEquals(secretText, String(loaded!!))

        assertTrue(store.deleteSecret("cred-nas-1"))
        assertFalse(store.hasSecret("cred-nas-1"))
        assertNull(store.getSecret("cred-nas-1"))
        assertFalse(store.deleteSecret("cred-nas-1"))
    }

    @Test
    fun smbConnectionPool_enforcesDefaultsMaxTwoSessionsTtlAndRetryBackoff() = runBlocking {
        val defaultConfig = SmbPoolConfig()
        assertEquals(2, defaultConfig.maxSessionsPerShare)
        assertEquals(60_000L, defaultConfig.idleTtlMs)
        assertEquals(2_000L, defaultConfig.connectTimeoutMs)
        assertEquals(5_000L, defaultConfig.readTimeoutMs)
        assertEquals(listOf(200L, 500L, 1500L), defaultConfig.retryBackoffMs)

        var nowMs = 1_000L
        val sleeps = mutableListOf<Long>()
        val createdCount = AtomicInteger(0)
        val activeCount = AtomicInteger(0)
        val maxObservedActive = AtomicInteger(0)
        val sessions = mutableListOf<FakeSmbShareSession>()
        var failRemaining = 3 // 3 failures => backoff [200, 500, 1500], 4th attempt succeeds

        val factory = object : SmbSessionFactory {
            override fun openSession(
                endpoint: SmbShareKey,
                password: CharArray?,
                config: SmbPoolConfig,
            ): SmbShareSession {
                if (failRemaining > 0) {
                    failRemaining--
                    throw IOException("Simulated transient SMB connect error")
                }
                val current = activeCount.incrementAndGet()
                maxObservedActive.updateAndGet { maxOf(it, current) }
                createdCount.incrementAndGet()
                return FakeSmbShareSession(
                    onClose = { activeCount.decrementAndGet() },
                ).also { sessions.add(it) }
            }
        }

        val pool = SmbConnectionPool(
            config = defaultConfig,
            sessionFactory = factory,
            clockMs = { nowMs },
            sleeper = { ms -> sleeps.add(ms) },
        )
        val endpoint = SmbShareKey(host = "nas.local", port = 445, share = "Photos")

        // Verify [200, 500, 1500] backoff on first acquire
        val lease1 = pool.acquireLease(endpoint)
        assertEquals(listOf(200L, 500L, 1500L), sleeps)
        assertEquals(1, pool.availablePermits(endpoint))

        // Verify max 2 concurrent sessions per share: 2nd succeeds, 3rd waits until 1st releases
        val lease2 = pool.acquireLease(endpoint)
        assertEquals(0, pool.availablePermits(endpoint))
        assertEquals(2, maxObservedActive.get())

        val thirdStarted = CompletableDeferred<Unit>()
        val thirdAcquired = async {
            thirdStarted.complete(Unit)
            pool.acquireLease(endpoint)
        }
        thirdStarted.await()
        yield()
        assertFalse(thirdAcquired.isCompleted)
        assertEquals(2, createdCount.get())

        lease1.release()
        val lease3 = thirdAcquired.await()
        assertEquals(2, maxObservedActive.get())
        assertEquals(2, createdCount.get()) // reused lease1's idle session

        lease2.release()
        lease3.release()
        assertEquals(2, pool.idleSessionCount(endpoint))

        // Verify 60s idle TTL eviction
        nowMs += 60_000L
        val evicted = pool.evictExpiredIdle()
        assertEquals(2, evicted)
        assertEquals(0, pool.idleSessionCount(endpoint))
        assertTrue(sessions.all { it.closed })

        // Verify failing past all retries throws and sleeps full [200, 500, 1500]
        sleeps.clear()
        failRemaining = 10
        var threw = false
        try {
            pool.acquireLease(endpoint)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(listOf(200L, 500L, 1500L), sleeps)
        pool.close()
    }

    @Test
    fun smbStorageBackend_respectsPerChannelReadOnlyAndNotifiesTransportFailure() = runBlocking {
        val fakeSession = FakeSmbShareSession()
        val pool = SmbConnectionPool(
            config = SmbPoolConfig(retryBackoffMs = listOf(1L)),
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession = fakeSession
            },
            sleeper = {},
        )
        var volume = LibraryVolumeEntity(
            libraryId = "lib-smb",
            alias = "Home NAS",
            transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
            smbHost = "192.168.1.50",
            smbShare = "Media",
            smbSubdir = "Family/Album",
            safReadOnly = false,
            smbReadOnly = false,
        )
        val failureCalls = mutableListOf<String>()

        val backend = SmbStorageBackend(
            volume = volume,
            pool = pool,
            onReadOnlyChanged = { ro -> volume = volume.copy(smbReadOnly = ro) },
            onTransportFailure = { libId, _ -> failureCalls.add(libId) },
        )

        backend.writeAtomic(".localalbum/library.json") { out ->
            out.write("""{"libraryId":"lib-smb"}""".toByteArray(Charsets.UTF_8))
        }
        assertTrue(fakeSession.files.containsKey("Family/Album/.localalbum/library.json"))
        assertTrue(backend.exists(".localalbum/library.json"))
        assertEquals(
            """{"libraryId":"lib-smb"}""",
            backend.openInputStream(".localalbum/library.json").bufferedReader().use { it.readText() },
        )

        // Probe read-only SMB share updates ONLY smbReadOnly without touching safReadOnly
        fakeSession.writable = false
        assertFalse(backend.probeWritable())
        assertFalse(backend.isWritable)
        assertTrue(volume.smbReadOnly)
        assertFalse(volume.safReadOnly)

        assertThrowsSecurity {
            runBlocking { backend.writeAtomic("a.txt") { it.write(byteArrayOf(1)) } }
        }
        assertThrowsSecurity {
            runBlocking { backend.appendLine("a.txt", "line") }
        }
        assertThrowsSecurity {
            runBlocking { backend.deleteFile(".localalbum/library.json") }
        }

        // Stale idle session transport error is transparently retried on a fresh session without failing
        fakeSession.failNextReadWithIo = true
        val retriedContent = backend.openInputStream(".localalbum/library.json").bufferedReader().use { it.readText() }
        assertEquals("""{"libraryId":"lib-smb"}""", retriedContent)
        assertTrue("Single stale idle failure should recover without signaling transport failure", failureCalls.isEmpty())

        // Persistent/fresh transport failures trigger onTransportFailure callback
        fakeSession.persistentReadFailure = true
        var ioCaught = false
        try {
            backend.openInputStream(".localalbum/library.json").close()
        } catch (_: IOException) {
            ioCaught = true
        }
        assertTrue(ioCaught)
        assertEquals(listOf("lib-smb"), failureCalls)
        fakeSession.persistentReadFailure = false
        pool.close()
    }

    @Test
    fun smbStorageBackend_invalidatesSessionAfterMidStreamReadIoError() = runBlocking {
        val closedCount = java.util.concurrent.atomic.AtomicInteger(0)
        var createdCount = 0
        val pool = SmbConnectionPool(
            config = SmbPoolConfig(retryBackoffMs = listOf(1L)),
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession {
                    createdCount++
                    return object : SmbShareSession {
                        private var closedFlag = false
                        override val isConnected: Boolean get() = !closedFlag
                        override fun fileExists(shareRelPosix: String): Boolean = true
                        override fun folderExists(shareRelPosix: String): Boolean = true
                        override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? = null
                        override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
                        override fun mkdirs(shareRelDirPosix: String) = Unit
                        override fun openInputStream(shareRelPosix: String): InputStream = object : InputStream() {
                            override fun read(): Int = throw IOException("Mid-stream socket reset")
                        }
                        override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
                            throw UnsupportedOperationException()
                        }
                        override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
                        override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
                        override fun appendLine(shareRelPosix: String, line: String) = Unit
                        override fun deleteFile(shareRelPosix: String): Boolean = false
                        override fun probeWritable(probeShareRelPosix: String): Boolean = true
                        override fun close() {
                            if (!closedFlag) {
                                closedFlag = true
                                closedCount.incrementAndGet()
                            }
                        }
                    }
                }
            },
            sleeper = {},
        )
        val volume = LibraryVolumeEntity(
            libraryId = "lib-midstream",
            alias = "Midstream NAS",
            transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
            smbHost = "192.168.1.51",
            smbShare = "Media",
        )
        val backend = SmbStorageBackend(volume = volume, pool = pool)
        val stream = backend.openInputStream("a.jpg")
        var caught = false
        try {
            stream.read()
        } catch (_: IOException) {
            caught = true
        } finally {
            stream.close()
        }
        assertTrue(caught)
        assertEquals(0, pool.idleSessionCount(backend.endpoint))
        assertEquals(1, closedCount.get())
        assertEquals(1, createdCount)
        pool.close()
    }

    @Test
    fun smbStorageBackend_acceptsRootSlashAndBackslashSubdir_andRejectsInvalidSubdirs() = runBlocking {
        val fakeSession = FakeSmbShareSession()
        val pool = SmbConnectionPool(
            config = SmbPoolConfig(retryBackoffMs = listOf(1L)),
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession = fakeSession
            },
            sleeper = {},
        )
        val baseVol = LibraryVolumeEntity(
            libraryId = "lib-smb-root",
            alias = "NAS Root",
            transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
            smbHost = "192.168.1.50",
            smbShare = "Media",
        )

        for (rootSubdir in listOf("/", "\\", " / \\ ")) {
            fakeSession.files.clear()
            val backend = SmbStorageBackend(volume = baseVol.copy(smbSubdir = rootSubdir), pool = pool)
            backend.writeAtomic(".localalbum/library.json") { out ->
                out.write("""{"ok":true}""".toByteArray(Charsets.UTF_8))
            }
            assertTrue(
                "Root smbSubdir '$rootSubdir' should map to share root",
                fakeSession.files.containsKey(".localalbum/library.json"),
            )
        }

        for (badSubdir in listOf("a\\b", "../secret", ".", "a/../b", "a\u0000b")) {
            assertThrowsIllegalArgument {
                SmbStorageBackend(volume = baseVol.copy(smbSubdir = badSubdir), pool = pool)
            }
        }
        pool.close()
    }

    @Test
    fun smbConnectionPool_isTransportOrSessionError_walksFullCauseChain() {
        val multiHopTransport = SMBRuntimeException(
            ExecutionException(TransportException("socket reset")),
        )
        assertTrue(SmbConnectionPool.isTransportOrSessionError(multiHopTransport))

        val multiHopTimeout = SMBRuntimeException(
            ExecutionException(TimeoutException("smb read timed out")),
        )
        assertTrue(SmbConnectionPool.isTransportOrSessionError(multiHopTimeout))

        val wrappedNotFound = RuntimeException(
            ExecutionException(FileNotFoundException("missing.jpg")),
        )
        assertFalse(SmbConnectionPool.isTransportOrSessionError(wrappedNotFound))

        val wrappedAccessDenied = SMBRuntimeException(
            ExecutionException(
                SMBApiException(NtStatus.STATUS_ACCESS_DENIED.value, SMB2MessageCommandCode.SMB2_READ, null),
            ),
        )
        assertFalse(SmbConnectionPool.isTransportOrSessionError(wrappedAccessDenied))

        val wrappedDisconnect = SMBRuntimeException(
            ExecutionException(
                SMBApiException(NtStatus.STATUS_IO_TIMEOUT.value, SMB2MessageCommandCode.SMB2_READ, null),
            ),
        )
        assertTrue(SmbConnectionPool.isTransportOrSessionError(wrappedDisconnect))
    }

    @Test
    fun smbConnectionPool_failsFastWithoutBackoffOnFatalAuthAndNonTransientErrors() = runBlocking {
        val fatalErrors: List<Throwable> = listOf(
            NullPointerException("derivationKey is null"),
            IllegalArgumentException("bad endpoint"),
            SecurityException("denied"),
            SMBApiException(NtStatus.STATUS_LOGON_FAILURE.value, SMB2MessageCommandCode.SMB2_SESSION_SETUP, null),
            SMBApiException(NtStatus.STATUS_ACCESS_DENIED.value, SMB2MessageCommandCode.SMB2_TREE_CONNECT, null),
            SMBApiException(NtStatus.STATUS_BAD_NETWORK_NAME.value, SMB2MessageCommandCode.SMB2_TREE_CONNECT, null),
            SMBRuntimeException(
                ExecutionException(
                    SMBApiException(0xC000006AL, SMB2MessageCommandCode.SMB2_SESSION_SETUP, null),
                ),
            ),
        )
        val endpoint = SmbShareKey(host = "192.168.8.1", port = 445, share = "Renyxin7")

        for (error in fatalErrors) {
            val attempts = AtomicInteger(0)
            val sleeps = mutableListOf<Long>()
            val pool = SmbConnectionPool(
                config = SmbPoolConfig(),
                sessionFactory = object : SmbSessionFactory {
                    override fun openSession(
                        endpoint: SmbShareKey,
                        password: CharArray?,
                        config: SmbPoolConfig,
                    ): SmbShareSession {
                        attempts.incrementAndGet()
                        throw error
                    }
                },
                sleeper = { ms -> sleeps.add(ms) },
            )
            val thrown = runCatching { pool.acquireLease(endpoint) }.exceptionOrNull()
            assertTrue("Expected failure for ${error::class.java.simpleName}", thrown === error)
            assertEquals("Fatal error should fail on first attempt: $error", 1, attempts.get())
            assertTrue("Fatal error should not sleep backoff: $sleeps", sleeps.isEmpty())
            pool.close()
        }

        // Transient SMB error remains retryable
        val transientSmb = SMBApiException(
            NtStatus.STATUS_IO_TIMEOUT.value,
            SMB2MessageCommandCode.SMB2_SESSION_SETUP,
            null,
        )
        assertTrue(SmbConnectionPool.isRetryableSessionOpenError(transientSmb))
        assertTrue(SmbConnectionPool.isRetryableSessionOpenError(IOException("reset")))
    }

    @Test
    fun smbjSessionFactory_blankUsernameTriesGuestFirstThenAnonymousFallback() {
        val blankEndpoint = SmbShareKey(host = "192.168.8.1", port = 445, share = "Renyxin7", username = null)

        // 1. Blank username succeeds immediately with guest auth
        val tried1 = mutableListOf<AuthenticationContext>()
        val ok = SmbjSessionFactory.authenticateEndpoint(blankEndpoint, null) { auth ->
            tried1.add(auth)
            "guest-session"
        }
        assertEquals("guest-session", ok)
        assertEquals(1, tried1.size)
        assertTrue(tried1[0].isGuest)

        // 2. Guest rejected with SMBApiException -> falls back to anonymous
        val tried2 = mutableListOf<AuthenticationContext>()
        val fallbackOk = SmbjSessionFactory.authenticateEndpoint(blankEndpoint, null) { auth ->
            tried2.add(auth)
            if (auth.isGuest) {
                throw SMBApiException(
                    NtStatus.STATUS_LOGON_FAILURE.value,
                    SMB2MessageCommandCode.SMB2_SESSION_SETUP,
                    null,
                )
            }
            "anon-session"
        }
        assertEquals("anon-session", fallbackOk)
        assertEquals(2, tried2.size)
        assertTrue(tried2[0].isGuest)
        assertTrue(tried2[1].isAnonymous)

        // 3. Guest rejected AND anonymous throws SMB 3.1.1 NPE -> rethrows original SMBApiException
        val guestReject = SMBApiException(
            NtStatus.STATUS_LOGON_FAILURE.value,
            SMB2MessageCommandCode.SMB2_SESSION_SETUP,
            null,
        )
        val npe = NullPointerException("derivationKey is null")
        val thrown = runCatching {
            SmbjSessionFactory.authenticateEndpoint(blankEndpoint, null) { auth ->
                if (auth.isGuest) throw guestReject else throw npe
            }
        }.exceptionOrNull()
        assertTrue(thrown === guestReject)
        assertEquals(listOf(npe), thrown?.suppressed?.toList())

        // 4. Explicit username uses credentials directly without guest/anonymous
        val authEndpoint = blankEndpoint.copy(username = "alice", domain = "WORKGROUP")
        val tried4 = mutableListOf<AuthenticationContext>()
        SmbjSessionFactory.authenticateEndpoint(authEndpoint, "secret".toCharArray()) { auth ->
            tried4.add(auth)
            "user-session"
        }
        assertEquals(1, tried4.size)
        assertEquals("alice", tried4[0].username)
        assertEquals("WORKGROUP", tried4[0].domain)
        assertArrayEquals("secret".toCharArray(), tried4[0].password)
    }

    @Test
    fun smbjSessionFactory_configuresZeroSoTimeoutAndPreservesTransactTimeout() {
        val mobileConfig = SmbPoolConfig.forMobileRuntime()
        val smbConfig = SmbjSessionFactory.buildSmbConfig(mobileConfig)

        assertEquals(0, smbConfig.soTimeout)
        assertEquals(mobileConfig.readTimeoutMs, smbConfig.transactTimeout)
        assertEquals(SmbjSessionFactory.SMB_READ_BUFFER_BYTES, smbConfig.readBufferSize)
        assertEquals(SmbjSessionFactory.SMB_WRITE_BUFFER_BYTES, smbConfig.writeBufferSize)
    }

    @Test
    fun smbConnectionPool_releasesSemaphoreBeforeCloseAndUsesCloseImmediateOnInvalidationAndEvict() = runBlocking {
        val events = mutableListOf<String>()
        val endpoint = SmbShareKey(host = "192.168.8.1", port = 445, share = "Renyxin7")
        lateinit var pool: SmbConnectionPool
        val factory = object : SmbSessionFactory {
            override fun openSession(
                endpoint: SmbShareKey,
                password: CharArray?,
                config: SmbPoolConfig,
            ): SmbShareSession = object : SmbShareSession {
                private val closedFlag = AtomicBoolean(false)
                override val isConnected: Boolean get() = !closedFlag.get()
                override fun fileExists(shareRelPosix: String): Boolean = true
                override fun folderExists(shareRelPosix: String): Boolean = true
                override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? = null
                override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
                override fun mkdirs(shareRelDirPosix: String) = Unit
                override fun openInputStream(shareRelPosix: String): InputStream = ByteArrayInputStream(ByteArray(0))
                override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
                    throw UnsupportedOperationException()
                }
                override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
                override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
                override fun appendLine(shareRelPosix: String, line: String) = Unit
                override fun deleteFile(shareRelPosix: String): Boolean = false
                override fun probeWritable(probeShareRelPosix: String): Boolean = true
                override fun close() {
                    closedFlag.set(true)
                    events.add("close:permits=${pool.availablePermits(endpoint)}")
                }
                override fun closeImmediate() {
                    closedFlag.set(true)
                    events.add("closeImmediate:permits=${pool.availablePermits(endpoint)}")
                }
            }
        }
        pool = SmbConnectionPool(
            config = SmbPoolConfig(maxSessionsPerShare = 1, retryBackoffMs = listOf(1L)),
            sessionFactory = factory,
            sleeper = {},
        )

        val lease1 = pool.acquireLease(endpoint)
        assertEquals(0, pool.availablePermits(endpoint))
        lease1.release(invalidate = true)
        assertEquals(1, pool.availablePermits(endpoint))
        assertEquals(listOf("closeImmediate:permits=1"), events)

        events.clear()
        val lease2 = pool.acquireLease(endpoint)
        lease2.release(invalidate = false)
        assertEquals(1, pool.idleSessionCount(endpoint))
        pool.evictShare(endpoint)
        assertEquals(0, pool.idleSessionCount(endpoint))
        assertEquals(listOf("closeImmediate:permits=1"), events)
        pool.close()
    }

    @Test
    fun smbConnectionPool_evictShareCloseActive_closesLeasedSessionAndRestoresPermits() = runBlocking {
        val events = mutableListOf<String>()
        val endpoint = SmbShareKey(host = "192.168.8.1", port = 445, share = "ActiveEvict")
        lateinit var pool: SmbConnectionPool
        pool = SmbConnectionPool(
            config = SmbPoolConfig(maxSessionsPerShare = 1, retryBackoffMs = listOf(1L)),
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession = object : SmbShareSession {
                    private val closedFlag = AtomicBoolean(false)
                    override val isConnected: Boolean get() = !closedFlag.get()
                    override fun fileExists(shareRelPosix: String): Boolean = false
                    override fun folderExists(shareRelPosix: String): Boolean = true
                    override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? = null
                    override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
                    override fun mkdirs(shareRelDirPosix: String) = Unit
                    override fun openInputStream(shareRelPosix: String): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
                        throw UnsupportedOperationException()
                    }
                    override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
                    override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
                    override fun appendLine(shareRelPosix: String, line: String) = Unit
                    override fun deleteFile(shareRelPosix: String): Boolean = false
                    override fun probeWritable(probeShareRelPosix: String): Boolean = true
                    override fun close() {
                        closedFlag.set(true)
                        events.add("close")
                    }
                    override fun closeImmediate() {
                        closedFlag.set(true)
                        events.add("closeImmediate")
                    }
                }
            },
            sleeper = {},
        )

        val lease = pool.acquireLease(endpoint)
        assertEquals(0, pool.availablePermits(endpoint))

        // Default evictShare does not kill active leased session
        pool.evictShare(endpoint)
        assertTrue(events.isEmpty())
        assertTrue(lease.session.isConnected)

        // closeActive = true force-closes the active leased session immediately
        pool.evictShare(endpoint, closeActive = true)
        assertEquals(listOf("closeImmediate"), events)
        assertFalse(lease.session.isConnected)

        // Releasing the invalidated lease restores permits without returning dead session to idle
        lease.release(invalidate = false)
        assertEquals(1, pool.availablePermits(endpoint))
        assertEquals(0, pool.idleSessionCount(endpoint))
        pool.close()
    }

    @Test
    fun smbStorageBackend_leaseBoundInputStream_releasesInvalidatedLeaseBeforeDelegateClose() = runBlocking {
        val events = mutableListOf<String>()
        val endpoint = SmbShareKey(host = "192.168.8.1", port = 445, share = "Renyxin7")
        val pool = SmbConnectionPool(
            config = SmbPoolConfig(maxSessionsPerShare = 1, retryBackoffMs = listOf(1L)),
            sessionFactory = object : SmbSessionFactory {
                override fun openSession(
                    endpoint: SmbShareKey,
                    password: CharArray?,
                    config: SmbPoolConfig,
                ): SmbShareSession = object : SmbShareSession {
                    private val closedFlag = AtomicBoolean(false)
                    override val isConnected: Boolean get() = !closedFlag.get()
                    override fun fileExists(shareRelPosix: String): Boolean = true
                    override fun folderExists(shareRelPosix: String): Boolean = true
                    override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? = null
                    override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> = emptyList()
                    override fun mkdirs(shareRelDirPosix: String) = Unit
                    override fun openInputStream(shareRelPosix: String): InputStream = object : InputStream() {
                        override fun read(): Int = throw IOException("mid-stream timeout")
                        override fun close() {
                            events.add("delegateClose")
                        }
                    }
                    override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
                        throw UnsupportedOperationException()
                    }
                    override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) = Unit
                    override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) = Unit
                    override fun appendLine(shareRelPosix: String, line: String) = Unit
                    override fun deleteFile(shareRelPosix: String): Boolean = false
                    override fun probeWritable(probeShareRelPosix: String): Boolean = true
                    override fun close() {
                        closedFlag.set(true)
                        events.add("sessionClose")
                    }
                    override fun closeImmediate() {
                        closedFlag.set(true)
                        events.add("sessionCloseImmediate")
                    }
                }
            },
            sleeper = {},
        )
        val backend = SmbStorageBackend(
            volume = LibraryVolumeEntity(
                libraryId = "lib-order",
                alias = "NAS",
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = endpoint.host,
                smbPort = endpoint.port,
                smbShare = endpoint.share,
            ),
            pool = pool,
        )

        val stream = backend.openInputStream("2026/a.jpg")
        try {
            stream.read()
        } catch (_: IOException) {
        } finally {
            stream.close()
        }

        assertEquals(listOf("sessionCloseImmediate", "delegateClose"), events)
        assertEquals(1, pool.availablePermits(endpoint))
        pool.close()
    }

    private class FakeSmbShareSession(
        private val onClose: () -> Unit = {},
    ) : SmbShareSession {
        val files = linkedMapOf<String, ByteArray>()
        var writable: Boolean = true
        var failNextReadWithIo: Boolean = false
        var persistentReadFailure: Boolean = false
        var closed: Boolean = false

        override val isConnected: Boolean
            get() = !closed

        override fun fileExists(shareRelPosix: String): Boolean = files.containsKey(shareRelPosix)

        override fun folderExists(shareRelPosix: String): Boolean =
            shareRelPosix.isEmpty() || files.keys.any { it.startsWith("$shareRelPosix/") }

        override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? {
            val bytes = files[shareRelPosix] ?: return if (folderExists(shareRelPosix)) {
                StorageFileStat(reportedRelPath, true, 0L, 1_000L)
            } else {
                null
            }
            return StorageFileStat(reportedRelPath, false, bytes.size.toLong(), 1_000L)
        }

        override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> {
            val prefix = if (shareRelDirPosix.isEmpty()) "" else "$shareRelDirPosix/"
            return files.keys
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix) }
                .filter { '/' !in it }
                .map { name ->
                    val full = prefix + name
                    val bytes = files.getValue(full)
                    StorageEntry(
                        name = name,
                        relPath = if (baseReportedDir.isEmpty()) name else "$baseReportedDir/$name",
                        isDirectory = false,
                        byteSize = bytes.size.toLong(),
                        modifiedAtMs = 1_000L,
                    )
                }
        }

        override fun mkdirs(shareRelDirPosix: String) = Unit

        override fun openInputStream(shareRelPosix: String): InputStream {
            if (persistentReadFailure) {
                throw IOException("Persistent SMB transport loss")
            }
            if (failNextReadWithIo) {
                failNextReadWithIo = false
                throw IOException("Simulated SMB transport loss")
            }
            val data = files[shareRelPosix]
                ?: throw FileNotFoundException("Missing $shareRelPosix")
            return ByteArrayInputStream(data)
        }

        override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
            val data = files[shareRelPosix]
                ?: throw FileNotFoundException("Missing $shareRelPosix")
            return object : SeekableMediaReader {
                override val length: Long = data.size.toLong()
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    if (offset >= data.size) return -1
                    val toCopy = minOf(length, data.size - offset.toInt())
                    System.arraycopy(data, offset.toInt(), buffer, destOffset, toCopy)
                    return toCopy
                }
                override fun close() = Unit
            }
        }

        override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) {
            if (!writable) throw SecurityException("Read-only share")
            val out = ByteArrayOutputStream()
            writer(out)
            files[shareRelPosix] = out.toByteArray()
        }

        override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) {
            if (!writable) throw SecurityException("Read-only share")
            val data = files.remove(fromShareRelPosix)
                ?: throw FileNotFoundException("Missing staging $fromShareRelPosix")
            files[toShareRelPosix] = data
        }

        override fun appendLine(shareRelPosix: String, line: String) {
            if (!writable) throw SecurityException("Read-only share")
            val prev = files[shareRelPosix] ?: ByteArray(0)
            files[shareRelPosix] = prev + (line + "\n").toByteArray(Charsets.UTF_8)
        }

        override fun deleteFile(shareRelPosix: String): Boolean {
            if (!writable) throw SecurityException("Read-only share")
            return files.remove(shareRelPosix) != null
        }

        override fun probeWritable(probeShareRelPosix: String): Boolean = writable

        override fun close() {
            if (!closed) {
                closed = true
                onClose()
            }
        }
    }

    private fun sha256Hex(text: String): String =
        sha256BytesHex(text.toByteArray(Charsets.UTF_8))

    private fun sha256BytesHex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private inline fun assertThrowsIllegalArgument(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }

    private inline fun assertThrowsSecurity(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue("Expected SecurityException", threw)
    }
}
