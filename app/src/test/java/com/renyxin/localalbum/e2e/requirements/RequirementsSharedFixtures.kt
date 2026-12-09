package com.renyxin.localalbum.e2e.requirements

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.core.storage.SeekableMediaReader
import com.renyxin.localalbum.core.storage.SmbPoolConfig
import com.renyxin.localalbum.core.storage.SmbSessionFactory
import com.renyxin.localalbum.core.storage.SmbShareKey
import com.renyxin.localalbum.core.storage.SmbShareSession
import com.renyxin.localalbum.core.storage.StorageEntry
import com.renyxin.localalbum.core.storage.StorageFileStat
import com.renyxin.localalbum.data.db.AppDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Shared dual-flavor (`fullDebug` + `liteDebug`) requirement-test fixtures & reference helpers.
 *
 * Strictly uses `main` + shared test harness symbols only — zero imports from `app/src/full/`
 * or `app/src/lite/`.
 */
object RequirementsSharedFixtures {

    data class GoldenParityVector(
        val libraryId: String,
        val relPath: String,
        val payload: ByteArray,
        val boxLeft: Float,
        val boxTop: Float,
        val boxRight: Float,
        val boxBottom: Float,
    )

    /**
     * Exact golden vectors matching `pc_scanner/tests/e2e_requirements/test_tier3_python_pairwise.py:79-100`.
     */
    val PYTHON_PARITY_VECTORS: List<GoldenParityVector> = listOf(
        GoldenParityVector(
            libraryId = "lib-t7",
            relPath = "DCIM/2026/IMG_0001.jpg",
            payload = ByteArray(0),
            boxLeft = 0.0f,
            boxTop = 0.0f,
            boxRight = 1.0f,
            boxBottom = 1.0f,
        ),
        GoldenParityVector(
            libraryId = "lib-t7",
            relPath = "2026/春节/团圆.png",
            payload = ByteArray(4096) { 'A'.code.toByte() },
            boxLeft = 0.0025f,
            boxTop = 0.1235f,
            boxRight = 0.5005f,
            boxBottom = 0.9995f,
        ),
        GoldenParityVector(
            libraryId = "lib-smb",
            relPath = "Family/Trip/clip.mp4",
            payload = ("HDR!".repeat(1024) + "TAIL_DIFF_1").toByteArray(StandardCharsets.UTF_8),
            boxLeft = 0.2f,
            boxTop = 0.3f,
            boxRight = 0.6f,
            boxBottom = 0.8f,
        ),
        GoldenParityVector(
            libraryId = "lib-smb",
            relPath = "Family/Trip/clip.mp4",
            payload = ("HDR!".repeat(1024) + "TAIL_DIFF_2").toByteArray(StandardCharsets.UTF_8),
            boxLeft = 0.2f,
            boxTop = 0.3f,
            boxRight = 0.6f,
            boxBottom = 0.8f,
        ),
    )

    fun findProjectRoot(): File =
        generateSequence(File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { current ->
            current.parentFile?.takeUnless { it == current }
        }.firstOrNull { File(it, "app/schemas").isDirectory && File(it, "scripts").isDirectory }
            ?: error("Unable to locate project root from user.dir=${System.getProperty("user.dir")}")

    fun loadSchemaV37Json(): JSONObject {
        val file = File(findProjectRoot(), "app/schemas/com.renyxin.localalbum.data.db.AppDatabase/37.json")
        return JSONObject(file.readText(StandardCharsets.UTF_8))
    }

    fun loadLitePurposePolicyJson(): JSONObject {
        val file = File(findProjectRoot(), "scripts/lite-artifact-purpose-policy.json")
        return JSONObject(file.readText(StandardCharsets.UTF_8))
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }

    fun sha256Hex(text: String): String =
        sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

    fun independentMediaKey(
        libraryId: String,
        posixRelPath: String,
        data: ByteArray,
    ): String {
        val headBytes = if (data.size <= 4096) data else data.copyOfRange(0, 4096)
        val fpHead = sha256Hex(headBytes)
        return sha256Hex("$libraryId\u0000$posixRelPath\u0000${data.size.toLong()}\u0000$fpHead")
    }

    fun independentFaceKey(
        mediaKey: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): String {
        fun q(v: Float): Int {
            val clamped = v.coerceIn(0f, 1f)
            if (clamped == 0f) return 0
            return BigDecimal(clamped.toString())
                .multiply(BigDecimal(1000))
                .setScale(0, RoundingMode.HALF_UP)
                .toInt()
        }
        return sha256Hex("$mediaKey\u0000${q(left)},${q(top)},${q(right)},${q(bottom)}")
    }

    fun independentThumbRelPath(kind: String, key: String): String =
        ".localalbum/thumbs/$kind/${key.substring(0, 2)}/${key.substring(2, 4)}/$key.webp"

    fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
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

    inline fun <reified T : Throwable> assertThrows(message: String = "Expected ${T::class.java.simpleName}", block: () -> Unit): T {
        try {
            block()
        } catch (t: Throwable) {
            if (T::class.java.isInstance(t)) {
                @Suppress("UNCHECKED_CAST")
                return t as T
            }
            throw AssertionError("$message, but caught ${t::class.java.name}: ${t.message}", t)
        }
        fail("$message, but completed normally")
        throw AssertionError("Unreachable")
    }

    /**
     * Static protobuf-inspecting [ModelRuntimeVerifier] exercising real input planning & output
     * shape contract verification in [com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator].
     */
    class StaticV2ModelRuntimeVerifier : ModelRuntimeVerifier {
        val recordedInputsByModel = LinkedHashMap<String, Map<String, ModelRuntimeVerifier.DummyInputSpec>>()

        override suspend fun verifyOnnx(
            modelFile: File,
            timeoutMs: Long,
            planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) {
            val inspected = OnnxGraphInspector.inspect(modelFile)
            val inputs = inspected.inputs.map { t ->
                ModelRuntimeVerifier.ProbedTensor(
                    name = t.name,
                    dataType = t.elemType.manifestType ?: TensorDataType.FLOAT32,
                    shape = t.dims.map { it.value ?: -1L }.toLongArray(),
                )
            }
            val outputs = inspected.outputs.map { t ->
                ModelRuntimeVerifier.ProbedTensor(
                    name = t.name,
                    dataType = t.elemType.manifestType ?: TensorDataType.FLOAT32,
                    shape = t.dims.map { it.value ?: -1L }.toLongArray(),
                )
            }
            val feed = planInputs(inputs, outputs)
            recordedInputsByModel[modelFile.name] = feed

            val probedOutputs = outputs.map { out ->
                val resolvedShape = LongArray(out.shape.size) { idx ->
                    val d = out.shape[idx]
                    when {
                        d > 0L -> d
                        idx == 0 -> 1L
                        out.shape.size == 3 && idx == 1 -> 16L
                        else -> 1L
                    }
                }
                val count = resolvedShape.fold(1L) { acc, v -> acc * v }.toInt().coerceAtLeast(1)
                ModelRuntimeVerifier.ProbedOutput(
                    name = out.name,
                    dataType = out.dataType,
                    shape = resolvedShape,
                    floatValues = FloatArray(count) { 0.25f },
                )
            }
            validateOutputs(probedOutputs)
        }

        override suspend fun verifyTflite(
            modelFile: File,
            timeoutMs: Long,
            planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) {
            val dummyOut = ModelRuntimeVerifier.ProbedOutput(
                name = "logits",
                dataType = TensorDataType.FLOAT32,
                shape = longArrayOf(1L, 4L),
                floatValues = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f),
            )
            validateOutputs(listOf(dummyOut))
        }
    }

    /**
     * Builds a real SQLite v36 database file matching `36.json` and runs [AppDatabase.MIGRATION_36_37]
     * directly on Robolectric JVM SQLite.
     */
    fun openAndMigrateV36Database(
        context: Context,
        dbFile: File,
        seedV36Data: Boolean = true,
    ): SupportSQLiteDatabase {
        if (dbFile.exists()) dbFile.delete()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(36) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            createV36Schema(db)
                            if (seedV36Data) {
                                seedV36SampleRows(db)
                            }
                        }

                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    },
                )
                .build(),
        )
        val db = helper.writableDatabase
        AppDatabase.MIGRATION_36_37.migrate(db)
        return db
    }

    private fun createV36Schema(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `media_items` (
                `filePath` TEXT NOT NULL, `fileName` TEXT NOT NULL, `mediaType` TEXT NOT NULL,
                `capturedAtMs` INTEGER NOT NULL, `modifiedAtMs` INTEGER NOT NULL, `indexedAtMs` INTEGER NOT NULL,
                `parentPath` TEXT NOT NULL, `fileSize` INTEGER NOT NULL, `isFavorite` INTEGER NOT NULL,
                `isTrashed` INTEGER NOT NULL, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL,
                `mimeType` TEXT NOT NULL, `durationMs` INTEGER NOT NULL, `latitude` REAL, `longitude` REAL,
                `make` TEXT, `model` TEXT, `aperture` TEXT, `focalLength` TEXT, `iso` TEXT,
                `exposureTime` TEXT, `orientation` INTEGER NOT NULL, `sceneType` TEXT, `thumbnailPath` TEXT,
                `fingerprintHead` TEXT, `perceptualHash` INTEGER NOT NULL DEFAULT 0, `ocrText` TEXT,
                `qualityScore` REAL NOT NULL DEFAULT 0.0, `deletedAtMs` INTEGER NOT NULL,
                `isCorrupted` INTEGER NOT NULL DEFAULT 0, `faceClusterId` TEXT,
                `scanGeneration` INTEGER NOT NULL DEFAULT 0, `mediaDomain` TEXT, `aiLabels` TEXT,
                `aigcPrompt` TEXT, `aigcModel` TEXT, PRIMARY KEY(`filePath`)
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `import_media_staging` (
                `generation` TEXT NOT NULL, `filePath` TEXT NOT NULL, `fileName` TEXT NOT NULL,
                `mediaType` TEXT NOT NULL, `capturedAtMs` INTEGER NOT NULL, `modifiedAtMs` INTEGER NOT NULL,
                `indexedAtMs` INTEGER NOT NULL, `parentPath` TEXT NOT NULL, `fileSize` INTEGER NOT NULL,
                `isFavorite` INTEGER NOT NULL, `isTrashed` INTEGER NOT NULL, `width` INTEGER NOT NULL,
                `height` INTEGER NOT NULL, `mimeType` TEXT NOT NULL, `durationMs` INTEGER NOT NULL,
                `latitude` REAL, `longitude` REAL, `make` TEXT, `model` TEXT, `aperture` TEXT,
                `focalLength` TEXT, `iso` TEXT, `exposureTime` TEXT, `orientation` INTEGER NOT NULL,
                `sceneType` TEXT, `thumbnailPath` TEXT, `fingerprintHead` TEXT,
                `perceptualHash` INTEGER NOT NULL, `ocrText` TEXT, `qualityScore` REAL NOT NULL,
                `deletedAtMs` INTEGER NOT NULL, `isCorrupted` INTEGER NOT NULL, `faceClusterId` TEXT,
                `scanGeneration` INTEGER NOT NULL, `mediaDomain` TEXT, `aiLabels` TEXT,
                `aigcPrompt` TEXT, `aigcModel` TEXT, PRIMARY KEY(`generation`, `filePath`)
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `home_media_snapshot` (
                `filePath` TEXT NOT NULL, `fileName` TEXT NOT NULL, `mediaType` TEXT NOT NULL,
                `capturedAtMs` INTEGER NOT NULL, `modifiedAtMs` INTEGER NOT NULL, `fileSize` INTEGER NOT NULL,
                `isFavorite` INTEGER NOT NULL, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL,
                `mimeType` TEXT NOT NULL, `durationMs` INTEGER NOT NULL, `parentPath` TEXT NOT NULL,
                `latitude` REAL, `longitude` REAL, `make` TEXT, `model` TEXT, `aperture` TEXT,
                `focalLength` TEXT, `iso` TEXT, `exposureTime` TEXT, `orientation` INTEGER NOT NULL,
                `thumbnailPath` TEXT, `thumbnailState` TEXT NOT NULL, `isCorrupted` INTEGER NOT NULL,
                `publishedGeneration` INTEGER NOT NULL, PRIMARY KEY(`filePath`)
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `media_embeddings` (
                `filePath` TEXT NOT NULL, `embedding` TEXT NOT NULL, `modelVersion` INTEGER NOT NULL,
                `generatedAtMs` INTEGER NOT NULL, `source` TEXT NOT NULL, `embeddingBlob` BLOB,
                `providerId` TEXT NOT NULL, `modelId` TEXT NOT NULL, `dimension` INTEGER NOT NULL,
                `spaceId` TEXT NOT NULL, `generation` INTEGER NOT NULL, `codecId` TEXT NOT NULL,
                `formatVersion` INTEGER NOT NULL, PRIMARY KEY(`filePath`)
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `import_embedding_staging` (
                `generation` TEXT NOT NULL, `filePath` TEXT NOT NULL, `embedding` TEXT NOT NULL,
                `modelVersion` INTEGER NOT NULL, `generatedAtMs` INTEGER NOT NULL, `source` TEXT NOT NULL,
                `embeddingBlob` BLOB, `providerId` TEXT NOT NULL, `modelId` TEXT NOT NULL,
                `dimension` INTEGER NOT NULL, `spaceId` TEXT NOT NULL, `vectorGeneration` INTEGER NOT NULL,
                `codecId` TEXT NOT NULL, `formatVersion` INTEGER NOT NULL, PRIMARY KEY(`generation`, `filePath`)
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `faces` (
                `faceId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `filePath` TEXT NOT NULL,
                `clusterId` TEXT, `personName` TEXT, `embedding` TEXT NOT NULL,
                `boxLeft` REAL NOT NULL, `boxTop` REAL NOT NULL, `boxRight` REAL NOT NULL,
                `boxBottom` REAL NOT NULL, `thumbnailPath` TEXT, `detectedAtMs` INTEGER NOT NULL
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `import_face_staging` (
                `stagingId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `generation` TEXT NOT NULL,
                `faceId` INTEGER NOT NULL, `filePath` TEXT NOT NULL, `clusterId` TEXT,
                `personName` TEXT, `embedding` TEXT NOT NULL, `boxLeft` REAL NOT NULL,
                `boxTop` REAL NOT NULL, `boxRight` REAL NOT NULL, `boxBottom` REAL NOT NULL,
                `thumbnailPath` TEXT, `detectedAtMs` INTEGER NOT NULL
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `face_cluster_meta` (
                `generation` INTEGER NOT NULL, `clusterId` TEXT NOT NULL, `personName` TEXT,
                `status` TEXT NOT NULL, `providerScope` TEXT NOT NULL, `modelScope` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`generation`, `clusterId`)
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `custom_albums` (
                `albumId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `parentId` INTEGER,
                `name` TEXT NOT NULL, `coverPath` TEXT, `sortOrder` INTEGER NOT NULL,
                `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL
            )""".trimIndent(),
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS `user_tags` (
                `tagId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL,
                `normalizedName` TEXT NOT NULL, `colorHex` TEXT, `pinned` INTEGER NOT NULL,
                `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL
            )""".trimIndent(),
        )
    }

    private fun seedV36SampleRows(db: SupportSQLiteDatabase) {
        db.execSQL(
            """INSERT INTO media_items(
                filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType,
                durationMs, orientation, perceptualHash, qualityScore, deletedAtMs,
                isCorrupted, scanGeneration
            ) VALUES (
                '/storage/emulated/0/DCIM/v36.jpg', 'v36.jpg', 'IMAGE', 1000, 1000, 1000,
                '/storage/emulated/0/DCIM', 4096, 0, 0, 100, 100, 'image/jpeg',
                0, 0, 0, 0.0, 0, 0, 1
            )""".trimIndent(),
        )
        db.execSQL(
            """INSERT INTO media_embeddings(
                filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                providerId, modelId, dimension, spaceId, generation, codecId, formatVersion
            ) VALUES (
                '/storage/emulated/0/DCIM/v36.jpg', '0.1,0.2', 1, 1000, 'legacy', NULL,
                'legacy', 'legacy', 2, '', 1, 'float32-le', 1
            )""".trimIndent(),
        )
        db.execSQL(
            """INSERT INTO import_embedding_staging(
                generation, filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                providerId, modelId, dimension, spaceId, vectorGeneration, codecId, formatVersion
            ) VALUES (
                'g1', '/storage/emulated/0/DCIM/staged.jpg', '0.1,0.2', 1, 1000, 'legacy', NULL,
                'legacy', 'legacy', 2, '', 1, 'float32-le', 1
            )""".trimIndent(),
        )
        db.execSQL(
            """INSERT INTO custom_albums(albumId, parentId, name, coverPath, sortOrder, createdAtMs, updatedAtMs)
               VALUES (7, NULL, 'Trips', NULL, 0, 1000, 1000)""".trimIndent(),
        )
        db.execSQL(
            """INSERT INTO user_tags(tagId, name, normalizedName, colorHex, pinned, createdAtMs, updatedAtMs)
               VALUES (9, 'Nature', 'nature', NULL, 0, 1000, 1000)""".trimIndent(),
        )
        db.execSQL(
            """INSERT INTO faces(faceId, filePath, clusterId, personName, embedding, boxLeft, boxTop, boxRight, boxBottom, thumbnailPath, detectedAtMs)
               VALUES (1, '/storage/emulated/0/DCIM/v36.jpg', 'c42', 'Alice', '0.1,0.2', 0.1, 0.1, 0.5, 0.5, NULL, 1000)""".trimIndent(),
        )
        db.execSQL(
            """INSERT INTO face_cluster_meta(generation, clusterId, personName, status, providerScope, modelScope, createdAt, updatedAt)
               VALUES (1, 'c42', 'Alice', 'ACTIVE', 'insightface', 'dim512', 1000, 1000)""".trimIndent(),
        )
    }

    /**
     * Minimal pre-v37 NDJSON backup ZIP without v37 columns (`libraryId`, `isOnline`, `syncTier`,
     * `spaceId`, `albumUuid`, `tagUuid`, `clusterUuid`).
     */
    fun createPreV37MinimalBackupZip(targetFile: File): File {
        val mediaLine = JSONObject().apply {
            put("filePath", "/storage/emulated/0/DCIM/old_phone.jpg")
            put("fileName", "old_phone.jpg")
            put("mediaType", "IMAGE")
            put("capturedAtMs", 1_700_000_000_000L)
            put("modifiedAtMs", 1_700_000_000_000L)
            put("indexedAtMs", 1_700_000_000_000L)
            put("parentPath", "/storage/emulated/0/DCIM")
            put("fileSize", 1024L)
            put("isFavorite", false)
            put("isTrashed", false)
            put("width", 100)
            put("height", 100)
            put("mimeType", "image/jpeg")
            put("durationMs", 0L)
            put("orientation", 0)
            put("perceptualHash", 0L)
            put("qualityScore", 0.5)
            put("deletedAtMs", 0L)
            put("isCorrupted", false)
        }.toString() + "\n"

        val embLine = JSONObject().apply {
            put("filePath", "/storage/emulated/0/DCIM/old_phone.jpg")
            put("embedding", "0.5,0.5")
            put("modelVersion", 1)
            put("generatedAtMs", 1_000L)
            put("source", "legacy")
            put("providerId", "legacy")
            put("modelId", "legacy")
            put("dimension", 2)
            put("generation", 1L)
            put("codecId", "float32-le")
            put("formatVersion", 1)
        }.toString() + "\n"

        val mediaBytes = mediaLine.toByteArray(StandardCharsets.UTF_8)
        val facesBytes = ByteArray(0)
        val embBytes = embLine.toByteArray(StandardCharsets.UTF_8)
        fun entryMeta(data: ByteArray, lineCount: Int): JSONObject = JSONObject().apply {
            put("bytes", data.size.toLong())
            put("lines", lineCount)
            put("sha256", sha256Hex(data))
        }
        val manifest = JSONObject().apply {
            put("version", 3)
            put("format", "localalbum-ndjson-zip")
            put("capabilities", JSONArray(listOf(
                com.renyxin.localalbum.data.backup.BackupContract.CAP_CORE,
                com.renyxin.localalbum.data.backup.BackupContract.CAP_EMBEDDING_SPACES,
            )))
            put(
                "tables",
                JSONArray().apply {
                    put(JSONObject().put("entry", "media.ndjson").put("table", "media_items").put("required", true).put("capability", "core"))
                    put(JSONObject().put("entry", "faces.ndjson").put("table", "faces").put("required", true).put("capability", "face"))
                    put(JSONObject().put("entry", "embeddings.ndjson").put("table", "media_embeddings").put("required", true).put("capability", "semantic"))
                },
            )
            put(
                "entries",
                JSONObject().apply {
                    put("media.ndjson", entryMeta(mediaBytes, 1))
                    put("faces.ndjson", entryMeta(facesBytes, 0))
                    put("embeddings.ndjson", entryMeta(embBytes, 1))
                },
            )
        }.toString()

        val bytes = buildZipBytes(
            linkedMapOf(
                "manifest.json" to manifest.toByteArray(StandardCharsets.UTF_8),
                "media.ndjson" to mediaBytes,
                "faces.ndjson" to facesBytes,
                "embeddings.ndjson" to embBytes,
            ),
        )
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(bytes)
        return targetFile
    }

    /**
     * Recording [SmbShareSession] & [SmbSessionFactory] for testing [com.renyxin.localalbum.core.storage.SmbConnectionPool]
     * and [com.renyxin.localalbum.core.storage.SmbStorageBackend] without a live TCP SMB server.
     */
    class RecordingSmbShareSession(
        private val onClose: () -> Unit = {},
    ) : SmbShareSession {
        val files = LinkedHashMap<String, ByteArray>()
        var writable: Boolean = true
        var failNextReadWithIo: Boolean = false
        var closed: Boolean = false
        val readCalls = mutableListOf<Pair<Long, Int>>()

        override val isConnected: Boolean get() = !closed

        override fun fileExists(shareRelPosix: String): Boolean = files.containsKey(shareRelPosix)

        override fun folderExists(shareRelPosix: String): Boolean =
            shareRelPosix.isEmpty() || files.keys.any { it.startsWith("$shareRelPosix/") }

        override fun stat(shareRelPosix: String, reportedRelPath: String): StorageFileStat? {
            val data = files[shareRelPosix] ?: return if (folderExists(shareRelPosix)) {
                StorageFileStat(reportedRelPath, true, 0L, 1_000L)
            } else {
                null
            }
            return StorageFileStat(reportedRelPath, false, data.size.toLong(), 1_000L)
        }

        override fun list(shareRelDirPosix: String, baseReportedDir: String): List<StorageEntry> {
            val prefix = if (shareRelDirPosix.isEmpty()) "" else "$shareRelDirPosix/"
            return files.keys
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix) }
                .filter { '/' !in it }
                .map { name ->
                    val data = files.getValue(prefix + name)
                    StorageEntry(
                        name = name,
                        relPath = if (baseReportedDir.isEmpty()) name else "$baseReportedDir/$name",
                        isDirectory = false,
                        byteSize = data.size.toLong(),
                        modifiedAtMs = 1_000L,
                    )
                }
        }

        override fun mkdirs(shareRelDirPosix: String) = Unit

        override fun openInputStream(shareRelPosix: String): InputStream {
            if (failNextReadWithIo) {
                failNextReadWithIo = false
                throw IOException("Simulated SMB transport error")
            }
            val data = files[shareRelPosix] ?: throw FileNotFoundException("Missing $shareRelPosix")
            return ByteArrayInputStream(data)
        }

        override fun openRandomAccess(shareRelPosix: String): SeekableMediaReader {
            if (failNextReadWithIo) {
                failNextReadWithIo = false
                throw IOException("Simulated SMB openRandomAccess error")
            }
            val data = files[shareRelPosix] ?: throw FileNotFoundException("Missing $shareRelPosix")
            return object : SeekableMediaReader {
                override val length: Long = data.size.toLong()
                override fun readAt(offset: Long, buffer: ByteArray, destOffset: Int, length: Int): Int {
                    readCalls += offset to length
                    if (failNextReadWithIo) {
                        failNextReadWithIo = false
                        throw IOException("Simulated SMB seek read error")
                    }
                    if (offset >= data.size) return -1
                    val toCopy = minOf(length, data.size - offset.toInt())
                    System.arraycopy(data, offset.toInt(), buffer, destOffset, toCopy)
                    return toCopy
                }

                override fun close() = Unit
            }
        }

        override fun writeFile(shareRelPosix: String, writer: (OutputStream) -> Unit) {
            if (!writable) throw SecurityException("Read-only SMB share")
            val out = ByteArrayOutputStream()
            writer(out)
            files[shareRelPosix] = out.toByteArray()
        }

        override fun renameReplacing(fromShareRelPosix: String, toShareRelPosix: String) {
            if (!writable) throw SecurityException("Read-only SMB share")
            val data = files.remove(fromShareRelPosix) ?: throw FileNotFoundException(fromShareRelPosix)
            files[toShareRelPosix] = data
        }

        override fun appendLine(shareRelPosix: String, line: String) {
            if (!writable) throw SecurityException("Read-only SMB share")
            val prev = files[shareRelPosix] ?: ByteArray(0)
            files[shareRelPosix] = prev + (line + "\n").toByteArray(StandardCharsets.UTF_8)
        }

        override fun deleteFile(shareRelPosix: String): Boolean {
            if (!writable) throw SecurityException("Read-only SMB share")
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

    class RecordingSmbSessionFactory(
        private val sharedSession: RecordingSmbShareSession? = null,
    ) : SmbSessionFactory {
        val openedCount = AtomicInteger(0)
        val activeCount = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val sessions = mutableListOf<RecordingSmbShareSession>()
        var failRemaining: Int = 0

        override fun openSession(
            endpoint: SmbShareKey,
            password: CharArray?,
            config: SmbPoolConfig,
        ): SmbShareSession {
            if (failRemaining > 0) {
                failRemaining--
                throw IOException("Simulated SMB connection failure")
            }
            openedCount.incrementAndGet()
            if (sharedSession != null) return sharedSession
            val cur = activeCount.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, cur) }
            return RecordingSmbShareSession(
                onClose = { activeCount.decrementAndGet() },
            ).also { sessions += it }
        }
    }

    /**
     * Real [DocumentsProvider] backed by a temporary directory for Robolectric [SafStorageBackend] tests.
     */
    class TempDirDocumentsProvider : DocumentsProvider() {
        companion object {
            const val AUTHORITY = "com.renyxin.localalbum.test.saf"
            private val rootDirs = ConcurrentHashMap<String, File>()
            private val readOnlyRoots = ConcurrentHashMap<String, Boolean>()

            fun configureRoot(rootId: String, dir: File, readOnly: Boolean = false): Uri {
                dir.mkdirs()
                rootDirs[rootId] = dir
                readOnlyRoots[rootId] = readOnly
                return DocumentsContract.buildTreeDocumentUri(AUTHORITY, rootId)
            }

            fun setReadOnly(rootId: String, readOnly: Boolean) {
                readOnlyRoots[rootId] = readOnly
            }
        }

        override fun onCreate(): Boolean = true

        override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
            documentId == parentDocumentId || documentId.startsWith("$parentDocumentId/")

        /**
         * Wraps this [DocumentsProvider] in a [ContentProvider] that routes Robolectric's legacy 5-arg
         * `ContentResolver.query(uri, projection, selection, selectionArgs, sortOrder)` calls through
         * [DocumentsProvider.query(Uri, String[], Bundle, CancellationSignal)], avoiding SDK 35's
         * `UnsupportedOperationException("Pre-Android-O query format not supported.")`.
         */
        fun asRobolectricContentProvider(context: Context, info: android.content.pm.ProviderInfo): android.content.ContentProvider {
            attachInfo(context, info)
            val delegate = this
            val wrapper = object : android.content.ContentProvider() {
                override fun onCreate(): Boolean = true
                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor? = delegate.query(uri, projection, android.os.Bundle(), null)

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    queryArgs: android.os.Bundle?,
                    cancellationSignal: CancellationSignal?,
                ): Cursor? = delegate.query(uri, projection, queryArgs, cancellationSignal)

                override fun getType(uri: Uri): String? = delegate.getType(uri)
                override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = delegate.insert(uri, values)
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
                    delegate.delete(uri, selection, selectionArgs)

                override fun update(
                    uri: Uri,
                    values: android.content.ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ): Int = delegate.update(uri, values, selection, selectionArgs)

                override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
                    delegate.openFile(uri, mode)

                override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor? =
                    delegate.openFile(uri, mode, signal)

                override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? =
                    delegate.call(method, arg, extras)

                override fun call(authority: String, method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? =
                    delegate.call(authority, method, arg, extras)
            }
            wrapper.attachInfo(context, info)
            return wrapper
        }

        private fun resolveFile(documentId: String): File {
            val slash = documentId.indexOf('/')
            val rootId = if (slash < 0) documentId else documentId.substring(0, slash)
            val rel = if (slash < 0) "" else documentId.substring(slash + 1)
            val base = rootDirs[rootId] ?: throw FileNotFoundException("Unknown rootId: $rootId")
            return if (rel.isEmpty()) base else File(base, rel)
        }

        private fun isReadOnlyDoc(documentId: String): Boolean {
            val rootId = documentId.substringBefore('/')
            return readOnlyRoots[rootId] ?: false
        }

        private fun docIdForFile(rootId: String, base: File, target: File): String {
            val rel = target.relativeTo(base).path.replace(File.separatorChar, '/')
            return if (rel.isEmpty() || rel == ".") rootId else "$rootId/$rel"
        }

        override fun queryRoots(projection: Array<out String>?): Cursor {
            val cols = projection ?: arrayOf(
                DocumentsContract.Root.COLUMN_ROOT_ID,
                DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                DocumentsContract.Root.COLUMN_TITLE,
                DocumentsContract.Root.COLUMN_FLAGS,
            )
            return MatrixCursor(cols).apply {
                rootDirs.keys.forEach { id ->
                    val ro = readOnlyRoots[id] ?: false
                    newRow().apply {
                        add(DocumentsContract.Root.COLUMN_ROOT_ID, id)
                        add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, id)
                        add(DocumentsContract.Root.COLUMN_TITLE, id)
                        add(
                            DocumentsContract.Root.COLUMN_FLAGS,
                            if (ro) 0 else DocumentsContract.Root.FLAG_SUPPORTS_CREATE,
                        )
                    }
                }
            }
        }

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            val file = resolveFile(documentId)
            if (!file.exists()) throw FileNotFoundException(documentId)
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_FLAGS,
            )
            return MatrixCursor(cols).apply {
                addFileRow(this, cols, documentId, file)
            }
        }

        override fun queryChildDocuments(
            parentDocumentId: String,
            projection: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val parent = resolveFile(parentDocumentId)
            val rootId = parentDocumentId.substringBefore('/')
            val base = rootDirs[rootId] ?: throw FileNotFoundException(parentDocumentId)
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_FLAGS,
            )
            return MatrixCursor(cols).apply {
                parent.listFiles()?.sortedBy { it.name }?.forEach { child ->
                    addFileRow(this, cols, docIdForFile(rootId, base, child), child)
                }
            }
        }

        private fun addFileRow(cursor: MatrixCursor, cols: Array<out String>, docId: String, file: File) {
            val ro = isReadOnlyDoc(docId)
            val flags = if (ro) {
                0
            } else if (file.isDirectory) {
                DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                    DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                    DocumentsContract.Document.FLAG_SUPPORTS_DELETE
            } else {
                DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                    DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                    DocumentsContract.Document.FLAG_SUPPORTS_RENAME
            }
            val mime = if (file.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
            val row = cursor.newRow()
            cols.forEach { col ->
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> row.add(col, docId)
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> row.add(col, file.name)
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> row.add(col, mime)
                    DocumentsContract.Document.COLUMN_SIZE -> row.add(col, if (file.isDirectory) 0L else file.length())
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> row.add(col, file.lastModified())
                    DocumentsContract.Document.COLUMN_FLAGS -> row.add(col, flags)
                    else -> row.add(col, null)
                }
            }
        }

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            if (isReadOnlyDoc(parentDocumentId)) throw SecurityException("Read-only SAF root")
            val parent = resolveFile(parentDocumentId)
            val rootId = parentDocumentId.substringBefore('/')
            val base = rootDirs[rootId] ?: throw FileNotFoundException(parentDocumentId)
            val target = File(parent, displayName)
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                target.createNewFile()
            }
            return docIdForFile(rootId, base, target)
        }

        override fun deleteDocument(documentId: String) {
            if (isReadOnlyDoc(documentId)) throw SecurityException("Read-only SAF root")
            val target = resolveFile(documentId)
            if (!target.deleteRecursively()) {
                throw FileNotFoundException(documentId)
            }
        }

        override fun renameDocument(documentId: String, displayName: String): String {
            if (isReadOnlyDoc(documentId)) throw SecurityException("Read-only SAF root")
            val target = resolveFile(documentId)
            val rootId = documentId.substringBefore('/')
            val base = rootDirs[rootId] ?: throw FileNotFoundException(documentId)
            val dest = File(target.parentFile, displayName)
            if (dest.exists()) dest.delete()
            if (!target.renameTo(dest)) {
                throw IOException("Rename failed for $documentId -> $displayName")
            }
            return docIdForFile(rootId, base, dest)
        }

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?,
        ): ParcelFileDescriptor {
            val file = resolveFile(documentId)
            if (mode.contains('w') && isReadOnlyDoc(documentId)) {
                throw SecurityException("Read-only SAF root")
            }
            val pfdMode = ParcelFileDescriptor.parseMode(mode)
            return ParcelFileDescriptor.open(file, pfdMode)
        }
    }
}
