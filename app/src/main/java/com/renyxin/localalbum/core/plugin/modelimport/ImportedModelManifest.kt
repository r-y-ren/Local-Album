package com.renyxin.localalbum.core.plugin.modelimport

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 本地模型包导入校验、解析或运行时检查失败异常。
 */
class ModelImportException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * 四大能力槽位的架构契约。
 */
sealed interface ImportedSlotContract {
    data class SemanticClipContract(
        val imageSize: Int,
        val contextLength: Int = 77,
        val embeddingDim: Int,
        val mean: FloatArray = floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f),
        val std: FloatArray = floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f),
        val sotTokenId: Int = 49406,
        val eotTokenId: Int = 49407,
        val l2Normalize: Boolean = true,
    ) : ImportedSlotContract {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SemanticClipContract) return false
            return imageSize == other.imageSize &&
                contextLength == other.contextLength &&
                embeddingDim == other.embeddingDim &&
                mean.contentEquals(other.mean) &&
                std.contentEquals(other.std) &&
                sotTokenId == other.sotTokenId &&
                eotTokenId == other.eotTokenId &&
                l2Normalize == other.l2Normalize
        }

        override fun hashCode(): Int {
            var result = imageSize
            result = 31 * result + contextLength
            result = 31 * result + embeddingDim
            result = 31 * result + mean.contentHashCode()
            result = 31 * result + std.contentHashCode()
            result = 31 * result + sotTokenId
            result = 31 * result + eotTokenId
            result = 31 * result + l2Normalize.hashCode()
            return result
        }
    }

    data class SceneClassifierContract(
        val inputWidth: Int,
        val inputHeight: Int,
        val numClasses: Int,
        val normalizeMean: FloatArray = floatArrayOf(0f, 0f, 0f),
        val normalizeStd: FloatArray = floatArrayOf(1f, 1f, 1f),
        val bgrToRgb: Boolean = false,
        val cropToSquare: Boolean = true,
        val hasBackgroundClass: Boolean = false,
    ) : ImportedSlotContract {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SceneClassifierContract) return false
            return inputWidth == other.inputWidth &&
                inputHeight == other.inputHeight &&
                numClasses == other.numClasses &&
                normalizeMean.contentEquals(other.normalizeMean) &&
                normalizeStd.contentEquals(other.normalizeStd) &&
                bgrToRgb == other.bgrToRgb &&
                cropToSquare == other.cropToSquare &&
                hasBackgroundClass == other.hasBackgroundClass
        }

        override fun hashCode(): Int {
            var result = inputWidth
            result = 31 * result + inputHeight
            result = 31 * result + numClasses
            result = 31 * result + normalizeMean.contentHashCode()
            result = 31 * result + normalizeStd.contentHashCode()
            result = 31 * result + bgrToRgb.hashCode()
            result = 31 * result + cropToSquare.hashCode()
            result = 31 * result + hasBackgroundClass.hashCode()
            return result
        }
    }

    data class FaceScrfdArcFaceContract(
        val detInputSize: Int = 640,
        val recInputSize: Int = 112,
        val embeddingDim: Int = 512,
        val supportsFivePointLandmarks: Boolean = true,
        val scrfdStrides: List<Int> = listOf(8, 16, 32),
        val scrfdNumAnchors: Int = 2,
    ) : ImportedSlotContract

    data class OcrPpOcrContract(
        val detMaxSide: Int = 960,
        val detMean: FloatArray = floatArrayOf(0.485f, 0.456f, 0.406f),
        val detStd: FloatArray = floatArrayOf(0.229f, 0.224f, 0.225f),
        val recInputHeight: Int = 48,
        val recMaxWidth: Int = 1280,
        val blankIndex: Int = 0,
        val dictSize: Int,
    ) : ImportedSlotContract {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is OcrPpOcrContract) return false
            return detMaxSide == other.detMaxSide &&
                detMean.contentEquals(other.detMean) &&
                detStd.contentEquals(other.detStd) &&
                recInputHeight == other.recInputHeight &&
                recMaxWidth == other.recMaxWidth &&
                blankIndex == other.blankIndex &&
                dictSize == other.dictSize
        }

        override fun hashCode(): Int {
            var result = detMaxSide
            result = 31 * result + detMean.contentHashCode()
            result = 31 * result + detStd.contentHashCode()
            result = 31 * result + recInputHeight
            result = 31 * result + recMaxWidth
            result = 31 * result + blankIndex
            result = 31 * result + dictSize
            return result
        }
    }
}

/**
 * 标准化 `.zip` 模型包根目录 `manifest.json`（v1）结构。
 */
data class ImportedModelManifest(
    val schemaVersion: Int,
    val slotId: String,
    val architectureFamily: String,
    val providerId: String,
    val modelId: String,
    val displayName: String,
    val modelVersion: Int,
    val runtime: String,
    val description: String?,
    val files: Map<String, String>,
    val contract: ImportedSlotContract,
)

/**
 * 已持久化在 `filesDir/imported_models/<slotId>/<modelKey>/` 中的导入模型记录。
 */
data class ImportedModelRecord(
    val providerId: String,
    val slotId: String,
    val modelId: String,
    val displayName: String,
    val modelVersion: Int,
    val architectureFamily: String,
    val runtime: String,
    val storageDirPath: String,
    val importedAtMs: Long,
    val totalBytes: Long,
    val manifest: ImportedModelManifest,
)

object ModelImportSpec {
    const val SUPPORTED_SCHEMA_VERSION = 1

    const val SLOT_SEMANTIC = "semantic"
    const val SLOT_SCENE = "scene"
    const val SLOT_FACE = "face"
    const val SLOT_OCR = "ocr"

    val ALLOWED_SLOTS: Set<String> = setOf(SLOT_SEMANTIC, SLOT_SCENE, SLOT_FACE, SLOT_OCR)

    const val ARCH_CLIP_DUAL_ENCODER_ONNX = "clip_dual_encoder_onnx"
    const val ARCH_IMAGE_CLASSIFIER_ONNX = "image_classifier_onnx"
    const val ARCH_IMAGE_CLASSIFIER_TFLITE = "image_classifier_tflite"
    const val ARCH_SCRFD_ARCFACE_ONNX = "scrfd_arcface_onnx"
    const val ARCH_PPOCR_DB_CTC_ONNX = "ppocr_db_ctc_onnx"

    const val RUNTIME_ONNX = "onnx"
    const val RUNTIME_TFLITE = "tflite"

    val PROVIDER_ID_REGEX = Regex("^imported:(semantic|scene|face|ocr):([a-z0-9][a-z0-9._-]{0,63})$")
    val MODEL_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}$")

    fun expectedRuntimeFor(slotId: String, architectureFamily: String): String? = when (slotId to architectureFamily) {
        SLOT_SEMANTIC to ARCH_CLIP_DUAL_ENCODER_ONNX -> RUNTIME_ONNX
        SLOT_SCENE to ARCH_IMAGE_CLASSIFIER_ONNX -> RUNTIME_ONNX
        SLOT_SCENE to ARCH_IMAGE_CLASSIFIER_TFLITE -> RUNTIME_TFLITE
        SLOT_FACE to ARCH_SCRFD_ARCFACE_ONNX -> RUNTIME_ONNX
        SLOT_OCR to ARCH_PPOCR_DB_CTC_ONNX -> RUNTIME_ONNX
        else -> null
    }

    fun isSafeRelativePath(path: String): Boolean {
        if (path.isEmpty() || path.length > 512) return false
        if (path.startsWith("/") || path.startsWith("\\")) return false
        if (path.contains('\\') || path.contains(':') || path.contains('\u0000')) return false
        for (ch in path) {
            val code = ch.code
            if (code < 0x20 || code == 0x7F) return false
        }
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        return true
    }

    fun sanitizeStorageKey(providerId: String): String {
        val raw = providerId.substringAfterLast(':')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
        return raw.ifEmpty { "imported_model" }.take(64)
    }

    fun sanitizeCacheKeySegment(providerId: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(providerId.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(24)
        for (i in 0 until 12) {
            val b = digest[i].toInt() and 0xFF
            sb.append("0123456789abcdef"[b ushr 4])
            sb.append("0123456789abcdef"[b and 0x0F])
        }
        return sb.toString()
    }
}

object ImportedModelManifestParser {

    private val RESERVED_METADATA_FILENAMES: Set<String> = setOf("manifest.json", "import_meta.json")

    private val SEMANTIC_REQUIRED_FILE_KEYS: Set<String> = setOf("visualModel", "textModel", "vocab", "merges")
    private val SEMANTIC_ALLOWED_FILE_KEYS: Set<String> = SEMANTIC_REQUIRED_FILE_KEYS + "tokenizerConfig"
    private val SCENE_ALLOWED_FILE_KEYS: Set<String> = setOf("model", "labels")
    private val FACE_ALLOWED_FILE_KEYS: Set<String> = setOf("detectorModel", "recognizerModel")
    private val OCR_REQUIRED_FILE_KEYS: Set<String> = setOf("detectorModel", "recognizerModel", "dictionary")
    private val OCR_ALLOWED_FILE_KEYS: Set<String> = OCR_REQUIRED_FILE_KEYS + setOf("detectorConfig", "recognizerConfig")

    fun parse(jsonText: String): ImportedModelManifest {
        val root = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            throw ModelImportException("manifest.json JSON 格式无效: ${e.message}", e)
        }

        if (!root.has("schemaVersion") || root.isNull("schemaVersion")) {
            throw ModelImportException("manifest.json 缺少 schemaVersion")
        }
        val schemaVersion = parseStrictInt(root, "schemaVersion", scope = "manifest.json")
        if (schemaVersion != ModelImportSpec.SUPPORTED_SCHEMA_VERSION) {
            throw ModelImportException("不支持的 schemaVersion: $schemaVersion（仅支持 ${ModelImportSpec.SUPPORTED_SCHEMA_VERSION}）")
        }

        val slotId = requireNonBlankString(root, "slotId")
        if (slotId !in ModelImportSpec.ALLOWED_SLOTS) {
            throw ModelImportException("不支持的 slotId: $slotId")
        }

        val architectureFamily = requireNonBlankString(root, "architectureFamily")
        val runtime = requireNonBlankString(root, "runtime")
        val expectedRuntime = ModelImportSpec.expectedRuntimeFor(slotId, architectureFamily)
            ?: throw ModelImportException("slotId='$slotId' 与 architectureFamily='$architectureFamily' 不匹配")
        if (runtime != expectedRuntime) {
            throw ModelImportException("architectureFamily='$architectureFamily' 要求 runtime='$expectedRuntime'，实际为 '$runtime'")
        }

        val providerId = validateProviderId(requireNonBlankString(root, "providerId"), slotId)
        val modelId = requireNonBlankString(root, "modelId")
        if (!ModelImportSpec.MODEL_ID_REGEX.matches(modelId) || modelId.contains("..")) {
            throw ModelImportException("非法的 modelId: $modelId")
        }

        val displayName = requireNonBlankString(root, "displayName")
        if (displayName.length > 120) {
            throw ModelImportException("displayName 过长（最大 120 字符）")
        }

        if (!root.has("modelVersion") || root.isNull("modelVersion")) {
            throw ModelImportException("manifest.json 缺少 modelVersion")
        }
        val modelVersion = parseStrictInt(root, "modelVersion", scope = "manifest.json")
        if (modelVersion < 1) {
            throw ModelImportException("modelVersion 必须 >= 1，实际为 $modelVersion")
        }

        val description = if (root.has("description") && !root.isNull("description")) {
            val raw = root.opt("description")
            if (raw !is String) {
                throw ModelImportException("manifest.json 字段 'description' 必须是字符串，实际为 $raw")
            }
            raw.takeIf { it.isNotBlank() }
        } else {
            null
        }

        val filesObj = root.optJSONObject("files")
            ?: throw ModelImportException("manifest.json 缺少 files 对象")
        val files = LinkedHashMap<String, String>()
        val seenPaths = HashSet<String>()
        val fileKeys = filesObj.keys()
        while (fileKeys.hasNext()) {
            val key = fileKeys.next()
            val rawPath = filesObj.opt(key) as? String
                ?: throw ModelImportException("files['$key'] 必须是字符串路径")
            val relPath = rawPath.trim()
            if (!ModelImportSpec.isSafeRelativePath(relPath)) {
                throw ModelImportException("files['$key'] 路径不安全: '$relPath'")
            }
            if (relPath in RESERVED_METADATA_FILENAMES) {
                throw ModelImportException("files['$key'] 禁止引用保留元数据文件名: '$relPath'")
            }
            if (!seenPaths.add(relPath)) {
                throw ModelImportException("manifest.files 存在重复的目标路径: '$relPath'")
            }
            files[key] = relPath
        }
        if (files.isEmpty()) {
            throw ModelImportException("manifest.files 不能为空")
        }

        val contractObj = root.optJSONObject("contract")
            ?: throw ModelImportException("manifest.json 缺少 contract 对象")

        val contract = when (slotId) {
            ModelImportSpec.SLOT_SEMANTIC -> {
                requireFileKeys(files, SEMANTIC_REQUIRED_FILE_KEYS, SEMANTIC_ALLOWED_FILE_KEYS)
                parseSemanticContract(contractObj)
            }
            ModelImportSpec.SLOT_SCENE -> {
                requireFileKeys(files, SCENE_ALLOWED_FILE_KEYS, SCENE_ALLOWED_FILE_KEYS)
                parseSceneContract(contractObj)
            }
            ModelImportSpec.SLOT_FACE -> {
                requireFileKeys(files, FACE_ALLOWED_FILE_KEYS, FACE_ALLOWED_FILE_KEYS)
                parseFaceContract(contractObj)
            }
            ModelImportSpec.SLOT_OCR -> {
                requireFileKeys(files, OCR_REQUIRED_FILE_KEYS, OCR_ALLOWED_FILE_KEYS)
                parseOcrContract(contractObj)
            }
            else -> throw ModelImportException("未知 slotId: $slotId")
        }

        return ImportedModelManifest(
            schemaVersion = schemaVersion,
            slotId = slotId,
            architectureFamily = architectureFamily,
            providerId = providerId,
            modelId = modelId,
            displayName = displayName,
            modelVersion = modelVersion,
            runtime = runtime,
            description = description,
            files = files,
            contract = contract,
        )
    }

    fun toJson(manifest: ImportedModelManifest): String {
        val obj = JSONObject().apply {
            put("schemaVersion", manifest.schemaVersion)
            put("slotId", manifest.slotId)
            put("architectureFamily", manifest.architectureFamily)
            put("providerId", manifest.providerId)
            put("modelId", manifest.modelId)
            put("displayName", manifest.displayName)
            put("modelVersion", manifest.modelVersion)
            put("runtime", manifest.runtime)
            if (manifest.description != null) {
                put("description", manifest.description)
            }
            put("files", JSONObject().apply {
                manifest.files.forEach { (k, v) -> put(k, v) }
            })
            put("contract", contractToJson(manifest.contract))
        }
        return obj.toString(2)
    }

    fun metaToJson(record: ImportedModelRecord): String = JSONObject().apply {
        put("providerId", record.providerId)
        put("slotId", record.slotId)
        put("modelId", record.modelId)
        put("displayName", record.displayName)
        put("modelVersion", record.modelVersion)
        put("architectureFamily", record.architectureFamily)
        put("runtime", record.runtime)
        put("importedAtMs", record.importedAtMs)
        put("totalBytes", record.totalBytes)
    }.toString(2)

    fun parseRecord(metaJson: String, manifestJson: String, storageDir: File): ImportedModelRecord {
        val meta = try {
            JSONObject(metaJson)
        } catch (e: Exception) {
            throw ModelImportException("import_meta.json 格式无效: ${e.message}", e)
        }
        val manifest = parse(manifestJson)
        val metaProviderId = meta.opt("providerId") as? String ?: ""
        val metaSlotId = meta.opt("slotId") as? String ?: ""
        if (metaProviderId != manifest.providerId || metaSlotId != manifest.slotId) {
            throw ModelImportException("import_meta.json 与 manifest.json 元数据不一致")
        }
        val importedAtMs = meta.optLong("importedAtMs", 0L)
        val totalBytes = meta.optLong("totalBytes", 0L).coerceAtLeast(0L)
        return ImportedModelRecord(
            providerId = manifest.providerId,
            slotId = manifest.slotId,
            modelId = manifest.modelId,
            displayName = manifest.displayName,
            modelVersion = manifest.modelVersion,
            architectureFamily = manifest.architectureFamily,
            runtime = manifest.runtime,
            storageDirPath = storageDir.absolutePath,
            importedAtMs = importedAtMs,
            totalBytes = totalBytes,
            manifest = manifest,
        )
    }

    private fun validateProviderId(providerId: String, slotId: String): String {
        val match = ModelImportSpec.PROVIDER_ID_REGEX.matchEntire(providerId)
            ?: throw ModelImportException("providerId 格式非法，必须形如 'imported:<slotId>:<id>': $providerId")
        val idSlot = match.groupValues[1]
        val suffix = match.groupValues[2]
        if (idSlot != slotId) {
            throw ModelImportException("providerId 槽位 '$idSlot' 与 manifest.slotId '$slotId' 不一致")
        }
        if (suffix.contains("..")) {
            throw ModelImportException("providerId 后缀禁止包含 '..': $providerId")
        }
        return providerId
    }

    private fun requireFileKeys(
        files: Map<String, String>,
        requiredKeys: Set<String>,
        allowedKeys: Set<String> = requiredKeys,
    ) {
        for (key in requiredKeys) {
            if (files[key].isNullOrBlank()) {
                throw ModelImportException("manifest.files 缺少必需文件字段 '$key'")
            }
        }
        val extraKeys = files.keys - allowedKeys
        if (extraKeys.isNotEmpty()) {
            throw ModelImportException(
                "manifest.files 包含未允许的未知字段: ${extraKeys.sorted().joinToString()}",
            )
        }
    }

    private fun parseSemanticContract(obj: JSONObject): ImportedSlotContract.SemanticClipContract {
        val imageSize = requirePositiveInt(obj, "imageSize", maxValue = 4096)
        val contextLength = optPositiveInt(obj, "contextLength", 77, maxValue = 4096)
        val embeddingDim = requirePositiveInt(obj, "embeddingDim", maxValue = 16384)
        val mean = optFloat3(obj, "mean", floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f), positiveOnly = false)
        val std = optFloat3(obj, "std", floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f), positiveOnly = true)
        val sotTokenId = optStrictInt(obj, "sotTokenId", defaultValue = 49406, minValue = 0)
        val eotTokenId = optStrictInt(obj, "eotTokenId", defaultValue = 49407, minValue = 0)
        val l2Normalize = optStrictBoolean(obj, "l2Normalize", true)
        return ImportedSlotContract.SemanticClipContract(
            imageSize = imageSize,
            contextLength = contextLength,
            embeddingDim = embeddingDim,
            mean = mean,
            std = std,
            sotTokenId = sotTokenId,
            eotTokenId = eotTokenId,
            l2Normalize = l2Normalize,
        )
    }

    private fun parseSceneContract(obj: JSONObject): ImportedSlotContract.SceneClassifierContract {
        val inputWidth = requirePositiveInt(obj, "inputWidth", maxValue = 4096)
        val inputHeight = requirePositiveInt(obj, "inputHeight", maxValue = 4096)
        val numClasses = requirePositiveInt(obj, "numClasses", maxValue = 1_000_000)
        val normalizeMean = optFloat3(obj, "normalizeMean", floatArrayOf(0f, 0f, 0f), positiveOnly = false)
        val normalizeStd = optFloat3(obj, "normalizeStd", floatArrayOf(1f, 1f, 1f), positiveOnly = true)
        val bgrToRgb = optStrictBoolean(obj, "bgrToRgb", false)
        val cropToSquare = optStrictBoolean(obj, "cropToSquare", true)
        val hasBackgroundClass = optStrictBoolean(obj, "hasBackgroundClass", false)
        return ImportedSlotContract.SceneClassifierContract(
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            numClasses = numClasses,
            normalizeMean = normalizeMean,
            normalizeStd = normalizeStd,
            bgrToRgb = bgrToRgb,
            cropToSquare = cropToSquare,
            hasBackgroundClass = hasBackgroundClass,
        )
    }

    private fun parseFaceContract(obj: JSONObject): ImportedSlotContract.FaceScrfdArcFaceContract {
        val detInputSize = optPositiveInt(obj, "detInputSize", 640, maxValue = 4096)
        val recInputSize = optPositiveInt(obj, "recInputSize", 112, maxValue = 1024)
        val embeddingDim = optPositiveInt(obj, "embeddingDim", 512, maxValue = 16384)
        val supportsFivePointLandmarks = optStrictBoolean(obj, "supportsFivePointLandmarks", true)
        if (!supportsFivePointLandmarks) {
            throw ModelImportException("scrfd_arcface_onnx 契约要求 supportsFivePointLandmarks=true")
        }
        val strides = if (obj.has("scrfdStrides") && !obj.isNull("scrfdStrides")) {
            val arr = obj.opt("scrfdStrides") as? JSONArray
                ?: throw ModelImportException("face contract scrfdStrides 必须是整数数组")
            val list = ArrayList<Int>(arr.length())
            for (i in 0 until arr.length()) {
                val raw = arr.opt(i)
                val lv = when (raw) {
                    is Int -> raw.toLong()
                    is Long -> raw
                    else -> throw ModelImportException("scrfdStrides[$i] 必须是整数，实际为 $raw")
                }
                if (lv <= 0L || lv > Int.MAX_VALUE.toLong()) {
                    throw ModelImportException("scrfdStrides[$i] 元素必须 > 0，实际为 $lv")
                }
                list.add(lv.toInt())
            }
            if (list.isEmpty() || list.toSet().size != list.size) {
                throw ModelImportException("scrfdStrides 不能为空且不能包含重复值")
            }
            list
        } else {
            listOf(8, 16, 32)
        }
        if (strides.any { detInputSize % it != 0 }) {
            throw ModelImportException("detInputSize=$detInputSize 必须能整除所有 scrfdStrides=$strides")
        }
        val numAnchors = optPositiveInt(obj, "scrfdNumAnchors", 2, maxValue = 64)
        return ImportedSlotContract.FaceScrfdArcFaceContract(
            detInputSize = detInputSize,
            recInputSize = recInputSize,
            embeddingDim = embeddingDim,
            supportsFivePointLandmarks = supportsFivePointLandmarks,
            scrfdStrides = strides,
            scrfdNumAnchors = numAnchors,
        )
    }

    private fun parseOcrContract(obj: JSONObject): ImportedSlotContract.OcrPpOcrContract {
        val detMaxSide = optPositiveInt(obj, "detMaxSide", 960, maxValue = 4096)
        if (detMaxSide < 32 || detMaxSide % 32 != 0) {
            throw ModelImportException("ocr contract detMaxSide=$detMaxSide 必须 >= 32 且为 32 的倍数")
        }
        val detMean = optFloat3(obj, "detMean", floatArrayOf(0.485f, 0.456f, 0.406f), positiveOnly = false)
        val detStd = optFloat3(obj, "detStd", floatArrayOf(0.229f, 0.224f, 0.225f), positiveOnly = true)
        val recInputHeight = optPositiveInt(obj, "recInputHeight", 48, maxValue = 1024)
        val recMaxWidth = optPositiveInt(obj, "recMaxWidth", 1280, maxValue = 8192)
        val blankIndex = optStrictInt(obj, "blankIndex", defaultValue = 0, minValue = 0)
        val dictSize = requirePositiveInt(obj, "dictSize", maxValue = 1_000_000)
        return ImportedSlotContract.OcrPpOcrContract(
            detMaxSide = detMaxSide,
            detMean = detMean,
            detStd = detStd,
            recInputHeight = recInputHeight,
            recMaxWidth = recMaxWidth,
            blankIndex = blankIndex,
            dictSize = dictSize,
        )
    }

    private fun contractToJson(contract: ImportedSlotContract): JSONObject = when (contract) {
        is ImportedSlotContract.SemanticClipContract -> JSONObject().apply {
            put("imageSize", contract.imageSize)
            put("contextLength", contract.contextLength)
            put("embeddingDim", contract.embeddingDim)
            put("mean", JSONArray(contract.mean.map { it.toDouble() }))
            put("std", JSONArray(contract.std.map { it.toDouble() }))
            put("sotTokenId", contract.sotTokenId)
            put("eotTokenId", contract.eotTokenId)
            put("l2Normalize", contract.l2Normalize)
        }
        is ImportedSlotContract.SceneClassifierContract -> JSONObject().apply {
            put("inputWidth", contract.inputWidth)
            put("inputHeight", contract.inputHeight)
            put("numClasses", contract.numClasses)
            put("normalizeMean", JSONArray(contract.normalizeMean.map { it.toDouble() }))
            put("normalizeStd", JSONArray(contract.normalizeStd.map { it.toDouble() }))
            put("bgrToRgb", contract.bgrToRgb)
            put("cropToSquare", contract.cropToSquare)
            put("hasBackgroundClass", contract.hasBackgroundClass)
        }
        is ImportedSlotContract.FaceScrfdArcFaceContract -> JSONObject().apply {
            put("detInputSize", contract.detInputSize)
            put("recInputSize", contract.recInputSize)
            put("embeddingDim", contract.embeddingDim)
            put("supportsFivePointLandmarks", contract.supportsFivePointLandmarks)
            put("scrfdStrides", JSONArray(contract.scrfdStrides))
            put("scrfdNumAnchors", contract.scrfdNumAnchors)
        }
        is ImportedSlotContract.OcrPpOcrContract -> JSONObject().apply {
            put("detMaxSide", contract.detMaxSide)
            put("detMean", JSONArray(contract.detMean.map { it.toDouble() }))
            put("detStd", JSONArray(contract.detStd.map { it.toDouble() }))
            put("recInputHeight", contract.recInputHeight)
            put("recMaxWidth", contract.recMaxWidth)
            put("blankIndex", contract.blankIndex)
            put("dictSize", contract.dictSize)
        }
    }

    private fun requireNonBlankString(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) {
            throw ModelImportException("manifest.json 缺少或为空字段 '$key'")
        }
        val raw = obj.opt(key)
        if (raw !is String) {
            throw ModelImportException("manifest.json 字段 '$key' 必须是字符串，实际为 $raw")
        }
        val value = raw.trim()
        if (value.isEmpty()) {
            throw ModelImportException("manifest.json 缺少或为空字段 '$key'")
        }
        return value
    }

    private fun requirePositiveInt(obj: JSONObject, key: String, maxValue: Int = Int.MAX_VALUE): Int {
        if (!obj.has(key) || obj.isNull(key)) {
            throw ModelImportException("contract 缺少字段 '$key'")
        }
        return parseBoundedInt(obj, key, maxValue)
    }

    private fun optPositiveInt(
        obj: JSONObject,
        key: String,
        defaultValue: Int,
        maxValue: Int = Int.MAX_VALUE,
    ): Int {
        if (!obj.has(key) || obj.isNull(key)) return defaultValue
        return parseBoundedInt(obj, key, maxValue)
    }

    private fun optStrictInt(
        obj: JSONObject,
        key: String,
        defaultValue: Int,
        minValue: Int = Int.MIN_VALUE,
        maxValue: Int = Int.MAX_VALUE,
    ): Int {
        if (!obj.has(key) || obj.isNull(key)) return defaultValue
        val value = parseStrictInt(obj, key, scope = "contract")
        if (value < minValue || value > maxValue) {
            throw ModelImportException("contract['$key'] 必须在 $minValue..$maxValue 范围内，实际为 $value")
        }
        return value
    }

    private fun optStrictBoolean(
        obj: JSONObject,
        key: String,
        defaultValue: Boolean,
    ): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return defaultValue
        val raw = obj.opt(key)
        return raw as? Boolean
            ?: throw ModelImportException("contract['$key'] 必须是布尔值，实际为 $raw")
    }

    private fun parseStrictInt(obj: JSONObject, key: String, scope: String): Int {
        val raw = obj.opt(key)
        val lv = when (raw) {
            is Int -> raw.toLong()
            is Long -> raw
            else -> throw ModelImportException("$scope['$key'] 必须是整数，实际为 $raw")
        }
        if (lv < Int.MIN_VALUE.toLong() || lv > Int.MAX_VALUE.toLong()) {
            throw ModelImportException("$scope['$key'] 超出 Int 范围: $lv")
        }
        return lv.toInt()
    }

    private fun parseBoundedInt(obj: JSONObject, key: String, maxValue: Int): Int {
        val raw = obj.opt(key)
        val lv = when (raw) {
            is Int -> raw.toLong()
            is Long -> raw
            else -> throw ModelImportException("contract['$key'] 必须是整数，实际为 $raw")
        }
        if (lv <= 0L || lv > maxValue.toLong()) {
            throw ModelImportException("contract['$key'] 必须在 1..$maxValue 范围内，实际为 $lv")
        }
        return lv.toInt()
    }

    private fun optFloat3(
        obj: JSONObject,
        key: String,
        defaultValues: FloatArray,
        positiveOnly: Boolean,
    ): FloatArray {
        if (!obj.has(key) || obj.isNull(key)) return defaultValues.copyOf()
        val arr = obj.opt(key) as? JSONArray
            ?: throw ModelImportException("contract['$key'] 必须是长度为 3 的数值数组")
        if (arr.length() != 3) {
            throw ModelImportException("contract['$key'] 长度必须为 3，实际为 ${arr.length()}")
        }
        val out = FloatArray(3)
        for (i in 0 until 3) {
            val raw = arr.opt(i)
            val d = (raw as? Number)?.toDouble()
                ?: throw ModelImportException("contract['$key'][$i] 必须是数值，实际为 $raw")
            val f = d.toFloat()
            if (!f.isFinite()) {
                throw ModelImportException("contract['$key'][$i] 非有限浮点数")
            }
            if (positiveOnly && f <= 0f) {
                throw ModelImportException("contract['$key'][$i] 必须 > 0，实际为 $f")
            }
            out[i] = f
        }
        return out
    }
}
