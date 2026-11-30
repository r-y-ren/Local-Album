package com.renyxin.localalbum.core.exif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
}
