package com.renyxin.localalbum.core.storage

import com.hierynomus.mserref.NtStatus
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Arrays
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

data class SmbShareKey(
    val host: String,
    val port: Int = 445,
    val share: String,
    val username: String? = null,
    val domain: String? = null,
    val credentialKey: String? = null,
) {
    fun normalized(): SmbShareKey = copy(
        host = host.trim().lowercase(Locale.ROOT),
        share = share.trim(),
        username = username?.trim()?.takeIf { it.isNotEmpty() },
        domain = domain?.trim()?.takeIf { it.isNotEmpty() },
        credentialKey = credentialKey?.trim()?.takeIf { it.isNotEmpty() },
    )
}

data class SmbPoolConfig(
    val maxSessionsPerShare: Int = DEFAULT_MAX_SESSIONS_PER_SHARE,
    val idleTtlMs: Long = DEFAULT_IDLE_TTL_MS,
    val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    val retryBackoffMs: List<Long> = DEFAULT_RETRY_BACKOFF_MS,
    val interactiveReservedPermits: Int = PriorityPermitGate.DEFAULT_INTERACTIVE_RESERVED,
    val prefetchInteractiveHeadroom: Int = PriorityPermitGate.DEFAULT_PREFETCH_HEADROOM,
) {
    init {
        require(maxSessionsPerShare >= 1) { "maxSessionsPerShare must be >= 1" }
        require(idleTtlMs > 0L) { "idleTtlMs must be > 0" }
        require(connectTimeoutMs > 0L) { "connectTimeoutMs must be > 0" }
        require(readTimeoutMs > 0L) { "readTimeoutMs must be > 0" }
        require(interactiveReservedPermits >= 0) { "interactiveReservedPermits must be >= 0" }
        require(prefetchInteractiveHeadroom >= 0) { "prefetchInteractiveHeadroom must be >= 0" }
    }

    companion object {
        const val DEFAULT_MAX_SESSIONS_PER_SHARE = 2
        const val DEFAULT_IDLE_TTL_MS = 60_000L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 2_000L
        const val DEFAULT_READ_TIMEOUT_MS = 5_000L
        val DEFAULT_RETRY_BACKOFF_MS = listOf(200L, 500L, 1500L)

        fun forMobileRuntime(): SmbPoolConfig = SmbPoolConfig(
            maxSessionsPerShare = 8,
            idleTtlMs = 45_000L,
            connectTimeoutMs = 4_000L,
            readTimeoutMs = 12_000L,
            interactiveReservedPermits = PriorityPermitGate.DEFAULT_INTERACTIVE_RESERVED,
            prefetchInteractiveHeadroom = PriorityPermitGate.DEFAULT_PREFETCH_HEADROOM,
        )
    }
}

interface SmbShareSession : Closeable {
    val isConnected: Boolean

    fun fileExists(shareRelPosix: String): Boolean

    fun folderExists(shareRelPosix: String): Boolean

    fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat?

    fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry>

    fun mkdirs(shareRelDirPosix: String)

    fun openInputStream(shareRelPosix: String): InputStream

    fun openRandomAccess(shareRelPosix: String): SeekableMediaReader

    fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit)

    fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String)

    fun appendLine(shareRelPosix: String, line: String)

    fun deleteFile(shareRelPosix: String): Boolean

    fun probeWritable(probeShareRelPosix: String): Boolean

    fun closeImmediate() {
        close()
    }
}

interface SmbSessionFactory {
    fun openSession(
        endpoint: SmbShareKey,
        password: CharArray?,
        config: SmbPoolConfig,
    ): SmbShareSession
}

class SmbConnectionPool(
    private val credentialStore: SmbCredentialStore? = null,
    val config: SmbPoolConfig = SmbPoolConfig(),
    private val sessionFactory: SmbSessionFactory = SmbjSessionFactory(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { ms -> delay(ms) },
) : Closeable {

    internal data class IdleEntry(
        val session: SmbShareSession,
        val lastUsedAtMs: Long,
    )

    internal class SharePool(
        maxPermits: Int,
        interactiveReservedPermits: Int,
        prefetchInteractiveHeadroom: Int,
    ) {
        val permitGate = PriorityPermitGate(
            totalPermits = maxPermits,
            interactiveReservedPermits = interactiveReservedPermits,
            prefetchInteractiveHeadroom = prefetchInteractiveHeadroom,
        )
        val lock = Any()
        val idle = ArrayDeque<IdleEntry>()
        val active = LinkedHashSet<SmbShareSession>()
        var epoch: Long = 0L
    }

    class LeasedSession internal constructor(
        private val pool: SmbConnectionPool,
        private val key: SmbShareKey,
        private val sharePool: SharePool,
        private val acquiredEpoch: Long,
        val session: SmbShareSession,
        val reusedFromIdle: Boolean = false,
        val priority: SmbIoPriority = SmbIoPriority.INTERACTIVE,
    ) : Closeable {
        @Volatile
        private var released = false

        fun release(invalidate: Boolean = false) {
            if (released) return
            synchronized(this) {
                if (released) return
                released = true
            }
            pool.releaseLease(key, sharePool, acquiredEpoch, session, invalidate, priority)
        }

        override fun close() {
            release(invalidate = false)
        }
    }

    private val pools = ConcurrentHashMap<SmbShareKey, SharePool>()

    @Volatile
    private var closed = false

    suspend fun <T> withSession(
        endpoint: SmbShareKey,
        block: suspend (SmbShareSession) -> T,
    ): T = withSession(endpoint, transientPassword = null, block = block)

    suspend fun <T> withSession(
        endpoint: SmbShareKey,
        transientPassword: CharArray? = null,
        block: suspend (SmbShareSession) -> T,
    ): T {
        val retrySchedule = booleanArrayOf(true, false)
        for (allowIdleReuse in retrySchedule) {
            val lease = acquireLease(endpoint, transientPassword, allowIdleReuse = allowIdleReuse)
            var broken = false
            try {
                return block(lease.session)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (isTransportOrSessionError(t)) {
                    broken = true
                    if (allowIdleReuse && lease.reusedFromIdle) {
                        continue
                    }
                }
                throw t
            } finally {
                lease.release(invalidate = broken)
            }
        }
        error("Unreachable")
    }

    suspend fun acquireLease(
        endpoint: SmbShareKey,
        transientPassword: CharArray? = null,
        allowIdleReuse: Boolean = true,
        priority: SmbIoPriority? = null,
    ): LeasedSession {
        check(!closed) { "SmbConnectionPool is closed" }
        val resolvedPriority = priority
            ?: currentCoroutineContext()[SmbPriorityContext]?.priority
            ?: SmbIoPriority.INTERACTIVE
        val normKey = endpoint.normalized()
        val sharePool = pools.computeIfAbsent(normKey) {
            SharePool(
                maxPermits = config.maxSessionsPerShare,
                interactiveReservedPermits = config.interactiveReservedPermits,
                prefetchInteractiveHeadroom = config.prefetchInteractiveHeadroom,
            )
        }
        evictExpiredInPool(sharePool)
        sharePool.permitGate.acquire(resolvedPriority)
        return try {
            val now = clockMs()
            var candidate: SmbShareSession? = null
            var epochAtAcquire: Long
            val deadToForceClose = ArrayList<SmbShareSession>()
            val expiredToClose = ArrayList<SmbShareSession>()
            synchronized(sharePool.lock) {
                epochAtAcquire = sharePool.epoch
                if (allowIdleReuse) {
                    while (sharePool.idle.isNotEmpty()) {
                        val entry = sharePool.idle.removeLast()
                        if (!entry.session.isConnected) {
                            deadToForceClose.add(entry.session)
                        } else if ((now - entry.lastUsedAtMs) >= config.idleTtlMs) {
                            expiredToClose.add(entry.session)
                        } else {
                            candidate = entry.session
                            break
                        }
                    }
                }
            }
            deadToForceClose.forEach { runCatching { it.closeImmediate() } }
            expiredToClose.forEach { runCatching { it.close() } }
            val reusedFromIdle = candidate != null
            val session = candidate ?: openSessionWithRetry(normKey, transientPassword)
            val evictedDuringOpen = synchronized(sharePool.lock) {
                if (closed || sharePool.epoch != epochAtAcquire) {
                    true
                } else {
                    sharePool.active.add(session)
                    false
                }
            }
            if (evictedDuringOpen) {
                runCatching { session.closeImmediate() }
                throw IOException("SMB share '${normKey.host}/${normKey.share}' was evicted during session open")
            }
            LeasedSession(
                pool = this,
                key = normKey,
                sharePool = sharePool,
                acquiredEpoch = epochAtAcquire,
                session = session,
                reusedFromIdle = reusedFromIdle,
                priority = resolvedPriority,
            )
        } catch (t: Throwable) {
            sharePool.permitGate.release(resolvedPriority)
            throw t
        }
    }

    private suspend fun openSessionWithRetry(
        endpoint: SmbShareKey,
        transientPassword: CharArray? = null,
    ): SmbShareSession {
        var lastError: Throwable? = null
        val maxRetries = config.retryBackoffMs.size
        for (attempt in 0..maxRetries) {
            val storedSecret = endpoint.credentialKey?.let { key ->
                credentialStore?.getSecret(key)
            }
            val secret = storedSecret ?: transientPassword?.copyOf()
            try {
                return sessionFactory.openSession(endpoint, secret, config)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                lastError = t
                if (attempt < maxRetries && isRetryableSessionOpenError(t)) {
                    sleeper(config.retryBackoffMs[attempt])
                } else {
                    break
                }
            } finally {
                if (secret != null) {
                    Arrays.fill(secret, '\u0000')
                }
            }
        }
        throw lastError ?: IOException("Failed to open SMB session for ${endpoint.host}/${endpoint.share}")
    }

    private fun releaseLease(
        key: SmbShareKey,
        sharePool: SharePool,
        acquiredEpoch: Long,
        session: SmbShareSession,
        invalidate: Boolean,
        priority: SmbIoPriority,
    ) {
        var shouldClose = false
        var forceImmediate = false
        try {
            val now = clockMs()
            shouldClose = closed || invalidate || !session.isConnected
            forceImmediate = shouldClose
            synchronized(sharePool.lock) {
                sharePool.active.remove(session)
                if (!shouldClose) {
                    if (sharePool.epoch != acquiredEpoch ||
                        sharePool.idle.size >= config.maxSessionsPerShare
                    ) {
                        shouldClose = true
                    } else {
                        sharePool.idle.addLast(IdleEntry(session, now))
                    }
                }
            }
        } finally {
            sharePool.permitGate.release(priority)
        }
        if (shouldClose) {
            runCatching {
                if (forceImmediate) session.closeImmediate() else session.close()
            }
        }
    }

    fun evictExpiredIdle(): Int {
        var evicted = 0
        for (sharePool in pools.values) {
            evicted += evictExpiredInPool(sharePool)
        }
        return evicted
    }

    private fun evictExpiredInPool(sharePool: SharePool): Int {
        val now = clockMs()
        val deadToForceClose = ArrayList<SmbShareSession>()
        val expiredToClose = ArrayList<SmbShareSession>()
        synchronized(sharePool.lock) {
            val iterator = sharePool.idle.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (!entry.session.isConnected) {
                    iterator.remove()
                    deadToForceClose.add(entry.session)
                } else if ((now - entry.lastUsedAtMs) >= config.idleTtlMs) {
                    iterator.remove()
                    expiredToClose.add(entry.session)
                }
            }
        }
        deadToForceClose.forEach { runCatching { it.closeImmediate() } }
        expiredToClose.forEach { runCatching { it.close() } }
        return deadToForceClose.size + expiredToClose.size
    }

    fun evictShare(endpoint: SmbShareKey, closeActive: Boolean = false) {
        val normKey = endpoint.normalized()
        val sharePool = pools[normKey] ?: return
        val toClose = ArrayList<SmbShareSession>()
        synchronized(sharePool.lock) {
            sharePool.epoch++
            while (sharePool.idle.isNotEmpty()) {
                toClose.add(sharePool.idle.removeFirst().session)
            }
            if (closeActive) {
                toClose.addAll(sharePool.active)
                sharePool.active.clear()
            }
        }
        toClose.forEach { runCatching { it.closeImmediate() } }
    }

    fun idleSessionCount(endpoint: SmbShareKey): Int {
        val sharePool = pools[endpoint.normalized()] ?: return 0
        return synchronized(sharePool.lock) { sharePool.idle.size }
    }

    fun availablePermits(endpoint: SmbShareKey): Int {
        val sharePool = pools[endpoint.normalized()] ?: return config.maxSessionsPerShare
        return (config.maxSessionsPerShare - sharePool.permitGate.activeTotalCount()).coerceAtLeast(0)
    }

    override fun close() {
        closed = true
        val toClose = ArrayList<SmbShareSession>()
        for (sharePool in pools.values) {
            synchronized(sharePool.lock) {
                sharePool.epoch++
                while (sharePool.idle.isNotEmpty()) {
                    toClose.add(sharePool.idle.removeFirst().session)
                }
                toClose.addAll(sharePool.active)
                sharePool.active.clear()
            }
        }
        pools.clear()
        toClose.forEach { runCatching { it.closeImmediate() } }
        val closeableFactory = sessionFactory as? Closeable
        if (closeableFactory != null) {
            runCatching { closeableFactory.close() }
        }
    }

    companion object {
        private const val STATUS_CODE_MEDIA_WRITE_PROTECTED = 0xC00000A2L
        private const val STATUS_CODE_WRONG_PASSWORD = 0xC000006AL
        private const val STATUS_CODE_ACCOUNT_LOCKED_OUT = 0xC0000234L

        internal fun isRetryableSessionOpenError(t: Throwable): Boolean {
            val chain = generateSequence(t) { cur -> cur.cause?.takeIf { it !== cur } }
                .take(32)
                .toList()
            for (cause in chain) {
                if (cause is Error ||
                    cause is NullPointerException ||
                    cause is IllegalArgumentException ||
                    cause is IllegalStateException ||
                    cause is SecurityException
                ) {
                    return false
                }
                if (cause is SMBApiException) {
                    val status = cause.status
                    val fatalAuthOrShare = status == NtStatus.STATUS_LOGON_FAILURE ||
                        status == NtStatus.STATUS_ACCESS_DENIED ||
                        status == NtStatus.STATUS_PASSWORD_EXPIRED ||
                        status == NtStatus.STATUS_ACCOUNT_DISABLED ||
                        status == NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED ||
                        status == NtStatus.STATUS_BAD_NETWORK_NAME ||
                        status == NtStatus.STATUS_BAD_NETWORK_PATH ||
                        cause.statusCode == STATUS_CODE_WRONG_PASSWORD ||
                        cause.statusCode == STATUS_CODE_ACCOUNT_LOCKED_OUT
                    return !fatalAuthOrShare
                }
            }
            return true
        }

        internal fun isTransportOrSessionError(t: Throwable): Boolean {
            val chain = generateSequence(t) { cur -> cur.cause?.takeIf { it !== cur } }
                .take(32)
                .toList()
            for (cause in chain) {
                if (cause is FileNotFoundException ||
                    cause is SecurityException ||
                    cause is IllegalArgumentException
                ) {
                    return false
                }
                if (cause is SMBApiException) {
                    val status = cause.status
                    return status != NtStatus.STATUS_OBJECT_NAME_NOT_FOUND &&
                        status != NtStatus.STATUS_OBJECT_PATH_NOT_FOUND &&
                        status != NtStatus.STATUS_NO_SUCH_FILE &&
                        status != NtStatus.STATUS_ACCESS_DENIED &&
                        cause.statusCode != STATUS_CODE_MEDIA_WRITE_PROTECTED &&
                        status != NtStatus.STATUS_OBJECT_NAME_COLLISION &&
                        status != NtStatus.STATUS_DELETE_PENDING
                }
            }
            return chain.any { it is IOException || it is java.util.concurrent.TimeoutException }
        }
    }
}

class SmbjSessionFactory : SmbSessionFactory, Closeable {
    private val configsByTimeout = ConcurrentHashMap<Pair<Long, Long>, SmbConfig>()
    private val closeThreadSeq = AtomicInteger(0)
    private val gracefulCloseExecutor: ExecutorService = ThreadPoolExecutor(
        0,
        4,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(16),
    ) { runnable ->
        Thread(runnable, "smb-session-close-${closeThreadSeq.incrementAndGet()}").apply {
            isDaemon = true
        }
    }

    override fun openSession(
        endpoint: SmbShareKey,
        password: CharArray?,
        config: SmbPoolConfig,
    ): SmbShareSession {
        val smbConfig = configsByTimeout.computeIfAbsent(config.connectTimeoutMs to config.readTimeoutMs) {
            buildSmbConfig(config)
        }
        // Dedicated client+Connection per pooled session keeps Pooled.leases == 1 so PacketReader errors
        // tear down the dead TCP socket immediately and avoids multi-session quirks on router servers.
        val client = SMBClient(smbConfig)
        val connection = try {
            client.connect(endpoint.host, endpoint.port)
        } catch (t: Throwable) {
            runCatching { client.close() }
            throw t
        }
        return try {
            val session = authenticateEndpoint(endpoint, password) { auth ->
                connection.authenticate(auth)
            }
            val connectedShare = session.connectShare(endpoint.share)
            val share = connectedShare as? DiskShare
                ?: throw IOException("SMB share '${endpoint.share}' is not a DiskShare")
            SmbjShareSession(client, connection, session, share, gracefulCloseExecutor)
        } catch (t: Throwable) {
            runCatching { connection.close(true) }
            runCatching { client.close() }
            throw t
        }
    }

    override fun close() {
        gracefulCloseExecutor.shutdownNow()
        configsByTimeout.clear()
    }

    companion object {
        internal const val SMB_READ_BUFFER_BYTES = 2 * 1024 * 1024
        internal const val SMB_WRITE_BUFFER_BYTES = 1024 * 1024
        private const val SOCKET_RCVBUF_BYTES = 2 * 1024 * 1024
        private const val SOCKET_SNDBUF_BYTES = 1024 * 1024

        internal fun buildSmbConfig(config: SmbPoolConfig): SmbConfig =
            SmbConfig.builder()
                .withMultiProtocolNegotiate(true)
                .withReadBufferSize(SMB_READ_BUFFER_BYTES)
                .withWriteBufferSize(SMB_WRITE_BUFFER_BYTES)
                .withDfsEnabled(false)
                .withTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
                // Keep socket read timeout infinite (smbj default) so idle PacketReader threads do not abort.
                .withSoTimeout(0L, TimeUnit.MILLISECONDS)
                .withSocketFactory(ConnectTimeoutSocketFactory(config.connectTimeoutMs.toInt()))
                .build()

        internal fun <S> authenticateEndpoint(
            endpoint: SmbShareKey,
            password: CharArray?,
            authenticator: (AuthenticationContext) -> S,
        ): S {
            if (!endpoint.username.isNullOrBlank()) {
                return authenticator(
                    AuthenticationContext(endpoint.username, password ?: CharArray(0), endpoint.domain),
                )
            }
            // smbj 0.13.0 throws NullPointerException (derivationKey == null) for anonymous() on SMB 3.1.1;
            // authenticate as guest first (standard for passwordless Samba/router shares), and fall back to
            // anonymous only when the server explicitly rejects guest via SMBApiException.
            return try {
                authenticator(AuthenticationContext.guest())
            } catch (guestError: SMBApiException) {
                try {
                    authenticator(AuthenticationContext.anonymous())
                } catch (anonError: Throwable) {
                    guestError.addSuppressed(anonError)
                    throw guestError
                }
            }
        }
    }

    private class ConnectTimeoutSocketFactory(
        private val connectTimeoutMs: Int,
    ) : SocketFactory() {
        private fun configureSocket(socket: Socket): Socket = socket.apply {
            tcpNoDelay = true
            keepAlive = true
            runCatching { receiveBufferSize = SOCKET_RCVBUF_BYTES }
            runCatching { sendBufferSize = SOCKET_SNDBUF_BYTES }
        }

        override fun createSocket(): Socket = configureSocket(Socket())

        override fun createSocket(host: String, port: Int): Socket =
            configureSocket(Socket()).apply {
                connect(InetSocketAddress(host, port), connectTimeoutMs)
            }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            configureSocket(Socket()).apply {
                bind(InetSocketAddress(localHost, localPort))
                connect(InetSocketAddress(host, port), connectTimeoutMs)
            }

        override fun createSocket(host: InetAddress, port: Int): Socket =
            configureSocket(Socket()).apply {
                connect(InetSocketAddress(host, port), connectTimeoutMs)
            }

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = configureSocket(Socket()).apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port), connectTimeoutMs)
        }
    }
}

private class SmbjShareSession(
    private val client: SMBClient,
    private val connection: Connection,
    private val session: Session,
    private val share: DiskShare,
    private val closeExecutor: ExecutorService,
) : SmbShareSession {
    private val closedFlag = AtomicBoolean(false)

    override val isConnected: Boolean
        get() = !closedFlag.get() && connection.isConnected && share.isConnected

    override fun fileExists(shareRelPosix: String): Boolean {
        val smbPath = toSmbPath(shareRelPosix)
        if (smbPath.isEmpty()) return false
        return share.fileExists(smbPath)
    }

    override fun folderExists(shareRelPosix: String): Boolean {
        val smbPath = toSmbPath(shareRelPosix)
        return if (smbPath.isEmpty()) share.isConnected else share.folderExists(smbPath)
    }

    override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? {
        val smbPath = toSmbPath(shareRelPosix)
        if (smbPath.isEmpty()) {
            return if (share.isConnected) {
                StorageFileStat(reportedRelPath, isDirectory = true, byteSize = 0L, modifiedAtMs = 0L)
            } else {
                null
            }
        }
        return try {
            val info = share.getFileInformation(smbPath)
            val isDir = info.standardInformation.isDirectory
            StorageFileStat(
                relPath = reportedRelPath,
                isDirectory = isDir,
                byteSize = if (isDir) 0L else info.standardInformation.endOfFile,
                modifiedAtMs = info.basicInformation.lastWriteTime.toEpochMillis(),
            )
        } catch (e: SMBApiException) {
            if (isMissingStatus(e.status)) null else throw e
        }
    }

    override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> {
        val smbDir = toSmbPath(shareRelDirPosix)
        val entries = try {
            share.list(smbDir)
        } catch (e: SMBApiException) {
            if (isMissingStatus(e.status)) return emptyList()
            throw e
        }
        return entries
            .mapNotNull { entry ->
                val name = entry.fileName
                if (name == "." || name == "..") return@mapNotNull null
                val isDir = (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                val childRel = if (baseReportedDir.isEmpty()) name else "$baseReportedDir/$name"
                StorageEntry(
                    name = name,
                    relPath = childRel,
                    isDirectory = isDir,
                    byteSize = if (isDir) 0L else entry.endOfFile,
                    modifiedAtMs = entry.lastWriteTime.toEpochMillis(),
                )
            }
            .sortedBy { it.name }
    }

    override fun mkdirs(shareRelDirPosix: String) {
        val parts = shareRelDirPosix.split('/').filter { it.isNotEmpty() }
        var acc = ""
        for (part in parts) {
            acc = if (acc.isEmpty()) part else "$acc\\$part"
            if (!share.folderExists(acc)) {
                try {
                    share.mkdir(acc)
                } catch (e: SMBApiException) {
                    if (e.status != NtStatus.STATUS_OBJECT_NAME_COLLISION && !share.folderExists(acc)) {
                        throw e
                    }
                }
            }
        }
    }

    override fun openInputStream(shareRelPosix: String): InputStream {
        val smbPath = toSmbPath(shareRelPosix)
        val smbFile = try {
            share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            )
        } catch (e: SMBApiException) {
            if (isMissingStatus(e.status)) {
                throw FileNotFoundException("SMB media file not found: $shareRelPosix").initCause(e)
            }
            throw e
        }
        val delegate = smbFile.inputStream
        return object : FilterInputStream(delegate) {
            @Volatile
            private var closedFlag = false
            override fun close() {
                if (closedFlag) return
                closedFlag = true
                try {
                    super.close()
                } finally {
                    runCatching { smbFile.close() }
                }
            }
        }
    }

    override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
        val smbPath = toSmbPath(shareRelPosix)
        val smbFile = try {
            share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            )
        } catch (e: SMBApiException) {
            if (isMissingStatus(e.status)) {
                throw FileNotFoundException("SMB media file not found: $shareRelPosix").initCause(e)
            }
            throw e
        }
        val totalLength = try {
            smbFile.getFileInformation(FileStandardInformation::class.java).endOfFile
        } catch (t: Throwable) {
            runCatching { smbFile.close() }
            throw t
        }
        return object : SeekableMediaReader {
            private val lock = Any()
            override val length: Long = totalLength

            override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                require(offset >= 0L) { "offset must be >= 0: $offset" }
                require(destOffset >= 0 && length >= 0 && destOffset + length <= buffer.size) {
                    "Invalid buffer slice destOffset=$destOffset length=$length size=${buffer.size}"
                }
                if (length == 0) return 0
                synchronized(lock) {
                    if (offset >= totalLength) return -1
                    return smbFile.read(buffer, offset, destOffset, length)
                }
            }

            override fun close() {
                synchronized(lock) {
                    runCatching { smbFile.close() }
                }
            }
        }
    }

    override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) {
        val smbPath = toSmbPath(shareRelPosix)
        val smbFile = share.openFile(
            smbPath,
            EnumSet.of(AccessMask.GENERIC_WRITE),
            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF,
            null,
        )
        try {
            smbFile.outputStream.use { out ->
                writer(out)
                out.flush()
            }
        } finally {
            runCatching { smbFile.close() }
        }
    }

    override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) {
        val fromSmb = toSmbPath(fromShareRelPosix)
        val toSmb = toSmbPath(toShareRelPosix)
        val smbFile = share.openFile(
            fromSmb,
            EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_WRITE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        try {
            smbFile.rename(toSmb, true)
        } finally {
            runCatching { smbFile.close() }
        }
    }

    override fun appendLine(shareRelPosix: String, line: String) {
        val smbPath = toSmbPath(shareRelPosix)
        val smbFile = share.openFile(
            smbPath,
            EnumSet.of(
                AccessMask.FILE_APPEND_DATA,
                AccessMask.FILE_READ_ATTRIBUTES,
                AccessMask.SYNCHRONIZE,
            ),
            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN_IF,
            null,
        )
        try {
            smbFile.getOutputStream(true).use { out ->
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } finally {
            runCatching { smbFile.close() }
        }
    }

    override fun deleteFile(shareRelPosix: String): Boolean {
        val smbPath = toSmbPath(shareRelPosix)
        if (!share.fileExists(smbPath)) return false
        share.rm(smbPath)
        return true
    }

    override fun probeWritable(probeShareRelPosix: String): Boolean {
        val smbPath = toSmbPath(probeShareRelPosix)
        return try {
            val smbFile = share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                null,
            )
            try {
                smbFile.deleteOnClose()
            } finally {
                runCatching { smbFile.close() }
            }
            true
        } catch (e: SMBApiException) {
            if (e.status == NtStatus.STATUS_ACCESS_DENIED ||
                e.statusCode == 0xC00000A2L
            ) {
                false
            } else {
                throw e
            }
        }
    }

    override fun closeImmediate() {
        if (!closedFlag.compareAndSet(false, true)) return
        runCatching { connection.close(true) }
        runCatching { client.close() }
    }

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        try {
            closeExecutor.execute {
                if (connection.isConnected) {
                    runCatching { share.close() }
                    runCatching { session.close() }
                }
                runCatching { connection.close(true) }
                runCatching { client.close() }
            }
        } catch (_: Throwable) {
            runCatching { connection.close(true) }
            runCatching { client.close() }
        }
    }

    private fun toSmbPath(shareRelPosix: String): String =
        shareRelPosix.replace('/', '\\')

    private fun isMissingStatus(status: NtStatus): Boolean =
        status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND ||
            status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND ||
            status == NtStatus.STATUS_NO_SUCH_FILE ||
            status == NtStatus.STATUS_DELETE_PENDING
}
