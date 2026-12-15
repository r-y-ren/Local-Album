package com.renyxin.localalbum.core.recommendation

import com.renyxin.localalbum.core.model.Album
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

class RecommendationEngineTest {

    private val fixedNow = Instant.parse("2026-07-01T00:00:00Z")
    private val fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC)

    @Test
    fun `large album returns at least one recommendation`() = runBlocking {
        val media = (0 until 700).map { index ->
            MediaItem(
                id = "$index",
                filePath = "/dcim/camera/$index.jpg",
                fileName = "$index.jpg",
                type = if (index % 20 == 0) MediaType.VIDEO else MediaType.IMAGE,
                capturedAt = fixedNow.minus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = fixedNow.minus(index.toLong(), ChronoUnit.HOURS),
            )
        }

        val album = Album(
            id = "a1",
            name = "Camera",
            directoryPath = "/dcim/camera",
            mediaItems = media,
        )

        val output = RecommendationEngine(clock = fixedClock).generate(listOf(album), maxResults = 5)

        assertTrue(output.isNotEmpty())
        assertTrue(output.first().mediaItems.isNotEmpty())
    }

    @Test
    fun `recommendations are deterministic - no random factor`() = runBlocking {
        val media = (0 until 50).map { index ->
            MediaItem(
                id = "$index",
                filePath = "/dcim/camera/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                modifiedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                qualityScore = 0.5f,
            )
        }
        val album = Album(
            id = "a1",
            name = "Camera",
            directoryPath = "/dcim/camera",
            mediaItems = media,
        )
        val engine = RecommendationEngine(clock = fixedClock)

        val firstRun = engine.generate(listOf(album), maxResults = 5)
        val secondRun = engine.generate(listOf(album), maxResults = 5)

        // 两次运行结果完全一致（确定性）
        assertEquals(firstRun.map { it.score }, secondRun.map { it.score })
        assertEquals(firstRun.map { it.albumId }, secondRun.map { it.albumId })
    }

    @Test
    fun `higher quality score yields higher recommendation score`() = runBlocking {
        val baseTime = fixedNow.minus(10, ChronoUnit.DAYS)
        val lowQualityMedia = (0 until 10).map { index ->
            MediaItem(
                id = "low-$index",
                filePath = "/dcim/low/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                qualityScore = 0.1f,
            )
        }
        val highQualityMedia = (0 until 10).map { index ->
            MediaItem(
                id = "high-$index",
                filePath = "/dcim/high/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                qualityScore = 0.9f,
            )
        }
        val lowAlbum = Album(
            id = "low",
            name = "LowQuality",
            directoryPath = "/dcim/low",
            mediaItems = lowQualityMedia,
        )
        val highAlbum = Album(
            id = "high",
            name = "HighQuality",
            directoryPath = "/dcim/high",
            mediaItems = highQualityMedia,
        )
        val engine = RecommendationEngine(clock = fixedClock)

        val output = engine.generate(listOf(lowAlbum, highAlbum), maxResults = 10)

        // 高质量相册的推荐评分应高于低质量相册
        val highScore = output.filter { it.albumId == "high" }.maxOfOrNull { it.score } ?: 0.0
        val lowScore = output.filter { it.albumId == "low" }.maxOfOrNull { it.score } ?: 0.0
        assertTrue("高质量相册评分 ($highScore) 应高于低质量相册 ($lowScore)", highScore > lowScore)
    }

    @Test
    fun `cross-directory event aggregation produces event recommendations`() = runBlocking {
        // 两个不同目录，但时间和地点相近的照片 → 应聚合为事件
        val baseTime = fixedNow.minus(5, ChronoUnit.DAYS)
        val album1Media = (0 until 5).map { index ->
            MediaItem(
                id = "a1-$index",
                filePath = "/dcim/camera1/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                latitude = 39.9,
                longitude = 116.4,
            )
        }
        val album2Media = (0 until 5).map { index ->
            MediaItem(
                id = "a2-$index",
                filePath = "/dcim/camera2/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                latitude = 39.91,
                longitude = 116.41,
            )
        }
        val album1 = Album(id = "a1", name = "Camera1", directoryPath = "/dcim/camera1", mediaItems = album1Media)
        val album2 = Album(id = "a2", name = "Camera2", directoryPath = "/dcim/camera2", mediaItems = album2Media)

        val engine = RecommendationEngine(clock = fixedClock)
        val output = engine.generate(listOf(album1, album2), maxResults = 20)

        // 应存在跨目录事件推荐
        val eventRecs = output.filter { it.albumId.startsWith("event-") }
        assertTrue("应产生跨目录事件推荐", eventRecs.isNotEmpty())
        // 事件推荐应包含来自两个目录的照片
        val eventPaths = eventRecs.flatMap { it.mediaItems.map { item -> item.filePath } }
        assertTrue("事件应包含 camera1 的照片", eventPaths.any { it.contains("camera1") })
        assertTrue("事件应包含 camera2 的照片", eventPaths.any { it.contains("camera2") })
    }

    // ---- Phase 5 新增测试 ----

    @Test
    fun `Phase5 - favorite items boost recommendation score`() = runBlocking {
        val baseTime = fixedNow.minus(10, ChronoUnit.DAYS)
        val noFavoriteMedia = (0 until 10).map { index ->
            MediaItem(
                id = "nofav-$index",
                filePath = "/dcim/nofav/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                qualityScore = 0.5f,
                isFavorite = false,
            )
        }
        val withFavoriteMedia = (0 until 10).map { index ->
            MediaItem(
                id = "fav-$index",
                filePath = "/dcim/fav/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                qualityScore = 0.5f,
                isFavorite = true,
            )
        }
        val noFavAlbum = Album(id = "nofav", name = "NoFavorite", directoryPath = "/dcim/nofav", mediaItems = noFavoriteMedia)
        val favAlbum = Album(id = "fav", name = "WithFavorite", directoryPath = "/dcim/fav", mediaItems = withFavoriteMedia)

        val engine = RecommendationEngine(clock = fixedClock)
        val output = engine.generate(listOf(noFavAlbum, favAlbum), maxResults = 10)

        val favScore = output.filter { it.albumId == "fav" }.maxOfOrNull { it.score } ?: 0.0
        val noFavScore = output.filter { it.albumId == "nofav" }.maxOfOrNull { it.score } ?: 0.0
        assertTrue("含收藏的相册评分 ($favScore) 应高于无收藏 ($noFavScore)", favScore > noFavScore)
    }

    @Test
    fun `Phase5 - scene theme recommendations are generated`() = runBlocking {
        val media = (0 until 20).map { index ->
            MediaItem(
                id = "$index",
                filePath = "/dcim/camera/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                modifiedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                qualityScore = 0.7f,
                sceneType = "landscape",
            )
        }
        val album = Album(id = "a1", name = "Camera", directoryPath = "/dcim/camera", mediaItems = media)

        val engine = RecommendationEngine(clock = fixedClock)
        val output = engine.generateAll(listOf(album))

        val sceneRecs = output.filter { it.category == RecommendationCategory.SCENE_THEME }
        assertTrue("应产生场景主题推荐", sceneRecs.isNotEmpty())
        assertTrue("场景推荐名称应为风景精选", sceneRecs.any { it.albumName == "风景精选" })
    }

    @Test
    fun `Phase5 - event aggregation works without GPS`() = runBlocking {
        // 无 GPS 的照片，时间相近 → 应聚合为事件（不阻断）
        val baseTime = fixedNow.minus(5, ChronoUnit.DAYS)
        val album1Media = (0 until 5).map { index ->
            MediaItem(
                id = "a1-$index",
                filePath = "/dcim/camera1/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                // 无 latitude/longitude
            )
        }
        val album2Media = (0 until 5).map { index ->
            MediaItem(
                id = "a2-$index",
                filePath = "/dcim/camera2/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                modifiedAt = baseTime.plus(index.toLong(), ChronoUnit.HOURS),
                // 无 latitude/longitude
            )
        }
        val album1 = Album(id = "a1", name = "Camera1", directoryPath = "/dcim/camera1", mediaItems = album1Media)
        val album2 = Album(id = "a2", name = "Camera2", directoryPath = "/dcim/camera2", mediaItems = album2Media)

        val engine = RecommendationEngine(clock = fixedClock)
        val output = engine.generateAll(listOf(album1, album2))

        val eventRecs = output.filter { it.albumId.startsWith("event-") }
        assertTrue("无 GPS 时也应产生事件推荐", eventRecs.isNotEmpty())
    }

    @Test
    fun `Phase5 - recommendations have category labels`() = runBlocking {
        val media = (0 until 10).map { index ->
            MediaItem(
                id = "$index",
                filePath = "/dcim/camera/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                modifiedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                qualityScore = 0.5f,
            )
        }
        val album = Album(id = "a1", name = "Camera", directoryPath = "/dcim/camera", mediaItems = media)

        val engine = RecommendationEngine(clock = fixedClock)
        val output = engine.generateAll(listOf(album))

        assertTrue("推荐结果不应为空", output.isNotEmpty())
        assertTrue("应存在 WHOLE_ALBUM 类别", output.any { it.category == RecommendationCategory.WHOLE_ALBUM })
    }

    @Test
    fun `Phase5 - thumbnailPaths selects highest quality items`() = runBlocking {
        val media = (0 until 10).map { index ->
            MediaItem(
                id = "$index",
                filePath = "/dcim/camera/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                modifiedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                qualityScore = index * 0.1f, // 索引越大质量越高
            )
        }
        val album = Album(id = "a1", name = "Camera", directoryPath = "/dcim/camera", mediaItems = media)

        val engine = RecommendationEngine(clock = fixedClock)
        val output = engine.generate(listOf(album), maxResults = 1)

        assertTrue(output.isNotEmpty())
        val rec = output.first()
        // thumbnailPaths 应取质量最高的 4 张（索引 9,8,7,6）
        assertEquals(4, rec.thumbnailPaths.size)
        // 验证取的是高质量图片的路径
        assertTrue(rec.thumbnailPaths.any { it.contains("9") })
        assertTrue(rec.thumbnailPaths.any { it.contains("8") })
    }

    @Test
    fun `Phase5 - favoriteCount and avgQualityScore are populated`() = runBlocking {
        val media = (0 until 10).map { index ->
            MediaItem(
                id = "$index",
                filePath = "/dcim/camera/$index.jpg",
                fileName = "$index.jpg",
                type = MediaType.IMAGE,
                capturedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                modifiedAt = fixedNow.minus(index.toLong(), ChronoUnit.DAYS),
                qualityScore = 0.5f,
                isFavorite = index < 3, // 前 3 张收藏
            )
        }
        val album = Album(id = "a1", name = "Camera", directoryPath = "/dcim/camera", mediaItems = media)

        val engine = RecommendationEngine(clock = fixedClock)
        val output = engine.generate(listOf(album), maxResults = 1)

        assertTrue(output.isNotEmpty())
        val rec = output.first()
        assertEquals(3, rec.favoriteCount)
        assertTrue(rec.avgQualityScore > 0f)
    }

    @Test
    fun `GPS-less event grouping separates incompatible media domains`() = runBlocking {
        val baseTime = fixedNow.minus(4, ChronoUnit.DAYS)
        val mixed = listOf(
            MediaItem(
                id = "p1", filePath = "/dcim/p1.jpg", fileName = "p1.jpg", type = MediaType.IMAGE,
                capturedAt = baseTime, modifiedAt = baseTime, mediaDomain = "photo",
            ),
            MediaItem(
                id = "s1", filePath = "/dcim/s1.png", fileName = "s1.png", type = MediaType.IMAGE,
                capturedAt = baseTime.plus(10, ChronoUnit.MINUTES), modifiedAt = baseTime, mediaDomain = "screenshot",
            ),
            MediaItem(
                id = "p2", filePath = "/dcim/p2.jpg", fileName = "p2.jpg", type = MediaType.IMAGE,
                capturedAt = baseTime.plus(20, ChronoUnit.MINUTES), modifiedAt = baseTime, mediaDomain = "photo",
            ),
            MediaItem(
                id = "s2", filePath = "/dcim/s2.png", fileName = "s2.png", type = MediaType.IMAGE,
                capturedAt = baseTime.plus(30, ChronoUnit.MINUTES), modifiedAt = baseTime, mediaDomain = "screenshot",
            ),
        )
        val album = Album(id = "mixed", name = "Mixed", directoryPath = "/dcim", mediaItems = mixed)
        val output = RecommendationEngine(
            clock = fixedClock,
            largeAlbumThreshold = 50,
            largeAlbumSpanDays = 30,
        ).generateAll(listOf(album))
        val events = output.filter { it.category == RecommendationCategory.EVENT }
        // Alternating photo/screenshot breaks contiguous domain runs so neither reaches 3 items
        assertTrue("Incompatible domains must not merge into a single event", events.isEmpty())
    }

    @Test
    fun `external library windowRecommendations matches dense burst across days`() = runBlocking {
        // 40 sparse days (1/day) + 7 dense days (10/day) in external volume
        val items = mutableListOf<MediaItem>()
        for (d in 0 until 40) {
            val t = fixedNow.minus((d + 20).toLong(), ChronoUnit.DAYS)
            items += MediaItem(
                id = "sparse-$d",
                filePath = "ext://nas-1/sparse/$d.jpg",
                fileName = "$d.jpg",
                type = MediaType.IMAGE,
                capturedAt = t,
                modifiedAt = t,
                qualityScore = 0.5f,
            )
        }
        for (d in 0 until 7) {
            for (k in 0 until 10) {
                val t = fixedNow.minus(d.toLong(), ChronoUnit.DAYS).plus((k + 60).toLong(), ChronoUnit.SECONDS)
                items += MediaItem(
                    id = "dense-$d-$k",
                    filePath = "ext://nas-1/trip/img_${d}_$k.jpg",
                    fileName = "img_${d}_$k.jpg",
                    type = MediaType.IMAGE,
                    capturedAt = t,
                    modifiedAt = t,
                    qualityScore = 0.8f,
                )
            }
        }
        val album = Album(
            id = "ext-nas-1",
            name = "Trip",
            directoryPath = "ext://nas-1/trip",
            mediaItems = items,
        )
        val output = RecommendationEngine(
            clock = fixedClock,
            largeAlbumThreshold = 50,
            largeAlbumSpanDays = 30,
        ).generateAll(listOf(album))
        assertTrue(
            "External album dense burst should produce TIME_WINDOW recommendations",
            output.any { it.category == RecommendationCategory.TIME_WINDOW && it.mediaItems.size == 70 },
        )
    }
}
