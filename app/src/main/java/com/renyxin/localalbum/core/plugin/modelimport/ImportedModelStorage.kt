package com.renyxin.localalbum.core.plugin.modelimport

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 已导入模型包独立磁盘存储与生命周期管理器。
 *
 * 目录布局：
 * ```
 * filesDir/imported_models/
 * ├── .staging/<uuid>/           # 解包与哑推理校验暂存区（失败或取消后彻底删除）
 * ├── semantic/<modelKey>/       # 校验通过后原子迁入的隔离模型目录
 * │   ├── manifest.json
 * │   ├── import_meta.json
 * │   └── ...
 * ├── scene/<modelKey>/
 * ├── face/<modelKey>/
 * └── ocr/<modelKey>/
 * ```
 * 与随包默认模型目录 `filesDir/models/` 完全隔离，互不污染。
 */
class ImportedModelStorage(
    private val filesDir: File,
    private val codeCacheDir: File,
) {
    constructor(context: Context) : this(
        filesDir = context.filesDir,
        codeCacheDir = context.codeCacheDir,
    )

    companion object {
        private const val TAG = "ImportedModelStorage"
        const val ROOT_DIR_NAME = "imported_models"
        const val STAGING_DIR_NAME = ".staging"
        const val META_FILE_NAME = "import_meta.json"
        const val MANIFEST_FILE_NAME = "manifest.json"
        private const val ORT_OPT_DIR_NAME = "ort_opt"
        private const val PROVIDER_DIGEST_HEX_LEN = 24
        private val CACHE_KEY_SAFE_REGEX = Regex("[^A-Za-z0-9-]")
        private val activeStagingPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun providerCacheDigest(providerId: String): String {
            val bytes = MessageDigest.getInstance("SHA-256")
                .digest(providerId.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(PROVIDER_DIGEST_HEX_LEN)
            for (i in 0 until PROVIDER_DIGEST_HEX_LEN / 2) {
                val b = bytes[i].toInt() and 0xFF
                sb.append("0123456789abcdef"[b ushr 4])
                sb.append("0123456789abcdef"[b and 0x0F])
            }
            return sb.toString()
        }

        fun ortCachePrefixForProvider(providerId: String): String =
            "imp_${providerCacheDigest(providerId)}_"

        fun ortCacheKeyForProvider(providerId: String, role: String): String {
            val safeRole = role.replace(CACHE_KEY_SAFE_REGEX, "").ifEmpty { "model" }
            return "${ortCachePrefixForProvider(providerId)}$safeRole"
        }

        fun ortCacheFilePrefixForProvider(providerId: String): String =
            "v2_${ortCachePrefixForProvider(providerId)}"
    }

    val rootDir: File
        get() = File(filesDir, ROOT_DIR_NAME)

    val stagingRootDir: File
        get() = File(rootDir, STAGING_DIR_NAME)

    private val storageLock = Any()

    fun prepareStagingDir(): File = synchronized(storageLock) {
        cleanupStaleStagingLocked()
        createStagingDirLocked()
    }

    fun createStagingDir(): File = synchronized(storageLock) {
        createStagingDirLocked()
    }

    fun cleanupStaleStaging() {
        synchronized(storageLock) {
            cleanupStaleStagingLocked()
        }
    }

    fun releaseStagingDir(stagingDir: File) {
        val canonical = runCatching { stagingDir.canonicalPath }.getOrElse { stagingDir.absolutePath }
        try {
            runCatching { stagingDir.deleteRecursively() }
        } finally {
            activeStagingPaths.remove(canonical)
        }
    }

    private fun createStagingDirLocked(): File {
        rootDir.mkdirs()
        stagingRootDir.mkdirs()
        val dir = File(stagingRootDir, UUID.randomUUID().toString())
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw ModelImportException("无法创建暂存目录: ${dir.absolutePath}")
        }
        val canonical = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
        activeStagingPaths.add(canonical)
        return dir
    }

    private fun cleanupStaleStagingLocked() {
        runCatching {
            val staging = stagingRootDir
            if (staging.exists()) {
                staging.listFiles()?.forEach { child ->
                    val canonical = runCatching { child.canonicalPath }.getOrElse { child.absolutePath }
                    if (canonical !in activeStagingPaths) {
                        child.deleteRecursively()
                    }
                }
            }
        }
    }

    fun findByProviderId(providerId: String): ImportedModelRecord? = synchronized(storageLock) {
        listImportedModelsLocked(slotId = null).firstOrNull { it.providerId == providerId }
    }

    fun commitFromStaging(
        stagedContentDir: File,
        manifest: ImportedModelManifest,
        totalBytes: Long,
        importedAtMs: Long = System.currentTimeMillis(),
    ): ImportedModelRecord = synchronized(storageLock) {
        if (listImportedModelsLocked(slotId = manifest.slotId).any { it.providerId == manifest.providerId }) {
            throw ModelImportException("已存在相同 providerId 的导入模型: ${manifest.providerId}，请先删除原模型后再导入")
        }

        val slotDir = File(rootDir, manifest.slotId)
        if (!slotDir.exists() && !slotDir.mkdirs()) {
            throw ModelImportException("无法创建槽位存储目录: ${slotDir.absolutePath}")
        }

        val baseKey = ModelImportSpec.sanitizeStorageKey(manifest.providerId)
        var targetDir = File(slotDir, baseKey)
        var suffix = 2
        while (targetDir.exists()) {
            targetDir = File(slotDir, "${baseKey}_$suffix")
            suffix++
        }

        val metaFile = File(stagedContentDir, META_FILE_NAME)
        val pendingRecord = ImportedModelRecord(
            providerId = manifest.providerId,
            slotId = manifest.slotId,
            modelId = manifest.modelId,
            displayName = manifest.displayName,
            modelVersion = manifest.modelVersion,
            architectureFamily = manifest.architectureFamily,
            runtime = manifest.runtime,
            storageDirPath = targetDir.absolutePath,
            importedAtMs = importedAtMs,
            totalBytes = totalBytes,
            manifest = manifest,
        )
        metaFile.writeText(ImportedModelManifestParser.metaToJson(pendingRecord), StandardCharsets.UTF_8)

        try {
            try {
                Files.move(
                    stagedContentDir.toPath(),
                    targetDir.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                if (!stagedContentDir.renameTo(targetDir)) {
                    throw ModelImportException("无法将校验通过的模型目录原子迁入: ${targetDir.absolutePath}")
                }
            }
        } catch (e: Exception) {
            runCatching { targetDir.deleteRecursively() }
            if (e is ModelImportException) throw e
            throw ModelImportException("模型提交失败: ${e.message}", e)
        }

        pendingRecord
    }

    fun listImportedModels(slotId: String? = null): List<ImportedModelRecord> = synchronized(storageLock) {
        listImportedModelsLocked(slotId)
    }

    private fun listImportedModelsLocked(slotId: String?): List<ImportedModelRecord> {
        if (!rootDir.isDirectory) return emptyList()

        val targetSlots = if (slotId != null) {
            if (slotId !in ModelImportSpec.ALLOWED_SLOTS) return emptyList()
            listOf(slotId)
        } else {
            ModelImportSpec.ALLOWED_SLOTS.toList()
        }

        val records = ArrayList<ImportedModelRecord>()
        for (slot in targetSlots) {
            val slotDir = File(rootDir, slot)
            if (!slotDir.isDirectory) continue
            val children = slotDir.listFiles() ?: continue
            for (modelDir in children) {
                if (!modelDir.isDirectory || modelDir.name.startsWith(".")) continue
                val manifestFile = File(modelDir, MANIFEST_FILE_NAME)
                val metaFile = File(modelDir, META_FILE_NAME)
                if (!manifestFile.isFile || !metaFile.isFile) continue
                try {
                    val record = ImportedModelManifestParser.parseRecord(
                        metaJson = metaFile.readText(StandardCharsets.UTF_8),
                        manifestJson = manifestFile.readText(StandardCharsets.UTF_8),
                        storageDir = modelDir,
                    )
                    if (record.slotId == slot) {
                        records.add(record)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "跳过损坏的导入模型目录: ${modelDir.absolutePath}: ${e.message}")
                }
            }
        }
        return records.sortedWith(compareBy({ it.importedAtMs }, { it.providerId }))
    }

    fun deleteImportedModel(providerId: String): Result<Unit> = synchronized(storageLock) {
        val record = findByProviderId(providerId)
            ?: return@synchronized Result.failure(ModelImportException("未找到已导入模型: $providerId"))

        val modelDir = File(record.storageDirPath)
        val canonicalRoot = rootDir.canonicalFile.toPath()
        if (modelDir.exists()) {
            if (!modelDir.canonicalFile.toPath().startsWith(canonicalRoot)) {
                return@synchronized Result.failure(ModelImportException("拒绝删除越界目录: ${modelDir.absolutePath}"))
            }
            if (!modelDir.deleteRecursively()) {
                return@synchronized Result.failure(ModelImportException("无法删除模型目录: ${modelDir.absolutePath}"))
            }
        }

        pruneOrtOptimizationCache(providerId)
        Result.success(Unit)
    }

    fun pruneOrtOptimizationCache(providerId: String): Int {
        val ortOptDir = File(codeCacheDir, ORT_OPT_DIR_NAME)
        if (!ortOptDir.isDirectory) return 0
        val digest = providerCacheDigest(providerId)
        val pattern = Regex("^v\\d+_imp_${digest}_[A-Za-z0-9-]+_\\d+_\\d+\\.onnx$")
        var deleted = 0
        ortOptDir.listFiles { file ->
            file.isFile && pattern.matches(file.name)
        }?.forEach { file ->
            if (runCatching { file.delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        return deleted
    }
}
