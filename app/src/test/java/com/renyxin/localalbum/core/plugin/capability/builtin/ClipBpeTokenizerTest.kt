package com.renyxin.localalbum.core.plugin.capability.builtin

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ClipBpeTokenizerTest {

    private fun loadRealTokenizer(): ClipBpeTokenizer {
        val candidates = listOf(
            File("src/full/assets/models/eva02_clip"),
            File("app/src/full/assets/models/eva02_clip"),
        )
        val dir = candidates.firstOrNull { File(it, "vocab.json").isFile }
            ?: error("无法定位 eva02_clip vocab.json / merges.txt，cwd=${File("").absolutePath}")
        return ClipBpeTokenizer(
            vocabReader = File(dir, "vocab.json").bufferedReader(),
            mergesReader = File(dir, "merges.txt").bufferedReader(),
            contextLength = 77,
        )
    }

    @Test
    fun `matches standard open_clip golden token IDs with end-of-word markers`() {
        val tokenizer = loadRealTokenizer()
        assertEquals(49408, tokenizer.vocabSize)

        // open_clip.tokenize("a photo of a cat") 标准结果:
        // <|startoftext|>=49406, a</w>=320, photo</w>=1125, of</w>=539, a</w>=320, cat</w>=2368, <|endoftext|>=49407
        val encoded = tokenizer.encode("a photo of a cat")
        assertEquals(77, encoded.size)
        assertArrayEquals(
            longArrayOf(49406L, 320L, 1125L, 539L, 320L, 2368L, 49407L),
            encoded.copyOfRange(0, 7),
        )
        // 尾部必须补 0（open_clip 文本编码器靠 argmax 找 49407）
        assertTrue(encoded.copyOfRange(7, 77).all { it == 0L })
    }

    @Test
    fun `encodes dual-domain photography and anime prompts to exact word-end tokens`() {
        val tokenizer = loadRealTokenizer()

        // sunset</w>=3424, beach</w>=2117, anime</w>=6469
        val sunset = tokenizer.encode("  SUNSET   beach  ")
        assertArrayEquals(
            longArrayOf(49406L, 3424L, 2117L, 49407L),
            sunset.copyOfRange(0, 4),
        )

        val anime = tokenizer.encode("anime")
        assertArrayEquals(
            longArrayOf(49406L, 6469L, 49407L),
            anime.copyOfRange(0, 3),
        )
    }

    @Test
    fun `truncates long prompts to 77 tokens ending with EOT`() {
        val tokenizer = loadRealTokenizer()
        val longText = (1..120).joinToString(" ") { "sunset" }
        val encoded = tokenizer.encode(longText)
        assertEquals(77, encoded.size)
        assertEquals(49406L, encoded[0])
        assertEquals(3424L, encoded[1])
        assertEquals(49407L, encoded[76])
    }

    @Test
    fun `blank text produces SOT followed immediately by EOT and zero padding`() {
        val tokenizer = loadRealTokenizer()
        val encoded = tokenizer.encode("   \n\t  ")
        assertEquals(49406L, encoded[0])
        assertEquals(49407L, encoded[1])
        assertTrue(encoded.copyOfRange(2, 77).all { it == 0L })
    }
}
