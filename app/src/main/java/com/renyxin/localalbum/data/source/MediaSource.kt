package com.renyxin.localalbum.data.source

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import com.renyxin.localalbum.core.index.IgnorePatternMatcher
import com.renyxin.localalbum.core.index.MediaStoreIdentity
import com.renyxin.localalbum.core.index.ScanRootPolicy
import com.renyxin.localalbum.core.index.ScanRunCache
import com.renyxin.localalbum.core.thumbnail.HeadFingerprint
import com.renyxin.localalbum.core.thumbnail.SourceVersionCodec
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.core.thumbnail.ThumbnailSpec
import com.renyxin.localalbum.core.model.DirectoryNode
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.regex.Pattern
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 媒体元数据缓存接口，用于增量扫描时跳过未修改的文件解析。
 */
interface MediaMetadataCache {
    fun getCapturedAtMs(path: String, modifiedAtMs: Long): Long?
}

enum class MediaStoreLookupStatus {
    INCLUDED,
    EXCLUDED,
    UNRESOLVED,
}

data class ResolvedMediaStoreItem(
    val identity: MediaStoreIdentity,
    val contentUri: String,
    val status: MediaStoreLookupStatus,
    val filePath: String? = null,
    val mediaItem: MediaItem? = null,
)

/**
 * 增强版媒体扫描器。
 * - 基于 File API 遍历真实文件路径
 * - 提取完整 EXIF 元数据 (GPS, 相机型号, 光圈, ISO 等)
 * - 为视频提取时长和缩略图
 * - 支持协程化非阻塞扫描
 * - 生成缩略图并缓存到应用内部存储
 */
class MediaSource(
    private val context: Context? = null,
    private val ignoreDirNames: Set<String> = DefaultIgnoreDirs,
) {
    private val thumbDir: File? by lazy {
        context?.let { File(it.cacheDir, "thumbnails").also { it.mkdirs() } }
    }

    /**
     * 视频/图片元数据提取用的超时线程池（F3）。
     *
     * [MediaMetadataRetriever.setDataSource] 在遇到 DRM 保护、损坏、特定编码视频时会
     * **无限阻塞**（native 调用，runCatching 无法捕获，withTimeout 无法中断）。
     * 此处使用独立线程 + [java.util.concurrent.Future.get] 超时模式，确保单个问题文件
     * 不会卡死整个扫描流程。
     */
    private val mediaMetaExecutor by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Executors.newFixedThreadPool(
            minOf(Runtime.getRuntime().availableProcessors(), 4),
        ) { r -> Thread(r, "media-meta").apply { isDaemon = true } }
    }

    /**
     * 视频元数据聚合结果（F2：单次 MediaMetadataRetriever 提取全部字段）。
     */
    private data class VideoMeta(
        val width: String,
        val height: String,
        val durationMs: String,
        val mimeType: String,
        val capturedAt: Instant?,
    ) {
        fun toMap(): Map<String, String> = mapOf(
            "width" to width,
            "height" to height,
            "durationMs" to durationMs,
            "mimeType" to mimeType,
        )
    }

    /** Resolves only the requested stable MediaStore identities. */
    suspend fun resolveMediaStoreItems(
        identities: Collection<MediaStoreIdentity>,
        rootPaths: List<String>,
        allowNomedia: Boolean = false,
        ignorePatterns: List<String> = emptyList(),
        cache: MediaMetadataCache? = null,
        scanCache: ScanRunCache? = null,
    ): List<ResolvedMediaStoreItem> = withContext(Dispatchers.IO) {
        require(identities.size <= MAX_MEDIASTORE_RESOLVE_BATCH) {
            "MediaStore 单批解析超过 $MAX_MEDIASTORE_RESOLVE_BATCH"
        }
        if (identities.isEmpty()) return@withContext emptyList()
        val resolver = requireNotNull(context) { "MediaStore 解析需要 Android Context" }.contentResolver
        val roots = ScanRootPolicy.normalize(rootPaths)
        val compiledIgnore = IgnorePatternMatcher.compile(ignorePatterns)
        val directoryDecisionCache = HashMap<String, Boolean>()
        val resolved = ArrayList<ResolvedMediaStoreItem>(identities.size)

        identities.distinct().groupBy { it.volumeName to it.mediaType }.forEach { (group, groupItems) ->
            val (volumeName, mediaType) = group
            val collectionUri = mediaStoreCollectionUri(volumeName, mediaType)
            val projection = mediaStoreProjection(mediaType)
            val ids = groupItems.map { it.mediaStoreId }.distinct()
            val selection = "${MediaStore.MediaColumns._ID} IN (${ids.joinToString(",") { "?" }})"
            val cursor = resolver.query(
                collectionUri,
                projection,
                selection,
                ids.map(Long::toString).toTypedArray(),
                null,
            )
            if (cursor == null) {
                // ROM/provider visibility failure is not evidence of deletion. Keep every identity
                // explicit so the indexer schedules bounded reconciliation instead of purging it.
                groupItems.forEach { identity ->
                    resolved += ResolvedMediaStoreItem(
                        identity = identity,
                        contentUri = identity.canonicalContentUri(),
                        status = MediaStoreLookupStatus.UNRESOLVED,
                    )
                }
                return@forEach
            }
            cursor.use {
                val idColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val dataColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                val requestedById = groupItems.associateBy(MediaStoreIdentity::mediaStoreId)
                while (it.moveToNext()) {
                    val identity = requestedById[it.getLong(idColumn)] ?: continue
                    val contentUri = ContentUris.withAppendedId(
                        collectionUri,
                        identity.mediaStoreId,
                    ).toString()
                    val path = if (dataColumn >= 0 && !it.isNull(dataColumn)) it.getString(dataColumn) else null
                    if (path == null) {
                        resolved += ResolvedMediaStoreItem(
                            identity = identity,
                            contentUri = contentUri,
                            status = MediaStoreLookupStatus.UNRESOLVED,
                        )
                        continue
                    }
                    val file = File(path)
                    if (!file.exists() || !file.isFile) {
                        // A MediaStore row still exists, so transient storage/permission visibility
                        // cannot be interpreted as a confirmed delete or policy exclusion.
                        resolved += ResolvedMediaStoreItem(
                            identity = identity,
                            contentUri = contentUri,
                            status = MediaStoreLookupStatus.UNRESOLVED,
                            filePath = path,
                        )
                        continue
                    }
                    if (!isAllowedDeltaFile(file, roots, allowNomedia, compiledIgnore, directoryDecisionCache)) {
                        resolved += ResolvedMediaStoreItem(
                            identity = identity,
                            contentUri = contentUri,
                            status = MediaStoreLookupStatus.EXCLUDED,
                            filePath = path,
                        )
                        continue
                    }
                    resolved += ResolvedMediaStoreItem(
                        identity = identity,
                        contentUri = contentUri,
                        status = MediaStoreLookupStatus.INCLUDED,
                        filePath = path,
                        mediaItem = buildMediaItem(file, mediaType, cache, scanCache),
                    )
                }
            }
        }
        resolved
    }

    private fun mediaStoreCollectionUri(volumeName: String, mediaType: MediaType): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return when (mediaType) {
                MediaType.IMAGE -> MediaStore.Images.Media.getContentUri(volumeName)
                MediaType.VIDEO -> MediaStore.Video.Media.getContentUri(volumeName)
            }
        }
        return when (mediaType) {
            MediaType.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            MediaType.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
    }

    private fun mediaStoreProjection(mediaType: MediaType): Array<String> = when (mediaType) {
        MediaType.IMAGE -> arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATA)
        MediaType.VIDEO -> arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DATA)
    }

    internal fun isAllowedMediaFile(
        file: File,
        normalizedRoots: List<String>,
        allowNomedia: Boolean,
        compiledIgnore: List<Pattern>,
        directoryDecisionCache: MutableMap<String, Boolean>? = null,
    ): Boolean {
        if (normalizedRoots.isEmpty()) return false
        if (shouldIgnoreFile(file.name, compiledIgnore)) return false
        val parentDir = file.parentFile ?: return false
        val rawParentKey = parentDir.path
        directoryDecisionCache?.get(rawParentKey)?.let { return it }

        val canonicalParent = runCatching { parentDir.canonicalPath }.getOrElse { parentDir.absolutePath }
        directoryDecisionCache?.get(canonicalParent)?.let { cached ->
            directoryDecisionCache[rawParentKey] = cached
            return cached
        }

        // 选择最深（最长）的匹配扫描根，避免外层根的忽略/.nomedia 规则误杀显式配置的嵌套子根，
        // 同时绝不拒绝扫描根本身及其上层祖先（例如位于隐藏临时目录之下的根目录）。
        val matchingRoot = normalizedRoots
            .filter { root -> isPathUnderRoot(canonicalParent, root) }
            .maxByOrNull { it.length }
        if (matchingRoot == null) {
            directoryDecisionCache?.put(rawParentKey, false)
            directoryDecisionCache?.put(canonicalParent, false)
            return false
        }

        val walked = ArrayList<String>()
        var current: File? = File(canonicalParent)
        var allowed = true
        while (current != null && current.path != matchingRoot) {
            val path = current.path
            val cached = directoryDecisionCache?.get(path)
            if (cached != null) {
                allowed = cached
                break
            }
            walked += path
            if (shouldIgnoreDir(current.name, compiledIgnore) || hasNoMedia(current, allowNomedia)) {
                allowed = false
                break
            }
            current = current.parentFile
        }
        directoryDecisionCache?.let { cache ->
            walked.forEach { cache[it] = allowed }
            cache[rawParentKey] = allowed
            cache[canonicalParent] = allowed
        }
        return allowed
    }

    private fun isPathUnderRoot(path: String, root: String): Boolean =
        path == root ||
            (root == File.separator && path.startsWith(File.separator)) ||
            path.startsWith("$root${File.separator}")

    private fun isAllowedDeltaFile(
        file: File,
        roots: List<String>,
        allowNomedia: Boolean,
        ignorePatterns: List<Pattern>,
        directoryDecisionCache: MutableMap<String, Boolean>? = null,
    ): Boolean = isAllowedMediaFile(
        file = file,
        normalizedRoots = roots,
        allowNomedia = allowNomedia,
        compiledIgnore = ignorePatterns,
        directoryDecisionCache = directoryDecisionCache,
    )

    /**
     * 为索引器提供不构造 DirectoryNode 树的有界批次枚举。
     * 单个目录的 listFiles 数组仍由平台 API 分配，但跨目录、跨图库不会累计媒体实体。
     */
    suspend fun enumerateMediaBatches(
        rootPaths: List<String>,
        cache: MediaMetadataCache? = null,
        allowNomedia: Boolean = false,
        ignorePatterns: List<String> = emptyList(),
        batchSize: Int = 250,
        scanCache: ScanRunCache? = null,
        emit: suspend (List<MediaItem>) -> Unit,
    ) = withContext(Dispatchers.IO) {
        require(batchSize > 0)
        val compiled = IgnorePatternMatcher.compile(ignorePatterns)
        val pendingDirs = java.util.ArrayDeque<File>()
        ScanRootPolicy.normalize(rootPaths).forEach { rootPath ->
            val root = File(rootPath)
            require(root.exists() && root.isDirectory && root.canRead()) {
                "扫描根目录不可访问: ${root.name}"
            }
            pendingDirs.addLast(root)
        }
        val visitedDirs = HashSet<String>()
        val batch = ArrayList<Pair<File, MediaType>>(batchSize)
        while (pendingDirs.isNotEmpty()) {
            val dir = pendingDirs.removeLast()
            val directoryKey = ScanRootPolicy.directoryKey(dir) ?: continue
            if (!visitedDirs.add(directoryKey)) continue
            val files = dir.listFiles() ?: error("扫描目录遍历失败: ${dir.name}")
            for (file in files) {
                when {
                    file.isDirectory -> {
                        if (ScanRootPolicy.isSymbolicLink(file)) continue
                        if (shouldIgnoreDir(file.name, compiled) || hasNoMedia(file, allowNomedia)) continue
                        pendingDirs.addLast(file)
                    }
                    file.isFile -> {
                        if (shouldIgnoreFile(file.name, compiled)) continue
                        val type = detectMediaType(file.name) ?: continue
                        batch += file to type
                        if (batch.size == batchSize) {
                            emit(parseMediaBatch(batch.toList(),cache,scanCache))
                            batch.clear()
                        }
                    }
                }
            }
        }
        if (batch.isNotEmpty()) emit(parseMediaBatch(batch.toList(),cache,scanCache))
    }

    /**
     * 批内有界并行解析元数据（EXIF / MediaMetadataRetriever），取代旧的单协程逐文件
     * 串行解析。批粒度、批内文件顺序（map+awaitAll 保序）与单文件解析语义不变；
     * 每批打一行耗时日志用于定位扫描瓶颈。
     */
    private suspend fun parseMediaBatch(
        batch: List<Pair<File, MediaType>>,
        cache: MediaMetadataCache?,
        scanCache: ScanRunCache?,
    ): List<MediaItem> {
        val startedAt = SystemClock.elapsedRealtime()
        val parallel = adaptiveScanParseConcurrency().coerceIn(1, maxOf(1, batch.size))
        val slots = Semaphore(parallel)
        val parsed = coroutineScope {
            batch.map { (file, type) ->
                async(Dispatchers.IO) { slots.withPermit { buildMediaItem(file, type, cache, scanCache) } }
            }.awaitAll()
        }
        val images = parsed.count { it.type == MediaType.IMAGE }
        Log.i(
            TAG,
            "scan parse batch=${parsed.size} image=$images video=${parsed.size - images} " +
                "parallel=$parallel elapsed=${SystemClock.elapsedRealtime() - startedAt}ms",
        )
        return parsed
    }

    /**
     * 异步扫描多个根目录，返回每个根对应的 [DirectoryNode]。
     * @param allowNomedia 为 true 时不再跳过含 .nomedia 的目录
     * @param ignorePatterns 用户配置的忽略规则（正则字符串列表），同时匹配目录名与文件名。
     *        非法正则会在编译阶段被跳过（见 [IgnorePatternMatcher.compile]）。
     */
    suspend fun scanRoots(
        rootPaths: List<String>,
        cache: MediaMetadataCache? = null,
        allowNomedia: Boolean = false,
        ignorePatterns: List<String> = emptyList(),
        failOnUnreadable: Boolean = false,
    ): List<DirectoryNode> = withContext(Dispatchers.IO) {
        val compiled = IgnorePatternMatcher.compile(ignorePatterns)
        rootPaths.mapNotNull { rootPath ->
            val rootDir = File(rootPath)
            if (!rootDir.exists() || !rootDir.isDirectory || !rootDir.canRead()) {
                if (failOnUnreadable) error("扫描根目录不可访问: ${rootDir.name}")
                Log.w(TAG, "跳过不存在或不可读的根目录: $rootPath")
                return@mapNotNull null
            }
            buildNode(rootDir, parentPath = null, cache = cache, allowNomedia = allowNomedia, ignorePatterns = compiled, failOnUnreadable = failOnUnreadable)
        }
    }

    /**
     * 同步版本，在 IO 协程中调用。
     * @param allowNomedia 为 true 时不再跳过含 .nomedia 的目录
     * @param ignorePatterns 用户配置的忽略规则（正则字符串列表），同时匹配目录名与文件名。
     */
    fun scanRootsSync(
        rootPaths: List<String>,
        cache: MediaMetadataCache? = null,
        allowNomedia: Boolean = false,
        ignorePatterns: List<String> = emptyList(),
        failOnUnreadable: Boolean = false,
    ): List<DirectoryNode> = buildList {
        val compiled = IgnorePatternMatcher.compile(ignorePatterns)
        for (rootPath in rootPaths) {
            val rootDir = File(rootPath)
            if (!rootDir.exists() || !rootDir.isDirectory || !rootDir.canRead()) {
                if (failOnUnreadable) error("扫描根目录不可访问: ${rootDir.name}")
                Log.w(TAG, "跳过不存在或不可读的根目录: $rootPath")
                continue
            }
            add(buildNode(rootDir, parentPath = null, cache = cache, allowNomedia = allowNomedia, ignorePatterns = compiled, failOnUnreadable = failOnUnreadable))
        }
    }

    private fun buildNode(
        dir: File,
        parentPath: String?,
        cache: MediaMetadataCache?,
        allowNomedia: Boolean = false,
        ignorePatterns: List<Pattern> = emptyList(),
        failOnUnreadable: Boolean = false,
    ): DirectoryNode {
        val children = mutableListOf<DirectoryNode>()
        val mediaItems = mutableListOf<MediaItem>()

        val files = dir.listFiles()
        if (files == null && failOnUnreadable) {
            error("扫描目录遍历失败: ${dir.name}")
        }
        if (files != null) {
            for (file in files) {
                when {
                    file.isDirectory -> {
                        if (shouldIgnoreDir(file.name, ignorePatterns)) continue
                        if (hasNoMedia(file, allowNomedia)) continue
                        children += buildNode(file, parentPath = dir.absolutePath, cache = cache, allowNomedia = allowNomedia, ignorePatterns = ignorePatterns, failOnUnreadable = failOnUnreadable)
                    }
                    file.isFile -> {
                        // 用户配置的正则忽略规则对文件名生效（如 ^.trash 命中以 .trash 开头的文件）
                        if (shouldIgnoreFile(file.name, ignorePatterns)) continue
                        val mediaType = detectMediaType(file.name)
                        if (mediaType != null) {
                            mediaItems += buildMediaItem(file, mediaType, cache)
                        }
                    }
                }
            }
        }

        return DirectoryNode(
            path = dir.absolutePath,
            name = dir.name,
            parentPath = parentPath,
            children = children.sortedBy { it.name },
            mediaItems = mediaItems.sortedBy { it.capturedAt },
        )
    }

    /**
     * 判断目录是否应被忽略。
     *
     * 三层规则（任一命中即跳过）：
     * 1. 以 `.` 开头的隐藏目录（系统约定，始终跳过）；
     * 2. [DefaultIgnoreDirs] 中的精确目录名（大小写不敏感）；
     * 3. 用户配置的正则忽略规则（[IgnorePatternMatcher.matchesAny]）。
     */
    private fun shouldIgnoreDir(name: String, ignorePatterns: List<Pattern> = emptyList()): Boolean {
        if (name.startsWith('.')) return true
        if (ignoreDirNames.any { it.equals(name, ignoreCase = true) }) return true
        return IgnorePatternMatcher.matchesAny(name, ignorePatterns)
    }

    /**
     * 判断文件是否应被忽略（仅用户配置的正则忽略规则生效）。
     *
     * 注意：此处不自动跳过以 `.` 开头的隐藏文件——隐藏文件是否为媒体由 [detectMediaType]
     * 的扩展名判定决定；用户若需排除特定前缀文件，请配置正则规则（如 `^.trash`）。
     */
    private fun shouldIgnoreFile(name: String, ignorePatterns: List<Pattern>): Boolean {
        return IgnorePatternMatcher.matchesAny(name, ignorePatterns)
    }

    private fun hasNoMedia(dir: File, allowNomedia: Boolean = false): Boolean {
        if (allowNomedia) return false
        return File(dir, ".nomedia").exists()
    }

    internal fun buildMediaItem(
        file: File,
        type: MediaType,
        cache: MediaMetadataCache?,
        scanCache: ScanRunCache? = null,
    ): MediaItem {
        val modifiedMs = file.lastModified().coerceAtLeast(0L)

        // F1: 扫描阶段跳过损坏检测。
        // isFileCorrupted 对图片用 BitmapFactory.decodeFile、对视频用 MediaMetadataRetriever，
        // 是单文件最重操作。isCorrupted 字段无任何 WHERE 过滤查询（全局确认），
        // 损坏文件的缩略图生成会自然失败（ThumbnailWorker 跳过），不影响展示。
        val corrupted = false

        // 尝试从缓存获取拍摄时间
        val cachedCapturedAtMs = cache?.getCapturedAtMs(file.absolutePath, modifiedMs)

        // F2: 每文件只打开 1 次 ExifInterface / MediaMetadataRetriever，一次提取全部字段。
        // 原实现对同一图片开 2 次 ExifInterface、对同一视频开 3 次 MediaMetadataRetriever。
        val exifData: Map<String, String>
        val videoMeta: Map<String, String>
        val capturedAt: Instant
        val aigcMeta: com.renyxin.localalbum.core.exif.AigcMetadataExtractor.AigcMetadata?

        when (type) {
            MediaType.IMAGE -> {
                // GIF/BMP 不被 androidx ExifInterface 支持，打开只白付一次文件嗅探 I/O；
                // 跳过后用等价的全默认值映射，字段级结果与真实解析完全一致。
                val ext = file.extension.lowercase()
                val skipExif = ext in NO_EXIF_EXTENSIONS
                val exif = if (skipExif) null
                    else runCatching { ExifInterface(file.absolutePath) }.getOrNull()
                capturedAt = if (cachedCapturedAtMs != null) {
                    Instant.ofEpochMilli(cachedCapturedAtMs)
                } else {
                    exif?.let { readExifDateTimeFromInterface(it) } ?: Instant.ofEpochMilli(modifiedMs)
                }
                exifData = if (skipExif) {
                    emptyExifDataForUnsupportedFormat(file)
                } else {
                    exif?.let { readAllExifData(it, file) } ?: emptyMap()
                }
                videoMeta = emptyMap()
                // 零算力提取 PNG / WebP / JPEG 的 AIGC 生成参数（JPEG/WebP 复用已打开的 ExifInterface，零二次打开）
                aigcMeta = when (ext) {
                    "png" -> com.renyxin.localalbum.core.exif.AigcMetadataExtractor.extract(file.absolutePath)
                    "webp", "jpg", "jpeg" -> exif?.let {
                        com.renyxin.localalbum.core.exif.AigcMetadataExtractor.extractFromExif(it)
                    }
                    else -> null
                }
            }
            MediaType.VIDEO -> {
                // F2+F3: 单次 MediaMetadataRetriever 读取全部字段（带超时保护与扫描内黑名单）
                val meta = readVideoMetaWithTimeout(file, scanCache = scanCache)
                capturedAt = if (cachedCapturedAtMs != null) {
                    Instant.ofEpochMilli(cachedCapturedAtMs)
                } else {
                    meta?.capturedAt ?: Instant.ofEpochMilli(modifiedMs)
                }
                exifData = emptyMap()
                videoMeta = meta?.toMap() ?: emptyMap()
                aigcMeta = null
            }
        }

        // 生成缩略图（仅返回已缓存路径，新文件交给 ThumbnailWorker 异步补齐）
        val thumbPath = generateThumbnail(file, type, scanCache)

        return MediaItem(
            id = UUID.nameUUIDFromBytes(file.absolutePath.toByteArray()).toString(),
            filePath = file.absolutePath,
            fileName = file.name,
            type = type,
            capturedAt = capturedAt,
            modifiedAt = Instant.ofEpochMilli(modifiedMs),
            fileSize = file.length().coerceAtLeast(0L),
            isFavorite = false,
            width = exifData["width"]?.toIntOrNull() ?: videoMeta["width"]?.toIntOrNull() ?: 0,
            height = exifData["height"]?.toIntOrNull() ?: videoMeta["height"]?.toIntOrNull() ?: 0,
            mimeType = exifData["mimeType"] ?: videoMeta["mimeType"] ?: "",
            durationMs = videoMeta["durationMs"]?.toLongOrNull() ?: 0L,
            latitude = exifData["latitude"]?.toDoubleOrNull(),
            longitude = exifData["longitude"]?.toDoubleOrNull(),
            make = exifData["make"],
            model = exifData["model"],
            aperture = exifData["aperture"],
            focalLength = exifData["focalLength"],
            iso = exifData["iso"],
            exposureTime = exifData["exposureTime"],
            orientation = exifData["orientation"]?.toIntOrNull() ?: 0,
            thumbnailPath = thumbPath,
            isCorrupted = corrupted,
            aigcPrompt = aigcMeta?.compactPrompt,
            aigcModel = aigcMeta?.compactModel,
        )
    }

    /**
     * 校验文件是否损坏。
     * - 图片：使用 [BitmapFactory] 的 inJustDecodeBounds 尝试解码边界，失败则视为损坏
     * - 视频：使用 [MediaMetadataRetriever] 尝试提取元数据，抛异常则视为损坏
     */
    fun isFileCorrupted(file: File, type: MediaType? = null): Boolean = isFileCorrupted(
        file = file,
        type = type,
        probeImageReadable = { target ->
            val options = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeFile(target.absolutePath, options)
            options.outWidth > 0 && options.outHeight > 0
        },
        probeVideoReadable = { target ->
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(target.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) != null
            } finally {
                retriever.release()
            }
        },
    )

    internal fun isFileCorrupted(
        file: File,
        type: MediaType? = null,
        probeImageReadable: (File) -> Boolean,
        probeVideoReadable: (File) -> Boolean,
    ): Boolean {
        if (!file.exists() || !file.isFile || file.length() == 0L) return true
        val detectedType = type ?: detectMediaType(file.name) ?: return false
        val readable = when (detectedType) {
            MediaType.IMAGE -> runCatching { probeImageReadable(file) }.getOrDefault(false)
            MediaType.VIDEO -> runCatching { probeVideoReadable(file) }.getOrDefault(false)
        }
        return !readable
    }

    // ---- EXIF 提取（F2: 接收已打开的 ExifInterface 实例，避免重复打开文件） ----

    /**
     * 从已打开的 [ExifInterface] 实例提取全部 EXIF 字段（F2）。
     * 原实现 [readExifData] 每次新建 ExifInterface，与 [readImageCapturedAt] 重复打开同一文件。
     */
    private fun readAllExifData(exif: ExifInterface, file: File): Map<String, String> {
        // ExifInterface.latLong 已完成 DMS 到十进制度数转换；坐标缺失时返回 null。
        val latLong = exif.latLong
        val latitudeStr = latLong?.get(0)?.toString().orEmpty()
        val longitudeStr = latLong?.get(1)?.toString().orEmpty()
        return mapOf(
            "width" to (exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0).toString()),
            "height" to (exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0).toString()),
            "make" to (exif.getAttribute(ExifInterface.TAG_MAKE) ?: ""),
            "model" to (exif.getAttribute(ExifInterface.TAG_MODEL) ?: ""),
            "aperture" to (exif.getAttribute(ExifInterface.TAG_F_NUMBER) ?: ""),
            "focalLength" to (exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH) ?: ""),
            "iso" to (exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY) ?: ""),
            "exposureTime" to (exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME) ?: ""),
            "orientation" to (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0).toString()),
            "latitude" to latitudeStr,
            "longitude" to longitudeStr,
            // 从扩展名推断 MIME 类型
            "mimeType" to mimeTypeForExtension(file.extension),
        )
    }

    /**
     * androidx ExifInterface 不支持格式的等价结果：属性全空（数值字段为默认 0，
     * 其余为空串），mimeType 仍按扩展名推断——与真实解析一个无 EXIF 文件的输出逐字段一致。
     */
    private fun emptyExifDataForUnsupportedFormat(file: File): Map<String, String> = mapOf(
        "width" to "0",
        "height" to "0",
        "make" to "",
        "model" to "",
        "aperture" to "",
        "focalLength" to "",
        "iso" to "",
        "exposureTime" to "",
        "orientation" to "0",
        "latitude" to "",
        "longitude" to "",
        "mimeType" to mimeTypeForExtension(file.extension),
    )

    /**
     * 从已打开的 [ExifInterface] 实例提取拍摄时间（F2）。
     * 原实现 [readImageCapturedAt] 每次新建 ExifInterface，与 [readExifData] 重复打开同一文件。
     */
    private fun readExifDateTimeFromInterface(exif: ExifInterface): Instant? {
        val tagKeys = listOf(
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_DIGITIZED,
        )
        for (key in tagKeys) {
            val value = exif.getAttribute(key) ?: continue
            val instant = parseExifDateTime(value) ?: continue
            return instant
        }
        return null
    }

    /**
     * 带超时保护的视频元数据提取（F2+F3）。
     *
     * 合并原 [readVideoCapturedAt] + [readVideoMeta] 为单次 [MediaMetadataRetriever] 调用（F2），
     * 并通过独立线程 + [java.util.concurrent.Future.get] 超时防止 native 阻塞挂起（F3）。
     *
     * 超时后返回 null，调用方用 file.lastModified() 兜底 capturedAt，width/height/duration
     * 由 MediaStore 数据补齐（mergeAndDeduplicate 中 MediaStore 优先）。
     * 超时的文件会记入 [ScanRunCache] 黑名单：native 提取不可中断，同一扫描内
     * 重复遇到该文件直接跳过，不再各吃满一次超时。
     *
     * @param timeoutMs 单文件元数据提取超时，默认 3 秒
     */
    private fun readVideoMetaWithTimeout(
        file: File,
        timeoutMs: Long = 3000L,
        scanCache: ScanRunCache? = null,
    ): VideoMeta? {
        if (scanCache?.isTimedOutVideo(file.absolutePath) == true) {
            Log.i(TAG, "视频元数据本扫描已超时过，直接跳过: ${file.absolutePath}")
            return null
        }
        val future = mediaMetaExecutor.submit<VideoMeta?> {
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    val dateStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                    val capturedAt = dateStr?.let { parseVideoMetadataDate(it) }
                    VideoMeta(
                        width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: "0",
                        height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: "0",
                        durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION) ?: "0",
                        mimeType = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) ?: "",
                        capturedAt = capturedAt,
                    )
                } finally {
                    retriever.release()
                }
            }.getOrNull()
        }
        return runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }
            .getOrElse {
                future.cancel(true)
                scanCache?.markTimedOutVideo(file.absolutePath)
                Log.w(TAG, "视频元数据提取超时(${timeoutMs}ms)，跳过: ${file.absolutePath}")
                null
            }
    }

    // ---- 缩略图生成 ----

    /**
     * 扫描主流程中调用的缩略图获取方法。
     * 仅返回已缓存的缩略图路径，新文件的缩略图交给 [ThumbnailWorker] 异步补齐，
     * 避免阻塞扫描主流程。
     */
    private fun generateThumbnail(
        file: File,
        @Suppress("UNUSED_PARAMETER") type: MediaType,
        scanCache: ScanRunCache? = null,
    ): String? {
        val dir = thumbDir ?: return null
        val webpThumb = File(dir, thumbnailCacheFileName(file, ThumbnailSpec.SIZE_GRID, scanCache))
        // 兼容历史仅按路径命名的缓存；新缓存的 key 包含修改时间和文件大小，
        // 可在源文件被替换后自动失效。
        val legacyWebpThumb = File(dir, "${file.absolutePath.hashCode()}.webp")
        val legacyJpgThumb = File(dir, "${file.absolutePath.hashCode()}.jpg")
        return when {
            webpThumb.exists() -> webpThumb.absolutePath
            legacyWebpThumb.exists() -> legacyWebpThumb.absolutePath
            legacyJpgThumb.exists() -> legacyJpgThumb.absolutePath
            else -> null // 新文件不在此同步生成，交给 ThumbnailWorker
        }
    }

    data class PhysicalSourceSignature(
        val canonicalPath: String,
        val mediaType: String,
        val modifiedAtMs: Long,
        val fileSize: Long,
        val fileKey: String?,
        val fingerprintHead: String?,
    )

    data class GeneratedThumbnail(
        val stagedPath: String,
        val signatureBefore: PhysicalSourceSignature,
        val signatureAfter: PhysicalSourceSignature,
        val decodeMs: Long,
        val encodeMs: Long,
        val totalMs: Long,
    )

    sealed class ThumbnailGenerationResult {
        data class Success(val thumbnail: GeneratedThumbnail) : ThumbnailGenerationResult()
        data class Failure(val code: String, val isPermanent: Boolean) : ThumbnailGenerationResult()
    }

    private sealed class VideoFrameDecodeResult {
        data class Decoded(val bitmap: Bitmap) : VideoFrameDecodeResult()
        data object TimedOut : VideoFrameDecodeResult()
        data class Failed(val cause: Throwable? = null) : VideoFrameDecodeResult()
    }

    /** 路径、类型、mtime、size、可用 dev/inode 与 fingerprint 的当前路径签名。 */
    fun physicalSourceSignature(file: File, type: MediaType): PhysicalSourceSignature? = runCatching {
        if (!file.isFile) return@runCatching null
        val detected = detectMediaType(file.name)
        if (detected != null && detected != type) return@runCatching null
        val canonical = ThumbnailIdentity.canonicalizePath(file.path)
        val stat = android.system.Os.stat(canonical)
        PhysicalSourceSignature(
            canonicalPath = canonical,
            mediaType = type.name,
            modifiedAtMs = (stat.st_mtim.tv_sec * 1_000L + stat.st_mtim.tv_nsec / 1_000_000L).coerceAtLeast(0L),
            fileSize = stat.st_size.coerceAtLeast(0L),
            fileKey = "${stat.st_dev}:${stat.st_ino}",
            fingerprintHead = fingerprintHead(File(canonical)),
        )
    }.getOrNull()

    /** 从已经打开的唯一 fd 取签名；fingerprint 读取后恢复文件位置。 */
    private fun physicalFdSignature(
        source: RandomAccessFile,
        canonicalPath: String,
        type: MediaType,
    ): PhysicalSourceSignature? = runCatching {
        val stat = android.system.Os.fstat(source.fd)
        PhysicalSourceSignature(
            canonicalPath = canonicalPath,
            mediaType = type.name,
            modifiedAtMs = (stat.st_mtim.tv_sec * 1_000L + stat.st_mtim.tv_nsec / 1_000_000L).coerceAtLeast(0L),
            fileSize = stat.st_size.coerceAtLeast(0L),
            fileKey = "${stat.st_dev}:${stat.st_ino}",
            fingerprintHead = fingerprintHead(source),
        )
    }.getOrNull()

    fun sourceMatchesIdentity(signature: PhysicalSourceSignature, identity: ThumbnailIdentity): Boolean =
        signature.canonicalPath == identity.canonicalPath &&
            signature.mediaType == identity.mediaType &&
            SourceVersionCodec.matchesPhysical(
                identity.sourceVersion,
                signature.modifiedAtMs,
                signature.fileSize,
                signature.fingerprintHead,
            )

    internal fun sourceSnapshotsAllowPublication(
        beforeFd: PhysicalSourceSignature,
        afterFd: PhysicalSourceSignature,
        currentPath: PhysicalSourceSignature,
        identity: ThumbnailIdentity,
    ): Boolean {
        val fdStable = beforeFd.canonicalPath == afterFd.canonicalPath &&
            beforeFd.mediaType == afterFd.mediaType &&
            beforeFd.modifiedAtMs == afterFd.modifiedAtMs &&
            beforeFd.fileSize == afterFd.fileSize &&
            beforeFd.fingerprintHead == afterFd.fingerprintHead &&
            (beforeFd.fileKey == null || afterFd.fileKey == null || beforeFd.fileKey == afterFd.fileKey)
        val pathStillBound = currentPath.canonicalPath == beforeFd.canonicalPath &&
            currentPath.mediaType == beforeFd.mediaType &&
            currentPath.modifiedAtMs == beforeFd.modifiedAtMs &&
            currentPath.fileSize == beforeFd.fileSize &&
            currentPath.fingerprintHead == beforeFd.fingerprintHead &&
            (beforeFd.fileKey == null || currentPath.fileKey == null || beforeFd.fileKey == currentPath.fileKey)
        // fileKey 不可得时明确降级为 fd before/after 与当前路径的 type/mtime/size/fingerprint
        // 全相等；任何一个可观察事实不一致均拒绝安装。
        return fdStable && pathStillBound && sourceMatchesIdentity(beforeFd,identity) &&
            sourceMatchesIdentity(afterFd,identity) && sourceMatchesIdentity(currentPath,identity)
    }

    /**
     * 先打开唯一只读 fd，再从该 fd 取得 before；图片/视频都使用同一 fd 解码并取得 after。
     * 最后独立读取当前路径，确认它仍绑定该 dev/inode（不可得时使用完整降级签名）。
     */
    fun generateThumbnailSync(
        file: File,
        type: MediaType,
        identity: ThumbnailIdentity,
        taskId: Long,
        leaseToken: String,
        publicationNonce: String = UUID.randomUUID().toString(),
    ): GeneratedThumbnail? =
        (generateThumbnailResult(
            file = file,
            type = type,
            identity = identity,
            taskId = taskId,
            leaseToken = leaseToken,
            publicationNonce = publicationNonce,
        ) as? ThumbnailGenerationResult.Success)?.thumbnail

    fun generateThumbnailResult(
        @Suppress("UNUSED_PARAMETER") file: File,
        type: MediaType,
        identity: ThumbnailIdentity,
        taskId: Long,
        leaseToken: String,
        publicationNonce: String = UUID.randomUUID().toString(),
        contentUri: String? = null,
    ): ThumbnailGenerationResult {
        val dir = thumbDir ?: return ThumbnailGenerationResult.Failure("thumb_dir_unavailable", isPermanent = false)
        val identityHash = identity.sha256()
        val leaseHash = sha256Hex(leaseToken).take(16)
        val staged = File(
            dir,
            ".staged_${taskId}_${leaseHash}_${identityHash}_${publicationNonce}.tmp",
        )
        val startedAt = SystemClock.elapsedRealtime()
        val canonicalPath = identity.canonicalPath
        val targetPx = ThumbnailSpec.targetPx(identity.sizeClass)
        val cropSquare = identity.sizeClass == ThumbnailSpec.SIZE_GRID

        fun fail(
            code: String,
            isPermanent: Boolean,
            error: Throwable? = null,
        ): ThumbnailGenerationResult.Failure {
            staged.delete()
            Log.w(
                TAG,
                "thumbnail failed type=${type.name} size=${identity.sizeClass} " +
                    "code=$code permanent=$isPermanent err=${error?.javaClass?.simpleName}",
            )
            return ThumbnailGenerationResult.Failure(code, isPermanent)
        }

        return try {
            val source = try {
                RandomAccessFile(canonicalPath, "r")
            } catch (openError: Throwable) {
                if (openError is OutOfMemoryError) {
                    return fail("out_of_memory", isPermanent = false, error = openError)
                }
                if (contentUri != null && context != null) {
                    val uriFallback = generateViaContentResolver(
                        contentUri = contentUri,
                        canonicalPath = canonicalPath,
                        type = type,
                        identity = identity,
                        targetPx = targetPx,
                        staged = staged,
                        startedAt = startedAt,
                    )
                    if (uriFallback != null) return uriFallback
                }
                val isPermissionDenied = openError is SecurityException ||
                    openError.message?.contains("EACCES", ignoreCase = true) == true ||
                    openError.message?.contains("Permission denied", ignoreCase = true) == true
                return when {
                    isPermissionDenied -> fail("permission_denied", isPermanent = true, error = openError)
                    !File(canonicalPath).exists() -> fail("source_missing", isPermanent = true, error = openError)
                    else -> fail("source_open_failed", isPermanent = true, error = openError)
                }
            }

            source.use { raf ->
                val before = physicalFdSignature(raf, canonicalPath, type)
                    ?: return fail("source_missing", isPermanent = true)
                if (!sourceMatchesIdentity(before, identity)) {
                    return fail("source_changed_before_decode", isPermanent = true)
                }
                raf.seek(0L)
                val decodeStartedAt = SystemClock.elapsedRealtime()
                val bitmap = when (type) {
                    MediaType.IMAGE -> com.renyxin.localalbum.core.image.RobustImageDecode
                        .decodeFd(raf, canonicalPath, targetPx, cropSquare = cropSquare)
                        ?: return fail("decode_failed", isPermanent = true)
                    MediaType.VIDEO -> when (
                        val videoResult = decodeVideoFrameForTarget(
                            raf,
                            canonicalPath,
                            targetPx,
                            cropSquare = cropSquare,
                        )
                    ) {
                        is VideoFrameDecodeResult.Decoded -> videoResult.bitmap
                        VideoFrameDecodeResult.TimedOut -> return fail("video_decode_timeout", isPermanent = false)
                        is VideoFrameDecodeResult.Failed -> return fail(
                            "video_decode_failed",
                            isPermanent = true,
                            error = videoResult.cause,
                        )
                    }
                }
                val decodeMs = SystemClock.elapsedRealtime() - decodeStartedAt
                val encodeStartedAt = SystemClock.elapsedRealtime()
                encodeThumbnail(bitmap, staged, identity.sizeClass)
                val encodeMs = SystemClock.elapsedRealtime() - encodeStartedAt
                if (!staged.isFile || staged.length() <= 0L || !validateGeneratedThumbnail(staged)) {
                    return fail("staging_validation_failed", isPermanent = false)
                }
                val after = physicalFdSignature(raf, canonicalPath, type)
                    ?: return fail("source_missing_after_decode", isPermanent = false)
                val currentPath = physicalSourceSignature(File(canonicalPath), type)
                    ?: return fail("source_changed_after_decode", isPermanent = false)
                if (!sourceSnapshotsAllowPublication(before, after, currentPath, identity)) {
                    return fail("source_changed_after_decode", isPermanent = false)
                }
                ThumbnailGenerationResult.Success(
                    GeneratedThumbnail(
                        staged.absolutePath, before, after, decodeMs, encodeMs,
                        SystemClock.elapsedRealtime() - startedAt,
                    ),
                )
            }
        } catch (oom: OutOfMemoryError) {
            fail("out_of_memory", isPermanent = false, error = oom)
        } catch (error: Throwable) {
            fail("decode_or_source_validation_failed", isPermanent = false, error = error)
        }
    }

    /**
     * Generates/stages a thumbnail for an `ext://` external media item without calling local
     * [RandomAccessFile] or `Os.stat`. Prefers pre-generated `.localalbum/thumbs/<sizeClass>/ab/cd/<mediaKey>.webp`
     * on [backend], falling back to streaming decode from the remote source.
     */
    suspend fun generateExternalThumbnailResult(
        backend: com.renyxin.localalbum.core.storage.StorageBackend,
        relPath: String,
        mediaKey: String?,
        type: MediaType,
        identity: ThumbnailIdentity,
        taskId: Long,
        leaseToken: String,
        publicationNonce: String = UUID.randomUUID().toString(),
        onDownloadedOriginal: (suspend (File, Long, Long) -> Unit)? = null,
    ): ThumbnailGenerationResult {
        val dir = thumbDir ?: return ThumbnailGenerationResult.Failure("thumb_dir_unavailable", isPermanent = false)
        val identityHash = identity.sha256()
        val leaseHash = sha256Hex(leaseToken).take(16)
        val staged = File(
            dir,
            ".staged_${taskId}_${leaseHash}_${identityHash}_${publicationNonce}.tmp",
        )
        val startedAt = SystemClock.elapsedRealtime()
        val targetPx = ThumbnailSpec.targetPx(identity.sizeClass)
        val cropSquare = identity.sizeClass == ThumbnailSpec.SIZE_GRID

        fun fail(
            code: String,
            isPermanent: Boolean,
            error: Throwable? = null,
        ): ThumbnailGenerationResult.Failure {
            staged.delete()
            Log.w(
                TAG,
                "external thumbnail failed type=${type.name} size=${identity.sizeClass} " +
                    "code=$code permanent=$isPermanent err=${error?.javaClass?.simpleName}",
            )
            return ThumbnailGenerationResult.Failure(code, isPermanent)
        }

        return try {
            // 1. Try pre-generated portable WebP thumbnail first (skip expensive remote stat RPC)
            if (!mediaKey.isNullOrBlank()) {
                val thumbRel = runCatching {
                    com.renyxin.localalbum.core.storage.MediaLocator.thumbRelPath(identity.sizeClass, mediaKey)
                }.getOrNull()
                if (thumbRel != null) {
                    val pulled = runCatching {
                        backend.openInputStream(thumbRel).use { input ->
                            FileOutputStream(staged).use { output -> input.copyTo(output) }
                        }
                        staged.isFile && staged.length() > 0L && validateGeneratedThumbnail(staged)
                    }.getOrDefault(false)
                    if (pulled) {
                        val elapsed = SystemClock.elapsedRealtime() - startedAt
                        val fastSig = PhysicalSourceSignature(
                            canonicalPath = identity.canonicalPath,
                            mediaType = type.name,
                            modifiedAtMs = 0L,
                            fileSize = 0L,
                            fileKey = null,
                            fingerprintHead = null,
                        )
                        return ThumbnailGenerationResult.Success(
                            GeneratedThumbnail(staged.absolutePath, fastSig, fastSig, 0L, 0L, elapsed),
                        )
                    }
                    staged.delete()
                }
            }

            // 2. Fallback: stat source and decode directly from StorageBackend stream / StorageMediaDataSource
            val remoteStat = runCatching { backend.stat(relPath) }.getOrNull()
            if (remoteStat == null) {
                val exists = runCatching { backend.exists(relPath) }.getOrDefault(false)
                if (!exists) return fail("source_missing", isPermanent = false)
            }
            val sig = PhysicalSourceSignature(
                canonicalPath = identity.canonicalPath,
                mediaType = type.name,
                modifiedAtMs = (remoteStat?.modifiedAtMs ?: 0L).coerceAtLeast(0L),
                fileSize = (remoteStat?.byteSize ?: 0L).coerceAtLeast(0L),
                fileKey = null,
                fingerprintHead = null,
            )
            val decodeStartedAt = SystemClock.elapsedRealtime()
            val bitmap: Bitmap = when (type) {
                MediaType.IMAGE -> {
                    val tmpSrc = File(dir, ".ext_src_${taskId}_${publicationNonce}.tmp")
                    try {
                        backend.openInputStream(relPath).use { input ->
                            FileOutputStream(tmpSrc).use { output -> input.copyTo(output) }
                        }
                        val decoded = if (cropSquare) {
                            com.renyxin.localalbum.core.image.RobustImageDecode
                                .decodeFileWithExifForCover(tmpSrc, targetPx)
                        } else {
                            com.renyxin.localalbum.core.image.RobustImageDecode
                                .decodeFileWithExif(tmpSrc, targetPx)
                        }
                            ?: return fail("decode_failed", isPermanent = true)
                        runCatching {
                            onDownloadedOriginal?.invoke(tmpSrc, sig.fileSize, sig.modifiedAtMs)
                        }
                        decoded
                    } finally {
                        tmpSrc.delete()
                    }
                }
                MediaType.VIDEO -> {
                    val reader = backend.openRandomAccess(relPath)
                    com.renyxin.localalbum.core.storage.StorageMediaDataSource(reader).use { ds ->
                        val retriever = MediaMetadataRetriever()
                        try {
                            retriever.setDataSource(ds)
                            extractBestVideoFrame(
                                retriever,
                                canonicalPath = null,
                                targetPx = targetPx,
                                cropSquare = cropSquare,
                            )
                                ?: return fail("video_decode_failed", isPermanent = true)
                        } finally {
                            runCatching { retriever.release() }
                        }
                    }
                }
            }
            val decodeMs = SystemClock.elapsedRealtime() - decodeStartedAt
            val encodeStartedAt = SystemClock.elapsedRealtime()
            encodeThumbnail(bitmap, staged, identity.sizeClass)
            val encodeMs = SystemClock.elapsedRealtime() - encodeStartedAt
            if (!staged.isFile || staged.length() <= 0L || !validateGeneratedThumbnail(staged)) {
                return fail("staging_validation_failed", isPermanent = false)
            }
            ThumbnailGenerationResult.Success(
                GeneratedThumbnail(
                    staged.absolutePath,
                    sig,
                    sig,
                    decodeMs,
                    encodeMs,
                    SystemClock.elapsedRealtime() - startedAt,
                ),
            )
        } catch (oom: OutOfMemoryError) {
            fail("out_of_memory", isPermanent = false, error = oom)
        } catch (error: Throwable) {
            fail("external_thumb_failed", isPermanent = false, error = error)
        }
    }

    private fun generateViaContentResolver(
        contentUri: String,
        canonicalPath: String,
        type: MediaType,
        identity: ThumbnailIdentity,
        targetPx: Int,
        staged: File,
        startedAt: Long,
    ): ThumbnailGenerationResult.Success? {
        val currentPath = physicalSourceSignature(File(canonicalPath), type) ?: return null
        if (!sourceMatchesIdentity(currentPath, identity)) return null
        val cropSquare = identity.sizeClass == ThumbnailSpec.SIZE_GRID
        val decodeStartedAt = SystemClock.elapsedRealtime()
        val bitmap = decodeViaContentResolver(
            Uri.parse(contentUri),
            type,
            targetPx,
            cropSquare = cropSquare,
        ) ?: return null
        val decodeMs = SystemClock.elapsedRealtime() - decodeStartedAt
        val encodeStartedAt = SystemClock.elapsedRealtime()
        encodeThumbnail(bitmap, staged, identity.sizeClass)
        val encodeMs = SystemClock.elapsedRealtime() - encodeStartedAt
        if (!staged.isFile || staged.length() <= 0L || !validateGeneratedThumbnail(staged)) {
            staged.delete()
            return null
        }
        val afterPath = physicalSourceSignature(File(canonicalPath), type) ?: run {
            staged.delete()
            return null
        }
        if (!sourceSnapshotsAllowPublication(currentPath, afterPath, afterPath, identity)) {
            staged.delete()
            return null
        }
        return ThumbnailGenerationResult.Success(
            GeneratedThumbnail(
                staged.absolutePath, currentPath, afterPath, decodeMs, encodeMs,
                SystemClock.elapsedRealtime() - startedAt,
            ),
        )
    }

    private fun decodeViaContentResolver(
        uri: Uri,
        type: MediaType,
        targetPx: Int,
        cropSquare: Boolean = false,
    ): Bitmap? {
        val resolver = context?.contentResolver ?: return null
        val decoded = when (type) {
            MediaType.IMAGE -> runCatching {
                val src = android.graphics.ImageDecoder.createSource(resolver, uri)
                android.graphics.ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    if (w > 0 && h > 0) {
                        val sample = if (cropSquare) {
                            com.renyxin.localalbum.core.image.RobustImageDecode
                                .powerOfTwoSampleForCover(w, h, targetPx)
                        } else {
                            var s = 1
                            while (w / s > targetPx || h / s > targetPx) s *= 2
                            s
                        }
                        decoder.setTargetSampleSize(sample)
                    }
                }.let(::ensureSoftwareArgb8888)
            }.getOrNull() ?: runCatching {
                resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@use null
                    val sample = if (cropSquare) {
                        com.renyxin.localalbum.core.image.RobustImageDecode
                            .powerOfTwoSampleForCover(bounds.outWidth, bounds.outHeight, targetPx)
                    } else {
                        var s = 1
                        while (bounds.outWidth / s > targetPx || bounds.outHeight / s > targetPx) s *= 2
                        s
                    }
                    val opts = android.graphics.BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    android.graphics.BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts)
                }
            }.getOrNull()
            MediaType.VIDEO -> runCatching {
                resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(pfd.fileDescriptor)
                        extractBestVideoFrame(
                            retriever,
                            canonicalPath = null,
                            targetPx = targetPx,
                            cropSquare = cropSquare,
                        )
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
            }.getOrNull()
        }
        if (decoded != null) return ensureSoftwareArgb8888(decoded)
        val loadDim = if (cropSquare) targetPx * 2 else targetPx
        return runCatching {
            resolver.loadThumbnail(uri, Size(loadDim, loadDim), null)?.let(::ensureSoftwareArgb8888)
        }.getOrNull()
    }

    /**
     * Atomically installs staged bytes at a lease-private final path.
     *
     * The database identity remains `(filePath,sizeClass,sourceVersion)`, but the physical path also
     * contains the task/lease publication identity. An expired worker can therefore delete only its
     * own unpublished bytes after `LEASE_LOST`; it can never unlink a newer lease's published file.
     */
    fun installGeneratedThumbnail(
        stagedPath: String,
        identity: ThumbnailIdentity,
        taskId: Long,
        leaseToken: String,
        publicationNonce: String,
    ): String? {
        val dir = thumbDir ?: return null
        val staged = File(stagedPath)
        if (!staged.isFile || staged.parentFile?.canonicalPath != dir.canonicalPath) return null
        val leaseHash = sha256Hex(leaseToken).take(16)
        val publicationId = "${taskId}_${leaseHash}_${identity.sha256()}_${publicationNonce}"
        val target = File(
            dir,
            thumbnailCacheFileName(
                identity.canonicalPath,
                identity.sourceVersion,
                identity.mediaType,
                identity.sizeClass,
                identity.formatVersion,
                publicationId,
            ),
        )
        return runCatching {
            check(!target.exists()) { "final_already_exists" }
            java.nio.file.Files.move(
                staged.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
            check(target.isFile && target.length() > 0L) { "cache_publish_failed" }
            target.absolutePath
        }.onFailure { staged.delete() }.getOrNull()
    }

    /** minSdk 29：retriever 始终绑定已校验的同一只读 fd；有限并发 + 多策略取帧 + 看门狗超时兜底。 */
    private fun decodeVideoFrameForTarget(
        source: RandomAccessFile,
        canonicalPath: String,
        targetPx: Int,
        cropSquare: Boolean = false,
    ): VideoFrameDecodeResult {
        try {
            videoDecodeSemaphore.acquire()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return VideoFrameDecodeResult.Failed(e)
        }
        return try {
            val retriever = MediaMetadataRetriever()
            val future = videoDecodeExecutor.submit(
                java.util.concurrent.Callable {
                    try {
                        try {
                            retriever.setDataSource(source.fd)
                        } catch (_: RuntimeException) {
                            retriever.setDataSource(canonicalPath)
                        }
                        extractBestVideoFrame(
                            retriever,
                            canonicalPath,
                            targetPx,
                            cropSquare = cropSquare,
                        )
                    } finally {
                        runCatching { retriever.release() }
                    }
                },
            )
            try {
                val bitmap = future.get(VIDEO_FRAME_DECODE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (bitmap != null) VideoFrameDecodeResult.Decoded(bitmap) else VideoFrameDecodeResult.Failed()
            } catch (_: java.util.concurrent.TimeoutException) {
                // 从调用侧 release 以中断原生提取；超时文件经任务重试走向 FAILED 终态，
                // 不再以每条 20-40s 的代价反复重试拖死缩略图车道。
                runCatching { retriever.release() }
                future.cancel(true)
                VideoFrameDecodeResult.TimedOut
            } catch (e: java.util.concurrent.ExecutionException) {
                VideoFrameDecodeResult.Failed(e.cause ?: e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                VideoFrameDecodeResult.Failed(e)
            }
        } finally {
            videoDecodeSemaphore.release()
        }
    }

    private fun resolveVideoFrameRequestDim(
        retriever: MediaMetadataRetriever,
        targetPx: Int,
        cropSquare: Boolean,
    ): Int {
        if (!cropSquare) return targetPx
        val vw = runCatching {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
        }.getOrNull() ?: 0
        val vh = runCatching {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
        }.getOrNull() ?: 0
        if (vw > 0 && vh > 0) {
            val aspect = (maxOf(vw, vh).toFloat() / minOf(vw, vh).toFloat()).coerceIn(1f, 4f)
            return kotlin.math.ceil(targetPx * aspect).toInt().coerceAtLeast(targetPx)
        }
        return targetPx * 2
    }

    private fun extractBestVideoFrame(
        retriever: MediaMetadataRetriever,
        canonicalPath: String?,
        targetPx: Int,
        cropSquare: Boolean = false,
    ): Bitmap? {
        val requestDim = resolveVideoFrameRequestDim(retriever, targetPx, cropSquare)
        val startedAt = SystemClock.elapsedRealtime()
        fun canContinueFallback(): Boolean =
            !Thread.currentThread().isInterrupted &&
                (SystemClock.elapsedRealtime() - startedAt) < VIDEO_FALLBACK_BUDGET_MS

        var raw = runCatching {
            retriever.getScaledFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                requestDim,
                requestDim,
            )
        }.getOrNull()
        if (raw == null && canContinueFallback()) {
            raw = runCatching {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull()
        }
        if (raw == null && canContinueFallback()) {
            raw = runCatching { retriever.getFrameAtTime(-1L) }.getOrNull()
        }
        if (raw == null && canContinueFallback()) {
            val durationMs = runCatching {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            }.getOrNull() ?: 0L
            if (durationMs > 0L && canContinueFallback()) {
                val frameTimeUs = minOf(durationMs * 1_000L / 3L, MAX_VIDEO_SEEK_US)
                raw = runCatching {
                    retriever.getScaledFrameAtTime(
                        frameTimeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        requestDim,
                        requestDim,
                    )
                }.getOrNull()
            }
        }
        if (raw == null && canonicalPath != null && canContinueFallback()) {
            raw = runCatching {
                ThumbnailUtils.createVideoThumbnail(
                    File(canonicalPath),
                    Size(requestDim, requestDim),
                    null,
                )
            }.getOrNull()
        }
        return raw?.let(::ensureSoftwareArgb8888)
    }

    private fun ensureSoftwareArgb8888(bitmap: Bitmap): Bitmap {
        val config = bitmap.config
        if (config == Bitmap.Config.ARGB_8888 || config == Bitmap.Config.RGB_565) return bitmap
        val copied = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return bitmap
        if (copied !== bitmap && !bitmap.isRecycled) bitmap.recycle()
        return copied
    }

    private fun validateGeneratedThumbnail(file: File): Boolean {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath,options)
        return options.outWidth > 0 && options.outHeight > 0
    }

    private fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.US, it) }

    internal fun fingerprintHead(file: File): String? =
        runCatching { HeadFingerprint.compute(file) }.getOrNull()

    /** Thumbnail validation hashes the opened fd and preserves its decode position. */
    internal fun fingerprintHead(source: RandomAccessFile): String? =
        runCatching { HeadFingerprint.compute(source) }.getOrNull()

    internal fun encodeThumbnail(bitmap: Bitmap, targetFile: File, sizeClass: String): String {
        var encoded: Bitmap? = null
        // 缩略图是可再生缓存：原子 move + 读回校验已保证一致性，
        // 逐文件 fsync 在慢闪存上单次可达数百毫秒，不值得为掉电窗口付这个代价。
        try {
            val (encodedWidth, encodedHeight) = ThumbnailSpec.encodedSize(
                bitmap.width,
                bitmap.height,
                sizeClass,
            )
            encoded = if (sizeClass == ThumbnailSpec.SIZE_GRID) {
                // 网格单元需要统一方形尺寸，允许居中裁剪。
                ThumbnailUtils.extractThumbnail(bitmap, encodedWidth, encodedHeight)
                    ?: error("extract_thumbnail_returned_null")
            } else if (bitmap.width != encodedWidth || bitmap.height != encodedHeight) {
                // 查看器预览必须完整保留原图宽高比，不能复用方形裁剪逻辑。
                Bitmap.createScaledBitmap(bitmap, encodedWidth, encodedHeight, true)
            } else {
                bitmap
            }
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            FileOutputStream(targetFile).use { out ->
                check(encoded.compress(format, 80, out))
            }
            return targetFile.absolutePath
        } finally {
            if (encoded != null && encoded !== bitmap && !encoded.isRecycled) encoded.recycle()
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /** 以源身份、尺寸档和格式版本构成缓存文件名。 */
    internal fun thumbnailCacheFileName(
        file: File,
        sizeClass: String,
        scanCache: ScanRunCache? = null,
    ): String =
        thumbnailCacheFileName(
            ThumbnailIdentity.canonicalizePath(file.absolutePath),
            ThumbnailSpec.sourceVersion(
                file.lastModified().coerceAtLeast(0L),
                file.length().coerceAtLeast(0L),
                scanCache?.fingerprintHead(file.absolutePath) ?: fingerprintHead(file),
            ),
            detectMediaType(file.name)?.name ?: ThumbnailIdentity.MEDIA_IMAGE,
            sizeClass,
            ThumbnailSpec.CACHE_FORMAT_VERSION,
        )

    private fun thumbnailCacheFileName(
        filePath: String,
        sourceVersion: String,
        mediaType: String,
        sizeClass: String,
        formatVersion: Int,
        publicationId: String? = null,
    ): String {
        val identityHash = sha256Hex(
            listOf(filePath,mediaType,sourceVersion,sizeClass,formatVersion.toString())
                .joinToString("\u0000"),
        )
        val publicationSuffix = publicationId?.let { "_$it" }.orEmpty()
        return "${identityHash}${publicationSuffix}_${sizeClass}_v${formatVersion}.webp"
    }

    // ---- 工具方法 ----

    internal fun parseVideoMetadataDate(value: String): Instant? {
        val cleaned = value.replace("\u0000", "").trim()
        if (cleaned.isEmpty()) return null
        val parsed = runCatching {
            OffsetDateTime.parse(cleaned, VIDEO_ISO_BASIC_OFFSET_FMT).toInstant()
        }.getOrNull()
            ?: runCatching {
                LocalDateTime.parse(cleaned, VIDEO_ISO_BASIC_LOCAL_FMT).toInstant(ZoneOffset.UTC)
            }.getOrNull()
            ?: runCatching {
                OffsetDateTime.parse(cleaned, VIDEO_ISO_EXT_OFFSET_FMT).toInstant()
            }.getOrNull()
            ?: runCatching {
                LocalDateTime.parse(cleaned, VIDEO_ISO_EXT_LOCAL_FMT).toInstant(ZoneOffset.UTC)
            }.getOrNull()
            ?: parseExifDateTime(cleaned)
        // 过滤 MP4/Stagefright 1904-01-01 及 Unix 1970-01-01 零值哨兵，让调用方回退到文件修改时间。
        return parsed?.takeIf { it.toEpochMilli() > 0L }
    }

    internal fun parseExifDateTime(value: String): Instant? {
        val cleaned = value.replace("\u0000", "").trim()
        if (cleaned.isEmpty()) return null
        // 尝试解析 "yyyy:MM:dd HH:mm:ss" 或 "yyyy-MM-dd HH:mm:ss"
        val first = cleaned.indexOf(':')
        val second = if (first >= 0) cleaned.indexOf(':', first + 1) else -1
        val normalised = if (first == 4 && second == 7) {
            cleaned.substring(0, first) + '-' +
                cleaned.substring(first + 1, second) + '-' +
                cleaned.substring(second + 1)
        } else {
            cleaned
        }
        return runCatching {
            val ldt = LocalDateTime.parse(normalised, EXIF_DATE_TIME_FMT)
            val zdt = ZonedDateTime.of(ldt, ZoneId.systemDefault())
            zdt.toInstant().takeIf { it.toEpochMilli() > 0L }
        }.getOrNull()
    }

    private fun detectMediaType(fileName: String): MediaType? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            in IMAGE_EXTS -> MediaType.IMAGE
            in VIDEO_EXTS -> MediaType.VIDEO
            else -> null
        }
    }

    private fun mimeTypeForExtension(ext: String): String = when (ext.lowercase()) {
        "jpg", "jpeg", "jfif" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "avif" -> "image/avif"
        "tif", "tiff" -> "image/tiff"
        "jxl" -> "image/jxl"
        "dng" -> "image/x-adobe-dng"
        "raw" -> "image/x-raw"
        else -> "image/*"
    }

    internal companion object {
        /** 单个视频帧提取的看门狗上限；4K 长视频的合法提取远低于此值。 */
        internal const val VIDEO_FRAME_DECODE_TIMEOUT_MS = 10_000L
        /** 视频兜底策略总预算：首次抽帧已耗尽解码器重试时，不再叠加后续兜底导致超时退避。 */
        private const val VIDEO_FALLBACK_BUDGET_MS = 5_000L
        private const val MAX_VIDEO_SEEK_US = 5_000_000L
        private const val MAX_CONCURRENT_VIDEO_DECODES = 2
        const val MAX_MEDIASTORE_RESOLVE_BATCH = 500
        const val TAG = "MediaSource"

        /**
         * 跨实例共享的视频帧提取线程池与并发信号量：避免高内存设备（thumbnailConcurrency=6）
         * 同时拉起过多原生 MediaMetadataRetriever 导致联发科/硬件解码实例耗尽或 10s 超时。
         */
        private val videoDecodeSemaphore = java.util.concurrent.Semaphore(MAX_CONCURRENT_VIDEO_DECODES)
        private val videoDecodeExecutor: java.util.concurrent.ExecutorService by lazy {
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "video-frame-decode").apply { isDaemon = true }
            }
        }

        val IMAGE_EXTS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "dng", "raw",
            "avif", "jfif", "tif", "tiff", "jxl", "ico", "arw", "cr2", "nef", "orf", "rw2", "srw", "heics",
        )
        val VIDEO_EXTS = setOf(
            "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v", "flv", "ts",
            "mpeg", "mpg", "wmv", "mts", "m2ts", "rmvb", "f4v", "ogv",
        )

        /** androidx ExifInterface 不支持的图片扩展名：构造实例只会白付一次嗅探 I/O。 */
        val NO_EXIF_EXTENSIONS = setOf("gif", "bmp")

        /** 扫描批内元数据解析基础并行度，视频仍受 mediaMetaExecutor (<=4) 池上限约束。 */
        const val SCAN_PARSE_CONCURRENCY = 4
        const val MAX_SCAN_PARSE_CONCURRENCY = 8

        internal fun adaptiveScanParseConcurrency(
            logicalCpuCores: Int = Runtime.getRuntime().availableProcessors(),
        ): Int = logicalCpuCores.coerceIn(SCAN_PARSE_CONCURRENCY, MAX_SCAN_PARSE_CONCURRENCY)

        val DefaultIgnoreDirs = setOf(
            ".thumbnails", ".thumbnails2",
            "thumbnail", "thumbnails",
            ".git", ".svn",
        )

        private val EXIF_DATE_TIME_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.US)
                .withResolverStyle(ResolverStyle.STRICT)

        private val VIDEO_ISO_BASIC_OFFSET_FMT: DateTimeFormatter = DateTimeFormatterBuilder()
            .appendPattern("uuuuMMdd'T'HHmmss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .appendPattern("[XXX][XX][X]")
            .toFormatter(Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

        private val VIDEO_ISO_BASIC_LOCAL_FMT: DateTimeFormatter = DateTimeFormatterBuilder()
            .appendPattern("uuuuMMdd'T'HHmmss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .toFormatter(Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

        private val VIDEO_ISO_EXT_OFFSET_FMT: DateTimeFormatter = DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd'T'HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .appendPattern("[XXX][XX][X]")
            .toFormatter(Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

        private val VIDEO_ISO_EXT_LOCAL_FMT: DateTimeFormatter = DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd'T'HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .toFormatter(Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)
    }
}