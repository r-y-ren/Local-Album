package com.renyxin.localalbum.core.model

import com.renyxin.localalbum.data.db.dao.CustomAlbumDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.data.repo.SettingsRepository
import com.renyxin.localalbum.ui.Screen
import com.renyxin.localalbum.ui.decodeScreen
import com.renyxin.localalbum.ui.encodeScreen
import com.renyxin.localalbum.ui.navigationStateKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class UserOrganizationTest {

    @Test
    fun `custom album tree aggregates descendant counts covers timestamps and handles orphans safely`() {
        val albums = listOf(
            CustomAlbumEntity(albumId = 1L, parentId = null, name = "旅行", sortOrder = 0),
            CustomAlbumEntity(albumId = 2L, parentId = 1L, name = "日本", sortOrder = 0),
            CustomAlbumEntity(albumId = 3L, parentId = 2L, name = "京都", sortOrder = 0),
            CustomAlbumEntity(albumId = 4L, parentId = 1L, name = "川西", sortOrder = 1),
            // 孤立父引用（999 不存在）应安全提升到根部而不是丢失
            CustomAlbumEntity(albumId = 5L, parentId = 999L, name = "孤立恢复", sortOrder = 2),
        )
        val stats = listOf(
            CustomAlbumDao.DirectAlbumStat(albumId = 1L, directMediaCount = 2, latestCapturedAtMs = 100L, latestCoverPath = "/root.jpg"),
            CustomAlbumDao.DirectAlbumStat(albumId = 3L, directMediaCount = 5, latestCapturedAtMs = 300L, latestCoverPath = "/kyoto.jpg"),
            CustomAlbumDao.DirectAlbumStat(albumId = 4L, directMediaCount = 3, latestCapturedAtMs = 200L, latestCoverPath = "/chuanxi.jpg"),
        )

        val tree = CustomAlbumTreeBuilder.buildTree(albums, stats)
        assertEquals(2, tree.size)
        val travel = tree.first { it.albumId == 1L }
        assertEquals(0, travel.depth)
        assertEquals(2, travel.directMediaCount)
        assertEquals(10, travel.totalMediaCount)
        assertEquals(300L, travel.latestCapturedAtMs)
        assertEquals(listOf("/root.jpg", "/kyoto.jpg", "/chuanxi.jpg"), travel.displayCoverPaths)
        assertEquals(3, travel.childAlbumCount)

        val pathToKyoto = CustomAlbumTreeBuilder.findPathToNode(tree, 3L)
        assertEquals(listOf(1L, 2L, 3L), pathToKyoto.map { it.albumId })
        assertEquals(listOf(0, 1, 2), pathToKyoto.map { it.depth })

        val flat = CustomAlbumTreeBuilder.flattenPreOrder(tree)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), flat.map { it.albumId })
    }

    @Test
    fun `custom album cycle detection blocks self direct and deep cycles`() {
        val albums = listOf(
            CustomAlbumEntity(albumId = 1L, parentId = null, name = "A"),
            CustomAlbumEntity(albumId = 2L, parentId = 1L, name = "B"),
            CustomAlbumEntity(albumId = 3L, parentId = 2L, name = "C"),
            CustomAlbumEntity(albumId = 4L, parentId = null, name = "D"),
        )

        assertTrue(CustomAlbumTreeBuilder.wouldCreateCycle(albums, 1L, 1L))
        assertTrue(CustomAlbumTreeBuilder.wouldCreateCycle(albums, 1L, 2L))
        assertTrue(CustomAlbumTreeBuilder.wouldCreateCycle(albums, 1L, 3L))
        assertFalse(CustomAlbumTreeBuilder.wouldCreateCycle(albums, 1L, 4L))
        assertFalse(CustomAlbumTreeBuilder.wouldCreateCycle(albums, 3L, null))
        assertEquals(listOf(1L, 2L, 3L), CustomAlbumTreeBuilder.collectSubtreeIds(1L, albums))
    }

    @Test
    fun `user tag normalization strips hash prefix whitespace and case`() {
        assertEquals("精选", UserTagEntity.displayName("  ##精选  "))
        assertEquals("cosplay", UserTagEntity.normalizeName(" #CosPlay "))
        assertEquals(UserTagEntity.normalizeName("#精选"), UserTagEntity.normalizeName(" 精选 "))
        assertEquals("", UserTagEntity.normalizeName("  ###  "))
    }

    @Test
    fun `smart tag availability hides zero-count tags and keeps home bar concise`() {
        val liteEmpty = SmartTagAvailability()
        assertTrue(liteEmpty.availableHomeTags().isEmpty())
        assertTrue(liteEmpty.availableSearchTags().isEmpty())

        val fullSample = SmartTagAvailability(
            mapOf(
                SmartTagKey.PHOTO to 120,
                SmartTagKey.ILLUSTRATION to 15,
                SmartTagKey.SCREENSHOT to 40,
                SmartTagKey.AIGC to 8,
                SmartTagKey.COMIC to 0,
            ),
        )
        assertEquals(
            listOf(SmartTagKey.PHOTO, SmartTagKey.ILLUSTRATION, SmartTagKey.AIGC),
            fullSample.availableHomeTags(),
        )
        assertEquals(
            listOf(SmartTagKey.PHOTO, SmartTagKey.ILLUSTRATION, SmartTagKey.SCREENSHOT, SmartTagKey.AIGC),
            fullSample.availableSearchTags(),
        )
    }

    @Test
    fun `repository blocks cyclic album move and supports subtree virtual move without deleting target`(): Unit = runBlocking {
        val mediaDao = Mockito.mock(MediaDao::class.java)
        val settingsRepo = Mockito.mock(SettingsRepository::class.java)
        val customAlbumDao = Mockito.mock(CustomAlbumDao::class.java)
        val userTagDao = Mockito.mock(UserTagDao::class.java)

        val albums = listOf(
            CustomAlbumEntity(albumId = 1L, parentId = null, name = "旅行"),
            CustomAlbumEntity(albumId = 2L, parentId = 1L, name = "日本"),
            CustomAlbumEntity(albumId = 3L, parentId = 1L, name = "川西"),
        )
        Mockito.`when`(customAlbumDao.getAllAlbums()).thenReturn(albums)

        val repo = AlbumRepository(
            mediaDao = mediaDao,
            settingsRepository = settingsRepo,
            customAlbumDao = customAlbumDao,
            userTagDao = userTagDao,
        )
        try {
            // 不允许将父相册移动到自己的子相册下
            assertFalse(repo.moveCustomAlbum(1L, 2L))
            Mockito.verify(customAlbumDao, Mockito.never()).updateParent(Mockito.anyLong(), Mockito.any(), Mockito.anyLong())

            // 允许将子相册提升到顶层
            assertTrue(repo.moveCustomAlbum(2L, null))
            Mockito.verify(customAlbumDao).updateParent(Mockito.eq(2L), Mockito.isNull(), Mockito.anyLong())

            // 从父相册（含子分类视图）虚拟移动到子相册 2：插入 2，仅从 1 和 3 移除，绝不把刚插入的 2 删掉
            val paths = listOf("/a.jpg", "/b.jpg")
            repo.moveMediaBetweenCustomAlbums(fromAlbumId = 1L, toAlbumId = 2L, filePaths = paths, includeSubAlbums = true)
            Mockito.verify(customAlbumDao).insertMembers(Mockito.anyList())
            Mockito.verify(customAlbumDao).removeMembers(1L, paths)
            Mockito.verify(customAlbumDao).removeMembers(3L, paths)
            Mockito.verify(customAlbumDao, Mockito.never()).removeMembers(2L, paths)

            // 删除父分类会软删子树索引（1, 2, 3），不会触发任何 mediaDao 删除
            repo.deleteCustomAlbum(1L)
            Mockito.verify(customAlbumDao).deleteMembersByAlbumIds(listOf(1L, 2L, 3L))
            Mockito.verify(customAlbumDao).softDeleteAlbumsByIds(
                Mockito.eq(listOf(1L, 2L, 3L)) ?: emptyList(),
                Mockito.anyLong(),
            )
            Mockito.verify(mediaDao, Mockito.never()).deleteByPaths(Mockito.anyList())
        } finally {
            repo.dispose()
        }
        Unit
    }

    @Test
    fun `repository computes tri-state tags syncs FTS on batch change and paginates tag deletion`(): Unit = runBlocking {
        val mediaDao = Mockito.mock(MediaDao::class.java)
        val settingsRepo = Mockito.mock(SettingsRepository::class.java)
        val userTagDao = Mockito.mock(UserTagDao::class.java)

        val files = listOf("/p1.jpg", "/p2.jpg")
        Mockito.`when`(userTagDao.getTagPairsForFiles(files)).thenReturn(
            listOf(
                UserTagDao.FileTagPair("/p1.jpg", 10L),
                UserTagDao.FileTagPair("/p2.jpg", 10L),
                UserTagDao.FileTagPair("/p1.jpg", 20L),
            ),
        )
        Mockito.`when`(userTagDao.getFilePathsByTagIdAfter(10L, null, 500)).thenReturn(files)

        val repo = AlbumRepository(
            mediaDao = mediaDao,
            settingsRepository = settingsRepo,
            userTagDao = userTagDao,
        )
        try {
            val states = repo.getBatchTagStates(files)
            assertEquals(BatchSelectionState.ON, states[10L])
            assertEquals(BatchSelectionState.INDETERMINATE, states[20L])
            assertEquals(null, states[30L])

            repo.applyBatchTagChanges(files, addedTagIds = setOf(20L), removedTagIds = setOf(10L))
            Mockito.verify(userTagDao).insertRefs(Mockito.anyList())
            Mockito.verify(userTagDao).deleteRefsForTagAndFiles(10L, files)
            Mockito.verify(mediaDao).syncFtsRowsFromMainTable(files)

            repo.deleteUserTag(10L)
            Mockito.verify(userTagDao).deleteRefsByTagId(10L)
            Mockito.verify(userTagDao).softDeleteTagById(Mockito.eq(10L), Mockito.anyLong())
            Mockito.verify(mediaDao, Mockito.times(2)).syncFtsRowsFromMainTable(files)
        } finally {
            repo.dispose()
        }
        Unit
    }

    @Test
    fun `navigation encoding round-trips CustomAlbumDetail TagSearch and Search v3 plus v2 backward compatibility`() {
        val customDetail = Screen.CustomAlbumDetail(albumId = 42L, albumName = "旅行/日本")
        assertEquals(customDetail, decodeScreen(requireNotNull(encodeScreen(customDetail))))
        assertEquals("custom-album:42", navigationStateKey(customDetail))

        val tagSearch = Screen.TagSearch(tagId = 7L)
        assertEquals(Screen.TagDetail(tagId = 7L), decodeScreen(requireNotNull(encodeScreen(tagSearch))))
        assertEquals("tag-detail:7", navigationStateKey(tagSearch))

        val tagDetail = Screen.TagDetail(tagId = 7L, fallbackName = "精选")
        assertEquals(tagDetail, decodeScreen(requireNotNull(encodeScreen(tagDetail))))
        assertEquals("tag-detail:7", navigationStateKey(tagDetail))

        val viewerFromCustom = Screen.MediaViewer(
            initialPath = "/dcim/1.jpg",
            queryContext = MediaQueryContext.CustomAlbum(
                albumId = 42L,
                includeSubAlbums = false,
                mediaType = MediaType.IMAGE,
            ),
            returnTo = customDetail,
        )
        assertEquals(viewerFromCustom, decodeScreen(requireNotNull(encodeScreen(viewerFromCustom))))

        val searchQuery = MediaSearchQuery(
            text = "樱花",
            mediaType = MediaType.IMAGE,
            mediaDomain = "photo",
            onlyFavorite = true,
            tagIds = listOf(3L, 9L),
            tagMatchAll = false,
        )
        val viewerFromTagDetail = Screen.MediaViewer(
            initialPath = "/dcim/2.jpg",
            queryContext = MediaQueryContext.Search(searchQuery),
            returnTo = Screen.TagDetail(tagId = 7L),
        )
        assertEquals(viewerFromTagDetail, decodeScreen(requireNotNull(encodeScreen(viewerFromTagDetail))))

        // 向后兼容旧版 ctx-search-v2 持久化返回栈
        val legacyV2Tokens = listOf(
            "viewer", "/dcim/old.jpg",
            "ctx-search-v2", "cat", "IMAGE", "", "", "Pixel", "photo", "", "0", "1", "1",
            "search",
        )
        val decodedLegacy = decodeScreen(legacyV2Tokens) as? Screen.MediaViewer
        assertNotNull(decodedLegacy)
        val decodedCtx = decodedLegacy!!.queryContext as MediaQueryContext.Search
        assertEquals("cat", decodedCtx.query.text)
        assertEquals("photo", decodedCtx.query.mediaDomain)
        assertTrue(decodedCtx.query.onlyFavorite)
        assertTrue(decodedCtx.query.excludeScreenshotsAndDocs)
        assertTrue(decodedCtx.query.tagIds.isEmpty())
        assertEquals(Screen.Search, decodedLegacy.returnTo)
    }
}
