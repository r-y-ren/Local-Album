package com.renyxin.localalbum.core.pipeline

import android.content.Context
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferences
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime
import com.renyxin.localalbum.core.analysis.OcrAnalysisScope
import com.renyxin.localalbum.core.concurrent.ThermalThrottlePauseException
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.pipeline.stages.FaceStage
import com.renyxin.localalbum.core.pipeline.stages.OcrStage
import com.renyxin.localalbum.core.pipeline.stages.SemanticStage
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotSceneProvider
import com.renyxin.localalbum.core.search.EmbeddingCodec
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import com.renyxin.localalbum.core.thumbnail.SourceVersionCodec
import com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.ThumbnailCacheDao
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailCacheEntryEntity
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.SettingsRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito
import java.io.File
import java.nio.file.Files

class BugbotRegressionTest {

    @After
    fun tearDown() {
        AnalysisBitmapResolver.resetForTest()
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences())
    }

    @Test
    fun `FaceStage preserves existing faces and clusters for skipped non-photo domains`(): Unit = runBlocking {
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences(skipNonPhotoFaceDetection = true))

        val tempDir = Files.createTempDirectory("face_stage_test").toFile()
        try {
            val mediaDao = Mockito.mock(MediaDao::class.java)
            val faceDao = Mockito.mock(FaceDao::class.java)
            val faceClusterDao = Mockito.mock(FaceClusterDao::class.java)

            val photoPath = File(tempDir, "real_photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
            val illustPath = File(tempDir, "anime_art.png").apply { writeBytes(byteArrayOf(4, 5, 6)) }.absolutePath
            val shotPath = File(tempDir, "screenshot_1.png").apply { writeBytes(byteArrayOf(7, 8, 9)) }.absolutePath

            Mockito.`when`(mediaDao.getFileDomainInfos(listOf(photoPath, illustPath, shotPath))).thenReturn(
                listOf(
                    MediaDao.FileDomainInfo(photoPath, mediaDomain = "photo", sceneType = "portrait", aiLabels = null),
                    MediaDao.FileDomainInfo(illustPath, mediaDomain = "illustration", sceneType = "anime", aiLabels = null),
                    MediaDao.FileDomainInfo(shotPath, mediaDomain = "screenshot", sceneType = "screenshot", aiLabels = null),
                ),
            )

            val detectedWithSourceFiles = mutableListOf<String>()
            var legacyDetectFacesCalled = false
            val provider = object : FaceProvider {
                override val providerId = "test:face"
                override val displayName = "Test Face"
                override val embeddingDim = 4
                override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> {
                    legacyDetectFacesCalled = true
                    return emptyList()
                }
                override suspend fun detectFacesWithSource(file: File): FaceProvider.DetectionWithSource {
                    detectedWithSourceFiles += file.absolutePath
                    return FaceProvider.DetectionWithSource(emptyList(), null)
                }
                override suspend fun release() = Unit
            }

            val stage = FaceStage(provider, mediaDao, faceDao, faceClusterDao)
            val result = stage.executeEnhanced(listOf(photoPath, illustPath, shotPath)) { _, _, _, _ -> }

            assertEquals(3, result.successCount)
            assertEquals(0, result.failedCount)
            assertEquals("2", result.extra["skippedNonPhoto"])
            assertEquals(listOf(photoPath), detectedWithSourceFiles)
            assertTrue("FaceStage 应优先走 detectFacesWithSource 以复用源图", !legacyDetectFacesCalled)

            // 只清理实际重新检测的 photoPath，绝不删除被跳过图片的旧人脸和聚类 ID
            Mockito.verify(faceDao).deleteByFilePaths(listOf(photoPath))
            Mockito.verify(mediaDao).clearFaceClusterId(listOf(photoPath))
            Mockito.verify(faceDao, Mockito.never()).deleteByFilePaths(listOf(photoPath, illustPath, shotPath))
            Mockito.verify(mediaDao, Mockito.never()).clearFaceClusterId(listOf(photoPath, illustPath, shotPath))
            Unit
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `AnalysisBitmapResolver never falls back to cropped SIZE_GRID for still photos unless explicitly allowed`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("resolver_test").toFile()
        try {
            val original = File(tempDir, "wide_group.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val gridThumb = File(tempDir, "grid_256.webp").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }

            val mediaDao = Mockito.mock(MediaDao::class.java)
            val cacheDao = Mockito.mock(ThumbnailCacheDao::class.java)

            val entity = MediaEntity(
                filePath = original.absolutePath,
                fileName = original.name,
                mediaType = MediaType.IMAGE,
                capturedAtMs = 1000L,
                modifiedAtMs = 2000L,
                parentPath = tempDir.absolutePath,
                fileSize = 4L,
                thumbnailPath = gridThumb.absolutePath,
            )
            val sourceVersion = SourceVersionCodec.encode(entity.modifiedAtMs, entity.fileSize, entity.fingerprintHead)
            Mockito.`when`(mediaDao.getByFilePathLight(original.absolutePath)).thenReturn(entity)
            Mockito.`when`(
                cacheDao.getReady(
                    filePath = original.absolutePath,
                    sizeClass = ThumbnailIdentity.SIZE_PREVIEW,
                    sourceVersion = sourceVersion,
                    mediaType = ThumbnailIdentity.MEDIA_IMAGE,
                ),
            ).thenReturn(null)
            Mockito.`when`(
                cacheDao.getReady(
                    filePath = original.absolutePath,
                    sizeClass = ThumbnailIdentity.SIZE_GRID,
                    sourceVersion = sourceVersion,
                    mediaType = ThumbnailIdentity.MEDIA_IMAGE,
                ),
            ).thenReturn(
                ThumbnailCacheEntryEntity(
                    filePath = original.absolutePath,
                    mediaType = ThumbnailIdentity.MEDIA_IMAGE,
                    sourceVersion = sourceVersion,
                    sizeClass = ThumbnailIdentity.SIZE_GRID,
                    formatVersion = ThumbnailIdentity.CURRENT_FORMAT_VERSION,
                    path = gridThumb.absolutePath,
                    byteSize = 4L,
                    lastAccessAt = 1L,
                    createdAt = 1L,
                    state = ThumbnailCacheEntryEntity.STATE_READY,
                    leaseUntil = 0L,
                    deleteAttemptCount = 0,
                ),
            )

            AnalysisBitmapResolver.initialize(mediaDao, cacheDao)

            // 默认 allowCroppedGridFallback=false 时，即使 allowVideoPoster=true 也绝不能降级到 256px 居中裁剪图
            val resolvedForFace = AnalysisBitmapResolver.resolveReadableImageFile(
                originalFile = original,
                minAcceptableDim = 512,
                allowVideoPoster = true,
            )
            assertEquals(original.absolutePath, resolvedForFace.absolutePath)

            // 即使 minAcceptableDim <= 256，未显式允许裁剪回退也不走 SIZE_GRID
            val resolvedWithoutFlag = AnalysisBitmapResolver.resolveReadableImageFile(
                originalFile = original,
                minAcceptableDim = 256,
                allowVideoPoster = true,
                allowCroppedGridFallback = false,
            )
            assertEquals(original.absolutePath, resolvedWithoutFlag.absolutePath)

            // 仅当显式声明 allowCroppedGridFallback=true 且 minAcceptableDim<=256（如 224 中心裁剪 B-16）才复用 SIZE_GRID
            val resolvedForB16 = AnalysisBitmapResolver.resolveReadableImageFile(
                originalFile = original,
                minAcceptableDim = 256,
                allowVideoPoster = true,
                allowCroppedGridFallback = true,
            )
            assertEquals(gridThumb.absolutePath, resolvedForB16.absolutePath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ClipZeroShotSceneProvider rejects embeddings from a different vector space and falls back`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("clip_space_test").toFile()
        try {
            val photo = File(tempDir, "portrait.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val context = Mockito.mock(Context::class.java)
            Mockito.`when`(context.filesDir).thenReturn(tempDir)

            val semanticProvider = object : SemanticEmbedProvider {
                override val providerId = "builtin:eva02_clip_b16"
                override val modelId = "eva02-clip-b16-224"
                override val modelVersion = 1
                override val displayName = "EVA02-B16"
                override val embeddingDim = 4
                override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray? = null
                override suspend fun embedText(query: String): FloatArray = floatArrayOf(1f, 0f, 0f, 0f)
                override suspend fun release() = Unit
            }
            val currentSpace = SemanticVectorSpace.from(semanticProvider)

            val embeddingDao = Mockito.mock(EmbeddingDao::class.java)
            // 当前空间无向量
            Mockito.`when`(embeddingDao.getByFilePathInSpace(photo.absolutePath, currentSpace.spaceId)).thenReturn(null)
            // 另一旧空间存在同维度（4 维）残留向量
            Mockito.`when`(embeddingDao.getByFilePath(photo.absolutePath)).thenReturn(
                MediaEmbedding(
                    filePath = photo.absolutePath,
                    embedding = "",
                    embeddingBlob = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)),
                    modelVersion = 1,
                    spaceId = "sem:other-legacy-model-space",
                    dimension = 4,
                ),
            )

            var fallbackCalled = false
            val fallbackScene = object : SceneProvider {
                override val providerId = "fallback:test"
                override val displayName = "Fallback"
                override val labels = listOf("people")
                override suspend fun classify(file: File): SceneProvider.SceneResult {
                    fallbackCalled = true
                    return SceneProvider.SceneResult(topLabel = "people", confidence = 0.9f)
                }
                override suspend fun release() = Unit
            }

            val provider = ClipZeroShotSceneProvider(
                context = context,
                semanticProviderFactory = { semanticProvider },
                embeddingDao = embeddingDao,
                fallbackProvider = fallbackScene,
            )

            val res = provider.classify(photo)
            assertTrue("当前空间无向量时必须降级至 fallbackProvider，绝不跨空间点积", fallbackCalled)
            assertEquals("people", res.topLabel)
            Mockito.verify(embeddingDao, Mockito.never()).getByFilePath(photo.absolutePath)
            Unit
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `OcrStage progress callback includes skipped files and matches total batch size`(): Unit = runBlocking {
        AiAnalysisPreferencesRuntime.update(
            AiAnalysisPreferences(ocrAnalysisScope = OcrAnalysisScope.DOCUMENTS_AND_SCREENSHOTS),
        )

        val tempDir = Files.createTempDirectory("ocr_stage_test").toFile()
        try {
            val mediaDao = Mockito.mock(MediaDao::class.java)
            val docPath = File(tempDir, "receipt.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
            val photo1 = File(tempDir, "sunset1.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }.absolutePath
            val photo2 = File(tempDir, "sunset2.jpg").apply { writeBytes(byteArrayOf(7, 8, 9)) }.absolutePath
            val allPaths = listOf(docPath, photo1, photo2)

            Mockito.`when`(mediaDao.getFileDomainInfos(allPaths)).thenReturn(
                listOf(
                    MediaDao.FileDomainInfo(docPath, mediaDomain = "document", sceneType = "document", aiLabels = null),
                    MediaDao.FileDomainInfo(photo1, mediaDomain = "photo", sceneType = "sunset", aiLabels = null),
                    MediaDao.FileDomainInfo(photo2, mediaDomain = "photo", sceneType = "beach", aiLabels = null),
                ),
            )

            val ocrProvider = object : OcrProvider {
                override val providerId = "test:ocr"
                override val displayName = "Test OCR"
                override suspend fun recognize(file: File): OcrProvider.OcrResult =
                    OcrProvider.OcrResult(fullText = "发票金额 100")
                override suspend fun release() = Unit
            }

            val reported = mutableListOf<Pair<Int, Int>>()
            val stage = OcrStage(ocrProvider, mediaDao)
            val result = stage.executeEnhanced(allPaths) { processed, total, _, _ ->
                reported += processed to total
            }

            assertEquals(3, result.successCount)
            assertEquals(0, result.failedCount)
            assertEquals("2", result.extra["skipped"])
            assertTrue("所有进度上报的分母都应为批次总数 3: $reported", reported.all { it.second == 3 })
            assertTrue("开始执行前应先上报跳过数 2/3: $reported", reported.firstOrNull() == (2 to 3))
            assertTrue("最终进度应包含跳过项达到 3/3: $reported", reported.any { it == (3 to 3) })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `FaceStage commits finished batch and preserves unprocessed batches on thermal pause`(): Unit = runBlocking {
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences(skipNonPhotoFaceDetection = false))

        val tempDir = Files.createTempDirectory("face_thermal_test").toFile()
        try {
            val batchSize = FaceStage.FACE_WRITE_BATCH_SIZE
            val allPaths = (0 until batchSize + 3).map { idx ->
                File(tempDir, "photo_%03d.jpg".format(idx)).apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
            }
            val batch1 = allPaths.take(batchSize)
            val batch2 = allPaths.drop(batchSize)

            val mediaDao = Mockito.mock(MediaDao::class.java)
            val faceDao = Mockito.mock(FaceDao::class.java)
            val faceClusterDao = Mockito.mock(FaceClusterDao::class.java)

            val deletedPaths = mutableListOf<String>()
            val clearedPaths = mutableListOf<String>()
            Mockito.doAnswer { inv ->
                @Suppress("UNCHECKED_CAST")
                deletedPaths += inv.getArgument<List<String>>(0)
                Unit
            }.`when`(faceDao).deleteByFilePaths(Mockito.anyList())
            Mockito.doAnswer { inv ->
                @Suppress("UNCHECKED_CAST")
                clearedPaths += inv.getArgument<List<String>>(0)
                Unit
            }.`when`(mediaDao).clearFaceClusterId(Mockito.anyList())

            val provider = object : FaceProvider {
                override val providerId = "test:face"
                override val displayName = "Test Face"
                override val embeddingDim = 4
                override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
                override suspend fun detectFacesWithSource(file: File): FaceProvider.DetectionWithSource {
                    if (file.absolutePath in batch2) {
                        throw ThermalThrottlePauseException(thermalStatus = 5, cooldownSeconds = 180L)
                    }
                    return FaceProvider.DetectionWithSource(emptyList(), null)
                }
                override suspend fun release() = Unit
            }

            val stage = FaceStage(provider, mediaDao, faceDao, faceClusterDao)
            var paused = false
            try {
                stage.executeEnhanced(allPaths) { _, _, _, _ -> }
                fail("温控暂停异常应透传给上层，而非吞掉")
            } catch (_: ThermalThrottlePauseException) {
                paused = true
            }

            assertTrue(paused)
            assertEquals("首批已检测完成的照片应落库替换", batch1, deletedPaths)
            assertEquals("首批已检测完成的照片应更新主表聚类字段", batch1, clearedPaths)
            assertTrue("温控中断的未处理批次绝不能清空旧人脸记录", batch2.none { it in deletedPaths })
            assertTrue("温控中断的未处理批次绝不能清空旧聚类 ID", batch2.none { it in clearedPaths })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `FaceStage does not wipe existing faces for individually failed files`(): Unit = runBlocking {
        AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences(skipNonPhotoFaceDetection = false))

        val tempDir = Files.createTempDirectory("face_fail_test").toFile()
        try {
            val goodPath = File(tempDir, "good.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
            val brokenPath = File(tempDir, "broken.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }.absolutePath

            val mediaDao = Mockito.mock(MediaDao::class.java)
            val faceDao = Mockito.mock(FaceDao::class.java)
            val faceClusterDao = Mockito.mock(FaceClusterDao::class.java)

            val provider = object : FaceProvider {
                override val providerId = "test:face"
                override val displayName = "Test Face"
                override val embeddingDim = 4
                override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> = emptyList()
                override suspend fun detectFacesWithSource(file: File): FaceProvider.DetectionWithSource {
                    if (file.absolutePath == brokenPath) error("corrupted_image")
                    return FaceProvider.DetectionWithSource(emptyList(), null)
                }
                override suspend fun release() = Unit
            }

            val stage = FaceStage(provider, mediaDao, faceDao, faceClusterDao)
            val result = stage.executeEnhanced(listOf(goodPath, brokenPath)) { _, _, _, _ -> }

            assertEquals(1, result.successCount)
            assertEquals(1, result.failedCount)
            assertEquals(setOf(brokenPath), result.failedPaths)
            Mockito.verify(faceDao).deleteByFilePaths(listOf(goodPath))
            Mockito.verify(mediaDao).clearFaceClusterId(listOf(goodPath))
            Mockito.verify(mediaDao).syncFtsRowsFromMainTable(listOf(goodPath))
            Mockito.verify(faceDao, Mockito.never()).deleteByFilePaths(listOf(goodPath, brokenPath))
            Unit
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `OcrStage shouldRunSmartOcr matches word boundaries without false substring hits`() {
        // 误伤回归用例：普通照片路径/常见标签绝不应触发智能 OCR
        assertFalse(OcrStage.shouldRunSmartOcr("/storage/emulated/0/Pictures/Scandinavia/IMG_001.jpg", "landscape"))
        assertFalse(OcrStage.shouldRunSmartOcr("/storage/emulated/0/DCIM/Camera/denoted_flower.jpg", "flower"))
        assertFalse(OcrStage.shouldRunSmartOcr("/storage/emulated/0/DCIM/Camera/another.jpg", "photo"))
        assertFalse(OcrStage.shouldRunSmartOcr("/storage/emulated/0/Pictures/RedmiNote12/IMG_001.jpg", "portrait"))
        assertFalse(OcrStage.shouldRunSmartOcr("/storage/emulated/0/DCIM/Note20/IMG_001.jpg", "portrait"))
        assertFalse(
            OcrStage.shouldRunSmartOcr(
                filePath = "/storage/emulated/0/DCIM/Camera/IMG_001.jpg",
                sceneType = "indoor",
                mediaDomain = "photo",
                aiLabels = "interior design, smooth texture, facebook",
            ),
        )

        // 正向用例：真实截图/扫描/笔记/文档/漫画路径与标签必须命中
        assertTrue(OcrStage.shouldRunSmartOcr("/storage/emulated/0/Pictures/Screenshots/Screenshot_20260501.png", null))
        assertTrue(OcrStage.shouldRunSmartOcr("/storage/emulated/0/Pictures/Screen_Shot/screen_shot_01.png", null))
        assertTrue(OcrStage.shouldRunSmartOcr("/storage/emulated/0/CamScanner/scan_001.jpg", null))
        assertTrue(OcrStage.shouldRunSmartOcr("/storage/emulated/0/Documents/scan002.jpg", null))
        assertTrue(OcrStage.shouldRunSmartOcr("/storage/emulated/0/Pictures/Notes/page_1.jpg", null))
        assertTrue(OcrStage.shouldRunSmartOcr("/storage/emulated/0/Pictures/Note/page_2.jpg", null))
        assertTrue(OcrStage.shouldRunSmartOcr("/storage/emulated/0/Pictures/截屏/123.png", null))
        assertTrue(
            OcrStage.shouldRunSmartOcr(
                filePath = "/storage/emulated/0/DCIM/Camera/IMG_002.jpg",
                sceneType = "street",
                mediaDomain = "photo",
                aiLabels = "street sign, neon text",
            ),
        )
    }

    @Test
    fun `SemanticStage persists CODEC_ID_SQ8 while keeping compatible vector spaceId`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("semantic_codec_test").toFile()
        try {
            val photoPath = File(tempDir, "sample.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
            val mediaDao = Mockito.mock(MediaDao::class.java)
            val embeddingDao = Mockito.mock(EmbeddingDao::class.java)

            val inserted = mutableListOf<MediaEmbedding>()
            Mockito.doAnswer { inv ->
                @Suppress("UNCHECKED_CAST")
                inserted += inv.getArgument<List<MediaEmbedding>>(0)
                Unit
            }.`when`(embeddingDao).insertEmbeddings(Mockito.anyList())

            val provider = object : SemanticEmbedProvider {
                override val providerId = "builtin:eva02_clip_b16"
                override val modelId = "eva02-clip-b16-224"
                override val modelVersion = 1
                override val displayName = "EVA02-B16"
                override val embeddingDim = 4
                override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray =
                    floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
                override suspend fun embedText(query: String): FloatArray = floatArrayOf(1f, 0f, 0f, 0f)
                override suspend fun release() = Unit
            }

            val stage = SemanticStage(provider, mediaDao, embeddingDao)
            val result = stage.executeEnhanced(listOf(photoPath)) { _, _, _, _ -> }

            assertEquals(1, result.successCount)
            assertEquals(1, inserted.size)
            val row = inserted.single()
            assertEquals(EmbeddingCodec.CODEC_ID_SQ8, row.codecId)
            assertEquals(SemanticVectorSpace.from(provider).spaceId, row.spaceId)
            assertTrue("落库 BLOB 应为自描述 SQ8 量化格式", EmbeddingCodec.isQuantized(row.embeddingBlob!!))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `AlbumRepository restoreFromTrash syncs FTS rows for restored paths`(): Unit = runBlocking {
        val settingsRepo = Mockito.mock(SettingsRepository::class.java)
        val mediaDao = Mockito.mock(MediaDao::class.java)
        Mockito.`when`(mediaDao.getDirectorySummaries()).thenReturn(emptyList())
        Mockito.`when`(mediaDao.getSceneTypeStats()).thenReturn(emptyList())
        Mockito.`when`(mediaDao.getCount()).thenReturn(0)
        Mockito.`when`(mediaDao.getFavoriteCount()).thenReturn(0)
        Mockito.`when`(mediaDao.getTrashedCount()).thenReturn(0)

        val repo = AlbumRepository(
            settingsRepository = settingsRepo,
            mediaDao = mediaDao,
        )
        val restored = listOf("/storage/emulated/0/DCIM/old_trashed.jpg")
        repo.restoreFromTrash(restored)

        Mockito.verify(mediaDao).restoreFromTrash(restored)
        Mockito.verify(mediaDao).syncFtsRowsFromMainTable(restored)
        Unit
    }
}
