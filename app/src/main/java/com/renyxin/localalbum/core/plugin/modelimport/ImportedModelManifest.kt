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
 * v2 semantic 文本编码器多输入张量绑定与输入整数类型。
 */
data class SemanticInputBindings(
    val inputIdsName: String = "input_ids",
    val attentionMaskName: String? = null,
    val tokenTypeIdsName: String? = null,
    val dtype: String? = null,
)

/**
 * 四大能力槽位的架构契约。
 */
sealed interface ImportedSlotContract {
    data class SemanticClipContract(
        val imageSize: Int = 0,
        val contextLength: Int = 77,
        val embeddingDim: Int,
        val mean: FloatArray = floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f),
        val std: FloatArray = floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f),
        val sotTokenId: Int = 49406,
        val eotTokenId: Int = 49407,
        val l2Normalize: Boolean = true,
        val mode: String = ModelImportSpec.MODE_FULL_DUAL_ENCODER,
        val tokenizerType: String = ModelImportSpec.TOKENIZER_BYTE_BPE,
        val maxSeqLen: Int = contextLength,
        val lowercase: Boolean = true,
        val nfkcNormalize: Boolean = false,
        val skipEnglishTranslation: Boolean = false,
        val pooling: String = ModelImportSpec.POOLING_EOS,
        val inputBindings: SemanticInputBindings? = null,
        val resizeMode: String = ModelImportSpec.RESIZE_CENTER_CROP,
        val addBos: Boolean? = null,
        val padTokenId: Int? = null,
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
                l2Normalize == other.l2Normalize &&
                mode == other.mode &&
                tokenizerType == other.tokenizerType &&
                maxSeqLen == other.maxSeqLen &&
                lowercase == other.lowercase &&
                nfkcNormalize == other.nfkcNormalize &&
                skipEnglishTranslation == other.skipEnglishTranslation &&
                pooling == other.pooling &&
                inputBindings == other.inputBindings &&
                resizeMode == other.resizeMode &&
                addBos == other.addBos &&
                padTokenId == other.padTokenId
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
            result = 31 * result + mode.hashCode()
            result = 31 * result + tokenizerType.hashCode()
            result = 31 * result + maxSeqLen
            result = 31 * result + lowercase.hashCode()
            result = 31 * result + nfkcNormalize.hashCode()
            result = 31 * result + skipEnglishTranslation.hashCode()
            result = 31 * result + pooling.hashCode()
            result = 31 * result + (inputBindings?.hashCode() ?: 0)
            result = 31 * result + resizeMode.hashCode()
            result = 31 * result + (addBos?.hashCode() ?: 0)
            result = 31 * result + (padTokenId ?: -1)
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

    data class SceneMultilabelTaggerContract(
        val imageSize: Int = 448,
        val colorOrder: String = ModelImportSpec.COLOR_ORDER_BGR,
        val scale: Float = 1.0f,
        val mean: FloatArray? = null,
        val std: FloatArray? = null,
        val layout: String = ModelImportSpec.LAYOUT_AUTO,
        val applySigmoid: Boolean? = null,
        val generalThreshold: Float = 0.35f,
        val characterThreshold: Float = 0.85f,
        val maxTags: Int = 32,
        val includeRating: Boolean = true,
    ) : ImportedSlotContract {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SceneMultilabelTaggerContract) return false
            return imageSize == other.imageSize &&
                colorOrder == other.colorOrder &&
                scale == other.scale &&
                (if (mean == null || other.mean == null) mean === other.mean else mean.contentEquals(other.mean)) &&
                (if (std == null || other.std == null) std === other.std else std.contentEquals(other.std)) &&
                layout == other.layout &&
                applySigmoid == other.applySigmoid &&
                generalThreshold == other.generalThreshold &&
                characterThreshold == other.characterThreshold &&
                maxTags == other.maxTags &&
                includeRating == other.includeRating
        }

        override fun hashCode(): Int {
            var result = imageSize
            result = 31 * result + colorOrder.hashCode()
            result = 31 * result + scale.hashCode()
            result = 31 * result + (mean?.contentHashCode() ?: 0)
            result = 31 * result + (std?.contentHashCode() ?: 0)
            result = 31 * result + layout.hashCode()
            result = 31 * result + (applySigmoid?.hashCode() ?: 0)
            result = 31 * result + generalThreshold.hashCode()
            result = 31 * result + characterThreshold.hashCode()
            result = 31 * result + maxTags
            result = 31 * result + includeRating.hashCode()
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
        val recColorOrder: String = ModelImportSpec.COLOR_ORDER_RGB,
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
 * 标准化 `.zip` 模型包根目录 `manifest.json`（v1 & v2）结构。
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
    val mode: String? = null,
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
    val SUPPORTED_SCHEMA_VERSIONS: Set<Int> = setOf(1, 2)

    const val SLOT_SEMANTIC = "semantic"
    const val SLOT_SCENE = "scene"
    const val SLOT_FACE = "face"
    const val SLOT_OCR = "ocr"

    val ALLOWED_SLOTS: Set<String> = setOf(SLOT_SEMANTIC, SLOT_SCENE, SLOT_FACE, SLOT_OCR)

    const val MODE_FULL_DUAL_ENCODER = "full_dual_encoder"
    const val MODE_TEXT_ONLY_COMPANION = "text_only_companion"
    val ALLOWED_SEMANTIC_MODES: Set<String> = setOf(MODE_FULL_DUAL_ENCODER, MODE_TEXT_ONLY_COMPANION)

    const val TOKENIZER_BYTE_BPE = "byte_bpe"
    const val TOKENIZER_WORDPIECE = "wordpiece"
    const val TOKENIZER_SENTENCEPIECE = "sentencepiece"
    val ALLOWED_TOKENIZER_TYPES: Set<String> = setOf(
        TOKENIZER_BYTE_BPE,
        TOKENIZER_WORDPIECE,
        TOKENIZER_SENTENCEPIECE,
    )

    const val POOLING_EOS = "eos"
    const val POOLING_CLS = "cls"
    const val POOLING_MEAN = "mean"
    const val POOLING_FIRST_OUTPUT = "first_output"
    val ALLOWED_POOLING_MODES: Set<String> = setOf(
        POOLING_EOS,
        POOLING_CLS,
        POOLING_MEAN,
        POOLING_FIRST_OUTPUT,
    )

    val ALLOWED_INPUT_DTYPES: Set<String> = setOf("int64", "int32")

    const val RESIZE_CENTER_CROP = "center_crop"
    const val RESIZE_SQUASH = "squash"
    val ALLOWED_RESIZE_MODES: Set<String> = setOf(RESIZE_CENTER_CROP, RESIZE_SQUASH)

    const val COLOR_ORDER_RGB = "rgb"
    const val COLOR_ORDER_BGR = "bgr"
    val ALLOWED_COLOR_ORDERS: Set<String> = setOf(COLOR_ORDER_RGB, COLOR_ORDER_BGR)

    const val LAYOUT_AUTO = "auto"
    const val LAYOUT_NHWC = "nhwc"
    const val LAYOUT_NCHW = "nchw"
    val ALLOWED_LAYOUTS: Set<String> = setOf(LAYOUT_AUTO, LAYOUT_NHWC, LAYOUT_NCHW)

    const val ARCH_CLIP_DUAL_ENCODER_ONNX = "clip_dual_encoder_onnx"
    const val ARCH_IMAGE_CLASSIFIER_ONNX = "image_classifier_onnx"
    const val ARCH_IMAGE_CLASSIFIER_TFLITE = "image_classifier_tflite"
    const val ARCH_MULTILABEL_TAGGER_ONNX = "multilabel_tagger_onnx"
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
        SLOT_SCENE to ARCH_MULTILABEL_TAGGER_ONNX -> RUNTIME_ONNX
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
    private val SEMANTIC_V2_ONLY_CONTRACT_KEYS: Set<String> = setOf(
        "tokenizerType",
        "maxSeqLen",
        "lowercase",
        "nfkcNormalize",
        "skipEnglishTranslation",
        "pooling",
        "inputBindings",
        "resizeMode",
        "addBos",
        "padTokenId",
    )
    private val INPUT_BINDINGS_ALLOWED_KEYS: Set<String> = setOf(
        "input_ids",
        "attention_mask",
        "token_type_ids",
        "dtype",
    )
    private val SCENE_ALLOWED_FILE_KEYS: Set<String> = setOf("model", "labels")
    private val SCENE_TAGGER_ALLOWED_FILE_KEYS: Set<String> = setOf("model", "tags", "labels", "tagTranslations")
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
        if (schemaVersion !in ModelImportSpec.SUPPORTED_SCHEMA_VERSIONS) {
            throw ModelImportException(
                "不支持的 schemaVersion: $schemaVersion（仅支持 ${ModelImportSpec.SUPPORTED_SCHEMA_VERSIONS.sorted().joinToString()}）",
            )
        }

        val slotId = requireNonBlankString(root, "slotId")
        if (slotId !in ModelImportSpec.ALLOWED_SLOTS) {
            throw ModelImportException("不支持的 slotId: $slotId")
        }

        val mode = if (root.has("mode") && !root.isNull("mode")) {
            val rawMode = root.opt("mode")
            if (rawMode !is String || rawMode.trim().isEmpty()) {
                throw ModelImportException("manifest.json 字段 'mode' 必须是非空字符串，实际为 $rawMode")
            }
            val normalizedMode = rawMode.trim()
            if (normalizedMode !in ModelImportSpec.ALLOWED_SEMANTIC_MODES) {
                throw ModelImportException("不支持的 semantic mode: $normalizedMode")
            }
            if (slotId != ModelImportSpec.SLOT_SEMANTIC) {
                throw ModelImportException("mode='$normalizedMode' 仅允许用于 semantic 槽位，实际 slotId='$slotId'")
            }
            if (schemaVersion == 1 && normalizedMode == ModelImportSpec.MODE_TEXT_ONLY_COMPANION) {
                throw ModelImportException("schemaVersion=1 不允许 mode='text_only_companion'")
            }
            normalizedMode
        } else {
            null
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
                if (schemaVersion == 1) {
                    val presentV2 = SEMANTIC_V2_ONLY_CONTRACT_KEYS.filter { contractObj.has(it) }.sorted()
                    if (presentV2.isNotEmpty()) {
                        throw ModelImportException(
                            "schemaVersion=1 semantic contract 不允许 v2 字段: ${presentV2.joinToString()}",
                        )
                    }
                    requireFileKeys(files, SEMANTIC_REQUIRED_FILE_KEYS, SEMANTIC_ALLOWED_FILE_KEYS)
                    parseSemanticContractV1(contractObj, mode ?: ModelImportSpec.MODE_FULL_DUAL_ENCODER)
                } else {
                    val effectiveMode = mode ?: ModelImportSpec.MODE_FULL_DUAL_ENCODER
                    val parsedContract = parseSemanticContractV2(contractObj, effectiveMode)
                    validateSemanticV2Files(files, effectiveMode, parsedContract.tokenizerType)
                    parsedContract
                }
            }
            ModelImportSpec.SLOT_SCENE -> {
                if (architectureFamily == ModelImportSpec.ARCH_MULTILABEL_TAGGER_ONNX) {
                    requireFileKeys(files, setOf("model"), SCENE_TAGGER_ALLOWED_FILE_KEYS)
                    if (files["tags"].isNullOrBlank() && files["labels"].isNullOrBlank()) {
                        throw ModelImportException("multilabel_tagger_onnx 必须在 manifest.files 中声明 'tags' 或 'labels'")
                    }
                    parseSceneMultilabelTaggerContract(contractObj)
                } else {
                    requireFileKeys(files, SCENE_ALLOWED_FILE_KEYS, SCENE_ALLOWED_FILE_KEYS)
                    parseSceneContract(contractObj)
                }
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
            mode = mode,
        )
    }

    fun toJson(manifest: ImportedModelManifest): String {
        val obj = JSONObject().apply {
            put("schemaVersion", manifest.schemaVersion)
            put("slotId", manifest.slotId)
            if (manifest.mode != null) {
                put("mode", manifest.mode)
            }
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
            put("contract", contractToJson(manifest.contract, manifest.schemaVersion))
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

    private fun validateSemanticV2Files(
        files: Map<String, String>,
        effectiveMode: String,
        tokenizerType: String,
    ) {
        if (effectiveMode == ModelImportSpec.MODE_FULL_DUAL_ENCODER && files["visualModel"].isNullOrBlank()) {
            throw ModelImportException("semantic full_dual_encoder 必须在 manifest.files 中声明 'visualModel'")
        }
        if (effectiveMode == ModelImportSpec.MODE_TEXT_ONLY_COMPANION && files.containsKey("visualModel")) {
            throw ModelImportException("semantic text_only_companion 禁止在 manifest.files 中包含 'visualModel'")
        }
        if (files["textModel"].isNullOrBlank()) {
            throw ModelImportException("semantic manifest.files 缺少必需文件字段 'textModel'")
        }
        val baseKeys = if (effectiveMode == ModelImportSpec.MODE_FULL_DUAL_ENCODER) {
            setOf("visualModel", "textModel", "tokenizerConfig")
        } else {
            setOf("textModel", "tokenizerConfig")
        }
        val allowedKeys = when (tokenizerType) {
            ModelImportSpec.TOKENIZER_BYTE_BPE -> {
                val reqTok = setOf("vocab", "merges")
                for (key in reqTok) {
                    if (files[key].isNullOrBlank()) {
                        throw ModelImportException("byte_bpe semantic files 缺少必需文件字段 '$key'")
                    }
                }
                baseKeys + reqTok
            }
            ModelImportSpec.TOKENIZER_WORDPIECE -> {
                val tokKeys = setOf("vocabTxt", "tokenizerJson")
                if (tokKeys.none { !files[it].isNullOrBlank() }) {
                    throw ModelImportException("wordpiece semantic files 至少需要声明 'vocabTxt' 或 'tokenizerJson'")
                }
                baseKeys + tokKeys
            }
            ModelImportSpec.TOKENIZER_SENTENCEPIECE -> {
                val tokKeys = setOf("spModel", "tokenizerJson")
                if (tokKeys.none { !files[it].isNullOrBlank() }) {
                    throw ModelImportException("sentencepiece semantic files 至少需要声明 'spModel' 或 'tokenizerJson'")
                }
                baseKeys + tokKeys
            }
            else -> throw ModelImportException("不支持的 tokenizerType: $tokenizerType")
        }
        val extraKeys = files.keys - allowedKeys
        if (extraKeys.isNotEmpty()) {
            throw ModelImportException(
                "manifest.files 包含与 mode=$effectiveMode, tokenizerType=$tokenizerType 不兼容的字段: ${extraKeys.sorted().joinToString()}",
            )
        }
    }

    private fun parseSemanticContractV1(
        obj: JSONObject,
        effectiveMode: String,
    ): ImportedSlotContract.SemanticClipContract {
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
            mode = effectiveMode,
            tokenizerType = ModelImportSpec.TOKENIZER_BYTE_BPE,
            maxSeqLen = contextLength,
            lowercase = true,
            nfkcNormalize = false,
            skipEnglishTranslation = false,
            pooling = ModelImportSpec.POOLING_EOS,
            inputBindings = null,
        )
    }

    private fun parseSemanticContractV2(
        obj: JSONObject,
        effectiveMode: String,
    ): ImportedSlotContract.SemanticClipContract {
        val tokenizerType = optNonBlankString(obj, "tokenizerType", ModelImportSpec.TOKENIZER_BYTE_BPE)
        if (tokenizerType !in ModelImportSpec.ALLOWED_TOKENIZER_TYPES) {
            throw ModelImportException("contract['tokenizerType'] 非法: $tokenizerType")
        }
        val pooling = optNonBlankString(obj, "pooling", ModelImportSpec.POOLING_EOS)
        if (pooling !in ModelImportSpec.ALLOWED_POOLING_MODES) {
            throw ModelImportException("contract['pooling'] 非法: $pooling")
        }
        val lowercase = optStrictBoolean(obj, "lowercase", true)
        val nfkcNormalize = optStrictBoolean(obj, "nfkcNormalize", false)
        val skipEnglishTranslation = optStrictBoolean(obj, "skipEnglishTranslation", false)
        val l2Normalize = optStrictBoolean(obj, "l2Normalize", true)
        val embeddingDim = requirePositiveInt(obj, "embeddingDim", maxValue = 16384)

        val hasCtx = obj.has("contextLength") && !obj.isNull("contextLength")
        val hasMax = obj.has("maxSeqLen") && !obj.isNull("maxSeqLen")
        val contextLength: Int
        val maxSeqLen: Int
        when {
            hasCtx && hasMax -> {
                contextLength = requirePositiveInt(obj, "contextLength", maxValue = 4096)
                maxSeqLen = requirePositiveInt(obj, "maxSeqLen", maxValue = 4096)
                if (maxSeqLen > contextLength) {
                    throw ModelImportException("contract.maxSeqLen=$maxSeqLen 不能大于 contract.contextLength=$contextLength")
                }
            }
            hasMax -> {
                maxSeqLen = requirePositiveInt(obj, "maxSeqLen", maxValue = 4096)
                contextLength = maxSeqLen
            }
            hasCtx -> {
                contextLength = requirePositiveInt(obj, "contextLength", maxValue = 4096)
                maxSeqLen = contextLength
            }
            else -> {
                contextLength = 77
                maxSeqLen = 77
            }
        }

        val imageSize = if (effectiveMode == ModelImportSpec.MODE_FULL_DUAL_ENCODER) {
            requirePositiveInt(obj, "imageSize", maxValue = 4096)
        } else if (obj.has("imageSize") && !obj.isNull("imageSize")) {
            requirePositiveInt(obj, "imageSize", maxValue = 4096)
        } else {
            0
        }
        val mean = optFloat3(obj, "mean", floatArrayOf(0.48145466f, 0.4578275f, 0.40821073f), positiveOnly = false)
        val std = optFloat3(obj, "std", floatArrayOf(0.26862954f, 0.26130258f, 0.27577711f), positiveOnly = true)
        val sotTokenId = optStrictInt(obj, "sotTokenId", defaultValue = 49406, minValue = 0)
        val eotTokenId = optStrictInt(obj, "eotTokenId", defaultValue = 49407, minValue = 0)
        val inputBindings = if (obj.has("inputBindings") && !obj.isNull("inputBindings")) {
            parseInputBindings(obj.opt("inputBindings"))
        } else {
            null
        }
        val resizeMode = optNonBlankString(obj, "resizeMode", ModelImportSpec.RESIZE_CENTER_CROP).lowercase(java.util.Locale.ROOT)
        if (resizeMode !in ModelImportSpec.ALLOWED_RESIZE_MODES) {
            throw ModelImportException(
                "contract['resizeMode'] 必须为 ${ModelImportSpec.ALLOWED_RESIZE_MODES.sorted()} 之一，实际为 '$resizeMode'",
            )
        }
        val addBos: Boolean? = if (obj.has("addBos") && !obj.isNull("addBos")) {
            obj.opt("addBos") as? Boolean
                ?: throw ModelImportException("contract['addBos'] 必须是布尔值或 null，实际为 ${obj.opt("addBos")}")
        } else {
            null
        }
        val padTokenId: Int? = if (obj.has("padTokenId") && !obj.isNull("padTokenId")) {
            val v = parseStrictInt(obj, "padTokenId", scope = "contract")
            if (v < 0) {
                throw ModelImportException("contract['padTokenId'] 必须 >= 0，实际为 $v")
            }
            v
        } else {
            null
        }

        return ImportedSlotContract.SemanticClipContract(
            imageSize = imageSize,
            contextLength = contextLength,
            embeddingDim = embeddingDim,
            mean = mean,
            std = std,
            sotTokenId = sotTokenId,
            eotTokenId = eotTokenId,
            l2Normalize = l2Normalize,
            mode = effectiveMode,
            tokenizerType = tokenizerType,
            maxSeqLen = maxSeqLen,
            lowercase = lowercase,
            nfkcNormalize = nfkcNormalize,
            skipEnglishTranslation = skipEnglishTranslation,
            pooling = pooling,
            inputBindings = inputBindings,
            resizeMode = resizeMode,
            addBos = addBos,
            padTokenId = padTokenId,
        )
    }

    private fun parseInputBindings(raw: Any?): SemanticInputBindings {
        val obj = raw as? JSONObject
            ?: throw ModelImportException("contract['inputBindings'] 必须是 JSON 对象")
        val keys = ArrayList<String>()
        val it = obj.keys()
        while (it.hasNext()) keys.add(it.next())
        val extra = keys.toSet() - INPUT_BINDINGS_ALLOWED_KEYS
        if (extra.isNotEmpty()) {
            throw ModelImportException("contract['inputBindings'] 包含未知字段: ${extra.sorted().joinToString()}")
        }
        val inputIds = if (obj.has("input_ids")) {
            val v = obj.opt("input_ids") as? String
            val trimmed = v?.trim()
            if (trimmed.isNullOrEmpty()) {
                throw ModelImportException("contract.inputBindings.input_ids 必须是非空字符串")
            }
            trimmed
        } else {
            "input_ids"
        }
        val attentionMask = optNullableDistinctTensorName(obj, "attention_mask", setOf(inputIds))
        val used = if (attentionMask != null) setOf(inputIds, attentionMask) else setOf(inputIds)
        val tokenTypeIds = optNullableDistinctTensorName(obj, "token_type_ids", used)
        val dtype = if (obj.has("dtype") && !obj.isNull("dtype")) {
            val rawDtype = obj.opt("dtype") as? String
                ?: throw ModelImportException("contract.inputBindings.dtype 必须是字符串或 null")
            val trimmed = rawDtype.trim()
            if (trimmed !in ModelImportSpec.ALLOWED_INPUT_DTYPES) {
                throw ModelImportException(
                    "contract.inputBindings.dtype 必须为 ${ModelImportSpec.ALLOWED_INPUT_DTYPES.sorted()} 之一，实际为 '$trimmed'",
                )
            }
            trimmed
        } else {
            null
        }
        return SemanticInputBindings(
            inputIdsName = inputIds,
            attentionMaskName = attentionMask,
            tokenTypeIdsName = tokenTypeIds,
            dtype = dtype,
        )
    }

    private fun optNullableDistinctTensorName(
        obj: JSONObject,
        key: String,
        alreadyUsed: Set<String>,
    ): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key) as? String
            ?: throw ModelImportException("contract.inputBindings.$key 必须是非空字符串或 null")
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw ModelImportException("contract.inputBindings.$key 必须是非空字符串或 null")
        }
        if (trimmed in alreadyUsed) {
            throw ModelImportException("contract.inputBindings.$key='$trimmed' 与其他输入张量名重复")
        }
        return trimmed
    }

    private fun optNonBlankString(obj: JSONObject, key: String, defaultValue: String): String {
        if (!obj.has(key) || obj.isNull(key)) return defaultValue
        val raw = obj.opt(key) as? String
            ?: throw ModelImportException("contract['$key'] 必须是字符串，实际为 ${obj.opt(key)}")
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw ModelImportException("contract['$key'] 不能为空")
        }
        return trimmed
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

    private fun parseSceneMultilabelTaggerContract(obj: JSONObject): ImportedSlotContract.SceneMultilabelTaggerContract {
        val imageSize = optPositiveInt(obj, "imageSize", 448, maxValue = 4096)
        val colorOrder = optNonBlankString(obj, "colorOrder", ModelImportSpec.COLOR_ORDER_BGR).lowercase(java.util.Locale.ROOT)
        if (colorOrder !in ModelImportSpec.ALLOWED_COLOR_ORDERS) {
            throw ModelImportException("multilabel_tagger_onnx contract['colorOrder'] 必须为 rgb/bgr，实际为 '$colorOrder'")
        }
        val scale = if (obj.has("scale") && !obj.isNull("scale")) {
            val raw = obj.opt("scale")
            val f = (raw as? Number)?.toDouble()?.toFloat()
                ?: throw ModelImportException("contract['scale'] 必须是数值，实际为 $raw")
            if (!f.isFinite() || f <= 0f) {
                throw ModelImportException("contract['scale'] 必须是正有限浮点数，实际为 $f")
            }
            f
        } else {
            1.0f
        }
        val mean = if (obj.has("mean") && !obj.isNull("mean")) {
            optFloat3(obj, "mean", floatArrayOf(0f, 0f, 0f), positiveOnly = false)
        } else {
            null
        }
        val std = if (obj.has("std") && !obj.isNull("std")) {
            optFloat3(obj, "std", floatArrayOf(1f, 1f, 1f), positiveOnly = true)
        } else {
            null
        }
        val layout = optNonBlankString(obj, "layout", ModelImportSpec.LAYOUT_AUTO).lowercase(java.util.Locale.ROOT)
        if (layout !in ModelImportSpec.ALLOWED_LAYOUTS) {
            throw ModelImportException("multilabel_tagger_onnx contract['layout'] 必须为 auto/nhwc/nchw，实际为 '$layout'")
        }
        val applySigmoid: Boolean? = if (obj.has("applySigmoid") && !obj.isNull("applySigmoid")) {
            obj.opt("applySigmoid") as? Boolean
                ?: throw ModelImportException("contract['applySigmoid'] 必须是布尔值或 null")
        } else {
            null
        }
        val generalThreshold = optUnitFloat(obj, "generalThreshold", 0.35f)
        val characterThreshold = optUnitFloat(obj, "characterThreshold", 0.85f)
        val maxTags = optPositiveInt(obj, "maxTags", 32, maxValue = 1024)
        val includeRating = optStrictBoolean(obj, "includeRating", true)
        return ImportedSlotContract.SceneMultilabelTaggerContract(
            imageSize = imageSize,
            colorOrder = colorOrder,
            scale = scale,
            mean = mean,
            std = std,
            layout = layout,
            applySigmoid = applySigmoid,
            generalThreshold = generalThreshold,
            characterThreshold = characterThreshold,
            maxTags = maxTags,
            includeRating = includeRating,
        )
    }

    private fun optUnitFloat(obj: JSONObject, key: String, defaultValue: Float): Float {
        if (!obj.has(key) || obj.isNull(key)) return defaultValue
        val raw = obj.opt(key)
        val f = (raw as? Number)?.toDouble()?.toFloat()
            ?: throw ModelImportException("contract['$key'] 必须是数值，实际为 $raw")
        if (!f.isFinite() || f <= 0f || f >= 1f) {
            throw ModelImportException("contract['$key'] 必须在 (0, 1) 范围内，实际为 $f")
        }
        return f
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
        val recColorOrder = optNonBlankString(obj, "recColorOrder", ModelImportSpec.COLOR_ORDER_RGB).lowercase(java.util.Locale.ROOT)
        if (recColorOrder !in ModelImportSpec.ALLOWED_COLOR_ORDERS) {
            throw ModelImportException("face contract['recColorOrder'] 必须为 rgb/bgr，实际为 '$recColorOrder'")
        }
        return ImportedSlotContract.FaceScrfdArcFaceContract(
            detInputSize = detInputSize,
            recInputSize = recInputSize,
            embeddingDim = embeddingDim,
            supportsFivePointLandmarks = supportsFivePointLandmarks,
            scrfdStrides = strides,
            scrfdNumAnchors = numAnchors,
            recColorOrder = recColorOrder,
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

    private fun contractToJson(contract: ImportedSlotContract, schemaVersion: Int = 1): JSONObject = when (contract) {
        is ImportedSlotContract.SemanticClipContract -> JSONObject().apply {
            if (contract.imageSize > 0) {
                put("imageSize", contract.imageSize)
            }
            put("contextLength", contract.contextLength)
            put("embeddingDim", contract.embeddingDim)
            put("mean", JSONArray(contract.mean.map { it.toDouble() }))
            put("std", JSONArray(contract.std.map { it.toDouble() }))
            put("sotTokenId", contract.sotTokenId)
            put("eotTokenId", contract.eotTokenId)
            put("l2Normalize", contract.l2Normalize)
            if (schemaVersion >= 2) {
                put("tokenizerType", contract.tokenizerType)
                put("maxSeqLen", contract.maxSeqLen)
                put("lowercase", contract.lowercase)
                put("nfkcNormalize", contract.nfkcNormalize)
                put("skipEnglishTranslation", contract.skipEnglishTranslation)
                put("pooling", contract.pooling)
                if (contract.resizeMode != ModelImportSpec.RESIZE_CENTER_CROP) {
                    put("resizeMode", contract.resizeMode)
                }
                if (contract.addBos != null) {
                    put("addBos", contract.addBos)
                }
                if (contract.padTokenId != null) {
                    put("padTokenId", contract.padTokenId)
                }
                if (contract.inputBindings != null) {
                    put(
                        "inputBindings",
                        JSONObject().apply {
                            put("input_ids", contract.inputBindings.inputIdsName)
                            if (contract.inputBindings.attentionMaskName != null) {
                                put("attention_mask", contract.inputBindings.attentionMaskName)
                            } else {
                                put("attention_mask", JSONObject.NULL)
                            }
                            if (contract.inputBindings.tokenTypeIdsName != null) {
                                put("token_type_ids", contract.inputBindings.tokenTypeIdsName)
                            } else {
                                put("token_type_ids", JSONObject.NULL)
                            }
                            if (contract.inputBindings.dtype != null) {
                                put("dtype", contract.inputBindings.dtype)
                            } else {
                                put("dtype", JSONObject.NULL)
                            }
                        },
                    )
                }
            }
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
        is ImportedSlotContract.SceneMultilabelTaggerContract -> JSONObject().apply {
            put("imageSize", contract.imageSize)
            put("colorOrder", contract.colorOrder)
            put("scale", contract.scale.toDouble())
            contract.mean?.let { put("mean", JSONArray(it.map { v -> v.toDouble() })) }
            contract.std?.let { put("std", JSONArray(it.map { v -> v.toDouble() })) }
            put("layout", contract.layout)
            contract.applySigmoid?.let { put("applySigmoid", it) }
            put("generalThreshold", contract.generalThreshold.toDouble())
            put("characterThreshold", contract.characterThreshold.toDouble())
            put("maxTags", contract.maxTags)
            put("includeRating", contract.includeRating)
        }
        is ImportedSlotContract.FaceScrfdArcFaceContract -> JSONObject().apply {
            put("detInputSize", contract.detInputSize)
            put("recInputSize", contract.recInputSize)
            put("embeddingDim", contract.embeddingDim)
            put("supportsFivePointLandmarks", contract.supportsFivePointLandmarks)
            put("scrfdStrides", JSONArray(contract.scrfdStrides))
            put("scrfdNumAnchors", contract.scrfdNumAnchors)
            if (contract.recColorOrder != ModelImportSpec.COLOR_ORDER_RGB) {
                put("recColorOrder", contract.recColorOrder)
            }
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
