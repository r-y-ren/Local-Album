package com.renyxin.localalbum.core.plugin.modelimport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * 标准化 `.zip` 模型包安全提取与防攻击校验器。
 *
 * 防护范围：
 * - 流式复制 SAF 输入流并严格限制压缩包体积与提取超时
 * - 拒绝非 ZIP / 损坏中央目录 / 空归档 / 重复条目 / 条目数超限（> 64）
 * - Zip Slip 防护：路径语法校验 + 规范路径前缀校验
 * - 符号链接防护：解析 ZIP Central Directory `externalFileAttributes` 拒绝 `S_IFLNK` (`0xA000`)
 * - Zip Bomb 防护：流式真实解压字节计数（不信任 ZIP header 声明长度），限制单条目/总字节与压缩比
 * - 白名单校验：仅允许 `manifest.json`（位于根目录且 <= 1MB）及 `manifest.files` 声明的正则文件
 */
class ZipModelSecurityValidator(
    private val maxArchiveBytes: Long = DEFAULT_MAX_ARCHIVE_BYTES,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val maxManifestBytes: Long = DEFAULT_MAX_MANIFEST_BYTES,
    private val maxTextAssetBytes: Long = DEFAULT_MAX_TEXT_ASSET_BYTES,
    private val maxCompressionRatio: Long = DEFAULT_MAX_COMPRESSION_RATIO,
    private val ratioCheckThresholdBytes: Long = DEFAULT_RATIO_CHECK_THRESHOLD_BYTES,
    private val extractTimeoutMs: Long = DEFAULT_EXTRACT_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_MAX_ARCHIVE_BYTES: Long = 2L * 1024L * 1024L * 1024L // 2 GiB
        const val DEFAULT_MAX_ENTRIES: Int = 64
        const val DEFAULT_MAX_ENTRY_BYTES: Long = 2L * 1024L * 1024L * 1024L // 2 GiB
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 2L * 1024L * 1024L * 1024L // 2 GiB
        const val DEFAULT_MAX_MANIFEST_BYTES: Long = 1L * 1024L * 1024L // 1 MiB
        const val DEFAULT_MAX_TEXT_ASSET_BYTES: Long = 32L * 1024L * 1024L // 32 MiB
        const val DEFAULT_MAX_COMPRESSION_RATIO: Long = 50L
        const val DEFAULT_RATIO_CHECK_THRESHOLD_BYTES: Long = 1024L * 1024L // 1 MiB
        const val DEFAULT_EXTRACT_TIMEOUT_MS: Long = 60_000L

        private const val COPY_BUFFER_SIZE = 32 * 1024
        private const val UNIX_FILE_TYPE_MASK = 0xF000
        private const val UNIX_SYMLINK_TYPE = 0xA000
        private const val MANIFEST_ENTRY = "manifest.json"

        val TEXT_ASSET_KEYS: Set<String> = setOf(
            "vocab",
            "merges",
            "tokenizerJson",
            "vocabTxt",
            "spModel",
            "tokenizerConfig",
            "labels",
            "tags",
            "tagTranslations",
            "dictionary",
            "detectorConfig",
            "recognizerConfig",
        )
    }

    data class StagedPackage(
        val contentDir: File,
        val manifest: ImportedModelManifest,
        val totalExtractedBytes: Long,
    )

    suspend fun extractAndValidate(
        archiveStream: InputStream,
        stagingWorkDir: File,
    ): StagedPackage = withTimeout(extractTimeoutMs) {
        if (!stagingWorkDir.exists() && !stagingWorkDir.mkdirs()) {
            throw ModelImportException("无法创建暂存目录: ${stagingWorkDir.absolutePath}")
        }
        val archiveFile = File(stagingWorkDir, "package.zip")
        val contentDir = File(stagingWorkDir, "content")
        if (!contentDir.mkdirs() && !contentDir.isDirectory) {
            throw ModelImportException("无法创建解包目录: ${contentDir.absolutePath}")
        }

        copyStreamBounded(archiveStream, archiveFile)
        extractAndValidateZipFile(archiveFile, contentDir)
    }

    suspend fun extractAndValidateZipFile(
        archiveFile: File,
        contentDir: File,
    ): StagedPackage = withTimeout(extractTimeoutMs) {
        if (!archiveFile.isFile || archiveFile.length() <= 0L) {
            throw ModelImportException("模型压缩包不存在或为空")
        }
        val archiveLength = archiveFile.length()
        if (archiveLength > maxArchiveBytes) {
            throw ModelImportException("模型压缩包超出最大体积限制 ($archiveLength > $maxArchiveBytes)")
        }
        if (!contentDir.exists() && !contentDir.mkdirs()) {
            throw ModelImportException("无法创建解包目录: ${contentDir.absolutePath}")
        }

        verifyCentralDirectoryNoSymlinks(archiveFile)

        val canonicalRoot = contentDir.canonicalFile.toPath()
        val seenNames = HashSet<String>()
        val extractedFiles = HashSet<String>()
        var totalBytes = 0L
        var entryCount = 0

        val zip = try {
            ZipFile(archiveFile)
        } catch (e: Exception) {
            throw ModelImportException("无效的 ZIP 文件或归档已损坏: ${e.message}", e)
        }

        zip.use { zipFile ->
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                currentCoroutineContext().ensureActive()
                val entry = entries.nextElement()
                entryCount++
                if (entryCount > maxEntries) {
                    throw ModelImportException("ZIP 条目数量超过限制 ($entryCount > $maxEntries)")
                }

                val rawName = entry.name
                if (entry.isDirectory) {
                    val dirRel = rawName.removeSuffix("/")
                    if (dirRel.isEmpty() || !ModelImportSpec.isSafeRelativePath(dirRel)) {
                        throw ModelImportException("检测到非法目录路径: $rawName")
                    }
                    continue
                }

                if (!ModelImportSpec.isSafeRelativePath(rawName)) {
                    throw ModelImportException("检测到不安全的 ZIP 条目路径（Zip Slip 防护）: '$rawName'")
                }
                if (!seenNames.add(rawName)) {
                    throw ModelImportException("ZIP 中存在重复条目: '$rawName'")
                }
                if (entry.size > maxEntryBytes) {
                    throw ModelImportException("ZIP 条目 '$rawName' 声明体积超限 (${entry.size} > $maxEntryBytes)")
                }
                if (entry.compressedSize < 0L || entry.compressedSize > archiveLength) {
                    throw ModelImportException(
                        "ZIP 条目 '$rawName' 声明压缩大小异常 (${entry.compressedSize}, 归档大小=$archiveLength)",
                    )
                }

                val destFile = File(contentDir, rawName)
                val destPath = destFile.canonicalFile.toPath()
                if (!destPath.startsWith(canonicalRoot)) {
                    throw ModelImportException("规范路径逃逸检测拒绝条目: '$rawName'")
                }

                destFile.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs()) {
                        throw ModelImportException("无法创建父目录: ${parent.absolutePath}")
                    }
                }

                val entryBytes = copyZipEntryBounded(
                    zipFile = zipFile,
                    entryName = rawName,
                    compressedSize = entry.compressedSize,
                    archiveLength = archiveLength,
                    isManifest = (rawName == MANIFEST_ENTRY),
                    destFile = destFile,
                    currentTotalBytes = totalBytes,
                )
                totalBytes += entryBytes
                extractedFiles.add(rawName)
            }
        }

        if (entryCount == 0 || extractedFiles.isEmpty()) {
            throw ModelImportException("ZIP 压缩包为空")
        }

        val manifestFile = File(contentDir, MANIFEST_ENTRY)
        if (MANIFEST_ENTRY !in extractedFiles || !manifestFile.isFile || manifestFile.length() <= 0L) {
            throw ModelImportException("模型包根目录缺少 manifest.json")
        }
        if (manifestFile.length() > maxManifestBytes) {
            throw ModelImportException("manifest.json 体积超过限制 (${manifestFile.length()} > $maxManifestBytes)")
        }

        val manifestText = manifestFile.readText(StandardCharsets.UTF_8)
        val manifest = ImportedModelManifestParser.parse(manifestText)

        // 验证 manifest.files 中声明的每个文件均真实存在且非空、无多余隐藏文件
        val declaredPaths = manifest.files.values.toSet()
        for ((key, relPath) in manifest.files) {
            val file = File(contentDir, relPath)
            if (!file.canonicalFile.toPath().startsWith(canonicalRoot)) {
                throw ModelImportException("manifest.files['$key'] 路径越界: '$relPath'")
            }
            if (!file.isFile || file.length() <= 0L) {
                throw ModelImportException("manifest.files['$key'] 指向的文件不存在或为空: '$relPath'")
            }
            if (key in TEXT_ASSET_KEYS && file.length() > maxTextAssetBytes) {
                throw ModelImportException("文本资源 '$key' 超出大小限制 (${file.length()} > $maxTextAssetBytes)")
            }
            when (key) {
                "vocabTxt" -> {
                    TextAssetSyntaxValidator.decodeStrictUtf8(file, "vocabTxt")
                }
                "tokenizerJson" -> {
                    val jsonText = TextAssetSyntaxValidator.decodeStrictUtf8(file, "tokenizerJson")
                    try {
                        JSONObject(jsonText)
                    } catch (e: Exception) {
                        throw ModelImportException("tokenizerJson 不是有效的 JSON 对象: ${e.message}", e)
                    }
                }
                "spModel" -> {
                    TextAssetSyntaxValidator.validateSentencePieceModelProto(file)
                }
            }
        }

        val unexpectedFiles = extractedFiles - declaredPaths - MANIFEST_ENTRY
        if (unexpectedFiles.isNotEmpty()) {
            throw ModelImportException("ZIP 中包含未在 manifest.files 声明的多余文件: ${unexpectedFiles.sorted().joinToString()}")
        }

        StagedPackage(
            contentDir = contentDir,
            manifest = manifest,
            totalExtractedBytes = totalBytes,
        )
    }

    private suspend fun copyStreamBounded(input: InputStream, destFile: File) {
        val buf = ByteArray(COPY_BUFFER_SIZE)
        var total = 0L
        destFile.outputStream().buffered().use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxArchiveBytes) {
                    throw ModelImportException("导入文件体积超过限制 ($total > $maxArchiveBytes)")
                }
                out.write(buf, 0, read)
            }
        }
        if (total <= 0L) {
            throw ModelImportException("导入文件为空")
        }
    }

    private suspend fun copyZipEntryBounded(
        zipFile: ZipFile,
        entryName: String,
        compressedSize: Long,
        archiveLength: Long,
        isManifest: Boolean,
        destFile: File,
        currentTotalBytes: Long,
    ): Long {
        val entryLimit = if (isManifest) minOf(maxEntryBytes, maxManifestBytes) else maxEntryBytes
        val entry = zipFile.getEntry(entryName)
            ?: throw ModelImportException("无法读取 ZIP 条目: $entryName")

        var entryWritten = 0L
        val buf = ByteArray(COPY_BUFFER_SIZE)
        try {
            zipFile.getInputStream(entry).use { input ->
                destFile.outputStream().buffered().use { out ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        entryWritten += read
                        if (entryWritten > entryLimit) {
                            throw ModelImportException("条目 '$entryName' 解压大小超限 ($entryWritten > $entryLimit)")
                        }
                        val newTotal = currentTotalBytes + entryWritten
                        if (newTotal > maxTotalBytes) {
                            throw ModelImportException("ZIP 总解压大小超过限制 ($maxTotalBytes)")
                        }
                        if (entryWritten > ratioCheckThresholdBytes) {
                            if (compressedSize <= 0L ||
                                compressedSize > Long.MAX_VALUE / maxCompressionRatio ||
                                entryWritten > compressedSize * maxCompressionRatio
                            ) {
                                throw ModelImportException(
                                    "检测到疑似 Zip Bomb（条目 '$entryName' 解压=$entryWritten, 压缩=$compressedSize, 倍率上限=${maxCompressionRatio}x）",
                                )
                            }
                        }
                        if (newTotal > ratioCheckThresholdBytes) {
                            if (archiveLength <= 0L ||
                                archiveLength > Long.MAX_VALUE / maxCompressionRatio ||
                                newTotal > archiveLength * maxCompressionRatio
                            ) {
                                throw ModelImportException(
                                    "检测到归档级疑似 Zip Bomb（累计解压=$newTotal, 归档大小=$archiveLength, 倍率上限=${maxCompressionRatio}x）",
                                )
                            }
                        }
                        out.write(buf, 0, read)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelImportException) {
            throw e
        } catch (e: Exception) {
            throw ModelImportException("解压条目 '$entryName' 失败（归档可能损坏）: ${e.message}", e)
        }
        if (entryWritten <= 0L) {
            throw ModelImportException("ZIP 条目 '$entryName' 内容为空")
        }
        return entryWritten
    }

    /**
     * 解析 ZIP End of Central Directory 与 Central Directory Header，
     * 检查 `externalFileAttributes` 中的 Unix 文件类型位，拒绝 `S_IFLNK (0xA000)` 符号链接条目。
     */
    private fun verifyCentralDirectoryNoSymlinks(archiveFile: File) {
        RandomAccessFile(archiveFile, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 22L) {
                throw ModelImportException("文件过小，不是有效的 ZIP 归档")
            }
            val searchLen = minOf(fileLen, 65_557L).toInt()
            val tailOffset = fileLen - searchLen
            val tail = ByteArray(searchLen)
            raf.seek(tailOffset)
            raf.readFully(tail)

            var eocdLocalPos = -1
            for (i in searchLen - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() &&
                    tail[i + 1] == 0x4B.toByte() &&
                    tail[i + 2] == 0x05.toByte() &&
                    tail[i + 3] == 0x06.toByte()
                ) {
                    val commentLen = (tail[i + 20].toInt() and 0xFF) or
                        ((tail[i + 21].toInt() and 0xFF) shl 8)
                    if (i + 22 + commentLen == searchLen) {
                        eocdLocalPos = i
                        break
                    }
                }
            }
            if (eocdLocalPos < 0) {
                throw ModelImportException("未找到 ZIP EOCD 签名，文件可能非 ZIP 或已截断")
            }

            val eocdBuf = ByteBuffer.wrap(tail, eocdLocalPos, 22).slice().order(ByteOrder.LITTLE_ENDIAN)
            val diskNumber = eocdBuf.getShort(4).toInt() and 0xFFFF
            val cdDiskNumber = eocdBuf.getShort(6).toInt() and 0xFFFF
            val entriesOnDisk = eocdBuf.getShort(8).toInt() and 0xFFFF
            val totalEntries = eocdBuf.getShort(10).toInt() and 0xFFFF
            val cdSize = eocdBuf.getInt(12).toLong() and 0xFFFFFFFFL
            val cdOffset = eocdBuf.getInt(16).toLong() and 0xFFFFFFFFL

            if (diskNumber == 0xFFFF || cdDiskNumber == 0xFFFF ||
                entriesOnDisk == 0xFFFF || totalEntries == 0xFFFF ||
                cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL
            ) {
                throw ModelImportException("不支持 ZIP64 或分卷 ZIP 模型包")
            }
            val eocdAbsPos = tailOffset + eocdLocalPos
            if (eocdAbsPos >= 20L) {
                raf.seek(eocdAbsPos - 20L)
                val locBuf = ByteArray(4)
                raf.readFully(locBuf)
                val locSig = ByteBuffer.wrap(locBuf).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                if (locSig == 0x07064B50) {
                    throw ModelImportException("不支持 ZIP64 模型包（检测到 ZIP64 EOCD Locator）")
                }
            }
            if (diskNumber != 0 || cdDiskNumber != 0 || entriesOnDisk != totalEntries) {
                throw ModelImportException("不支持分卷 ZIP 模型包")
            }
            if (totalEntries <= 0) {
                throw ModelImportException("ZIP 中央目录为空")
            }
            if (totalEntries > maxEntries) {
                throw ModelImportException("ZIP 中央目录条目数超过限制 ($totalEntries > $maxEntries)")
            }
            if (cdOffset > fileLen || cdSize > fileLen - cdOffset) {
                throw ModelImportException("ZIP 中央目录越界，归档可能损坏")
            }
            if (cdOffset + cdSize <= eocdAbsPos - 4L) {
                raf.seek(cdOffset + cdSize)
                val sigBuf = ByteArray(4)
                raf.readFully(sigBuf)
                val maybeZip64Sig = ByteBuffer.wrap(sigBuf).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                if (maybeZip64Sig == 0x06064B50) {
                    throw ModelImportException("不支持 ZIP64 模型包（检测到 ZIP64 EOCD）")
                }
            }
            if (cdSize > eocdAbsPos || cdOffset != eocdAbsPos - cdSize) {
                throw ModelImportException(
                    "ZIP 中央目录未紧邻 EOCD，疑似畸形或分片归档 (cdOffset=$cdOffset, cdSize=$cdSize, eocdAbsPos=$eocdAbsPos)",
                )
            }

            val cdEnd = cdOffset + cdSize
            raf.seek(cdOffset)
            val fixedHeader = ByteArray(46)
            var parsedEntries = 0
            while (raf.filePointer < cdEnd) {
                parsedEntries++
                if (parsedEntries > maxEntries) {
                    throw ModelImportException("ZIP 中央目录实际条目数超过限制 ($parsedEntries > $maxEntries)")
                }
                if (cdEnd - raf.filePointer < 46L) {
                    throw ModelImportException("ZIP 中央目录条目头截断")
                }
                raf.readFully(fixedHeader)
                val hdr = ByteBuffer.wrap(fixedHeader).order(ByteOrder.LITTLE_ENDIAN)
                val sig = hdr.getInt(0)
                if (sig != 0x02014B50) {
                    throw ModelImportException("ZIP 中央目录签名无效")
                }
                val nameLen = hdr.getShort(28).toInt() and 0xFFFF
                val extraLen = hdr.getShort(30).toInt() and 0xFFFF
                val commentLen = hdr.getShort(32).toInt() and 0xFFFF
                val externalAttr = hdr.getInt(38)
                val unixMode = (externalAttr ushr 16) and 0xFFFF

                val remainingInCd = cdEnd - raf.filePointer
                if (nameLen.toLong() > remainingInCd) {
                    throw ModelImportException("ZIP 中央目录文件名越界")
                }
                val nameBytes = ByteArray(nameLen)
                if (nameLen > 0) raf.readFully(nameBytes)
                val entryName = String(nameBytes, StandardCharsets.UTF_8)

                if ((unixMode and UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK_TYPE) {
                    throw ModelImportException("检测到 ZIP 符号链接条目（S_IFLNK），出于安全已拒绝: '$entryName'")
                }

                val skipBytes = extraLen.toLong() + commentLen.toLong()
                if (skipBytes > 0L) {
                    if (skipBytes > cdEnd - raf.filePointer) {
                        throw ModelImportException("ZIP 中央目录扩展字段越界")
                    }
                    raf.seek(raf.filePointer + skipBytes)
                }
            }
            if (raf.filePointer != cdEnd || parsedEntries != totalEntries) {
                throw ModelImportException(
                    "ZIP 中央目录条目数或字节长度与 EOCD 不一致 (parsed=$parsedEntries, declared=$totalEntries)",
                )
            }
        }
    }
}
