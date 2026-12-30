package com.renyxin.localalbum.core.image

import android.app.Application
import android.graphics.Bitmap
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.thumbnail.SourceVersionCodec
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.core.thumbnail.ThumbnailSpec
import com.renyxin.localalbum.data.source.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RobustImageDecodeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `computeScaledTargetDimensions preserves aspect ratio within maxDim`() {
        assertEquals(1280 to 640, RobustImageDecode.computeScaledTargetDimensions(2560, 1280, 1280))
        assertEquals(640 to 1280, RobustImageDecode.computeScaledTargetDimensions(1280, 2560, 1280))
        assertEquals(400 to 300, RobustImageDecode.computeScaledTargetDimensions(400, 300, 1280))
    }

    @Test
    fun `decodeFile and decodeFd decode valid png, reach ImageDecoder fallback, and return null for missing file`() {
        val valid = tempFolder.newFile("sample.png")
        val bmp = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        FileOutputStream(valid).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()

        val decodedFile = RobustImageDecode.decodeFile(valid, 256)
        assertNotNull(decodedFile)
        assertEquals(Bitmap.Config.ARGB_8888, decodedFile!!.config)

        RandomAccessFile(valid, "r").use { raf ->
            val decodedFd = RobustImageDecode.decodeFd(raf, valid.absolutePath, 256)
            assertNotNull(decodedFd)
            // 确认 decodeFd 不会关闭调用方持有的 RandomAccessFile（后续物理签名校验仍需读取）
            assertTrue(raf.channel.isOpen)
        }

        // 非 BitmapFactory 原生格式字节：验证不会在 inJustDecodeBounds 处提前 return null，
        // 而是确实进入 ImageDecoder 兜底链（Robolectric ShadowImageDecoder 会返回位图实例）。
        val imageDecoderOnly = tempFolder.newFile("sample.avif").apply {
            writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        }
        assertNotNull(RobustImageDecode.decodeFile(imageDecoderOnly, 256))
        assertNotNull(RobustImageDecode.decodeFileWithExif(imageDecoderOnly, 256))
        assertNotNull(RobustImageDecode.decodeFileScaled(imageDecoderOnly, 256))
        RandomAccessFile(imageDecoderOnly, "r").use { raf ->
            assertNotNull(RobustImageDecode.decodeFd(raf, imageDecoderOnly.absolutePath, 256))
            assertTrue(raf.channel.isOpen)
        }

        val missing = File(tempFolder.root, "does_not_exist.avif")
        assertNull(RobustImageDecode.decodeFile(missing, 256))
        assertNull(RobustImageDecode.decodeFileScaled(missing, 256))
    }

    @Test
    fun `physicalSourceSignature accepts extensionless and avif files when mediaType matches`() {
        val mediaSource = MediaSource(RuntimeEnvironment.getApplication())
        val avif = tempFolder.newFile("photo.avif").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val extensionless = tempFolder.newFile("no_ext_image").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val video = tempFolder.newFile("clip.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

        assertNotNull(mediaSource.physicalSourceSignature(avif, MediaType.IMAGE))
        assertNotNull(mediaSource.physicalSourceSignature(extensionless, MediaType.IMAGE))
        assertNull(mediaSource.physicalSourceSignature(video, MediaType.IMAGE))
    }

    @Test
    fun `generateThumbnailResult classifies missing file as permanent failure`() {
        val context = RuntimeEnvironment.getApplication()
        val mediaSource = MediaSource(context)
        val missing = File(tempFolder.root, "missing.jpg")
        val identity = ThumbnailIdentity(
            canonicalPath = ThumbnailIdentity.canonicalizePath(missing.absolutePath),
            mediaType = MediaType.IMAGE.name,
            sourceVersion = SourceVersionCodec.encode(1000L, 128L, null),
            sizeClass = ThumbnailSpec.SIZE_GRID,
        )
        val result = mediaSource.generateThumbnailResult(
            file = missing,
            type = MediaType.IMAGE,
            identity = identity,
            taskId = 1L,
            leaseToken = "lease-1",
        )
        assertTrue(result is MediaSource.ThumbnailGenerationResult.Failure)
        val failure = result as MediaSource.ThumbnailGenerationResult.Failure
        assertEquals("source_missing", failure.code)
        assertTrue(failure.isPermanent)
    }

    @Test
    fun `powerOfTwoSampleForCover preserves shortest side at or above targetPx with pixel budget guard`() {
        // 4:3 photo (3000×4000): sample=8 -> 375×500 (short side 375 >= 256, never 16 -> 187×250!)
        assertEquals(8, RobustImageDecode.powerOfTwoSampleForCover(3000, 4000, 256))
        // 20:9 screenshot (1080×2400): sample=4 -> 270×600 (short side 270 >= 256, never 16 -> 67×150!)
        assertEquals(4, RobustImageDecode.powerOfTwoSampleForCover(1080, 2400, 256))
        // Long screenshot (1080×6000): sample=4 -> 270×1500 (short side 270 >= 256, never 32 -> 33×187!)
        assertEquals(4, RobustImageDecode.powerOfTwoSampleForCover(1080, 6000, 256))
        // Extreme strip (1080×80000): pixel budget guard raises sample to 8 so decoded pixels <= 4M
        val extremeSample = RobustImageDecode.powerOfTwoSampleForCover(1080, 80000, 256)
        assertEquals(8, extremeSample)
        assertTrue((1080L / extremeSample) * (80000L / extremeSample) <= 4_000_000L)
        // Small image never upsampled
        assertEquals(1, RobustImageDecode.powerOfTwoSampleForCover(200, 400, 256))
    }

    @Test
    fun `decodeFd cropSquare and decodeFileWithExifForCover keep short side at least targetPx on tall image`() {
        val tall = tempFolder.newFile("tall_screenshot.png")
        val bmp = Bitmap.createBitmap(540, 1200, Bitmap.Config.ARGB_8888)
        FileOutputStream(tall).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()

        RandomAccessFile(tall, "r").use { raf ->
            val cover = RobustImageDecode.decodeFd(raf, tall.absolutePath, 256, cropSquare = true)
            assertNotNull(cover)
            assertTrue(
                "Expected cover decode short side >= 256, got ${cover!!.width}x${cover.height}",
                minOf(cover.width, cover.height) >= 256,
            )
            cover.recycle()
        }

        val fileCover = RobustImageDecode.decodeFileWithExifForCover(tall, 256)
        assertNotNull(fileCover)
        assertTrue(
            "Expected decodeFileWithExifForCover short side >= 256, got ${fileCover!!.width}x${fileCover.height}",
            minOf(fileCover.width, fileCover.height) >= 256,
        )
        fileCover.recycle()
    }
}
