package com.renyxin.localalbum.data.backup

import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.FaceClusterSummary
import com.renyxin.localalbum.data.db.dao.FaceStatsSummary
import com.renyxin.localalbum.data.db.dao.DirectorySummary
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaFts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * DatabaseExporter / DatabaseImporter 单元测试（Phase 4.2 数据库导入导出）。
 *
 * 使用内存模拟 DAO 验证导出 → 导入的完整往返（round-trip）数据一致性。
 */
@Suppress("DEPRECATION") // 本测试类专门验证历史单 JSON 兼容入口及其 DAO。
class DatabaseExporterTest {

    // ---- Fake DAOs ----

    private class FakeMediaDao : MediaDao {
        private val store = mutableMapOf<String, MediaEntity>()
        private val ftsStore = mutableMapOf<String, MediaFts>()

        @Suppress("OVERRIDE_DEPRECATION")
        override suspend fun getAllForLegacyExport(): List<MediaEntity> = store.values.toList()
        override suspend fun getPaged(limit: Int, offset: Int): List<MediaEntity> =
            store.values.toList().drop(offset).take(limit)
        override suspend fun getExportPageAfter(afterPath: String?, limit: Int): List<MediaEntity> =
            store.toSortedMap().values.filter { afterPath == null || it.filePath > afterPath }.take(limit)
        override suspend fun getRecommendationPageAfter(afterPath: String?, limit: Int): List<MediaEntity> =
            store.toSortedMap().values
                .filter { !it.isTrashed && (afterPath == null || it.filePath > afterPath) }
                .take(limit)
        override suspend fun getMediaByPaths(paths: List<String>): List<MediaEntity> =
            store.values.filter { !it.isTrashed && it.filePath in paths }
        override suspend fun getRecommendationCandidatesForDirectories(
            parentPaths: List<String>,
            limit: Int,
        ): List<MediaEntity> = store.values
            .filter { !it.isTrashed && it.parentPath in parentPaths }
            .sortedWith(compareByDescending<MediaEntity> { it.capturedAtMs }.thenBy { it.filePath })
            .take(limit)
        override fun pagingSource(includeOfflineExternal: Boolean): androidx.paging.PagingSource<Int, MediaEntity> =
            throw NotImplementedError("Not needed for test")
        override fun directoryPagingSource(query: androidx.sqlite.db.SupportSQLiteQuery): androidx.paging.PagingSource<Int, MediaEntity> =
            throw NotImplementedError("Not needed for test")
        override fun searchPagingSource(
            ftsQuery: String,
            mediaType: String?,
            startMs: Long?,
            endMs: Long?,
            model: String?,
            mediaDomain: String?,
            aigcModel: String?,
            onlyAigc: Boolean,
            onlyFavorite: Boolean,
            excludeScreenshotsAndDocs: Boolean,
            hasTags: Boolean,
            tagIds: List<Long>,
            requiredTagCount: Int,
            tagKeyword: String?,
            sourceScope: String,
            includeOfflineExternal: Boolean,
        ): androidx.paging.PagingSource<Int, MediaEntity> =
            throw NotImplementedError("Not needed for test")
        override fun filteredSearchPagingSource(
            mediaType: String?,
            startMs: Long?,
            endMs: Long?,
            model: String?,
            mediaDomain: String?,
            aigcModel: String?,
            onlyAigc: Boolean,
            onlyFavorite: Boolean,
            excludeScreenshotsAndDocs: Boolean,
            hasTags: Boolean,
            tagIds: List<Long>,
            requiredTagCount: Int,
            tagKeyword: String?,
            sourceScope: String,
            includeOfflineExternal: Boolean,
        ): androidx.paging.PagingSource<Int, MediaEntity> =
            throw NotImplementedError("Not needed for test")
        override suspend fun searchTopPathsByFts(ftsQuery: String, limit: Int): List<String> = emptyList()
        override fun trashPagingSource(): androidx.paging.PagingSource<Int, MediaEntity> =
            throw NotImplementedError("Not needed for test")
        override fun faceClusterPagingSource(
            clusterId: String,
            includeOfflineExternal: Boolean,
        ): androidx.paging.PagingSource<Int, MediaEntity> =
            throw NotImplementedError("Not needed for test")
        override suspend fun timelineOffset(
            capturedAtMs: Long,
            path: String,
            includeOfflineExternal: Boolean,
        ): Int = 0
        override suspend fun directoryOffset(query: androidx.sqlite.db.SupportSQLiteQuery): Int = 0
        override suspend fun favoritesOffset(
            capturedAtMs: Long,
            path: String,
            includeOfflineExternal: Boolean,
        ): Int = 0
        override suspend fun faceClusterOffset(
            clusterId: String,
            capturedAtMs: Long,
            path: String,
            includeOfflineExternal: Boolean,
        ): Int = 0
        override suspend fun searchOffset(
            ftsQuery: String,
            mediaType: String?,
            startMs: Long?,
            endMs: Long?,
            model: String?,
            capturedAtMs: Long,
            path: String,
            mediaDomain: String?,
            aigcModel: String?,
            onlyAigc: Boolean,
            onlyFavorite: Boolean,
            excludeScreenshotsAndDocs: Boolean,
            hasTags: Boolean,
            tagIds: List<Long>,
            requiredTagCount: Int,
            tagKeyword: String?,
            sourceScope: String,
            includeOfflineExternal: Boolean,
        ): Int = 0
        override suspend fun filteredSearchOffset(
            mediaType: String?,
            startMs: Long?,
            endMs: Long?,
            model: String?,
            capturedAtMs: Long,
            path: String,
            mediaDomain: String?,
            aigcModel: String?,
            onlyAigc: Boolean,
            onlyFavorite: Boolean,
            excludeScreenshotsAndDocs: Boolean,
            hasTags: Boolean,
            tagIds: List<Long>,
            requiredTagCount: Int,
            tagKeyword: String?,
            sourceScope: String,
            includeOfflineExternal: Boolean,
        ): Int = 0
        override suspend fun getDistinctModels(): List<String> = emptyList()
        override suspend fun getDistinctAigcModels(): List<String> = emptyList()
        override fun observeMediaDomainCounts(): Flow<List<MediaDao.DomainCount>> = flowOf(emptyList())
        override fun observeAigcCount(): Flow<Int> = flowOf(0)
        override suspend fun getMonthBuckets(
            mediaType: String?,
            mediaDomain: String?,
            onlyAigc: Boolean,
            excludeScreenshotsAndDocs: Boolean,
            hasTags: Boolean,
            tagIds: List<Long>,
            requiredTagCount: Int,
            sourceScope: String,
        ): List<MediaDao.MonthBucket> = emptyList()
        override suspend fun findDualBackedUpPaths(paths: List<String>): List<String> = emptyList()
        override suspend fun getMediaKeysByFilePaths(paths: List<String>): List<com.renyxin.localalbum.data.db.dao.FilePathMediaKey> = emptyList()
        override fun hasOnlineExternalMediaFlow(): Flow<Boolean> = flowOf(false)
        override suspend fun getDirectorySummaries(): List<DirectorySummary> = emptyList()
        override suspend fun getDirectorySummariesForPaths(parentPaths: List<String>): List<DirectorySummary> = emptyList()
        override suspend fun getCount(): Int = store.size
        override suspend fun search(query: String): List<MediaEntity> = emptyList()
        override suspend fun searchWithOcr(query: String, limit: Int): List<MediaEntity> = emptyList()
        override suspend fun searchPaged(query: String, limit: Int, offset: Int): List<MediaEntity> = emptyList()
        override suspend fun searchByDateRange(startMs: Long, endMs: Long): List<MediaEntity> = emptyList()
        override suspend fun getBySceneType(sceneType: String): List<MediaEntity> = emptyList()
        override fun favoritesPagingSource(includeOfflineExternal: Boolean): androidx.paging.PagingSource<Int, MediaEntity> =
            throw NotImplementedError("Not needed for test")
        override suspend fun getFavoriteCount(): Int = store.values.count { it.isFavorite && !it.isTrashed }
        override suspend fun setFavorite(path: String, favorite: Boolean) {}
        override suspend fun getFavoriteByPath(path: String): Boolean? = store[path]?.isFavorite
        override suspend fun batchSetFavorite(paths: List<String>, favorite: Boolean) {}
        override suspend fun getTrashedCount(): Int = store.values.count { it.isTrashed }
        override fun getTrashedCountFlow(): Flow<Int> = flowOf(store.values.count { it.isTrashed })
        override suspend fun getExpiredTrashPathsAfter(before: Long, afterPath: String, limit: Int): List<String> =
            store.values.filter { it.isTrashed && it.deletedAtMs in 1L..before && it.filePath > afterPath }
                .map { it.filePath }.sorted().take(limit)
        override suspend fun getTrashedPathsAfter(afterPath: String, limit: Int): List<String> =
            store.values.asSequence()
                .filter { it.isTrashed && it.filePath > afterPath }
                .map { it.filePath }
                .sorted()
                .take(limit)
                .toList()
        override suspend fun moveToTrash(paths: List<String>, deletedAtMs: Long) {}
        override suspend fun restoreFromTrash(paths: List<String>) {}
        override suspend fun insertAll(items: List<MediaEntity>) {
            for (item in items) store[item.filePath] = item
        }
        override suspend fun deleteByPaths(paths: List<String>) {
            for (p in paths) store.remove(p)
        }
        override suspend fun clearTrash() {}
        override suspend fun clearAll() {
            store.clear()
            ftsStore.clear()
        }
        override suspend fun markScanGeneration(paths: List<String>, generation: Long) {
            paths.forEach { path -> store[path]?.let { store[path] = it.copy(scanGeneration = generation) } }
        }
        override suspend fun getPathsOutsideGeneration(generation: Long, limit: Int): List<String> =
            store.values.filter { it.scanGeneration != generation }.map { it.filePath }.sorted().take(limit)
        override suspend fun getModifiedTimeMap(): List<com.renyxin.localalbum.data.db.dao.PathModifiedTime> = emptyList()
        override suspend fun getModifiedTimeForPath(path: String): com.renyxin.localalbum.data.db.dao.PathModifiedTime? = null
        override suspend fun getDuplicateCandidatesAfter(afterPath: String?, limit: Int): List<com.renyxin.localalbum.data.db.dao.DuplicateCandidate> = emptyList()
        override suspend fun getTimelineItemsByRange(startMs: Long, endMs: Long): List<MediaEntity> = emptyList()
        override suspend fun getCountByDateRange(startMs: Long, endMs: Long): Int = 0
        override suspend fun searchFts(ftsQuery: String, limit: Int, offset: Int): List<MediaEntity> = emptyList()
        override suspend fun countFts(ftsQuery: String): Int = 0
        override suspend fun getTopQualityOnlineCandidates(mediaType: String?, limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOnlineCandidatesForDirectories(parentPaths: List<String>, mediaType: String?, offset: Int, limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOnlineCandidatesByFaceClusters(clusterIds: List<String>, mediaType: String?, limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOfflineCachedThumbCandidates(mediaType: String?, limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOnlineFavoritesForDiscovery(limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOnlineCustomAlbumSeeds(limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOnlineTaggedSeeds(limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOnlineCandidatesByTagIds(tagIds: List<Long>, mediaType: String?, limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOnlineCandidatesMissingEmbeddings(spaceId: String, mediaType: String?, limit: Int): List<MediaEntity> = emptyList()
        override suspend fun getOnlineCandidatesInTimeRange(startMs: Long, endMs: Long, limit: Int): List<MediaEntity> = emptyList()
        override suspend fun filterEligibleOfflineCachedPaths(paths: List<String>): List<String> = emptyList()
        override suspend fun getLiveEntitiesForDiscovery(paths: List<String>): List<MediaEntity> = emptyList()
        override suspend fun deleteFtsEntry(filePath: String) { ftsStore.remove(filePath) }
        override suspend fun deleteFtsEntries(filePaths: List<String>) {
            for (p in filePaths) ftsStore.remove(p)
        }
        override suspend fun getAllFtsEntries(): List<MediaFts> = ftsStore.values.toList()
        override suspend fun getPagedFtsEntries(limit: Int, offset: Int): List<MediaFts> =
            ftsStore.values.toList().drop(offset).take(limit)
        override suspend fun getFtsEntriesAfter(afterPath: String?, limit: Int): List<MediaFts> =
            ftsStore.toSortedMap().values.filter { afterPath == null || it.filePath > afterPath }.take(limit)
        override suspend fun getFtsCount(): Int = ftsStore.size
        override suspend fun clearAllFts() { ftsStore.clear() }
        override suspend fun insertFtsEntry(
            filePath: String,
            fileName: String,
            parentPath: String,
            ocrText: String?,
            make: String?,
            model: String?,
        ) {
            ftsStore[filePath] = MediaFts(filePath, fileName, parentPath, ocrText, make, model)
        }
        override suspend fun insertFtsAll(entries: List<MediaFts>) {
            for (e in entries) ftsStore[e.filePath] = e
        }
        override suspend fun getEntitiesByPaths(filePaths: List<String>): List<MediaEntity> =
            filePaths.mapNotNull { store[it] }
        override suspend fun getPersonNamesByFilePaths(filePaths: List<String>): List<MediaDao.FilePersonName> =
            emptyList()
        override suspend fun getUserTagNamesByFilePaths(filePaths: List<String>): List<MediaDao.FileUserTagName> =
            emptyList()
        override suspend fun getFaceClusterTagNamesByFilePaths(filePaths: List<String>): List<MediaDao.FileFaceTagName> =
            emptyList()
        override suspend fun setMediaOnlineStateForVolume(libraryId: String, online: Boolean): Int {
            var count = 0
            store.entries.toList().forEach { (path, item) ->
                if (item.libraryId == libraryId) {
                    store[path] = item.copy(isOnline = online)
                    count++
                }
            }
            return count
        }
        override suspend fun setSnapshotOnlineStateForVolume(libraryId: String, online: Boolean): Int = 0
        override suspend fun getPathsByLibraryIdAfter(libraryId: String, afterPath: String, limit: Int): List<String> =
            store.toSortedMap().values
                .filter { it.libraryId == libraryId && it.filePath > afterPath }
                .take(limit)
                .map { it.filePath }
        override suspend fun updateQualityScore(path: String, score: Float) {}
        override suspend fun setQualityScore(path: String, score: Float) {}
        override suspend fun updatePerceptualHash(path: String, hash: Long) {}
        override suspend fun getWithPerceptualHash(): List<MediaEntity> = emptyList()
        override suspend fun setSceneType(path: String, sceneType: String) {}
        override suspend fun setSceneClassification(
            path: String,
            sceneType: String,
            mediaDomain: String?,
            aiLabels: String?,
        ) {
            store[path]?.let {
                store[path] = it.copy(
                    sceneType = sceneType,
                    mediaDomain = mediaDomain ?: it.mediaDomain,
                    aiLabels = aiLabels ?: it.aiLabels,
                )
            }
        }
        override suspend fun getFileDomainInfos(filePaths: List<String>): List<MediaDao.FileDomainInfo> =
            filePaths.mapNotNull { path ->
                store[path]?.let {
                    MediaDao.FileDomainInfo(it.filePath, it.mediaDomain, it.sceneType, it.aiLabels)
                }
            }
        override suspend fun setOcrText(path: String, ocrText: String?) {}
        override suspend fun setAnalysisFields(path: String, score: Float, sceneType: String, ocrText: String?) {}
        override suspend fun getGeoPaths(): List<String> = emptyList()
        override suspend fun getYearBuckets(): List<com.renyxin.localalbum.data.db.dao.TimelineBucket> = emptyList()
        override suspend fun getWithLocation(): List<MediaEntity> = store.values.filter { it.latitude != null }
        override suspend fun getSceneTypeStats(): List<com.renyxin.localalbum.data.db.dao.SceneTypeStat> = emptyList()
        override fun getTotalCountFlow(includeOfflineExternal: Boolean): Flow<Int> = flowOf(store.size)
        override fun getFavoriteCountFlow(includeOfflineExternal: Boolean): Flow<Int> = flowOf(0)
        override suspend fun markCorrupted(path: String) {}
        override suspend fun getMissingThumbnails(limit: Int): List<MediaEntity> = emptyList()
        override suspend fun updateThumbnailIfCanonical(
            filePath: String,
            sourceVersion: String,
            mediaType: String,
            thumbPath: String,
        ): Int {
            val item = store[filePath] ?: return 0
            if ("${item.modifiedAtMs}:${item.fileSize}" != sourceVersion ||
                item.mediaType.name != mediaType || item.isTrashed
            ) {
                return 0
            }
            store[filePath] = item.copy(thumbnailPath = thumbPath)
            return 1
        }
        override suspend fun getMissingThumbnailsAfter(afterPath: String, limit: Int): List<MediaEntity> =
            store.toSortedMap().values.filter { it.filePath > afterPath && it.thumbnailPath == null && !it.isTrashed }.take(limit)
        override suspend fun getByFilePathLight(path: String): MediaEntity? = store[path]
        override suspend fun getMediaKeyByFilePath(path: String): String? = getByFilePathLight(path)?.mediaKey
        override suspend fun getByFilePathsLight(paths: List<String>): List<MediaEntity> =
            paths.mapNotNull { store[it] }
        override fun observeNonTrashedByFilePaths(paths: List<String>): Flow<List<MediaEntity>> =
            flowOf(store.values.filter { !it.isTrashed && it.filePath in paths })
        override suspend fun getLocalMediaPendingLanUpgradeAfter(afterPath: String?, limit: Int): List<MediaEntity> =
            store.toSortedMap().values
                .filter { it.libraryId == null && !it.isTrashed && it.isOnline && it.syncTier != "PC_HIGH" && (afterPath == null || it.filePath > afterPath) }
                .take(limit)
        override suspend fun countLocalMediaPendingLanUpgrade(): Int =
            store.values.count { it.libraryId == null && !it.isTrashed && it.isOnline && it.syncTier != "PC_HIGH" }
        override suspend fun countLocalMediaPendingLanUpgradeByType(mediaType: String): Int =
            store.values.count {
                it.libraryId == null && !it.isTrashed && it.isOnline && it.syncTier != "PC_HIGH" && it.mediaType.name == mediaType
            }
        override suspend fun setFaceClusterId(path: String, clusterId: String) {}
        override suspend fun updateFaceClusterId(paths: List<String>, clusterId: String) {}
        override suspend fun updateFaceClusterIdWhereMatches(
            paths: List<String>,
            oldClusterId: String,
            newClusterId: String,
        ) {}
        override suspend fun clearFaceClusterId(paths: List<String>) {}
        override suspend fun getFaceClusterIds(): List<String> = emptyList()
        override suspend fun getWithFaceCluster(): List<MediaEntity> = emptyList()
        override suspend fun getExternalPrewarmCandidatesBefore(
            libraryId: String,
            mediaType: String?,
            beforeCapturedAtMs: Long,
            limit: Int,
        ): List<com.renyxin.localalbum.data.db.dao.ExternalPrewarmMediaRow> = emptyList()
        override suspend fun getExternalPrewarmCandidatesAtTimestamp(
            libraryId: String,
            mediaType: String?,
            capturedAtMs: Long,
        ): List<com.renyxin.localalbum.data.db.dao.ExternalPrewarmMediaRow> = emptyList()
    }

    private class FakeFaceDao : FaceDao {
        private val store = mutableListOf<FaceEntity>()
        override suspend fun insertFaces(faces: List<FaceEntity>) { store.addAll(faces) }
        override suspend fun insertFace(face: FaceEntity): Long {
            store.add(face); return face.faceId
        }
        override suspend fun deleteByFilePath(filePath: String) { store.removeAll { it.filePath == filePath } }
        override suspend fun deleteByFilePaths(filePaths: List<String>) {
            store.removeAll { it.filePath in filePaths }
        }
        override suspend fun clearAll() { store.clear() }
        @Suppress("OVERRIDE_DEPRECATION")
        override suspend fun getAllForLegacyExport(): List<FaceEntity> = store.toList()
        override suspend fun getPaged(limit: Int, offset: Int): List<FaceEntity> =
            store.drop(offset).take(limit)
        override suspend fun getPagedAfter(afterId: Long, limit: Int): List<FaceEntity> =
            store.sortedBy { it.faceId }.filter { it.faceId > afterId }.take(limit)
        override suspend fun getByFilePath(filePath: String): List<FaceEntity> = store.filter { it.filePath == filePath }
        override suspend fun getByFilePaths(filePaths: List<String>): List<FaceEntity> = store.filter { it.filePath in filePaths }
        override suspend fun getClusteredAfter(afterId: Long, limit: Int): List<FaceEntity> =
            store.sortedBy { it.faceId }.filter { it.faceId > afterId && it.clusterId != null }.take(limit)
        override suspend fun getUnclusteredOnlineAfter(afterId: Long, limit: Int): List<FaceEntity> =
            store.sortedBy { it.faceId }.filter { it.faceId > afterId && it.clusterId == null }.take(limit)
        override suspend fun countUnclusteredOnlineFaces(): Int =
            store.count { it.clusterId == null }
        override suspend fun getMaintenanceBatchAfter(afterId: Long, limit: Int): List<FaceEntity> =
            store.sortedBy { it.faceId }.filter { it.faceId > afterId }.take(limit)
        override suspend fun getByCluster(clusterId: String): List<FaceEntity> = store.filter { it.clusterId == clusterId }
        override fun getByClusterFlow(clusterId: String): Flow<List<FaceEntity>> = flowOf(emptyList())
        override suspend fun getClusterIds(): List<String> = store.mapNotNull { it.clusterId }.distinct()
        override suspend fun getClusterSummaries(): List<FaceClusterSummary> = emptyList()
        override fun getClusterSummariesFlow(): Flow<List<FaceClusterSummary>> = flowOf(emptyList())
        override fun getHiddenClusterSummariesFlow(): Flow<List<FaceClusterSummary>> = flowOf(emptyList())
        override suspend fun getFacesForPhoto(filePath: String): List<com.renyxin.localalbum.data.db.dao.PhotoFaceRow> =
            emptyList()
        override suspend fun getFilePathsForCluster(clusterId: String): List<String> =
            store.filter { it.clusterId == clusterId }.map { it.filePath }.distinct()
        override suspend fun getPersonNameForCluster(clusterId: String): String? =
            store.firstOrNull { it.clusterId == clusterId && !it.personName.isNullOrBlank() }?.personName
        override suspend fun getRemainingClusterIdForPhoto(filePath: String): String? =
            store.firstOrNull { it.filePath == filePath && it.clusterId != null }?.clusterId
        override fun getStatsFlow(): Flow<FaceStatsSummary> = flowOf(
            FaceStatsSummary(
                totalFaces = store.size,
                clusteredFaces = store.count { it.clusterId != null && !it.clusterId.orEmpty().startsWith("pending:") },
                clusterCount = store.mapNotNull { it.clusterId }
                    .filterNot { it.startsWith("pending:") }
                    .distinct()
                    .size,
            ),
        )
        override suspend fun updateClusterIds(faceIds: List<Long>, clusterId: String) {}
        override suspend fun updateClusterIdsByFilePaths(filePaths: List<String>, clusterId: String) {}
        override suspend fun updateClusterId(faceId: Long, clusterId: String) {}
        override suspend fun reassignCluster(sourceClusterId: String, targetClusterId: String) {}
        override suspend fun removePhotoFromCluster(clusterId: String, filePath: String) {}
        override suspend fun clearAllClusterIds() {}
        override suspend fun setPersonName(clusterId: String, name: String?) {}
        override suspend fun getCount(): Int = store.size
        override suspend fun getClusteredCount(): Int = store.count { it.clusterId != null }
        override suspend fun getClusterCount(): Int = store.mapNotNull { it.clusterId }.distinct().size
        override suspend fun getExternalFaceThumbRowsAfter(
            libraryId: String,
            afterFaceId: Long,
            limit: Int,
        ): List<com.renyxin.localalbum.data.db.dao.ExternalFaceThumbRow> = emptyList()
    }

    private class FakeEmbeddingDao : EmbeddingDao {
        private val store = mutableMapOf<Pair<String, String>, MediaEmbedding>()
        override suspend fun insertEmbedding(embedding: MediaEmbedding) {
            store[embedding.filePath to embedding.spaceId] = embedding
        }
        override suspend fun insertEmbeddings(embeddings: List<MediaEmbedding>) {
            for (e in embeddings) store[e.filePath to e.spaceId] = e
        }
        override suspend fun getByFilePath(filePath: String): MediaEmbedding? =
            store.values.firstOrNull { it.filePath == filePath }
        override suspend fun getByFilePathInSpace(filePath: String, spaceId: String) =
            store[filePath to spaceId]
        override suspend fun getByFilePathsInSpace(filePaths: List<String>, spaceId: String) =
            filePaths.mapNotNull { path -> store[path to spaceId] }
        @Suppress("OVERRIDE_DEPRECATION")
        override suspend fun getAllForLegacyExport(): List<MediaEmbedding> = store.values.toList()
        override suspend fun getPaged(limit: Int, offset: Int): List<MediaEmbedding> =
            store.values.toList().drop(offset).take(limit)
        override suspend fun getPagedAfter(afterPath: String?, limit: Int): List<MediaEmbedding> =
            store.values.sortedBy { it.filePath }.filter { afterPath == null || it.filePath > afterPath }.take(limit)
        override suspend fun getPagedAfterComposite(afterPath: String?, afterSpaceId: String?, limit: Int): List<MediaEmbedding> =
            store.values
                .sortedWith(compareBy<MediaEmbedding> { it.filePath }.thenBy { it.spaceId })
                .filter {
                    afterPath == null ||
                        it.filePath > afterPath ||
                        (it.filePath == afterPath && (afterSpaceId == null || it.spaceId > afterSpaceId))
                }
                .take(limit)
        override suspend fun getPagedAfterInSpace(spaceId: String, afterPath: String?, limit: Int) =
            store.values.filter { it.spaceId == spaceId && (afterPath == null || it.filePath > afterPath) }
                .sortedBy { it.filePath }
                .take(limit)
        override suspend fun getLegacyBackfillPage(legacySpaceId: String, afterPath: String?, limit: Int) =
            getPagedAfterInSpace(legacySpaceId, afterPath, limit)
        override suspend fun updateLegacyPayloadMetadata(filePath: String, legacySpaceId: String, blob: ByteArray, providerId: String, modelId: String, dimension: Int, generation: Long, codecId: String, formatVersion: Int) = 0
        override suspend fun getAllFilePaths(): List<String> = store.keys.map { it.first }.distinct()
        override suspend fun getCount(): Int = store.size
        override suspend fun getCountInSpace(spaceId: String) = store.values.count { it.spaceId == spaceId }
        override suspend fun getCountByModelVersion(modelVersion: Int): Int =
            store.values.count { it.modelVersion == modelVersion }
        override suspend fun deleteByFilePath(filePath: String) {
            store.keys.removeAll { it.first == filePath }
        }
        override suspend fun deleteByFilePaths(filePaths: List<String>) {
            val wanted = filePaths.toHashSet()
            store.keys.removeAll { it.first in wanted }
        }
        override suspend fun deleteByFilePathsInSpace(filePaths: List<String>, spaceId: String) {
            for (p in filePaths) store.remove(p to spaceId)
        }
        override suspend fun clearAll() { store.clear() }
        override suspend fun getMissingEmbeddings(limit: Int): List<String> = emptyList()
        override suspend fun getMissingEmbeddingsInSpace(spaceId: String, limit: Int): List<String> = emptyList()
        override suspend fun getDistinctSpaces(): List<String> =
            store.values.map { it.spaceId }.filter { it.isNotEmpty() }.distinct().sorted()
        override suspend fun getStaleEmbeddings(currentVersion: Int): List<String> = emptyList()
    }

    // ---- Test data ----

    private fun makeMediaEntity(path: String): MediaEntity = MediaEntity(
        filePath = path,
        fileName = path.substringAfterLast('/'),
        mediaType = MediaType.IMAGE,
        capturedAtMs = 1719129600000L,
        modifiedAtMs = 1719129600000L,
        indexedAtMs = 1719129600000L,
        parentPath = path.substringBeforeLast('/'),
        fileSize = 1024L,
        isFavorite = true,
        isTrashed = false,
        width = 1920,
        height = 1080,
        mimeType = "image/jpeg",
        durationMs = 0L,
        latitude = 31.2304,
        longitude = 121.4737,
        make = "Google",
        model = "Pixel 8",
        sceneType = "landscape",
        qualityScore = 85.5f,
        faceClusterId = "face-1",
    )

    private fun makeFaceEntity(path: String): FaceEntity = FaceEntity(
        faceId = 1L,
        filePath = path,
        clusterId = "face-1",
        personName = "Alice",
        embedding = "0.1,0.2,0.3",
        boxLeft = 0.1f,
        boxTop = 0.2f,
        boxRight = 0.5f,
        boxBottom = 0.6f,
        detectedAtMs = 1719129600000L,
    )

    private fun makeEmbedding(path: String): MediaEmbedding = MediaEmbedding(
        filePath = path,
        embedding = "0.1,0.2,0.3,0.4",
        modelVersion = 1,
        generatedAtMs = 1719129600000L,
        source = "concept",
    )

    private fun makeFts(path: String): MediaFts = MediaFts(
        filePath = path,
        fileName = path.substringAfterLast('/'),
        parentPath = path.substringBeforeLast('/', ""),
        ocrText = "hello world",
        make = "Google",
        model = "Pixel 8",
    )

    // ---- Tests ----

    @Test
    fun `export to JSON produces valid structure with correct counts`() = runBlocking {
        val mediaDao = FakeMediaDao()
        val faceDao = FakeFaceDao()
        val embeddingDao = FakeEmbeddingDao()

        mediaDao.insertAll(listOf(makeMediaEntity("/photos/a.jpg"), makeMediaEntity("/photos/b.jpg")))
        mediaDao.insertFtsEntry("/photos/a.jpg", "a.jpg", "/photos", "hello world", "Google", "Pixel 8")
        mediaDao.insertFtsEntry("/photos/b.jpg", "b.jpg", "/photos", "hello world", "Google", "Pixel 8")
        faceDao.insertFaces(listOf(makeFaceEntity("/photos/a.jpg")))
        embeddingDao.insertEmbeddings(listOf(makeEmbedding("/photos/a.jpg"), makeEmbedding("/photos/b.jpg")))

        val exporter = DatabaseExporter(mediaDao, faceDao, embeddingDao)
        val json = exporter.exportToJson("TestDevice")

        val root = org.json.JSONObject(json)
        assertEquals(DatabaseExporter.EXPORT_FORMAT_VERSION, root.getInt("version"))
        assertEquals("TestDevice", root.getString("deviceModel"))
        assertNotNull(root.getString("exportedAt"))

        val counts = root.getJSONObject("counts")
        assertEquals(2, counts.getInt("media"))
        assertEquals(1, counts.getInt("faces"))
        assertEquals(2, counts.getInt("embeddings"))
        assertEquals(2, counts.getInt("fts"))
    }

    @Test
    fun `export to file writes valid JSON`() = runBlocking {
        val mediaDao = FakeMediaDao()
        mediaDao.insertAll(listOf(makeMediaEntity("/photos/test.jpg")))

        val exporter = DatabaseExporter(mediaDao, null, null)
        val tempFile = File.createTempFile("export_test", ".json")
        tempFile.deleteOnExit()

        val result = exporter.exportToFile(tempFile, "TestDevice")
        assertTrue(result.success)
        assertEquals(tempFile.absolutePath, result.filePath)
        assertEquals(1, result.mediaCount)
        assertTrue(tempFile.exists())
        assertTrue(tempFile.length() > 0)
    }

    @Test
    fun `import from JSON restores all data correctly`() = runBlocking {
        val sourceMediaDao = FakeMediaDao()
        val sourceFaceDao = FakeFaceDao()
        val sourceEmbeddingDao = FakeEmbeddingDao()

        sourceMediaDao.insertAll(listOf(makeMediaEntity("/photos/a.jpg"), makeMediaEntity("/photos/b.jpg")))
        sourceMediaDao.insertFtsEntry("/photos/a.jpg", "a.jpg", "/photos", "hello world", "Google", "Pixel 8")
        sourceMediaDao.insertFtsEntry("/photos/b.jpg", "b.jpg", "/photos", "hello world", "Google", "Pixel 8")
        sourceFaceDao.insertFaces(listOf(makeFaceEntity("/photos/a.jpg")))
        sourceEmbeddingDao.insertEmbeddings(listOf(makeEmbedding("/photos/a.jpg")))

        val exporter = DatabaseExporter(sourceMediaDao, sourceFaceDao, sourceEmbeddingDao)
        val json = exporter.exportToJson("SourceDevice")

        // Import into fresh DAOs
        val targetMediaDao = FakeMediaDao()
        val targetFaceDao = FakeFaceDao()
        val targetEmbeddingDao = FakeEmbeddingDao()
        val importer = DatabaseImporter(targetMediaDao, targetFaceDao, targetEmbeddingDao)

        val result = importer.importFromJson(json)

        assertTrue(result.success)
        assertEquals(2, result.mediaCount)
        assertEquals(1, result.faceCount)
        assertEquals(1, result.embeddingCount)
        assertEquals(2, result.ftsCount)

        // Verify media data
        val restoredMedia = targetMediaDao.getPaged(100, 0)
        assertEquals(2, restoredMedia.size)
        val entity = restoredMedia.find { it.filePath == "/photos/a.jpg" }
        assertNotNull(entity)
        assertEquals("Pixel 8", entity!!.model)
        assertEquals("landscape", entity.sceneType)
        assertEquals(85.5f, entity.qualityScore, 0.01f)
        assertTrue(entity.isFavorite)
        assertEquals("face-1", entity.faceClusterId)

        // Verify face data
        val restoredFaces = targetFaceDao.getPaged(100, 0)
        assertEquals(1, restoredFaces.size)
        assertEquals("Alice", restoredFaces[0].personName)

        // Verify embedding data
        val restoredEmbeddings = targetEmbeddingDao.getPaged(100, 0)
        assertEquals(1, restoredEmbeddings.size)
        assertEquals("0.1,0.2,0.3,0.4", restoredEmbeddings[0].embedding)

        // Verify FTS data
        val restoredFts = targetMediaDao.getAllFtsEntries()
        assertEquals(2, restoredFts.size)
        val restoredA = restoredFts.find { it.filePath == "/photos/a.jpg" }
        assertEquals("/photos", restoredA?.parentPath)
        assertEquals("hello world", restoredA?.ocrText)
    }

    @Test
    fun `import rejects unsupported format version`() = runBlocking {
        val mediaDao = FakeMediaDao()
        val importer = DatabaseImporter(mediaDao, null, null)

        val badJson = """{"version": 999, "mediaItems": []}"""
        val result = importer.importFromJson(badJson)

        assertFalse(result.success)
        assertNotNull(result.errorMessage)
        assertTrue(result.errorMessage!!.contains("版本"))
    }

    @Test
    fun `import from file reads and restores data`() = runBlocking {
        val sourceMediaDao = FakeMediaDao()
        sourceMediaDao.insertAll(listOf(makeMediaEntity("/photos/file_test.jpg")))

        val exporter = DatabaseExporter(sourceMediaDao, null, null)
        val tempFile = File.createTempFile("import_test", ".json")
        tempFile.deleteOnExit()
        exporter.exportToFile(tempFile, "FileTestDevice")

        val targetMediaDao = FakeMediaDao()
        val importer = DatabaseImporter(targetMediaDao, null, null)
        val result = importer.importFromFile(tempFile)

        assertTrue(result.success)
        assertEquals(1, result.mediaCount)
        assertEquals(1, targetMediaDao.getPaged(100, 0).size)
    }

    @Test
    fun `ZIP NDJSON backup round trip streams all tables`() = runBlocking {
        val sourceMediaDao = FakeMediaDao()
        val sourceFaceDao = FakeFaceDao()
        val sourceEmbeddingDao = FakeEmbeddingDao()
        val first = makeMediaEntity("/photos/stream-a.jpg")
        val second = makeMediaEntity("/photos/stream-b.jpg")
        sourceMediaDao.insertAll(listOf(first, second))
        sourceMediaDao.insertFtsAll(listOf(makeFts(first.filePath), makeFts(second.filePath)))
        sourceFaceDao.insertFaces(listOf(makeFaceEntity(first.filePath)))
        sourceEmbeddingDao.insertEmbeddings(listOf(makeEmbedding(first.filePath)))

        val backup = File.createTempFile("stream_backup", ".zip")
        backup.deleteOnExit()
        val export = DatabaseExporter(sourceMediaDao, sourceFaceDao, sourceEmbeddingDao)
            .exportToFile(backup, "StreamDevice")
        assertTrue(export.success)
        ZipFile(backup).use { zip ->
            val manifestEntry = zip.getEntry("manifest.json")
            assertNotNull(manifestEntry)
            assertNotNull(zip.getEntry("media.ndjson"))
            assertNotNull(zip.getEntry("faces.ndjson"))
            assertNotNull(zip.getEntry("embeddings.ndjson"))
            assertNotNull(zip.getEntry("fts.ndjson"))
            val manifest = org.json.JSONObject(
                zip.getInputStream(manifestEntry).bufferedReader().use { it.readText() },
            )
            val mediaMeta = manifest.getJSONObject("entries").getJSONObject("media.ndjson")
            assertEquals(2, mediaMeta.getInt("lines"))
            assertTrue(mediaMeta.getLong("bytes") > 0)
            assertEquals(64, mediaMeta.getString("sha256").length)
        }

        val targetMediaDao = FakeMediaDao()
        val targetFaceDao = FakeFaceDao()
        val targetEmbeddingDao = FakeEmbeddingDao()
        val importer = DatabaseImporter(targetMediaDao, targetFaceDao, targetEmbeddingDao)
        assertTrue(importer.validateFile(backup).second == null)
        val restored = importer.importFromFile(backup)
        assertTrue(restored.success)
        assertEquals(2, restored.mediaCount)
        assertEquals(1, restored.faceCount)
        assertEquals(1, restored.embeddingCount)
        assertEquals(2, restored.ftsCount)
        assertEquals(2, targetMediaDao.getPaged(100, 0).size)
        assertEquals(1, targetFaceDao.getPaged(100, 0).size)
        assertEquals(1, targetEmbeddingDao.getPaged(100, 0).size)
    }

    @Test
    fun `tampered ZIP entry is rejected before restore`() = runBlocking {
        val mediaDao = FakeMediaDao()
        mediaDao.insertAll(listOf(makeMediaEntity("/photos/tamper.jpg")))
        val original = File.createTempFile("stream_original", ".zip")
        val tampered = File.createTempFile("stream_tampered", ".zip")
        DatabaseExporter(mediaDao).exportToFile(original)

        java.util.zip.ZipOutputStream(tampered.outputStream()).use { output ->
            ZipFile(original).use { input ->
                input.entries().asSequence().forEach { entry ->
                    output.putNextEntry(java.util.zip.ZipEntry(entry.name))
                    val bytes = input.getInputStream(entry).readBytes()
                    output.write(if (entry.name == "media.ndjson") bytes + "{}\n".toByteArray() else bytes)
                    output.closeEntry()
                }
            }
        }
        val (counts, error) = DatabaseImporter(FakeMediaDao()).validateFile(tampered)
        assertNull(counts)
        assertTrue(error?.contains("完整性校验失败") == true)
    }

    @Test
    fun `validate file returns counts for valid JSON`() = runBlocking {
        val sourceMediaDao = FakeMediaDao()
        sourceMediaDao.insertAll(listOf(makeMediaEntity("/photos/validate.jpg")))

        val exporter = DatabaseExporter(sourceMediaDao, null, null)
        val tempFile = File.createTempFile("validate_test", ".json")
        tempFile.deleteOnExit()
        exporter.exportToFile(tempFile, "ValidateDevice")

        val targetMediaDao = FakeMediaDao()
        val importer = DatabaseImporter(targetMediaDao, null, null)
        val (counts, error) = importer.validateFile(tempFile)

        assertNull(error)
        assertNotNull(counts)
        assertEquals(1, counts!!.getInt("media"))
    }

    @Test
    fun `validate file returns error for invalid JSON`() {
        val tempFile = File.createTempFile("invalid_test", ".json")
        tempFile.deleteOnExit()
        tempFile.writeText("not valid json {{{")

        val mediaDao = FakeMediaDao()
        val importer = DatabaseImporter(mediaDao, null, null)
        val (counts, error) = importer.validateFile(tempFile)

        assertNull(counts)
        assertNotNull(error)
    }

    @Test
    fun `export with empty database produces valid empty JSON`() = runBlocking {
        val mediaDao = FakeMediaDao()
        val exporter = DatabaseExporter(mediaDao, null, null)
        val json = exporter.exportToJson("EmptyDevice")

        val root = org.json.JSONObject(json)
        val counts = root.getJSONObject("counts")
        assertEquals(0, counts.getInt("media"))
        assertEquals(0, counts.getInt("faces"))
        assertEquals(0, counts.getInt("embeddings"))
        assertEquals(0, counts.getInt("fts"))
    }

    @Test
    fun `round trip preserves nullable fields correctly`() = runBlocking {
        val mediaDao = FakeMediaDao()
        // Entity with null fields
        val entity = MediaEntity(
            filePath = "/photos/nulls.jpg",
            fileName = "nulls.jpg",
            mediaType = MediaType.VIDEO,
            capturedAtMs = 1000L,
            modifiedAtMs = 2000L,
            parentPath = "/photos",
            latitude = null,
            longitude = null,
            make = null,
            model = null,
            sceneType = null,
            ocrText = null,
            faceClusterId = null,
        )
        mediaDao.insertAll(listOf(entity))

        val exporter = DatabaseExporter(mediaDao, null, null)
        val json = exporter.exportToJson("NullTest")

        val targetMediaDao = FakeMediaDao()
        val importer = DatabaseImporter(targetMediaDao, null, null)
        val result = importer.importFromJson(json)

        assertTrue(result.success)
        val restored = targetMediaDao.getByFilePathLight("/photos/nulls.jpg")
        assertNotNull(restored)
        assertNull(restored!!.latitude)
        assertNull(restored.make)
        assertNull(restored.sceneType)
        assertNull(restored.ocrText)
        assertEquals(MediaType.VIDEO, restored.mediaType)
    }
}
