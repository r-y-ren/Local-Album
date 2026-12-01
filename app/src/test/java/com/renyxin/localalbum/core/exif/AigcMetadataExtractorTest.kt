package com.renyxin.localalbum.core.exif

import androidx.exifinterface.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.DeflaterOutputStream

class AigcMetadataExtractorTest {

    private fun buildSyntheticPng(chunks: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        // Minimal IHDR chunk
        writeChunk(dos, "IHDR", ByteArray(13))
        for ((type, payload) in chunks) {
            writeChunk(dos, type, payload)
        }
        // IDAT + IEND
        writeChunk(dos, "IDAT", byteArrayOf(1, 2, 3, 4))
        writeChunk(dos, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writeChunk(dos: DataOutputStream, type: String, payload: ByteArray) {
        dos.writeInt(payload.size)
        dos.write(type.toByteArray(StandardCharsets.ISO_8859_1))
        dos.write(payload)
        dos.writeInt(0) // dummy CRC (extractor skips CRC)
    }

    private fun tEXt(key: String, value: String): Pair<String, ByteArray> {
        val baos = ByteArrayOutputStream()
        baos.write(key.toByteArray(StandardCharsets.ISO_8859_1))
        baos.write(0)
        baos.write(value.toByteArray(StandardCharsets.UTF_8))
        return "tEXt" to baos.toByteArray()
    }

    private fun zTXt(key: String, value: String): Pair<String, ByteArray> {
        val baos = ByteArrayOutputStream()
        baos.write(key.toByteArray(StandardCharsets.ISO_8859_1))
        baos.write(0)
        baos.write(0) // zlib compression method 0
        val deflated = ByteArrayOutputStream().apply {
            DeflaterOutputStream(this).use { it.write(value.toByteArray(StandardCharsets.UTF_8)) }
        }.toByteArray()
        baos.write(deflated)
        return "zTXt" to baos.toByteArray()
    }

    private fun iTXt(key: String, value: String): Pair<String, ByteArray> {
        val baos = ByteArrayOutputStream()
        baos.write(key.toByteArray(StandardCharsets.ISO_8859_1))
        baos.write(0) // NUL after keyword
        baos.write(0) // uncompressed
        baos.write(0) // compression method
        baos.write(0) // empty language tag
        baos.write(0) // empty translated keyword
        baos.write(value.toByteArray(StandardCharsets.UTF_8))
        return "iTXt" to baos.toByteArray()
    }

    @Test
    fun `extracts ComfyUI prompt, negative prompt, checkpoint, and LoRA from PNG tEXt`() {
        val comfyJson = """
            {
              "3": {"class_type": "KSampler", "inputs": {"positive": ["6", 0], "negative": ["7", 0], "seed": 42}},
              "4": {"class_type": "CheckpointLoaderSimple", "inputs": {"ckpt_name": "animagine\\illustriousXL_v10.safetensors"}},
              "5": {"class_type": "LoraLoader", "inputs": {"lora_name": "styles/watercolor_v2.safetensors"}},
              "6": {"class_type": "CLIPTextEncode", "inputs": {"text": "masterpiece, 1girl, silver hair, cherry blossoms"}},
              "7": {"class_type": "CLIPTextEncode", "inputs": {"text": "worst quality, lowres, bad anatomy"}}
            }
        """.trimIndent()
        val png = buildSyntheticPng(listOf(tEXt("prompt", comfyJson)))
        val meta = AigcMetadataExtractor.extractFromPngBytes(png)

        assertNotNull(meta)
        assertEquals("ComfyUI", meta!!.generator)
        assertEquals("masterpiece, 1girl, silver hair, cherry blossoms", meta.prompt)
        assertEquals("worst quality, lowres, bad anatomy", meta.negativePrompt)
        assertEquals("illustriousXL_v10", meta.model)
        assertEquals(listOf("watercolor_v2"), meta.loras)
        assertTrue(meta.compactModel!!.contains("illustriousXL_v10"))
        assertTrue(meta.compactModel!!.contains("LoRA:watercolor_v2"))
    }

    @Test
    fun `extracts SD WebUI parameters from zTXt compressed PNG chunk`() {
        val params = """
            cinematic lighting, sunset beach, <lora:film_grain:0.6>
            Negative prompt: blurry, watermark
            Steps: 28, Sampler: DPM++ 2M, CFG scale: 7, Model: ponyDiffusionV6XL
        """.trimIndent()
        val png = buildSyntheticPng(listOf(zTXt("parameters", params)))
        val meta = AigcMetadataExtractor.extractFromPngBytes(png)

        assertNotNull(meta)
        assertEquals("SD WebUI", meta!!.generator)
        assertTrue(meta.prompt!!.contains("sunset beach"))
        assertEquals("blurry, watermark", meta.negativePrompt)
        assertEquals("ponyDiffusionV6XL", meta.model)
        assertEquals(listOf("film_grain"), meta.loras)
    }

    @Test
    fun `extracts NovelAI metadata from iTXt chunks`() {
        val png = buildSyntheticPng(
            listOf(
                iTXt("Software", "NovelAI"),
                iTXt("Source", "NovelAI Diffusion V3"),
                iTXt("Description", "starry night, anime landscape"),
                iTXt("Comment", """{"prompt":"starry night, anime landscape","uc":"lowres"}"""),
            ),
        )
        val meta = AigcMetadataExtractor.extractFromPngBytes(png)
        assertNotNull(meta)
        assertEquals("NovelAI", meta!!.generator)
        assertEquals("starry night, anime landscape", meta.prompt)
        assertEquals("lowres", meta.negativePrompt)
        assertEquals("NovelAI Diffusion V3", meta.model)
    }

    @Test
    fun `returns null for regular PNG without AIGC metadata`() {
        val png = buildSyntheticPng(listOf(tEXt("Author", "regular camera")))
        assertNull(AigcMetadataExtractor.extractFromPngBytes(png))
    }

    @Test
    fun `extracts SD WebUI parameters from UNICODE UserComment with embedded NUL padding`() {
        val comment = "UNICODE\u0000m\u0000a\u0000s\u0000t\u0000e\u0000r\u0000p\u0000i\u0000e\u0000c\u0000e\u0000, golden hour, <lora:warm_glow:0.8>\n" +
            "Negative prompt: blurry\n" +
            "Steps: 30, Sampler: Euler a, Model: realvisXL_v4"
        val meta = AigcMetadataExtractor.extractFromExifAttributes(comment, null)

        assertNotNull(meta)
        assertEquals("SD WebUI", meta!!.generator)
        assertTrue(meta.prompt!!.contains("masterpiece, golden hour"))
        assertEquals("blurry", meta.negativePrompt)
        assertEquals("realvisXL_v4", meta.model)
        assertEquals(listOf("warm_glow"), meta.loras)
    }

    @Test
    fun `extracts ComfyUI prompt JSON from ASCII UserComment`() {
        val comfyJson = """{"1":{"class_type":"CheckpointLoaderSimple","inputs":{"ckpt_name":"flux1-dev.safetensors"}},"2":{"class_type":"CLIPTextEncode","inputs":{"text":"cyberpunk skyline"}}}"""
        val meta = AigcMetadataExtractor.extractFromExifAttributes("ASCII\u0000\u0000\u0000$comfyJson", null)

        assertNotNull(meta)
        assertEquals("ComfyUI", meta!!.generator)
        assertEquals("cyberpunk skyline", meta.prompt)
        assertEquals("flux1-dev", meta.model)
    }

    @Test
    fun `extracts NovelAI JSON from UserComment with ImageDescription`() {
        val meta = AigcMetadataExtractor.extractFromExifAttributes(
            userComment = """{"uc":"lowres, bad hands","steps":28}""",
            imageDescription = "moonlit sakura garden",
        )

        assertNotNull(meta)
        assertEquals("NovelAI", meta!!.generator)
        assertEquals("moonlit sakura garden", meta.prompt)
        assertEquals("lowres, bad hands", meta.negativePrompt)
    }

    @Test
    fun `extracts SD WebUI parameters from ImageDescription when UserComment is null and rejects regular descriptions`() {
        val webUiDesc = "portrait photo\nNegative prompt: cartoon\nSteps: 20, Model: epicRealism"
        val meta = AigcMetadataExtractor.extractFromExifAttributes(null, webUiDesc)
        assertNotNull(meta)
        assertEquals("SD WebUI", meta!!.generator)
        assertEquals("epicRealism", meta.model)

        assertNull(AigcMetadataExtractor.extractFromExifAttributes("Shot on Pixel 9", "SONY DSC"))
    }

    @Test
    fun `handles negative PNG chunk length invalid iTXt flag and deeply nested JSON without crashing`() {
        // Negative PNG chunk length terminates cleanly
        val badLengthPng = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            dos.writeInt(-1)
            dos.write("tEXt".toByteArray(StandardCharsets.ISO_8859_1))
            dos.write(byteArrayOf(1, 2, 3, 4))
        }.toByteArray()
        assertNull(AigcMetadataExtractor.extractFromPngBytes(badLengthPng))

        // Invalid iTXt compression flag (2) is rejected
        val invalidItxtPayload = ByteArrayOutputStream().apply {
            write("parameters".toByteArray(StandardCharsets.ISO_8859_1))
            write(0)
            write(2) // invalid compression flag
            write(0)
            write(0)
            write(0)
            write("cat\nSteps: 20".toByteArray(StandardCharsets.UTF_8))
        }.toByteArray()
        assertNull(AigcMetadataExtractor.extractFromPngBytes(buildSyntheticPng(listOf("iTXt" to invalidItxtPayload))))

        // Deeply nested JSON does not StackOverflow
        val deepObjects = """{"a":""" + "{".repeat(5000) + "}".repeat(5000) + """ ,"class_type":"KSampler"}"""
        assertNull(AigcMetadataExtractor.parseComfyUiPrompt(deepObjects))

        val deepArrays = """{"1":{"class_type":"KSampler","inputs":{"positive":""" + "[".repeat(5000) + "]".repeat(5000) + "}}}"
        assertNull(AigcMetadataExtractor.parseComfyUiPrompt(deepArrays))
    }

    @Test
    fun `extractFromExif decodes real ExifInterface JPEG UNICODE UTF-16BE UTF-16LE CJK and multiline ASCII UserComment bytes`() {
        val webUiText = "masterpiece, 1girl, sunset\n" +
            "Negative prompt: blurry, lowres\n" +
            "Steps: 28, Sampler: Euler a, CFG scale: 7, Model: ponyDiffusionV6XL"

        // 1. Real Automatic1111 / Forge format: UNICODE\0 + UTF-16BE (no BOM)
        val unicodeBePayload = "UNICODE\u0000".toByteArray(StandardCharsets.ISO_8859_1) +
            webUiText.toByteArray(StandardCharsets.UTF_16BE)
        val beMeta = AigcMetadataExtractor.extractFromExif(
            ExifInterface(ByteArrayInputStream(buildSyntheticExifJpeg(userComment = unicodeBePayload))),
        )
        assertNotNull(beMeta)
        assertEquals("SD WebUI", beMeta!!.generator)
        assertEquals("masterpiece, 1girl, sunset", beMeta.prompt)
        assertEquals("blurry, lowres", beMeta.negativePrompt)
        assertEquals("ponyDiffusionV6XL", beMeta.model)

        // 2. UNICODE\0 + UTF-16LE (no BOM)
        val unicodeLePayload = "UNICODE\u0000".toByteArray(StandardCharsets.ISO_8859_1) +
            webUiText.toByteArray(StandardCharsets.UTF_16LE)
        val leMeta = AigcMetadataExtractor.extractFromExif(
            ExifInterface(ByteArrayInputStream(buildSyntheticExifJpeg(userComment = unicodeLePayload))),
        )
        assertNotNull(leMeta)
        assertEquals("SD WebUI", leMeta!!.generator)
        assertEquals("masterpiece, 1girl, sunset", leMeta.prompt)
        assertEquals("blurry, lowres", leMeta.negativePrompt)
        assertEquals("ponyDiffusionV6XL", leMeta.model)

        // 3. UNICODE\0 + UTF-16BE with CJK prompt & LoRA
        val cjkText = "少女, 樱花树下, <lora:anime_v2:0.7>\n" +
            "Negative prompt: 模糊, 低画质\n" +
            "Steps: 24, Sampler: DPM++ 2M, Model: animagineXL"
        val unicodeCjkPayload = "UNICODE\u0000".toByteArray(StandardCharsets.ISO_8859_1) +
            cjkText.toByteArray(StandardCharsets.UTF_16BE)
        val cjkMeta = AigcMetadataExtractor.extractFromExif(
            ExifInterface(ByteArrayInputStream(buildSyntheticExifJpeg(userComment = unicodeCjkPayload))),
        )
        assertNotNull(cjkMeta)
        assertEquals("SD WebUI", cjkMeta!!.generator)
        assertTrue(cjkMeta.prompt!!.contains("少女, 樱花树下"))
        assertEquals("模糊, 低画质", cjkMeta.negativePrompt)
        assertEquals("animagineXL", cjkMeta.model)
        assertEquals(listOf("anime_v2"), cjkMeta.loras)

        // 4. ASCII\0\0\0 + multi-line UTF-8 (ExifInterface.getAttribute corrupts \n into '?')
        val asciiMultilinePayload = "ASCII\u0000\u0000\u0000".toByteArray(StandardCharsets.ISO_8859_1) +
            webUiText.toByteArray(StandardCharsets.UTF_8)
        val asciiMeta = AigcMetadataExtractor.extractFromExif(
            ExifInterface(ByteArrayInputStream(buildSyntheticExifJpeg(userComment = asciiMultilinePayload))),
        )
        assertNotNull(asciiMeta)
        assertEquals("SD WebUI", asciiMeta!!.generator)
        assertEquals("masterpiece, 1girl, sunset", asciiMeta.prompt)
        assertEquals("blurry, lowres", asciiMeta.negativePrompt)
        assertEquals("ponyDiffusionV6XL", asciiMeta.model)
    }

    @Test
    fun `rejects normal camera and portrait JPEG descriptions containing Model while preserving real WebUI outputs`() {
        // Real ExifInterface JPEGs with normal camera/portrait ImageDescription must return null
        val cameraJpeg = buildSyntheticExifJpeg(imageDescription = "Camera Model: Canon EOS R5")
        assertNull(
            AigcMetadataExtractor.extractFromExif(ExifInterface(ByteArrayInputStream(cameraJpeg))),
        )
        val portraitJpeg = buildSyntheticExifJpeg(imageDescription = "Studio Portrait - Model: Jane Doe")
        assertNull(
            AigcMetadataExtractor.extractFromExif(ExifInterface(ByteArrayInputStream(portraitJpeg))),
        )

        // Direct EXIF attribute edge cases must all return null
        assertNull(AigcMetadataExtractor.extractFromExifAttributes(null, "3D Model: .ckpt"))
        assertNull(AigcMetadataExtractor.extractFromExifAttributes(null, "My car Model: Tesla 3"))
        assertNull(AigcMetadataExtractor.extractFromExifAttributes("Camera Model: Canon EOS R5, Size: 4000x3000", null))
        assertNull(AigcMetadataExtractor.parseWebUiParameters("Portrait, Model: Jane Doe"))
        assertNull(AigcMetadataExtractor.parseWebUiParameters("Model: .ckpt, Sampler: Euler"))

        // Genuine WebUI outputs without Steps: but with Model + another WebUI footer marker still extract
        val modelAndSampler = AigcMetadataExtractor.parseWebUiParameters(
            "anime girl in neon city\nModel: ponyDiffusionV6XL.safetensors, Sampler: Euler a, CFG scale: 7",
        )
        assertNotNull(modelAndSampler)
        assertEquals("SD WebUI", modelAndSampler!!.generator)
        assertEquals("ponyDiffusionV6XL", modelAndSampler.model)

        val loraOnly = AigcMetadataExtractor.parseWebUiParameters("golden sunset <lora:warm_glow:0.8>")
        assertNotNull(loraOnly)
        assertEquals("SD WebUI", loraOnly!!.generator)
        assertEquals(listOf("warm_glow"), loraOnly.loras)
    }

    @Test
    fun `parseComfyUiPrompt handles 15000-node acyclic ref chain without StackOverflowError`() {
        val sb = StringBuilder()
        sb.append("{\"0\":{\"class_type\":\"KSampler\",\"inputs\":{\"positive\":[\"1\",0]}},")
        val chainLength = 15_000
        for (i in 1 until chainLength) {
            sb.append('"').append(i).append("\":{\"class_type\":\"ConditioningCombine\",\"inputs\":{\"conditioning\":[\"")
                .append(i + 1).append("\",0]}},")
        }
        sb.append('"').append(chainLength)
            .append("\":{\"class_type\":\"CLIPTextEncode\",\"inputs\":{\"text\":\"deep tail prompt\"}}}")

        val meta = AigcMetadataExtractor.parseComfyUiPrompt(sb.toString())
        assertNotNull(meta)
        assertEquals("ComfyUI", meta!!.generator)
        assertEquals("deep tail prompt", meta.prompt)
    }

    @Test
    fun `extractFromExif reads raw UTF-8 and multiline TAG_IMAGE_DESCRIPTION without question-mark corruption`() {
        val multilineDesc = "portrait photo\nNegative prompt: cartoon\nSteps: 20, Model: epicRealism"
        val webUiJpeg = buildSyntheticExifJpeg(imageDescription = multilineDesc)
        val webUiMeta = AigcMetadataExtractor.extractFromExif(ExifInterface(ByteArrayInputStream(webUiJpeg)))
        assertNotNull(webUiMeta)
        assertEquals("SD WebUI", webUiMeta!!.generator)
        assertEquals("portrait photo", webUiMeta.prompt)
        assertEquals("cartoon", webUiMeta.negativePrompt)
        assertEquals("epicRealism", webUiMeta.model)

        val novelAiComment = ("ASCII\u0000\u0000\u0000" + """{"uc":"lowres, bad hands","steps":28}""")
            .toByteArray(StandardCharsets.UTF_8)
        val novelAiJpeg = buildSyntheticExifJpeg(
            imageDescription = "月夜下的樱花庭院",
            userComment = novelAiComment,
        )
        val novelAiMeta = AigcMetadataExtractor.extractFromExif(ExifInterface(ByteArrayInputStream(novelAiJpeg)))
        assertNotNull(novelAiMeta)
        assertEquals("NovelAI", novelAiMeta!!.generator)
        assertEquals("月夜下的樱花庭院", novelAiMeta.prompt)
        assertEquals("lowres, bad hands", novelAiMeta.negativePrompt)
    }

    @Test
    fun `rejects Size plus Model descriptions, bare Negative prompt, and mid-sentence Negative prompt`() {
        val sonyJpeg = buildSyntheticExifJpeg(imageDescription = "Size: 1920x1080, Model: Sony A7IV")
        assertNull(AigcMetadataExtractor.extractFromExif(ExifInterface(ByteArrayInputStream(sonyJpeg))))
        assertNull(AigcMetadataExtractor.parseWebUiParameters("Size: 4032x3024\nModel: iPhone 15 Pro"))
        assertNull(AigcMetadataExtractor.parseWebUiParameters("Wedding Portrait\nModel: Canon EOS R5\nSize: 6000x4000"))
        assertNull(AigcMetadataExtractor.parseWebUiParameters("Negative prompt:"))
        assertNull(AigcMetadataExtractor.parseWebUiParameters("   Negative prompt:   "))
        assertNull(AigcMetadataExtractor.parseWebUiParameters("My blog about Negative prompt: writing tips"))
    }

    @Test
    fun `parseComfyUiPrompt resolves ConditioningCombine conditioning_1, SDXL text_g when text empty, and trims ckpt suffix`() {
        val combineJson = """
            {
              "2": {"class_type": "CLIPTextEncode", "inputs": {"text": "blurry, watermark, signature"}},
              "3": {"class_type": "CLIPTextEncode", "inputs": {"text": "sunlit alpine meadow"}},
              "4": {"class_type": "CLIPTextEncode", "inputs": {"text": "golden hour sky"}},
              "10": {"class_type": "ConditioningCombine", "inputs": {"conditioning_1": ["3", 0], "conditioning_2": ["4", 0]}},
              "11": {"class_type": "ControlNetApply", "inputs": {"conditioning": ["2", 0]}},
              "12": {"class_type": "CheckpointLoaderSimple", "inputs": {"ckpt_name": "models/flux1-dev.safetensors  "}},
              "0": {"class_type": "KSampler", "inputs": {"positive": ["10", 0], "negative": ["11", 0]}}
            }
        """.trimIndent()
        val combineMeta = AigcMetadataExtractor.parseComfyUiPrompt(combineJson)
        assertNotNull(combineMeta)
        assertEquals("sunlit alpine meadow", combineMeta!!.prompt)
        assertEquals("blurry, watermark, signature", combineMeta.negativePrompt)
        assertEquals("flux1-dev", combineMeta.model)

        val sdxlJson = """
            {
              "0": {"class_type": "KSampler", "inputs": {"positive": ["6", 0]}},
              "6": {"class_type": "CLIPTextEncodeSDXL", "inputs": {"text": "", "text_g": "sdxl global prompt", "text_l": "sdxl local"}}
            }
        """.trimIndent()
        val sdxlMeta = AigcMetadataExtractor.parseComfyUiPrompt(sdxlJson)
        assertNotNull(sdxlMeta)
        assertEquals("sdxl global prompt", sdxlMeta!!.prompt)
    }

    /** 构造最小合法 EXIF APP1 JPEG，供真实 androidx.exifinterface.media.ExifInterface 解析。 */
    private fun buildSyntheticExifJpeg(
        imageDescription: String? = null,
        userComment: ByteArray? = null,
    ): ByteArray {
        val tiff = ByteArrayOutputStream()
        val dos = DataOutputStream(tiff)
        // TIFF big-endian header: "MM", 0x002A, IFD0 offset = 8
        dos.writeByte('M'.code)
        dos.writeByte('M'.code)
        dos.writeShort(0x002A)
        dos.writeInt(8)

        val descBytes = imageDescription?.let { it.toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0) }
        val ifd0Count = (if (descBytes != null) 1 else 0) + (if (userComment != null) 1 else 0)
        // Offset after IFD0: 8 (header) + 2 (count) + 12 * ifd0Count + 4 (next IFD)
        var nextOffset = 8 + 2 + ifd0Count * 12 + 4
        val descInline = descBytes != null && descBytes.size <= 4
        val descOffset = if (descBytes != null && !descInline) {
            nextOffset.also { nextOffset += descBytes.size }
        } else {
            0
        }
        val exifIfdOffset = if (userComment != null) nextOffset else 0

        dos.writeShort(ifd0Count)
        if (descBytes != null) {
            dos.writeShort(0x010E) // TAG_IMAGE_DESCRIPTION
            dos.writeShort(2)      // ASCII
            dos.writeInt(descBytes.size)
            if (descInline) {
                dos.write(descBytes)
                repeat(4 - descBytes.size) { dos.writeByte(0) }
            } else {
                dos.writeInt(descOffset)
            }
        }
        if (userComment != null) {
            dos.writeShort(0x8769) // TAG_EXIF_IFD_POINTER
            dos.writeShort(4)      // LONG
            dos.writeInt(1)
            dos.writeInt(exifIfdOffset)
        }
        dos.writeInt(0) // next IFD0 = 0

        if (descBytes != null && !descInline) {
            dos.write(descBytes)
        }
        if (userComment != null) {
            val ucInline = userComment.size <= 4
            val ucDataOffset = exifIfdOffset + 2 + 12 + 4
            dos.writeShort(1)      // 1 entry in ExifIFD
            dos.writeShort(0x9286) // TAG_USER_COMMENT
            dos.writeShort(7)      // UNDEFINED
            dos.writeInt(userComment.size)
            if (ucInline) {
                dos.write(userComment)
                repeat(4 - userComment.size) { dos.writeByte(0) }
            } else {
                dos.writeInt(ucDataOffset)
            }
            dos.writeInt(0) // next ExifIFD = 0
            if (!ucInline) {
                dos.write(userComment)
            }
        }

        val tiffBytes = tiff.toByteArray()
        val app1Payload = "Exif\u0000\u0000".toByteArray(StandardCharsets.ISO_8859_1) + tiffBytes
        val jpeg = ByteArrayOutputStream()
        val jdos = DataOutputStream(jpeg)
        jdos.writeShort(0xFFD8) // SOI
        jdos.writeShort(0xFFE1) // APP1
        jdos.writeShort(app1Payload.size + 2)
        jdos.write(app1Payload)
        jdos.writeShort(0xFFD9) // EOI
        return jpeg.toByteArray()
    }
}
