package com.renyxin.localalbum.data.repo

import android.app.Application
import android.content.Context
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.analysis.FacePrototypePolicy
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.FaceClusterPrototypeEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class M3RepositoryAndSearchFixesTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var settingsRepo: SettingsRepository
    private val faceCodec = FaceClusterer()

    private val createdRepos = mutableListOf<AlbumRepository>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settingsRepo = Mockito.mock(SettingsRepository::class.java)
        Mockito.`when`(settingsRepo.state).thenReturn(
            kotlinx.coroutines.flow.flowOf(SettingsState(scanRoots = emptyList(), ignoreDirNames = emptyList())),
        )
    }

    @After
    fun tearDown() {
        createdRepos.forEach { it.dispose() }
        createdRepos.clear()
        db.close()
    }

    private fun newRepo(
        profile: KeywordSearchProfile = KeywordSearchProfile.FULL,
        ocrProviderFactory: (() -> OcrProvider?)? = null,
    ): AlbumRepository = AlbumRepository(
        mediaDao = db.mediaDao(),
        settingsRepository = settingsRepo,
        faceDao = db.faceDao(),
        embeddingDao = db.embeddingDao(),
        customAlbumDao = db.customAlbumDao(),
        userTagDao = db.userTagDao(),
        database = db,
        context = context,
        keywordSearchProfile = profile,
        ocrProviderFactory = ocrProviderFactory,
    ).also { createdRepos.add(it) }

    private fun sampleMedia(
        path: String,
        fileName: String = File(path).name,
        capturedAtMs: Long = 1_700_000_000_000L,
        isFavorite: Boolean = false,
        ocrText: String? = null,
        faceClusterId: String? = null,
    ): MediaEntity = MediaEntity(
        filePath = path,
        fileName = fileName,
        parentPath = File(path).parent ?: "/DCIM",
        mediaType = MediaType.IMAGE,
        capturedAtMs = capturedAtMs,
        modifiedAtMs = capturedAtMs,
        fileSize = 4096L,
        isFavorite = isFavorite,
        ocrText = ocrText,
        faceClusterId = faceClusterId,
    )

    private fun encodeFloats(vararg values: Float): String =
        faceCodec.serializeEmbedding(floatArrayOf(*values))

    private suspend fun loadAll(source: PagingSource<Int, MediaEntity>): List<MediaEntity> {
        val result = source.load(
            PagingSource.LoadParams.Refresh(
                key = null,
                loadSize = 50,
                placeholdersEnabled = false,
            ),
        )
        return (result as PagingSource.LoadResult.Page).data
    }

    private suspend fun searchPaths(repo: AlbumRepository, query: MediaSearchQuery): List<String> {
        val source = repo.createSearchPagingSource(query) ?: return emptyList()
        return loadAll(source).map { it.filePath }
    }

    @Test
    fun `real sqlite fts4 cjk search isolates ocrText on lite profile while keeping fileName hits and multi-word AND`() = runBlocking {
        val ocrOnly = sampleMedia("/DCIM/IMG_2026.jpg", fileName = "IMG_2026.jpg", ocrText = "上海外滩门票")
        val fileNameHit = sampleMedia("/DCIM/上海外滩夜景_2026.jpg", fileName = "上海外滩夜景_2026.jpg", ocrText = null)
        val nonAdjacent = sampleMedia("/DCIM/上海夜景外滩_2025.jpg", fileName = "上海夜景外滩_2025.jpg", ocrText = null)
        db.mediaDao().insertAll(listOf(ocrOnly, fileNameHit, nonAdjacent))
        db.mediaDao().rebuildFtsRowsFromEntities(listOf(ocrOnly, fileNameHit, nonAdjacent))

        val fullRepo = newRepo(profile = KeywordSearchProfile.FULL)
        val liteRepo = newRepo(profile = KeywordSearchProfile.LITE)

        val fullHits = searchPaths(fullRepo, MediaSearchQuery(text = "上海外滩"))
        val liteHits = searchPaths(liteRepo, MediaSearchQuery(text = "上海外滩"))

        assertEquals(setOf(ocrOnly.filePath, fileNameHit.filePath), fullHits.toSet())
        assertEquals(listOf(fileNameHit.filePath), liteHits)

        // 2-char CJK bigram also isolates ocrText on Lite
        assertEquals(listOf(ocrOnly.filePath), searchPaths(fullRepo, MediaSearchQuery(text = "门票")))
        assertTrue(searchPaths(liteRepo, MediaSearchQuery(text = "门票")).isEmpty())

        // Multi-word AND across CJK + ASCII works on real Android SQLite without parentheses
        assertEquals(setOf(ocrOnly.filePath, fileNameHit.filePath), searchPaths(fullRepo, MediaSearchQuery(text = "上海外滩 2026")).toSet())
        assertEquals(listOf(fileNameHit.filePath), searchPaths(liteRepo, MediaSearchQuery(text = "上海外滩 2026")))
        assertTrue(searchPaths(fullRepo, MediaSearchQuery(text = "上海外滩 2025")).isEmpty())

        fullRepo.dispose()
        liteRepo.dispose()
    }

    @Test
    fun `tagKeyword supports multi-word symbol and escapes LIKE wildcards without overmatching`() = runBlocking {
        val pTrip = sampleMedia("/DCIM/trip.jpg", capturedAtMs = 3000L)
        val pStar = sampleMedia("/DCIM/star.jpg", capturedAtMs = 2000L)
        val pPercent = sampleMedia("/DCIM/sale.jpg", capturedAtMs = 1000L)
        db.mediaDao().insertAll(listOf(pTrip, pStar, pPercent))
        db.mediaDao().rebuildFtsRowsFromEntities(listOf(pTrip, pStar, pPercent))

        val repo = newRepo()
        val tripTagId = repo.createOrGetUserTag("my trip")!!.tagId
        val starTagId = repo.createOrGetUserTag("⭐")!!.tagId
        val saleTagId = repo.createOrGetUserTag("100%_sale")!!.tagId
        repo.applyBatchTagChanges(listOf(pTrip.filePath), addedTagIds = setOf(tripTagId), removedTagIds = emptySet())
        repo.applyBatchTagChanges(listOf(pStar.filePath), addedTagIds = setOf(starTagId), removedTagIds = emptySet())
        repo.applyBatchTagChanges(listOf(pPercent.filePath), addedTagIds = setOf(saleTagId), removedTagIds = emptySet())

        assertEquals(listOf(pTrip.filePath), searchPaths(repo, MediaSearchQuery(text = "my trip")))
        assertEquals(listOf(pStar.filePath), searchPaths(repo, MediaSearchQuery(text = "⭐")))
        assertEquals(listOf(pPercent.filePath), searchPaths(repo, MediaSearchQuery(text = "%")))
        assertEquals(listOf(pPercent.filePath), searchPaths(repo, MediaSearchQuery(text = "_")))

        repo.dispose()
    }

    @Test
    fun `customAlbumTree deduplicates subtree counts and moveMediaBetweenCustomAlbums lifts sub-album items to parent`() = runBlocking {
        val p1 = sampleMedia("/DCIM/p1.jpg", capturedAtMs = 2000L)
        val p2 = sampleMedia("/DCIM/p2.jpg", capturedAtMs = 1000L)
        db.mediaDao().insertAll(listOf(p1, p2))

        val repo = newRepo()
        val travelId = repo.createCustomAlbum("旅行")!!
        val japanId = repo.createCustomAlbum("日本", parentId = travelId)!!

        // p1 同时属于父相册和子相册，p2 只属于子相册；父相册去重总数应为 2（非 3）
        repo.addMediaToCustomAlbum(travelId, listOf(p1.filePath))
        repo.addMediaToCustomAlbum(japanId, listOf(p1.filePath, p2.filePath))

        val tree = repo.customAlbumTree.first { it.isNotEmpty() && it.first().totalMediaCount > 0 }
        val travelNode = tree.first { it.albumId == travelId }
        assertEquals(1, travelNode.directMediaCount)
        assertEquals(2, travelNode.totalMediaCount)
        assertEquals(2, travelNode.children.first { it.albumId == japanId }.directMediaCount)

        // 将子相册的 p2 提升到父相册直属（from == to && includeSubAlbums = true）
        repo.moveMediaBetweenCustomAlbums(
            fromAlbumId = travelId,
            toAlbumId = travelId,
            filePaths = listOf(p2.filePath),
            includeSubAlbums = true,
        )

        val directTravel = loadAll(db.customAlbumDao().mediaPagingSourceForAlbums(listOf(travelId), null))
            .map { it.filePath }.toSet()
        val directJapan = loadAll(db.customAlbumDao().mediaPagingSourceForAlbums(listOf(japanId), null))
            .map { it.filePath }.toSet()

        assertEquals(setOf(p1.filePath, p2.filePath), directTravel)
        assertEquals(setOf(p1.filePath), directJapan)

        repo.dispose()
    }

    @Test
    fun `face cluster hide syncs FTS and merge preserves group photo third-person cluster inherits legacy name and migrates prototypes`() = runBlocking {
        val pSource = sampleMedia("/DCIM/src.jpg", faceClusterId = "cluster_src")
        val pGroup = sampleMedia("/DCIM/group.jpg", faceClusterId = "cluster_third")
        val pTarget = sampleMedia("/DCIM/dst.jpg", faceClusterId = "cluster_dst")
        db.mediaDao().insertAll(listOf(pSource, pGroup, pTarget))

        val gen = db.faceClusterDao().ensureActiveGeneration(now = 100L)
        db.faceDao().insertFaces(
            listOf(
                FaceEntity(
                    filePath = pSource.filePath,
                    boxLeft = 0f, boxTop = 0f, boxRight = 0.4f, boxBottom = 0.4f,
                    embedding = encodeFloats(1f, 0f, 0f, 0f),
                    clusterId = "cluster_src",
                    personName = "Alice",
                ),
                FaceEntity(
                    filePath = pGroup.filePath,
                    boxLeft = 0f, boxTop = 0f, boxRight = 0.3f, boxBottom = 0.3f,
                    embedding = encodeFloats(0.99f, 0.01f, 0f, 0f),
                    clusterId = "cluster_src",
                    personName = "Alice",
                ),
                FaceEntity(
                    filePath = pGroup.filePath,
                    boxLeft = 0.5f, boxTop = 0f, boxRight = 0.9f, boxBottom = 0.5f,
                    embedding = encodeFloats(0f, 1f, 0f, 0f),
                    clusterId = "cluster_third",
                    personName = "Charlie",
                ),
                FaceEntity(
                    filePath = pTarget.filePath,
                    boxLeft = 0f, boxTop = 0f, boxRight = 0.4f, boxBottom = 0.4f,
                    embedding = encodeFloats(0.98f, 0.02f, 0f, 0f),
                    clusterId = "cluster_dst",
                    personName = null,
                ),
            ),
        )
        db.faceClusterDao().upsertPrototypes(
            listOf(
                FaceClusterPrototypeEntity(
                    generation = gen,
                    clusterId = "cluster_src",
                    prototypeIndex = 0,
                    embedding = encodeFloats(1f, 0f, 0f, 0f),
                    sampleCount = 2,
                    providerScope = "test",
                    modelScope = "dim:4",
                    updatedAt = 100L,
                ),
                FaceClusterPrototypeEntity(
                    generation = gen,
                    clusterId = "cluster_dst",
                    prototypeIndex = 0,
                    embedding = encodeFloats(0.98f, 0.02f, 0f, 0f),
                    sampleCount = 1,
                    providerScope = "test",
                    modelScope = "dim:4",
                    updatedAt = 100L,
                ),
            ),
        )
        db.mediaDao().syncFtsRowsFromMainTable(listOf(pSource.filePath, pGroup.filePath, pTarget.filePath))

        val repo = newRepo()

        // 1. 隐藏 cluster_src 后 FTS 立即排除 Alice；恢复后重新可搜索
        repo.setFaceClusterHidden("cluster_src", true)
        assertTrue(searchPaths(repo, MediaSearchQuery(text = "Alice")).isEmpty())
        repo.setFaceClusterHidden("cluster_src", false)
        assertEquals(
            setOf(pSource.filePath, pGroup.filePath),
            searchPaths(repo, MediaSearchQuery(text = "Alice")).toSet(),
        )

        // 2. 合并 cluster_src -> cluster_dst（dst 未命名，src 仅在 faces 表有 legacy personName="Alice"）
        assertTrue(repo.mergeFaceClusters("cluster_src", "cluster_dst"))

        // pSource 主聚类切到 cluster_dst，但合照 pGroup 第三人主聚类保持 cluster_third
        assertEquals("cluster_dst", db.mediaDao().getByFilePathLight(pSource.filePath)?.faceClusterId)
        assertEquals("cluster_third", db.mediaDao().getByFilePathLight(pGroup.filePath)?.faceClusterId)

        // 目标继承 Alice 并刷新全部三张照片的 FTS
        assertEquals(
            setOf(pSource.filePath, pGroup.filePath, pTarget.filePath),
            searchPaths(repo, MediaSearchQuery(text = "Alice")).toSet(),
        )

        // 原型已从 src 迁入 dst（且不超过上限），src 原型已清理
        val dstProtos = db.faceClusterDao().prototypesForCluster(
            gen,
            "cluster_dst",
            FacePrototypePolicy.MAX_PROTOTYPES_PER_CLUSTER + 2,
        )
        assertEquals(2, dstProtos.size)
        assertTrue(db.faceClusterDao().prototypesForCluster(gen, "cluster_src", 10).isEmpty())

        // 3. 从 cluster_dst 移除 pTarget 后，FTS 不再为 pTarget 命中 Alice
        repo.removePhotoFromFaceCluster("cluster_dst", pTarget.filePath)
        assertEquals(
            setOf(pSource.filePath, pGroup.filePath),
            searchPaths(repo, MediaSearchQuery(text = "Alice")).toSet(),
        )

        repo.dispose()
    }

    @Test
    fun `deterministic paging tie-breaker favoriteCount and reactive StablePaths viewer`() = runBlocking {
        val pB = sampleMedia("/DCIM/b.jpg", capturedAtMs = 5000L, isFavorite = true)
        val pA = sampleMedia("/DCIM/a.jpg", capturedAtMs = 5000L, isFavorite = true)
        val pC = sampleMedia("/DCIM/c.jpg", capturedAtMs = 5000L, isFavorite = false)
        db.mediaDao().insertAll(listOf(pB, pA, pC))

        // 同时间戳按 filePath ASC 确定性排序
        assertEquals(
            listOf(pA.filePath, pB.filePath, pC.filePath),
            loadAll(db.mediaDao().pagingSource()).map { it.filePath },
        )
        assertEquals(
            listOf(pA.filePath, pB.filePath),
            loadAll(db.mediaDao().favoritesPagingSource()).map { it.filePath },
        )
        assertEquals(2, db.mediaDao().getFavoriteCount())

        // StablePaths 响应式排除回收站照片
        val repo = newRepo()
        val observed = db.mediaDao().observeNonTrashedByFilePaths(listOf(pA.filePath, pB.filePath))
        assertEquals(2, observed.first().size)
        db.mediaDao().moveToTrash(listOf(pA.filePath), deletedAtMs = 9999L)
        assertEquals(listOf(pB.filePath), observed.first().map { it.filePath })

        repo.dispose()
    }

    @Test
    fun `recognizeOcrOnDemand rejects error sentinel strings and always releases provider`() = runBlocking {
        val tmpFile = File.createTempFile("m3_ocr_test_", ".jpg", context.cacheDir)
        tmpFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        try {
            db.mediaDao().insertAll(listOf(sampleMedia(tmpFile.absolutePath)))

            var releasedCount = 0
            val sentinelProvider = object : OcrProvider {
                override val providerId: String = "test:ocr"
                override val displayName: String = "Test OCR"
                override suspend fun recognize(file: File): OcrProvider.OcrResult =
                    OcrProvider.OcrResult(
                        fullText = "OCR检测模型未就绪",
                        blocks = emptyList(),
                        averageConfidence = 0f,
                    )
                override suspend fun release() {
                    releasedCount++
                }
            }

            val repo = newRepo(ocrProviderFactory = { sentinelProvider })
            val rejected = repo.recognizeOcrOnDemand(tmpFile.absolutePath)
            assertNull(rejected)
            assertEquals(1, releasedCount)
            assertNull(db.mediaDao().getByFilePathLight(tmpFile.absolutePath)?.ocrText)

            val okProvider = object : OcrProvider {
                override val providerId: String = "test:ocr-ok"
                override val displayName: String = "Test OCR OK"
                override suspend fun recognize(file: File): OcrProvider.OcrResult =
                    OcrProvider.OcrResult(
                        fullText = "发票号码 20260001",
                        blocks = listOf(OcrProvider.TextBlock("发票号码 20260001", listOf("发票号码 20260001"), 0.95f)),
                        averageConfidence = 0.95f,
                    )
                override suspend fun release() {
                    releasedCount++
                }
            }
            val repo2 = newRepo(ocrProviderFactory = { okProvider })
            val text = repo2.recognizeOcrOnDemand(tmpFile.absolutePath)
            assertEquals("发票号码 20260001", text)
            assertEquals(2, releasedCount)
            assertEquals("发票号码 20260001", db.mediaDao().getByFilePathLight(tmpFile.absolutePath)?.ocrText)

            repo.dispose()
            repo2.dispose()
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun `tagWithCount latestCoverPath picks newest non-trashed thumbnail or path`() = runBlocking {
        val older = sampleMedia("/DCIM/old_view.jpg", capturedAtMs = 1_000L).copy(thumbnailPath = "/cache/old_thumb.jpg")
        val newer = sampleMedia("/DCIM/new_view.jpg", capturedAtMs = 2_000L).copy(thumbnailPath = "/cache/new_thumb.jpg")
        db.mediaDao().insertAll(listOf(older, newer))

        val repo = newRepo()
        val tag = repo.createOrGetUserTag("风景", "#42A5F5", pinned = false)!!
        repo.applyBatchTagChanges(
            filePaths = listOf(older.filePath, newer.filePath),
            addedTagIds = setOf(tag.tagId),
            removedTagIds = emptySet(),
        )

        val initial = db.userTagDao().getTagsWithCounts().single { it.tagId == tag.tagId }
        assertEquals(2, initial.mediaCount)
        assertEquals("/cache/new_thumb.jpg", initial.latestCoverPath)

        // Move newer photo to Trash -> cover must exclude trashed row and fall back to older photo
        db.mediaDao().moveToTrash(listOf(newer.filePath), deletedAtMs = 5_000L)
        val afterTrash = db.userTagDao().getTagsWithCounts().single { it.tagId == tag.tagId }
        assertEquals(1, afterTrash.mediaCount)
        assertEquals("/cache/old_thumb.jpg", afterTrash.latestCoverPath)

        repo.dispose()
    }

    @Test
    fun `deleteUserTags batch deletes tags and refs without touching media items`() = runBlocking {
        val p1 = sampleMedia("/DCIM/t1.jpg", capturedAtMs = 1_000L)
        val p2 = sampleMedia("/DCIM/t2.jpg", capturedAtMs = 2_000L)
        db.mediaDao().insertAll(listOf(p1, p2))

        val repo = newRepo()
        val tag1 = repo.createOrGetUserTag("标签甲", "#EF5350", pinned = true)!!
        val tag2 = repo.createOrGetUserTag("标签乙", "#66BB6A", pinned = false)!!
        repo.applyBatchTagChanges(listOf(p1.filePath, p2.filePath), setOf(tag1.tagId, tag2.tagId), emptySet())

        assertEquals(2, db.userTagDao().getTagsWithCounts().size)

        repo.deleteUserTags(listOf(tag1.tagId, tag2.tagId))

        assertTrue(db.userTagDao().getTagsWithCounts().isEmpty())
        assertEquals(false, db.mediaDao().getByFilePathLight(p1.filePath)?.isTrashed)
        assertEquals(false, db.mediaDao().getByFilePathLight(p2.filePath)?.isTrashed)
        repo.dispose()
    }

    @Test
    fun `semanticSearchResults prune on trash and sync isFavorite on batch favorite`() = runBlocking {
        val p1 = sampleMedia("/DCIM/sunset_lake.jpg", fileName = "sunset_lake.jpg", capturedAtMs = 1_000L)
        val p2 = sampleMedia("/DCIM/sunset_hill.jpg", fileName = "sunset_hill.jpg", capturedAtMs = 2_000L)
        db.mediaDao().insertAll(listOf(p1, p2))
        db.mediaDao().rebuildFtsRowsFromEntities(listOf(p1, p2))

        val repo = AlbumRepository(
            mediaDao = db.mediaDao(),
            settingsRepository = settingsRepo,
            faceDao = db.faceDao(),
            embeddingDao = db.embeddingDao(),
            customAlbumDao = db.customAlbumDao(),
            userTagDao = db.userTagDao(),
            database = db,
            context = context,
            semanticSearchEnabled = true,
            keywordSearchProfile = KeywordSearchProfile.FULL,
        ).also { createdRepos.add(it) }

        repo.semanticSearch("sunset")
        assertEquals(
            setOf(p1.filePath, p2.filePath),
            repo.semanticSearchResults.value.map { it.mediaItem.filePath }.toSet(),
        )

        repo.batchSetFavorite(listOf(p1.filePath), true)
        assertEquals(
            true,
            repo.semanticSearchResults.value.first { it.mediaItem.filePath == p1.filePath }.mediaItem.isFavorite,
        )

        repo.deleteMediaItems(listOf(p2.filePath))
        assertEquals(
            listOf(p1.filePath),
            repo.semanticSearchResults.value.map { it.mediaItem.filePath },
        )
        repo.dispose()
    }

    @Test
    fun `timelineMonthBuckets respects optional mediaType filter`() = runBlocking {
        val img = sampleMedia("/DCIM/b_img.jpg", capturedAtMs = 1_700_000_000_000L)
        val vid = sampleMedia("/DCIM/b_vid.mp4", capturedAtMs = 1_700_000_100_000L).copy(mediaType = MediaType.VIDEO)
        db.mediaDao().insertAll(listOf(img, vid))

        val repo = newRepo()
        val tag = repo.createOrGetUserTag("混排", "#42A5F5", pinned = false)!!
        repo.applyBatchTagChanges(listOf(img.filePath, vid.filePath), setOf(tag.tagId), emptySet())

        val allBuckets = repo.getTimelineMonthBuckets(tagIds = listOf(tag.tagId))
        val imageBuckets = repo.getTimelineMonthBuckets(tagIds = listOf(tag.tagId), mediaType = MediaType.IMAGE)
        assertEquals(2, allBuckets.sumOf { it.cnt })
        assertEquals(1, imageBuckets.sumOf { it.cnt })
        repo.dispose()
    }

    @Test
    fun `directory summaries prefer items with generated thumbnailPath over newer missing-thumbnail items`() = runBlocking {
        val olderWithThumb = sampleMedia("/DCIM/Videos/ok.mp4", capturedAtMs = 1_000L)
            .copy(mediaType = MediaType.VIDEO, thumbnailPath = "/cache/thumb_ok.webp")
        val newerNoThumb = sampleMedia("/DCIM/Videos/broken.mp4", capturedAtMs = 2_000L)
            .copy(mediaType = MediaType.VIDEO, thumbnailPath = null)
        val noThumbOld = sampleMedia("/DCIM/NoThumb/old.mp4", capturedAtMs = 1_000L)
            .copy(mediaType = MediaType.VIDEO, thumbnailPath = null)
        val noThumbNew = sampleMedia("/DCIM/NoThumb/new.mp4", capturedAtMs = 3_000L)
            .copy(mediaType = MediaType.VIDEO, thumbnailPath = null)
        db.mediaDao().insertAll(listOf(olderWithThumb, newerNoThumb, noThumbOld, noThumbNew))

        val allSummaries = db.mediaDao().getDirectorySummaries().associateBy { it.parentPath }
        val filteredSummaries = db.mediaDao()
            .getDirectorySummariesForPaths(listOf("/DCIM/Videos", "/DCIM/NoThumb"))
            .associateBy { it.parentPath }

        listOf(allSummaries, filteredSummaries).forEach { summaries ->
            val videos = summaries.getValue("/DCIM/Videos")
            assertEquals(2, videos.mediaCount)
            assertEquals("/cache/thumb_ok.webp", videos.coverThumbnailPath)
            assertEquals(olderWithThumb.filePath, videos.coverFilePath)

            val noThumb = summaries.getValue("/DCIM/NoThumb")
            assertEquals(2, noThumb.mediaCount)
            assertNull(noThumb.coverThumbnailPath)
            assertEquals(noThumbNew.filePath, noThumb.coverFilePath)
        }
    }
}
