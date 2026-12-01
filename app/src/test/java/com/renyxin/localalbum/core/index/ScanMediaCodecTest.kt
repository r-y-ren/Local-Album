package com.renyxin.localalbum.core.index

import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class ScanMediaCodecTest {
    @Test
    fun `round trip preserves scan metadata`() {
        val item = media("/a.jpg").copy(make = "Google", latitude = 31.2, orientation = 6)
        val decoded = ScanMediaCodec.decode(ScanMediaCodec.encode(item))
        // id 是由路径派生的非持久字段，其余扫描元数据必须无损。
        assertEquals(item.copy(id = decoded.id), decoded)
    }

    @Test
    fun `merge keeps MediaStore metadata but adopts filesystem physical version`() {
        val mediaStore = media("/same.jpg").copy(
            capturedAt = Instant.ofEpochMilli(100),
            modifiedAt = Instant.ofEpochMilli(1_787_037_277_000L),
            fileSize = 100,
            width = 4000,
        )
        val file = media("/same.jpg").copy(
            capturedAt = Instant.ofEpochMilli(200),
            modifiedAt = Instant.ofEpochMilli(1_787_037_277_145L),
            fileSize = 101,
            width = 10,
            make = "Canon",
            model = "R5",
            latitude = 12.3,
            orientation = 6,
        )

        val merged = ScanMediaCodec.merge(ScanMediaCodec.encode(mediaStore), ScanMediaCodec.encode(file))

        assertEquals(Instant.ofEpochMilli(100), merged.capturedAt)
        assertEquals(1_787_037_277_145L, merged.modifiedAt.toEpochMilli())
        assertEquals(101, merged.fileSize)
        assertEquals(4000, merged.width)
        assertEquals("Canon", merged.make)
        assertEquals("R5", merged.model)
        assertEquals(12.3, merged.latitude!!, 0.0)
        assertEquals(6, merged.orientation)
    }

    @Test
    fun `MediaStore-only merge keeps provider physical version`() {
        val mediaStore = media("/provider-only.jpg").copy(
            capturedAt = Instant.ofEpochMilli(1_787_037_100_000L),
            modifiedAt = Instant.ofEpochMilli(1_787_037_277_000L),
            fileSize = 100,
        )

        val merged = ScanMediaCodec.merge(ScanMediaCodec.encode(mediaStore), null)

        assertEquals(mediaStore.capturedAt, merged.capturedAt)
        assertEquals(mediaStore.modifiedAt, merged.modifiedAt)
        assertEquals(mediaStore.fileSize, merged.fileSize)
    }

    @Test
    fun `merge falls back to filesystem capturedAt when MediaStore capturedAt is epoch 0`() {
        val mediaStore = media("/missing-taken.jpg").copy(
            capturedAt = Instant.EPOCH,
            modifiedAt = Instant.ofEpochMilli(1_750_000_000_000L),
        )
        val file = media("/missing-taken.jpg").copy(
            capturedAt = Instant.ofEpochMilli(1_700_000_000_000L),
            modifiedAt = Instant.ofEpochMilli(1_750_000_000_500L),
        )

        val merged = ScanMediaCodec.merge(ScanMediaCodec.encode(mediaStore), ScanMediaCodec.encode(file))

        assertEquals(file.capturedAt, merged.capturedAt)
    }

    @Test
    fun `merge falls back to filesystem capturedAt when MediaStore capturedAt is negative`() {
        val mediaStore = media("/neg-taken.jpg").copy(
            capturedAt = Instant.ofEpochMilli(-1L),
            modifiedAt = Instant.ofEpochMilli(1_750_000_000_000L),
        )
        val file = media("/neg-taken.jpg").copy(
            capturedAt = Instant.ofEpochMilli(1_700_000_000_000L),
            modifiedAt = Instant.ofEpochMilli(1_750_000_000_500L),
        )

        val merged = ScanMediaCodec.merge(ScanMediaCodec.encode(mediaStore), ScanMediaCodec.encode(file))

        assertEquals(file.capturedAt, merged.capturedAt)
    }

    @Test
    fun `merge falls back to filesystem modifiedAt when both capturedAt values are epoch 0`() {
        val mediaStore = media("/both-zero.jpg").copy(
            capturedAt = Instant.EPOCH,
            modifiedAt = Instant.ofEpochMilli(1_705_000_000_000L),
        )
        val file = media("/both-zero.jpg").copy(
            capturedAt = Instant.EPOCH,
            modifiedAt = Instant.ofEpochMilli(1_710_000_000_000L),
        )

        val merged = ScanMediaCodec.merge(ScanMediaCodec.encode(mediaStore), ScanMediaCodec.encode(file))

        assertEquals(file.modifiedAt, merged.capturedAt)
    }

    @Test
    fun `MediaStore-only merge falls back to modifiedAt when capturedAt is epoch 0`() {
        val mediaStore = media("/ms-zero.jpg").copy(
            capturedAt = Instant.EPOCH,
            modifiedAt = Instant.ofEpochMilli(1_787_037_277_000L),
        )

        val merged = ScanMediaCodec.merge(ScanMediaCodec.encode(mediaStore), null)

        assertEquals(mediaStore.modifiedAt, merged.capturedAt)
    }

    @Test
    fun `FileSystem-only merge falls back to modifiedAt when capturedAt is epoch 0`() {
        val file = media("/fs-zero.jpg").copy(
            capturedAt = Instant.EPOCH,
            modifiedAt = Instant.ofEpochMilli(1_710_000_000_000L),
        )

        val merged = ScanMediaCodec.merge(null, ScanMediaCodec.encode(file))

        assertEquals(file.modifiedAt, merged.capturedAt)
    }

    @Test
    fun `merge fills zero width height duration and blank mimeType from filesystem while keeping non-zero MediaStore values`() {
        val mediaStore = media("/video.mp4").copy(
            type = MediaType.VIDEO,
            capturedAt = Instant.ofEpochMilli(1_720_000_000_000L),
            width = 0,
            height = 0,
            durationMs = 0L,
            mimeType = "",
        )
        val file = media("/video.mp4").copy(
            type = MediaType.VIDEO,
            capturedAt = Instant.ofEpochMilli(1_720_000_000_000L),
            width = 1920,
            height = 1080,
            durationMs = 15_400L,
            mimeType = "video/mp4",
        )

        val merged = ScanMediaCodec.merge(ScanMediaCodec.encode(mediaStore), ScanMediaCodec.encode(file))

        assertEquals(1920, merged.width)
        assertEquals(1080, merged.height)
        assertEquals(15_400L, merged.durationMs)
        assertEquals("video/mp4", merged.mimeType)

        val msPopulated = mediaStore.copy(width = 3840, height = 2160, durationMs = 20_000L, mimeType = "video/quicktime")
        val mergedKept = ScanMediaCodec.merge(ScanMediaCodec.encode(msPopulated), ScanMediaCodec.encode(file))
        assertEquals(3840, mergedKept.width)
        assertEquals(2160, mergedKept.height)
        assertEquals(20_000L, mergedKept.durationMs)
        assertEquals("video/quicktime", mergedKept.mimeType)
    }

    private fun media(path: String) = MediaItem(
        id = "id",
        filePath = path,
        fileName = path.substringAfterLast('/'),
        type = MediaType.IMAGE,
        capturedAt = Instant.EPOCH,
        modifiedAt = Instant.ofEpochMilli(10),
        fileSize = 100,
        width = 100,
        height = 80,
        mimeType = "image/jpeg",
    )
}
