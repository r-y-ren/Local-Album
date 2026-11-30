package com.renyxin.localalbum.core.exif

import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.InflaterInputStream

/**
 * 零算力 AIGC 生成元数据提取器（纯 Kotlin、流式解析，不解码图像像素）。
 *
 * 支持主流无审查本地生图工具的嵌入格式：
 * - **ComfyUI**：PNG `tEXt` / `iTXt` / `zTXt` 中的 `prompt` 与 `workflow` JSON；
 * - **Stable Diffusion WebUI / Forge**：PNG `parameters` 块及 WebP/JPEG EXIF `UserComment`；
 * - **NovelAI**：PNG `Description` + `Comment` JSON + `Source`；
 *
 * 性能特性：遇到 PNG `IDAT` 像素数据块即刻停止读取，单张 16-bit 大图仅读取头部数 KB（< 1ms）。
 */
object AigcMetadataExtractor {

    data class AigcMetadata(
        val prompt: String?,
        val negativePrompt: String? = null,
        val model: String? = null,
        val loras: List<String> = emptyList(),
        val generator: String? = null,
    ) {
        /** 适合存入 `media_items.aigcPrompt` 的精简正向提示词（上限 1000 字符）。 */
        val compactPrompt: String?
            get() = prompt?.trim()?.takeIf { it.isNotEmpty() }?.take(1000)

        /** 适合存入 `media_items.aigcModel` 的模型与 LoRA 摘要（上限 200 字符）。 */
        val compactModel: String?
            get() {
                val parts = mutableListOf<String>()
                model?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
                if (loras.isNotEmpty()) {
                    parts += loras.take(3).joinToString(", ") { "LoRA:$it" }
                }
                if (parts.isEmpty()) {
                    generator?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
                }
                return parts.joinToString(" | ").takeIf { it.isNotEmpty() }?.take(200)
            }
    }

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    private const val MAX_CHUNK_BYTES = 2 * 1024 * 1024 // 2 MB 单块保护上限
    private const val MAX_INFLATED_BYTES = 4 * 1024 * 1024

    /**
     * 从本地图片文件提取 AIGC 元数据；无 AIGC 信息时返回 null。
     */
    fun extract(filePath: String): AigcMetadata? {
        val file = File(filePath)
        if (!file.isFile || file.length() < 16L) return null
        val ext = file.extension.lowercase()
        return when (ext) {
            "png" -> runCatching {
                file.inputStream().buffered().use { extractFromPngStream(it) }
            }.getOrNull()
            "webp", "jpg", "jpeg" -> runCatching {
                val exif = ExifInterface(filePath)
                val comment = exif.getAttribute(ExifInterface.TAG_USER_COMMENT)
                    ?.removePrefix("UNICODE\u0000")
                    ?.removePrefix("ASCII\u0000\u0000\u0000")
                    ?.replace("\u0000", "")
                    ?.trim()
                val description = exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)?.trim()
                parseTextChunks(
                    buildMap {
                        if (!comment.isNullOrBlank()) {
                            if (comment.startsWith("{") && comment.contains("class_type")) {
                                put("prompt", comment)
                            } else {
                                put("parameters", comment)
                            }
                        }
                        if (!description.isNullOrBlank() && "parameters" !in this && "prompt" !in this) {
                            put("Description", description)
                        }
                    },
                )
            }.getOrNull()
            else -> null
        }
    }

    /** 便于纯 JVM 单元测试的字节数组入口。 */
    fun extractFromPngBytes(bytes: ByteArray): AigcMetadata? =
        extractFromPngStream(ByteArrayInputStream(bytes))

    fun extractFromPngStream(stream: InputStream): AigcMetadata? {
        val dis = DataInputStream(stream)
        val sig = ByteArray(8)
        if (readFullySafe(dis, sig) != 8 || !sig.contentEquals(PNG_SIGNATURE)) {
            return null
        }
        val chunks = LinkedHashMap<String, String>()
        while (true) {
            val length = try {
                dis.readInt()
            } catch (_: Exception) {
                break
            }
            val typeBytes = ByteArray(4)
            if (readFullySafe(dis, typeBytes) != 4) break
            val type = String(typeBytes, StandardCharsets.ISO_8859_1)

            // 遇到图像像素流或结束块即停止，避免读取数十 MB 像素数据
            if (type == "IDAT" || type == "IEND") break

            if (length < 0 || length > MAX_CHUNK_BYTES) {
                // 跳过异常超大块（+4 字节 CRC）
                if (length > 0) skipFullySafe(dis, length.toLong() + 4L)
                continue
            }

            if (type == "tEXt" || type == "iTXt" || type == "zTXt") {
                val data = ByteArray(length)
                if (readFullySafe(dis, data) != length) break
                skipFullySafe(dis, 4L) // CRC
                val parsed = when (type) {
                    "tEXt" -> parseTEChunk(data)
                    "zTXt" -> parseZTChunk(data)
                    "iTXt" -> parseITChunk(data)
                    else -> null
                }
                if (parsed != null) {
                    chunks[parsed.first] = parsed.second
                }
            } else {
                skipFullySafe(dis, length.toLong() + 4L)
            }
        }
        if (chunks.isEmpty()) return null
        return parseTextChunks(chunks)
    }

    internal fun parseTextChunks(chunks: Map<String, String>): AigcMetadata? {
        if (chunks.isEmpty()) return null

        // 1. ComfyUI: `prompt` JSON（图执行节点）优先，其次 `workflow`
        chunks["prompt"]?.let { promptJson ->
            parseComfyUiPrompt(promptJson)?.let { return it }
        }
        // 2. Stable Diffusion WebUI / Forge: `parameters`
        chunks["parameters"]?.let { params ->
            parseWebUiParameters(params)?.let { return it }
        }
        // 3. NovelAI: `Software` == NovelAI 或 `Description` + `Comment` JSON
        val software = chunks["Software"]
        val description = chunks["Description"]
        val comment = chunks["Comment"]
        if (
            software?.contains("NovelAI", ignoreCase = true) == true ||
            (!comment.isNullOrBlank() && comment.contains("\"uc\"") && !description.isNullOrBlank())
        ) {
            parseNovelAi(description, comment, chunks["Source"])?.let { return it }
        }
        // 4. 仅存在 ComfyUI `workflow`（部分工作流导出未保存 prompt 块）
        chunks["workflow"]?.let { workflowJson ->
            parseComfyUiWorkflowFallback(workflowJson)?.let { return it }
        }
        return null
    }

    /**
     * 解析 ComfyUI `prompt` JSON（纯 Kotlin，不依赖 Android org.json）。
     */
    internal fun parseComfyUiPrompt(json: String): AigcMetadata? {
        val trimmed = json.trim()
        if (!trimmed.startsWith("{") || !trimmed.contains("\"class_type\"")) return null

        val root = JsonLite.parseObject(trimmed) ?: return null
        val nodes = LinkedHashMap<String, Map<String, Any?>>()
        root.forEach { (id, value) ->
            @Suppress("UNCHECKED_CAST")
            val node = value as? Map<String, Any?> ?: return@forEach
            nodes[id] = node
        }
        if (nodes.isEmpty()) return null

        var positiveNodeId: String? = null
        var negativeNodeId: String? = null
        var modelName: String? = null
        val loras = linkedSetOf<String>()
        val textCandidates = mutableListOf<Pair<String, String>>() // nodeId to text

        for ((id, node) in nodes) {
            val classType = (node["class_type"] as? String).orEmpty()
            @Suppress("UNCHECKED_CAST")
            val inputs = node["inputs"] as? Map<String, Any?> ?: continue

            // 从采样器追踪 positive / negative 条件节点引用（形如 ["6", 0]）
            if (classType.contains("Sampler", ignoreCase = true) ||
                classType.contains("Guider", ignoreCase = true)
            ) {
                if (positiveNodeId == null) {
                    positiveNodeId = extractNodeRef(inputs["positive"]) ?: extractNodeRef(inputs["conditioning"])
                }
                if (negativeNodeId == null) {
                    negativeNodeId = extractNodeRef(inputs["negative"])
                }
            }

            // 模型名（Checkpoint / UNET / DiffusionModel / GGUF Loader）
            if (modelName == null) {
                val rawModel = (inputs["ckpt_name"] as? String)
                    ?: (inputs["unet_name"] as? String)
                    ?: (inputs["model_name"] as? String)
                    ?: (inputs["checkpoint"] as? String)
                if (!rawModel.isNullOrBlank()) {
                    modelName = cleanAssetName(rawModel)
                }
            }

            // LoRA 名称
            (inputs["lora_name"] as? String)?.takeIf { it.isNotBlank() }?.let {
                loras += cleanAssetName(it)
            }
            for ((k, v) in inputs) {
                if (k.contains("lora", ignoreCase = true) && v is String && v.isNotBlank() &&
                    !v.equals("None", ignoreCase = true) && !v.equals("off", ignoreCase = true)
                ) {
                    if (v.contains('.') || k.endsWith("name", ignoreCase = true)) {
                        loras += cleanAssetName(v)
                    }
                }
            }

            // 收集文本编码节点中的 prompt 文本
            if (classType.contains("CLIPTextEncode", ignoreCase = true) ||
                classType.contains("Prompt", ignoreCase = true) ||
                classType.contains("Text", ignoreCase = true)
            ) {
                val text = (inputs["text"] as? String)
                    ?: (inputs["text_g"] as? String)
                    ?: (inputs["text_l"] as? String)
                    ?: (inputs["prompt"] as? String)
                    ?: (inputs["string"] as? String)
                if (!text.isNullOrBlank()) {
                    textCandidates += id to text.trim()
                }
            }
        }

        val positiveText = resolveTextFromRef(positiveNodeId, nodes, mutableSetOf())
            ?: textCandidates.firstOrNull { (id, text) ->
                id != negativeNodeId && !looksLikeNegativePrompt(text)
            }?.second
            ?: textCandidates.firstOrNull()?.second
        val negativeText = resolveTextFromRef(negativeNodeId, nodes, mutableSetOf())
            ?: textCandidates.firstOrNull { (_, text) -> looksLikeNegativePrompt(text) }?.second

        if (positiveText.isNullOrBlank() && modelName.isNullOrBlank() && loras.isEmpty()) {
            return null
        }
        return AigcMetadata(
            prompt = positiveText,
            negativePrompt = negativeText,
            model = modelName,
            loras = loras.toList(),
            generator = "ComfyUI",
        )
    }

    private fun parseComfyUiWorkflowFallback(json: String): AigcMetadata? {
        if (!json.contains("\"nodes\"")) return null
        val modelMatch = Regex(""""([^"\n]+\.(?:safetensors|ckpt|gguf))"""").find(json)
        val model = modelMatch?.groupValues?.getOrNull(1)?.let(::cleanAssetName)
        return if (model != null) {
            AigcMetadata(prompt = null, model = model, generator = "ComfyUI")
        } else {
            null
        }
    }

    /**
     * 解析 Stable Diffusion WebUI / Forge 的 `parameters` 文本。
     */
    internal fun parseWebUiParameters(raw: String): AigcMetadata? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val negIdx = text.indexOf("Negative prompt:")
        val stepsIdx = Regex("""(^|\n)Steps:\s*\d+""").find(text)?.range?.first ?: -1

        val positiveEnd = listOf(negIdx, stepsIdx).filter { it >= 0 }.minOrNull() ?: text.length
        val positive = text.substring(0, positiveEnd).trim().takeIf { it.isNotEmpty() }

        val negative = if (negIdx >= 0) {
            val negStart = negIdx + "Negative prompt:".length
            val negEnd = if (stepsIdx > negStart) stepsIdx else text.length
            text.substring(negStart, negEnd).trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

        val footer = if (stepsIdx >= 0) text.substring(stepsIdx) else text
        val model = Regex("""Model:\s*([^,\n]+)""").find(footer)?.groupValues?.getOrNull(1)
            ?.trim()?.let(::cleanAssetName)
        val loras = Regex("""<lora:([^:>\n]+)""").findAll(text)
            .mapNotNull { it.groupValues.getOrNull(1)?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .toList()

        // 避免把普通非 AIGC 注释误判为 WebUI 参数：需命中 Steps/Model/Negative prompt 或 LoRA 标记之一
        val looksLikeWebUi = stepsIdx >= 0 || negIdx >= 0 || model != null || loras.isNotEmpty()
        if (!looksLikeWebUi) return null

        return AigcMetadata(
            prompt = positive,
            negativePrompt = negative,
            model = model,
            loras = loras,
            generator = "SD WebUI",
        )
    }

    private fun parseNovelAi(description: String?, comment: String?, source: String?): AigcMetadata? {
        val commentObj = comment?.let { JsonLite.parseObject(it.trim()) }
        val positive = (commentObj?.get("prompt") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: description?.trim()?.takeIf { it.isNotEmpty() }
        val negative = (commentObj?.get("uc") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val model = source?.trim()?.takeIf { it.isNotEmpty() } ?: "NovelAI"
        if (positive == null && negative == null) return null
        return AigcMetadata(
            prompt = positive,
            negativePrompt = negative,
            model = model,
            generator = "NovelAI",
        )
    }

    private fun resolveTextFromRef(
        nodeId: String?,
        nodes: Map<String, Map<String, Any?>>,
        visited: MutableSet<String>,
    ): String? {
        if (nodeId == null || !visited.add(nodeId)) return null
        val node = nodes[nodeId] ?: return null
        @Suppress("UNCHECKED_CAST")
        val inputs = node["inputs"] as? Map<String, Any?> ?: return null
        val direct = (inputs["text"] as? String)
            ?: (inputs["text_g"] as? String)
            ?: (inputs["text_l"] as? String)
            ?: (inputs["prompt"] as? String)
            ?: (inputs["string"] as? String)
        if (!direct.isNullOrBlank()) return direct.trim()
        // 递归追踪常见中转节点（如 FluxGuidance / ConditioningCombine / StringInput）
        for (key in listOf("conditioning", "positive", "text", "prompt", "string")) {
            val childRef = extractNodeRef(inputs[key]) ?: continue
            resolveTextFromRef(childRef, nodes, visited)?.let { return it }
        }
        return null
    }

    private fun extractNodeRef(value: Any?): String? {
        val list = value as? List<*> ?: return null
        return list.firstOrNull()?.toString()?.takeIf { it.isNotBlank() }
    }

    private fun looksLikeNegativePrompt(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("worst quality") ||
            lower.contains("low quality") ||
            lower.contains("bad anatomy") ||
            lower.contains("nsfw, lowres") ||
            lower.startsWith("lowres")
    }

    private fun cleanAssetName(raw: String): String {
        val normalized = raw.replace('\\', '/')
        val fileName = normalized.substringAfterLast('/')
        return fileName
            .removeSuffix(".safetensors")
            .removeSuffix(".ckpt")
            .removeSuffix(".gguf")
            .removeSuffix(".pt")
            .trim()
    }

    // ---- PNG 文本块解析 ----

    private fun parseTEChunk(data: ByteArray): Pair<String, String>? {
        val sep = data.indexOf(0.toByte())
        if (sep <= 0 || sep >= data.size - 1) return null
        val key = String(data, 0, sep, StandardCharsets.ISO_8859_1)
        val value = String(data, sep + 1, data.size - sep - 1, StandardCharsets.UTF_8)
        return key to value
    }

    private fun parseZTChunk(data: ByteArray): Pair<String, String>? {
        val sep = data.indexOf(0.toByte())
        if (sep <= 0 || sep + 2 >= data.size) return null
        val key = String(data, 0, sep, StandardCharsets.ISO_8859_1)
        val compressionMethod = data[sep + 1].toInt() and 0xFF
        if (compressionMethod != 0) return null
        val inflated = inflateBounded(data, sep + 2, data.size - (sep + 2)) ?: return null
        return key to String(inflated, StandardCharsets.UTF_8)
    }

    private fun parseITChunk(data: ByteArray): Pair<String, String>? {
        val sep1 = data.indexOf(0.toByte())
        if (sep1 <= 0 || sep1 + 3 >= data.size) return null
        val key = String(data, 0, sep1, StandardCharsets.ISO_8859_1)
        val compressionFlag = data[sep1 + 1].toInt() and 0xFF
        val compressionMethod = data[sep1 + 2].toInt() and 0xFF
        // 跳过 languageTag\0translatedKeyword\0
        var pos = sep1 + 3
        while (pos < data.size && data[pos] != 0.toByte()) pos++
        pos++ // skip NUL
        while (pos < data.size && data[pos] != 0.toByte()) pos++
        pos++ // skip NUL
        if (pos > data.size) return null
        val textBytes = if (compressionFlag == 1) {
            if (compressionMethod != 0) return null
            inflateBounded(data, pos, data.size - pos) ?: return null
        } else {
            data.copyOfRange(pos, data.size)
        }
        return key to String(textBytes, StandardCharsets.UTF_8)
    }

    private fun inflateBounded(data: ByteArray, offset: Int, length: Int): ByteArray? = runCatching {
        InflaterInputStream(ByteArrayInputStream(data, offset, length)).use { zis ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = zis.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_INFLATED_BYTES) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()

    private fun readFullySafe(input: InputStream, buf: ByteArray): Int {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n <= 0) break
            offset += n
        }
        return offset
    }

    private fun skipFullySafe(input: InputStream, bytes: Long) {
        var remaining = bytes
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val toRead = minOf(remaining, scratch.size.toLong()).toInt()
                val n = input.read(scratch, 0, toRead)
                if (n <= 0) break
                remaining -= n
            }
        }
    }

    // ---- 轻量纯 Kotlin JSON 解析器（不依赖 Android org.json，便于 JVM 单测） ----

    private class JsonLite(private val s: String) {
        private var pos = 0

        companion object {
            @Suppress("UNCHECKED_CAST")
            fun parseObject(json: String): Map<String, Any?>? = runCatching {
                val parser = JsonLite(json)
                parser.skipWs()
                parser.parseValue() as? Map<String, Any?>
            }.getOrNull()
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> { expectLiteral("true"); true }
                'f' -> { expectLiteral("false"); false }
                'n' -> { expectLiteral("null"); null }
                else -> parseNum()
            }
        }

        private fun parseObj(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                val key = parseStr()
                skipWs()
                if (pos < s.length && s[pos] == ':') pos++
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                } else if (pos < s.length && s[pos] == '}') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return map
        }

        private fun parseArr(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                list += parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                } else if (pos < s.length && s[pos] == ']') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return list
        }

        private fun parseStr(): String {
            if (pos >= s.length || s[pos] != '"') return ""
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                if (c == '"') break
                if (c == '\\' && pos < s.length) {
                    when (val esc = s[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (pos + 4 <= s.length) {
                            val code = s.substring(pos, pos + 4).toIntOrNull(16)
                            if (code != null) sb.append(code.toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun parseNum(): Number {
            val start = pos
            while (pos < s.length && s[pos] in "0123456789+-.eE") pos++
            val token = s.substring(start, pos)
            return token.toLongOrNull() ?: token.toDoubleOrNull() ?: 0
        }

        private fun expectLiteral(lit: String) {
            if (s.startsWith(lit, pos)) pos += lit.length else pos = s.length
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}
