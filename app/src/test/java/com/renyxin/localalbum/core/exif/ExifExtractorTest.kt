package com.renyxin.localalbum.core.exif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExifExtractorTest {

    @Test
    fun `formatExifInfo includes filename and filesize`() {
        val info = ExifExtractor.ExifInfo(
            fileName = "test.jpg",
            fileSize = 1048576L,
        )
        val formatted = ExifExtractor.formatExifInfo(info)
        val labels = formatted.map { it.first }
        assertTrue("文件名" in labels)
        assertTrue("文件大小" in labels)
        val fileSizePair = formatted.find { it.first == "文件大小" }
        assertNotNull(fileSizePair)
        assertEquals("1.00 MB", fileSizePair!!.second)
    }

    @Test
    fun `formatExifInfo includes camera info when present`() {
        val info = ExifExtractor.ExifInfo(
            fileName = "photo.jpg",
            fileSize = 2048L,
            make = "Canon",
            model = "EOS R5",
            aperture = "2.8",
            focalLength = "50",
            iso = "100",
        )
        val formatted = ExifExtractor.formatExifInfo(info)
        val map = formatted.toMap()
        assertEquals("Canon", map["设备品牌"])
        assertEquals("EOS R5", map["设备型号"])
        assertEquals("f/2.8", map["光圈"])
        assertEquals("50mm", map["焦距"])
        assertEquals("100", map["ISO"])
    }

    @Test
    fun `formatExifInfo includes resolution when width and height present`() {
        val info = ExifExtractor.ExifInfo(
            fileName = "photo.jpg",
            fileSize = 1024L,
            imageWidth = 4000,
            imageHeight = 3000,
        )
        val formatted = ExifExtractor.formatExifInfo(info)
        val map = formatted.toMap()
        assertEquals("4000x3000", map["分辨率"])
    }

    @Test
    fun `formatExifInfo omits null fields`() {
        val info = ExifExtractor.ExifInfo(
            fileName = "photo.jpg",
            fileSize = 512L,
            make = null,
            model = null,
        )
        val formatted = ExifExtractor.formatExifInfo(info)
        val labels = formatted.map { it.first }
        assertTrue("设备品牌" !in labels)
        assertTrue("设备型号" !in labels)
    }

    @Test
    fun `formatFileSize handles various sizes`() {
        val info1 = ExifExtractor.ExifInfo(fileName = "a.jpg", fileSize = 500L)
        val info2 = ExifExtractor.ExifInfo(fileName = "b.jpg", fileSize = 2048L)
        val info3 = ExifExtractor.ExifInfo(fileName = "c.jpg", fileSize = 1048576L)
        val info4 = ExifExtractor.ExifInfo(fileName = "d.jpg", fileSize = 1073741824L)

        assertEquals("500 B", ExifExtractor.formatExifInfo(info1).find { it.first == "文件大小" }!!.second)
        assertEquals("2.0 KB", ExifExtractor.formatExifInfo(info2).find { it.first == "文件大小" }!!.second)
        assertEquals("1.00 MB", ExifExtractor.formatExifInfo(info3).find { it.first == "文件大小" }!!.second)
        assertEquals("1.00 GB", ExifExtractor.formatExifInfo(info4).find { it.first == "文件大小" }!!.second)
    }

    @Test
    fun `formatGpsCoordinate applies N S E W hemisphere signs and avoids negative zero`() {
        // North / East positive
        assertEquals("35.68950", ExifExtractor.formatGpsCoordinate("35/1,41/1,2220/100", "N", "S"))
        assertEquals("139.69170", ExifExtractor.formatGpsCoordinate("139/1,41/1,3012/100", "E", "W"))

        // South / West negative
        assertEquals("-33.86882", ExifExtractor.formatGpsCoordinate("33/1,52/1,775/100", "S", "S"))
        assertEquals("-74.00597", ExifExtractor.formatGpsCoordinate("74/1,0/1,2149/100", "W", "W"))

        // Case/whitespace tolerance & no double-negation
        assertEquals("-33.86882", ExifExtractor.formatGpsCoordinate("33/1,52/1,775/100", " s ", "S"))
        assertEquals("-74.00597", ExifExtractor.formatGpsCoordinate("74/1,0/1,2149/100", "w", "W"))
        assertEquals("-33.50000", ExifExtractor.formatGpsCoordinate("-33/1,30/1,0/1", "S", "S"))

        // Negative zero degrees with missing ref preserves sign while pure zero stays 0.00000
        assertEquals("-0.50000", ExifExtractor.formatGpsCoordinate("-0/1,30/1,0/1", null, "S"))
        assertEquals("0.00000", ExifExtractor.formatGpsCoordinate("-0/1,0/1,0/1", null, "S"))

        // Zero coordinate never formats as -0.00000
        assertEquals("0.00000", ExifExtractor.formatGpsCoordinate("0/1,0/1,0/1", "S", "S"))

        // Malformed / zero-denominator / NaN / Infinity inputs do not crash
        assertEquals(null, ExifExtractor.rationalToDouble("1/0"))
        assertEquals(null, ExifExtractor.rationalToDouble("NaN"))
        assertEquals(null, ExifExtractor.rationalToDouble("Infinity"))
        assertEquals("bad", ExifExtractor.formatGpsCoordinate("bad", "S", "S"))
    }

    @Test
    fun `formatGpsAltitude respects below-sea-level ref and avoids negative zero`() {
        assertEquals("120 m", ExifExtractor.formatGpsAltitude("120/1", "0"))
        assertEquals("-430 m", ExifExtractor.formatGpsAltitude("430/1", "1"))
        assertEquals("0 m", ExifExtractor.formatGpsAltitude("0/1", "1"))
        assertEquals("-12.5 m", ExifExtractor.formatGpsAltitude("25/2", "1"))
    }

    @Test
    fun `formatting uses Locale US decimal separators even under comma-decimal default locale`() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("-33.86882", ExifExtractor.formatGpsCoordinate("33/1,52/1,775/100", "S", "S"))
            assertEquals("-12.5 m", ExifExtractor.formatGpsAltitude("25/2", "1"))
            val info = ExifExtractor.ExifInfo(fileName = "de.jpg", fileSize = 1_572_864L)
            assertEquals("1.50 MB", ExifExtractor.formatExifInfo(info).find { it.first == "文件大小" }!!.second)
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }
}
