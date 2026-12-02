package com.renyxin.localalbum.core.plugin.modelimport

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * SAF `.zip` 模型包导入协调入口：
 * 1. 流式读取 SAF `Uri` / `InputStream` / `.zip` 文件至 `.staging/<uuid>/`
 * 2. 安全解压校验（防 Zip Slip、符号链接、Zip Bomb、条目数/体积超限、隐藏未声明文件）
 * 3. 契约静态检验 + 有界超时哑推理自检
 * 4. 校验全通过后原子迁入 `filesDir/imported_models/<slotId>/<modelKey>/`；
 *    任何环节失败或超时均在 `finally` 中彻底清理暂存区，绝不污染目标目录
 */
class ModelPackageImporter(
    private val context: Context? = null,
    val storage: ImportedModelStorage,
    private val zipValidator: ZipModelSecurityValidator = ZipModelSecurityValidator(),
    private val contractValidator: ModelContractAndSmokeValidator = ModelContractAndSmokeValidator(),
) {
    constructor(
        context: Context,
        runtimeVerifier: ModelRuntimeVerifier = AndroidModelRuntimeVerifier(),
    ) : this(
        context = context.applicationContext,
        storage = ImportedModelStorage(context.applicationContext),
        zipValidator = ZipModelSecurityValidator(),
        contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = runtimeVerifier),
    )

    suspend fun importFromUri(uri: Uri): Result<ImportedModelRecord> = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext Result.failure(
            ModelImportException("ModelPackageImporter 缺少 Android Context，无法打开 SAF Uri"),
        )
        val inputStream = try {
            ctx.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(ModelImportException("无法通过 SAF 打开文件流: $uri"))
        } catch (e: Exception) {
            return@withContext Result.failure(ModelImportException("无法读取所选模型文件: ${e.message}", e))
        }
        inputStream.use { stream ->
            importFromInputStream(stream)
        }
    }

    suspend fun importFromInputStream(archiveStream: InputStream): Result<ImportedModelRecord> =
        withContext(Dispatchers.IO) {
            val stagingDir = storage.prepareStagingDir()
            try {
                val staged = zipValidator.extractAndValidate(archiveStream, stagingDir)
                contractValidator.validateAndSmokeTest(staged.contentDir, staged.manifest)
                val record = storage.commitFromStaging(
                    stagedContentDir = staged.contentDir,
                    manifest = staged.manifest,
                    totalBytes = staged.totalExtractedBytes,
                )
                Result.success(record)
            } catch (e: TimeoutCancellationException) {
                Result.failure(ModelImportException("模型包提取或哑推理自检超时: ${e.message}", e))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelImportException) {
                Result.failure(e)
            } catch (e: Throwable) {
                Result.failure(ModelImportException("模型包导入失败: ${e.message}", e))
            } finally {
                storage.releaseStagingDir(stagingDir)
            }
        }

    suspend fun importFromZipFile(zipFile: File): Result<ImportedModelRecord> =
        withContext(Dispatchers.IO) {
            val stagingDir = storage.prepareStagingDir()
            try {
                val contentDir = File(stagingDir, "content")
                val staged = zipValidator.extractAndValidateZipFile(zipFile, contentDir)
                contractValidator.validateAndSmokeTest(staged.contentDir, staged.manifest)
                val record = storage.commitFromStaging(
                    stagedContentDir = staged.contentDir,
                    manifest = staged.manifest,
                    totalBytes = staged.totalExtractedBytes,
                )
                Result.success(record)
            } catch (e: TimeoutCancellationException) {
                Result.failure(ModelImportException("模型包提取或哑推理自检超时: ${e.message}", e))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelImportException) {
                Result.failure(e)
            } catch (e: Throwable) {
                Result.failure(ModelImportException("模型包导入失败: ${e.message}", e))
            } finally {
                storage.releaseStagingDir(stagingDir)
            }
        }

    fun listImportedModels(slotId: String? = null): List<ImportedModelRecord> =
        storage.listImportedModels(slotId)

    fun deleteImportedModel(providerId: String): Result<Unit> =
        storage.deleteImportedModel(providerId)
}
