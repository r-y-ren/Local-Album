package com.renyxin.localalbum.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import com.renyxin.localalbum.data.db.dao.AlbumSnapshotDao
import com.renyxin.localalbum.data.db.dao.AnalysisStateDao
import com.renyxin.localalbum.data.db.dao.BackupStagingDao
import com.renyxin.localalbum.data.db.dao.AnalysisTaskDao
import com.renyxin.localalbum.data.db.dao.CustomAlbumDao
import com.renyxin.localalbum.data.db.dao.DeletionTombstoneDao
import com.renyxin.localalbum.data.db.dao.DuplicateMaintenanceDao
import com.renyxin.localalbum.data.db.dao.EmbeddingDao
import com.renyxin.localalbum.data.db.dao.EnhancementOutboxDao
import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.dao.FaceClusterTagDao
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.FeatureStoreDao
import com.renyxin.localalbum.data.db.dao.ImportStagingDao
import com.renyxin.localalbum.data.db.dao.HomeMediaSnapshotDao
import com.renyxin.localalbum.data.db.dao.LanUpgradeCheckpointDao
import com.renyxin.localalbum.data.db.dao.LibraryPipelineDao
import com.renyxin.localalbum.data.db.dao.LibraryVolumeDao
import com.renyxin.localalbum.data.db.dao.MediaChangeDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.dao.MediaEngagementDao
import com.renyxin.localalbum.data.db.dao.PendingPortableDeltaDao
import com.renyxin.localalbum.data.db.dao.PluginManifestDao
import com.renyxin.localalbum.data.db.dao.RemoteCacheDao
import com.renyxin.localalbum.data.db.dao.ScanRunDao
import com.renyxin.localalbum.data.db.dao.ScanStagingDao
import com.renyxin.localalbum.data.db.dao.SemanticDao
import com.renyxin.localalbum.data.db.dao.SyncDeviceCursorDao
import com.renyxin.localalbum.data.db.dao.ThumbnailCacheDao
import com.renyxin.localalbum.data.db.dao.ThumbnailTaskDao
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.db.dao.VideoSegmentEmbeddingDao
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotDirectoryEntity
import com.renyxin.localalbum.data.db.entity.AlbumSnapshotMetaEntity
import com.renyxin.localalbum.data.db.entity.AnalysisStateEntity
import com.renyxin.localalbum.data.db.entity.AnalysisTaskEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity
import com.renyxin.localalbum.data.db.entity.CustomAlbumMediaEntity
import com.renyxin.localalbum.data.db.entity.DeletionTombstoneEntity
import com.renyxin.localalbum.data.db.entity.DuplicateGroupEntity
import com.renyxin.localalbum.data.db.entity.DuplicateHashStagingEntity
import com.renyxin.localalbum.data.db.entity.DuplicateMemberEntity
import com.renyxin.localalbum.data.db.entity.EnhancementOutboxEntity
import com.renyxin.localalbum.data.db.entity.MaintenanceRunEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterPrototypeEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterTagEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import com.renyxin.localalbum.data.db.entity.FeatureStoreEntity
import com.renyxin.localalbum.data.db.entity.ImportEmbeddingStagingEntity
import com.renyxin.localalbum.data.db.entity.ImportFaceStagingEntity
import com.renyxin.localalbum.data.db.entity.ImportFtsStagingEntity
import com.renyxin.localalbum.data.db.entity.ImportMediaStagingEntity
import com.renyxin.localalbum.data.db.entity.HomeMediaSnapshotEntity
import com.renyxin.localalbum.data.db.entity.LanUpgradeCheckpointEntity
import com.renyxin.localalbum.data.db.entity.LibraryPipelineEntity
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.db.entity.MediaChangeEventEntity
import com.renyxin.localalbum.data.db.entity.MediaEmbedding
import com.renyxin.localalbum.data.db.entity.MediaEngagementSignalEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.MediaStoreReferenceEntity
import com.renyxin.localalbum.data.db.entity.MediaFts
import com.renyxin.localalbum.data.db.entity.MediaTagRefEntity
import com.renyxin.localalbum.data.db.entity.PendingPortableDeltaEntity
import com.renyxin.localalbum.data.db.entity.PluginManifestEntity
import com.renyxin.localalbum.data.db.entity.RemoteCacheEntryEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterGenerationEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterMemberEntity
import com.renyxin.localalbum.data.db.entity.SemanticClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity
import com.renyxin.localalbum.data.db.entity.SemanticMaintenanceRunEntity
import com.renyxin.localalbum.data.db.entity.ScanRunEntity
import com.renyxin.localalbum.data.db.entity.ScanStagingEntity
import com.renyxin.localalbum.data.db.entity.SyncDeviceCursorEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailCacheEntryEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailLaneWakeEntity
import com.renyxin.localalbum.data.db.entity.ThumbnailTaskEntity
import com.renyxin.localalbum.data.db.entity.UserTagEntity
import com.renyxin.localalbum.data.db.entity.VideoSegmentEmbeddingEntity

@Database(
    entities = [
        MediaEntity::class,
        MediaFts::class,
        FaceEntity::class,
        MediaEmbedding::class,
        FeatureStoreEntity::class,
        PluginManifestEntity::class,
        AnalysisStateEntity::class,
        ThumbnailTaskEntity::class,
        ThumbnailCacheEntryEntity::class,
        AnalysisTaskEntity::class,
        ScanRunEntity::class,
        ScanStagingEntity::class,
        ImportMediaStagingEntity::class,
        ImportFaceStagingEntity::class,
        ImportEmbeddingStagingEntity::class,
        ImportFtsStagingEntity::class,
        MaintenanceRunEntity::class,
        DuplicateHashStagingEntity::class,
        DuplicateGroupEntity::class,
        DuplicateMemberEntity::class,
        FaceClusterMetaEntity::class,
        FaceClusterPrototypeEntity::class,
        SemanticIndexMetaEntity::class,
        SemanticMaintenanceRunEntity::class,
        SemanticClusterGenerationEntity::class,
        SemanticClusterMetaEntity::class,
        SemanticClusterMemberEntity::class,
        DeletionTombstoneEntity::class,
        com.renyxin.localalbum.data.db.entity.BackupImportStagingEntity::class,
        AlbumSnapshotDirectoryEntity::class,
        AlbumSnapshotMetaEntity::class,
        MediaChangeEventEntity::class,
        MediaStoreReferenceEntity::class,
        EnhancementOutboxEntity::class,
        LibraryPipelineEntity::class,
        HomeMediaSnapshotEntity::class,
        ThumbnailLaneWakeEntity::class,
        CustomAlbumEntity::class,
        CustomAlbumMediaEntity::class,
        UserTagEntity::class,
        MediaTagRefEntity::class,
        LibraryVolumeEntity::class,
        VideoSegmentEmbeddingEntity::class,
        FaceClusterTagEntity::class,
        SyncDeviceCursorEntity::class,
        LanUpgradeCheckpointEntity::class,
        PendingPortableDeltaEntity::class,
        RemoteCacheEntryEntity::class,
        MediaEngagementSignalEntity::class,
    ],
    version = 39,
    exportSchema = true,
)
/**
 * 应用主数据库（Room，schema version 39，exportSchema = true）。
 *
 * 单例入口见 [getDatabase]；全部 DAO 通过 abstract 访问器暴露。
 *
 * ## 迁移规则（新增 schema 变更的固定流程）
 * 1. 新增一个 `MIGRATION_N_N+1`（object : Migration(N, N+1)）并附 KDoc 说明变更内容；
 * 2. **必须**同步追加到 [getDatabase] 的 `addMigrations(...)` 数组——遗漏会导致升级路径
 *    抛异常（本项目已配置升级缺失迁移时抛异常而非静默清库，仅降级允许销毁重建）；
 * 3. bump `@Database(version = ...)` 并重新编译生成 `app/schemas/.../{N+1}.json`；
 * 4. 验证导出的 schema JSON 与预期 diff 一致（历史版本 31/32.json 为参照）。
 *
 * companion object 中 MIGRATION_8_9 … MIGRATION_36_37 迁移链集中声明，
 * 为刻意保留：Room Migration 数组需静态引用，拆文件收益低且有 exportSchema 回归风险。
 */
abstract class AppDatabase : RoomDatabase() {
    abstract fun mediaDao(): MediaDao
    abstract fun faceDao(): FaceDao
    abstract fun embeddingDao(): EmbeddingDao
    abstract fun featureStoreDao(): FeatureStoreDao
    abstract fun pluginManifestDao(): PluginManifestDao
    abstract fun analysisStateDao(): AnalysisStateDao
    abstract fun thumbnailTaskDao(): ThumbnailTaskDao
    abstract fun thumbnailCacheDao(): ThumbnailCacheDao
    abstract fun analysisTaskDao(): AnalysisTaskDao
    abstract fun scanRunDao(): ScanRunDao
    abstract fun libraryPipelineDao(): LibraryPipelineDao
    abstract fun homeMediaSnapshotDao(): HomeMediaSnapshotDao
    abstract fun scanStagingDao(): ScanStagingDao
    abstract fun mediaChangeDao(): MediaChangeDao
    abstract fun enhancementOutboxDao(): EnhancementOutboxDao
    abstract fun albumSnapshotDao(): AlbumSnapshotDao
    abstract fun importStagingDao(): ImportStagingDao
    abstract fun backupStagingDao(): BackupStagingDao
    abstract fun duplicateMaintenanceDao(): DuplicateMaintenanceDao
    abstract fun faceClusterDao(): FaceClusterDao
    abstract fun semanticDao(): SemanticDao
    abstract fun deletionTombstoneDao(): DeletionTombstoneDao
    abstract fun customAlbumDao(): CustomAlbumDao
    abstract fun userTagDao(): UserTagDao
    abstract fun libraryVolumeDao(): LibraryVolumeDao
    abstract fun videoSegmentEmbeddingDao(): VideoSegmentEmbeddingDao
    abstract fun faceClusterTagDao(): FaceClusterTagDao
    abstract fun syncDeviceCursorDao(): SyncDeviceCursorDao
    abstract fun lanUpgradeCheckpointDao(): LanUpgradeCheckpointDao
    abstract fun pendingPortableDeltaDao(): PendingPortableDeltaDao
    abstract fun remoteCacheDao(): RemoteCacheDao
    abstract fun mediaEngagementDao(): MediaEngagementDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * Migration 8 → 9：新增 feature_store 通用异构存储表（Phase 1.3）。
         *
         * 该表用于持久化由外部未知模型插件生成的任意维度特征向量、
         * 自定义分类标签、特殊坐标等异构数据，消除对固定表结构的依赖。
         */
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS feature_store (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        filePath TEXT NOT NULL,
                        pluginId TEXT NOT NULL,
                        featureType TEXT NOT NULL,
                        dataJson TEXT NOT NULL,
                        schemaJson TEXT NOT NULL,
                        modelVersion INTEGER NOT NULL DEFAULT 1,
                        generatedAtMs INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())

                db.execSQL("""
                    CREATE UNIQUE INDEX IF NOT EXISTS index_feature_store_filePath_pluginId
                    ON feature_store(filePath, pluginId)
                """.trimIndent())

                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_feature_store_pluginId
                    ON feature_store(pluginId)
                """.trimIndent())

                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_feature_store_featureType
                    ON feature_store(featureType)
                """.trimIndent())

                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_feature_store_modelVersion
                    ON feature_store(modelVersion)
                """.trimIndent())
            }
        }

        /**
         * Migration 9 → 10：新增 plugin_manifest 表（Phase 4.2）。
         *
         * 持久化用户通过可视化向导或 JSON 编辑器导入的第三方 AI 插件配置。
         */
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS plugin_manifest (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        pluginId TEXT NOT NULL,
                        manifestJson TEXT NOT NULL,
                        isEnabled INTEGER NOT NULL DEFAULT 1,
                        pipelineStage TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL DEFAULT 0,
                        updatedAtMs INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())

                db.execSQL("""
                    CREATE UNIQUE INDEX IF NOT EXISTS index_plugin_manifest_pluginId
                    ON plugin_manifest(pluginId)
                """.trimIndent())

                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_plugin_manifest_isEnabled
                    ON plugin_manifest(isEnabled)
                """.trimIndent())

                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_plugin_manifest_pipelineStage
                    ON plugin_manifest(pipelineStage)
                """.trimIndent())
            }
        }

        /**
         * Migration 10 → 11：plugin_manifest 表新增 orderIndex 列（Phase 5 R1）。
         *
         * 支持同一 pipelineStage 内多个插件的执行顺序调整。
         * 现有行默认 orderIndex = 0。
         */
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    ALTER TABLE plugin_manifest ADD COLUMN orderIndex INTEGER NOT NULL DEFAULT 0
                """.trimIndent())
            }
        }

        /**
         * Migration 11 → 12：新增 analysis_state 表（Phase 1 断点续跑）。
         *
         * 持久化 (filePath, stageId) 粒度的分析阶段完成状态，进程重启后据此跳过已完成阶段。
         */
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS analysis_state (
                        filePath TEXT NOT NULL,
                        stageId TEXT NOT NULL,
                        status TEXT NOT NULL,
                        modelVersion INTEGER NOT NULL DEFAULT 1,
                        updatedAtMs INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(filePath, stageId)
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_analysis_state_stageId
                    ON analysis_state(stageId)
                """.trimIndent())
                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_analysis_state_status
                    ON analysis_state(status)
                """.trimIndent())
                db.execSQL("""
                    CREATE INDEX IF NOT EXISTS index_analysis_state_modelVersion
                    ON analysis_state(modelVersion)
                """.trimIndent())
            }
        }

        /**
         * Migration 12 → 13：移除 media_items.similarGroupId 列。
         *
         * 相似照片功能已移除，仅保留基于 SHA-256 的完全重复检测（运行时计算，不持久化）。
         * SQLite 不支持 ALTER TABLE DROP COLUMN（Android API < 35），需重建表。
         */
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. 创建不含 similarGroupId 的新表
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS media_items_new (
                        filePath TEXT NOT NULL PRIMARY KEY,
                        fileName TEXT NOT NULL,
                        mediaType TEXT NOT NULL,
                        capturedAtMs INTEGER NOT NULL,
                        modifiedAtMs INTEGER NOT NULL,
                        indexedAtMs INTEGER NOT NULL,
                        parentPath TEXT NOT NULL,
                        fileSize INTEGER NOT NULL,
                        isFavorite INTEGER NOT NULL DEFAULT 0,
                        isTrashed INTEGER NOT NULL DEFAULT 0,
                        width INTEGER NOT NULL,
                        height INTEGER NOT NULL,
                        mimeType TEXT NOT NULL,
                        durationMs INTEGER NOT NULL,
                        latitude REAL,
                        longitude REAL,
                        make TEXT,
                        model TEXT,
                        aperture TEXT,
                        focalLength TEXT,
                        iso TEXT,
                        exposureTime TEXT,
                        orientation INTEGER NOT NULL,
                        sceneType TEXT,
                        thumbnailPath TEXT,
                        fingerprintHead TEXT,
                        perceptualHash INTEGER NOT NULL DEFAULT 0,
                        ocrText TEXT,
                        qualityScore REAL NOT NULL DEFAULT 0.0,
                        deletedAtMs INTEGER NOT NULL DEFAULT 0,
                        isCorrupted INTEGER NOT NULL DEFAULT 0,
                        faceClusterId TEXT
                    )
                """.trimIndent())
                // 2. 复制数据（排除 similarGroupId）
                db.execSQL("""
                    INSERT INTO media_items_new (
                        filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                        parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType,
                        durationMs, latitude, longitude, make, model, aperture, focalLength,
                        iso, exposureTime, orientation, sceneType, thumbnailPath, fingerprintHead,
                        perceptualHash, ocrText, qualityScore, deletedAtMs,
                        isCorrupted, faceClusterId
                    )
                    SELECT
                        filePath, fileName, mediaType, capturedAtMs, modifiedAtMs, indexedAtMs,
                        parentPath, fileSize, isFavorite, isTrashed, width, height, mimeType,
                        durationMs, latitude, longitude, make, model, aperture, focalLength,
                        iso, exposureTime, orientation, sceneType, thumbnailPath, fingerprintHead,
                        perceptualHash, ocrText, qualityScore, deletedAtMs,
                        isCorrupted, faceClusterId
                    FROM media_items
                """.trimIndent())
                // 3. 删除旧表
                db.execSQL("DROP TABLE media_items")
                // 4. 重命名新表
                db.execSQL("ALTER TABLE media_items_new RENAME TO media_items")
                // 5. 重建索引
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_capturedAtMs ON media_items(capturedAtMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_parentPath ON media_items(parentPath)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_isFavorite ON media_items(isFavorite)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_isTrashed ON media_items(isTrashed)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_mediaType ON media_items(mediaType)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_sceneType ON media_items(sceneType)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_fileSize ON media_items(fileSize)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_modifiedAtMs ON media_items(modifiedAtMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_isCorrupted ON media_items(isCorrupted)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_faceClusterId ON media_items(faceClusterId)")
            }
        }

        /**
         * Migration 13 → 14：为大图库的分页时间线、收藏、目录和场景筛选补充复合索引。
         * 仅创建索引，不改变媒体内容，因此升级不会触发重扫或丢失用户分析结果。
         */
        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_isTrashed_capturedAtMs ON media_items(isTrashed, capturedAtMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_isFavorite_isTrashed_capturedAtMs ON media_items(isFavorite, isTrashed, capturedAtMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_parentPath_isTrashed_capturedAtMs ON media_items(parentPath, isTrashed, capturedAtMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_mediaType_isTrashed_capturedAtMs ON media_items(mediaType, isTrashed, capturedAtMs)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_sceneType_isTrashed_capturedAtMs ON media_items(sceneType, isTrashed, capturedAtMs)")
            }
        }

        /**
         * Migration 14 → 15：为语义向量添加 Float32 BLOB 存储。
         * 旧 CSV 字段保留，查询端对未迁移记录回退解析，不阻塞升级后的立即搜索。
         */
        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE media_embeddings ADD COLUMN embeddingBlob BLOB")
            }
        }

        /** Migration 15 → 16：新增可领取、可退避、可收敛的持久化缩略图任务表。 */
        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS thumbnail_tasks (
                        taskId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        filePath TEXT NOT NULL,
                        sizeClass TEXT NOT NULL,
                        sourceVersion TEXT NOT NULL,
                        mediaType TEXT NOT NULL,
                        priority INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        attemptCount INTEGER NOT NULL,
                        nextRetryAt INTEGER NOT NULL,
                        leaseUntil INTEGER NOT NULL,
                        leaseToken TEXT,
                        lastError TEXT,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_thumbnail_tasks_filePath_sizeClass_sourceVersion ON thumbnail_tasks(filePath, sizeClass, sourceVersion)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_thumbnail_tasks_status_nextRetryAt_priority ON thumbnail_tasks(status, nextRetryAt, priority)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_thumbnail_tasks_leaseUntil ON thumbnail_tasks(leaseUntil)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_thumbnail_tasks_leaseToken ON thumbnail_tasks(leaseToken)")
                val now = System.currentTimeMillis()
                db.execSQL("""
                    INSERT OR IGNORE INTO thumbnail_tasks
                        (filePath, sizeClass, sourceVersion, mediaType, priority, status,
                         attemptCount, nextRetryAt, leaseUntil, leaseToken, lastError, createdAt, updatedAt)
                    SELECT filePath, 'grid', modifiedAtMs || ':' || fileSize, mediaType, 0, 'PENDING',
                           0, 0, 0, NULL, NULL, $now, $now
                    FROM media_items WHERE thumbnailPath IS NULL AND isTrashed = 0
                """.trimIndent())
            }
        }

        /** Migration 16 → 17：扫描代次与可恢复分析任务基础设施。 */
        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE media_items ADD COLUMN scanGeneration INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_scanGeneration ON media_items(scanGeneration)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS analysis_tasks (
                        taskId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        filePath TEXT NOT NULL,
                        sourceVersion TEXT NOT NULL,
                        priority INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        attemptCount INTEGER NOT NULL,
                        nextRetryAt INTEGER NOT NULL,
                        leaseUntil INTEGER NOT NULL,
                        leaseToken TEXT,
                        lastError TEXT,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_analysis_tasks_filePath_sourceVersion ON analysis_tasks(filePath, sourceVersion)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_analysis_tasks_status_nextRetryAt_priority ON analysis_tasks(status, nextRetryAt, priority)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_analysis_tasks_leaseUntil ON analysis_tasks(leaseUntil)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_analysis_tasks_leaseToken ON analysis_tasks(leaseToken)")
                val now = System.currentTimeMillis()
                db.execSQL("""
                    INSERT OR IGNORE INTO analysis_tasks
                        (filePath, sourceVersion, priority, status, attemptCount, nextRetryAt,
                         leaseUntil, leaseToken, lastError, createdAt, updatedAt)
                    SELECT filePath, modifiedAtMs || ':' || fileSize, 0, 'PENDING', 0, 0,
                           0, NULL, NULL, $now, $now
                    FROM media_items WHERE mediaType = 'IMAGE' AND isTrashed = 0
                """.trimIndent())
            }
        }

        /** Migration 17 → 18：新增扫描运行状态机，作为孤儿删除的完整性门禁。 */
        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS scan_runs (
                        scanId TEXT NOT NULL PRIMARY KEY,
                        generation INTEGER NOT NULL,
                        scanType TEXT NOT NULL,
                        status TEXT NOT NULL,
                        mediaStoreCompleted INTEGER NOT NULL,
                        fileSystemCompleted INTEGER NOT NULL,
                        startedAt INTEGER NOT NULL,
                        completedAt INTEGER NOT NULL,
                        errorType TEXT
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_scan_runs_status_startedAt ON scan_runs(status, startedAt)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_scan_runs_generation ON scan_runs(generation)")
            }
        }

        /** Migration 18 → 19：新增扫描 staging，双来源去重不再依赖全量内存 Map。 */
        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS scan_staging (
                        scanId TEXT NOT NULL,
                        filePath TEXT NOT NULL,
                        sourceMask INTEGER NOT NULL,
                        mediaStoreJson TEXT,
                        fileSystemJson TEXT,
                        PRIMARY KEY(scanId, filePath)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_scan_staging_scanId_filePath ON scan_staging(scanId, filePath)")
            }
        }

        /** Migration 19 → 20：分析任务加入 pipeline scope 与旧 sourceVersion 淘汰语义。 */
        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE analysis_tasks ADD COLUMN pipelineScope TEXT NOT NULL DEFAULT 'core:v1'")
                db.execSQL("DROP INDEX IF EXISTS index_analysis_tasks_filePath_sourceVersion")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_analysis_tasks_filePath_sourceVersion_pipelineScope ON analysis_tasks(filePath, sourceVersion, pipelineScope)")
            }
        }

        /** Migration 20 → 21：新增四张 generation 隔离的覆盖式导入 staging 表。 */
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS import_media_staging (
                        generation TEXT NOT NULL, filePath TEXT NOT NULL, fileName TEXT NOT NULL,
                        mediaType TEXT NOT NULL, capturedAtMs INTEGER NOT NULL, modifiedAtMs INTEGER NOT NULL,
                        indexedAtMs INTEGER NOT NULL, parentPath TEXT NOT NULL, fileSize INTEGER NOT NULL,
                        isFavorite INTEGER NOT NULL, isTrashed INTEGER NOT NULL, width INTEGER NOT NULL,
                        height INTEGER NOT NULL, mimeType TEXT NOT NULL, durationMs INTEGER NOT NULL,
                        latitude REAL, longitude REAL, make TEXT, model TEXT, aperture TEXT, focalLength TEXT,
                        iso TEXT, exposureTime TEXT, orientation INTEGER NOT NULL, sceneType TEXT,
                        thumbnailPath TEXT, fingerprintHead TEXT, perceptualHash INTEGER NOT NULL,
                        ocrText TEXT, qualityScore REAL NOT NULL, deletedAtMs INTEGER NOT NULL,
                        isCorrupted INTEGER NOT NULL, faceClusterId TEXT, scanGeneration INTEGER NOT NULL,
                        PRIMARY KEY(generation, filePath)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_import_media_staging_generation ON import_media_staging(generation)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS import_face_staging (
                        stagingId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, generation TEXT NOT NULL,
                        faceId INTEGER NOT NULL, filePath TEXT NOT NULL, clusterId TEXT, personName TEXT,
                        embedding TEXT NOT NULL, boxLeft REAL NOT NULL, boxTop REAL NOT NULL,
                        boxRight REAL NOT NULL, boxBottom REAL NOT NULL, thumbnailPath TEXT,
                        detectedAtMs INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_import_face_staging_generation ON import_face_staging(generation)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS import_embedding_staging (
                        generation TEXT NOT NULL, filePath TEXT NOT NULL, embedding TEXT NOT NULL,
                        modelVersion INTEGER NOT NULL, generatedAtMs INTEGER NOT NULL, source TEXT NOT NULL,
                        embeddingBlob BLOB, PRIMARY KEY(generation, filePath)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_import_embedding_staging_generation ON import_embedding_staging(generation)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS import_fts_staging (
                        stagingId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, generation TEXT NOT NULL,
                        filePath TEXT NOT NULL, fileName TEXT NOT NULL, ocrText TEXT, make TEXT, model TEXT
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_import_fts_staging_generation ON import_fts_staging(generation)")
            }
        }

        /** Migration 21 → 22：新增 generation 隔离、可恢复的完全重复离线维护任务与结果。 */
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS maintenance_runs (
                        taskType TEXT NOT NULL, generation INTEGER NOT NULL, status TEXT NOT NULL,
                        cursorPath TEXT, scannedCount INTEGER NOT NULL, eligibleCount INTEGER NOT NULL,
                        failedCount INTEGER NOT NULL, groupCount INTEGER NOT NULL, memberCount INTEGER NOT NULL,
                        error TEXT, startedAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL,
                        completedAt INTEGER NOT NULL, isActive INTEGER NOT NULL,
                        PRIMARY KEY(taskType, generation)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_maintenance_runs_taskType_status_startedAt ON maintenance_runs(taskType, status, startedAt)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_maintenance_runs_taskType_isActive ON maintenance_runs(taskType, isActive)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS duplicate_hash_staging (
                        generation INTEGER NOT NULL, filePath TEXT NOT NULL, fileSize INTEGER NOT NULL,
                        exactHash TEXT NOT NULL, qualityScore REAL NOT NULL, modifiedAtMs INTEGER NOT NULL,
                        PRIMARY KEY(generation, filePath)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_duplicate_hash_staging_generation_fileSize_exactHash ON duplicate_hash_staging(generation, fileSize, exactHash)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_duplicate_hash_staging_generation_filePath ON duplicate_hash_staging(generation, filePath)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS duplicate_groups (
                        generation INTEGER NOT NULL, groupId TEXT NOT NULL, exactHash TEXT NOT NULL,
                        memberCount INTEGER NOT NULL, totalBytes INTEGER NOT NULL, wastedBytes INTEGER NOT NULL,
                        recommendedKeepPath TEXT NOT NULL, invalidated INTEGER NOT NULL, createdAt INTEGER NOT NULL,
                        PRIMARY KEY(generation, groupId)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_duplicate_groups_generation_invalidated_wastedBytes ON duplicate_groups(generation, invalidated, wastedBytes)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_duplicate_groups_generation_exactHash ON duplicate_groups(generation, exactHash)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS duplicate_members (
                        generation INTEGER NOT NULL, groupId TEXT NOT NULL, filePath TEXT NOT NULL,
                        fileSize INTEGER NOT NULL, qualityScore REAL NOT NULL, modifiedAtMs INTEGER NOT NULL,
                        isRecommendedKeep INTEGER NOT NULL,
                        PRIMARY KEY(generation, groupId, filePath)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_duplicate_members_generation_groupId_filePath ON duplicate_members(generation, groupId, filePath)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_duplicate_members_filePath ON duplicate_members(filePath)")
            }
        }

        /**
         * Migration 22 → 23：人物簇 metadata、多代表原型与 FACE_PROTOTYPES maintenance generation。
         * 不改写 faces/personName/media_items.faceClusterId；旧聚类由 Worker 按 faceId keyset 有界 bootstrap。
         */
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS face_cluster_meta (
                        generation INTEGER NOT NULL, clusterId TEXT NOT NULL, personName TEXT,
                        status TEXT NOT NULL, providerScope TEXT NOT NULL, modelScope TEXT NOT NULL,
                        createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL,
                        PRIMARY KEY(generation, clusterId)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_face_cluster_meta_generation_status_clusterId ON face_cluster_meta(generation, status, clusterId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_face_cluster_meta_clusterId ON face_cluster_meta(clusterId)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS face_cluster_prototypes (
                        generation INTEGER NOT NULL, clusterId TEXT NOT NULL, prototypeIndex INTEGER NOT NULL,
                        embedding TEXT NOT NULL, sampleCount INTEGER NOT NULL,
                        providerScope TEXT NOT NULL, modelScope TEXT NOT NULL, updatedAt INTEGER NOT NULL,
                        PRIMARY KEY(generation, clusterId, prototypeIndex)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_face_cluster_prototypes_generation_providerScope_modelScope_clusterId ON face_cluster_prototypes(generation, providerScope, modelScope, clusterId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_face_cluster_prototypes_generation_clusterId ON face_cluster_prototypes(generation, clusterId)")
            }
        }

        /** Migration 23 → 24：独立缩略图缓存元数据；保留任务表和 media thumbnailPath。 */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS thumbnail_cache_entries (
                        filePath TEXT NOT NULL,
                        sizeClass TEXT NOT NULL,
                        sourceVersion TEXT NOT NULL,
                        path TEXT NOT NULL,
                        byteSize INTEGER NOT NULL,
                        lastAccessAt INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL,
                        state TEXT NOT NULL,
                        leaseUntil INTEGER NOT NULL,
                        deleteAttemptCount INTEGER NOT NULL,
                        PRIMARY KEY(filePath, sizeClass, sourceVersion)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_thumbnail_cache_entries_state_lastAccessAt_filePath_sizeClass_sourceVersion ON thumbnail_cache_entries(state, lastAccessAt, filePath, sizeClass, sourceVersion)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_thumbnail_cache_entries_filePath_sizeClass_sourceVersion_state ON thumbnail_cache_entries(filePath, sizeClass, sourceVersion, state)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_thumbnail_cache_entries_leaseUntil ON thumbnail_cache_entries(leaseUntil)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_thumbnail_cache_entries_path ON thumbnail_cache_entries(path)")
                // 旧 media.thumbnailPath 保持原样；SQL migration 无法可靠读取派生文件 byteSize，
                // 因此不写入零字节伪 metadata。v24 Worker/UI 命中路径会以真实文件长度惰性建档。
            }
        }

        /**
         * Migration 24 → 25：语义向量空间、可恢复回填、Exact/ANN metadata 与持久主题簇。
         * 旧 CSV/BLOB 原样保留并隔离到 legacy space，不猜测 Provider 身份。
         */
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE media_embeddings ADD COLUMN providerId TEXT NOT NULL DEFAULT 'legacy'")
                db.execSQL("ALTER TABLE media_embeddings ADD COLUMN modelId TEXT NOT NULL DEFAULT 'legacy'")
                db.execSQL("ALTER TABLE media_embeddings ADD COLUMN dimension INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE media_embeddings ADD COLUMN spaceId TEXT NOT NULL DEFAULT 'semantic:legacy:v24'")
                db.execSQL("ALTER TABLE media_embeddings ADD COLUMN generation INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE media_embeddings ADD COLUMN codecId TEXT NOT NULL DEFAULT 'float32-le'")
                db.execSQL("ALTER TABLE media_embeddings ADD COLUMN formatVersion INTEGER NOT NULL DEFAULT 1")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_embeddings_spaceId_filePath ON media_embeddings(spaceId, filePath)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_embeddings_providerId_modelId_modelVersion ON media_embeddings(providerId, modelId, modelVersion)")
                db.execSQL("ALTER TABLE import_embedding_staging ADD COLUMN providerId TEXT NOT NULL DEFAULT 'legacy'")
                db.execSQL("ALTER TABLE import_embedding_staging ADD COLUMN modelId TEXT NOT NULL DEFAULT 'legacy'")
                db.execSQL("ALTER TABLE import_embedding_staging ADD COLUMN dimension INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE import_embedding_staging ADD COLUMN spaceId TEXT NOT NULL DEFAULT 'semantic:legacy:v24'")
                db.execSQL("ALTER TABLE import_embedding_staging ADD COLUMN vectorGeneration INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE import_embedding_staging ADD COLUMN codecId TEXT NOT NULL DEFAULT 'float32-le'")
                db.execSQL("ALTER TABLE import_embedding_staging ADD COLUMN formatVersion INTEGER NOT NULL DEFAULT 1")
                db.execSQL("""CREATE TABLE IF NOT EXISTS semantic_index_meta (spaceId TEXT NOT NULL PRIMARY KEY, providerId TEXT NOT NULL, modelId TEXT NOT NULL, modelVersion INTEGER NOT NULL, dimension INTEGER NOT NULL, codecId TEXT NOT NULL, formatVersion INTEGER NOT NULL, activeGeneration INTEGER NOT NULL, isActive INTEGER NOT NULL, status TEXT NOT NULL, vectorCount INTEGER NOT NULL, indexedCount INTEGER NOT NULL, deletedCount INTEGER NOT NULL, indexKind TEXT NOT NULL, builtAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL)""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_semantic_index_meta_isActive ON semantic_index_meta(isActive)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_semantic_index_meta_providerId_modelId_modelVersion_dimension ON semantic_index_meta(providerId,modelId,modelVersion,dimension)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS semantic_maintenance_runs (taskType TEXT NOT NULL, generation INTEGER NOT NULL, targetSpaceId TEXT NOT NULL, status TEXT NOT NULL, cursorPath TEXT, scannedCount INTEGER NOT NULL, convertedCount INTEGER NOT NULL, failedCount INTEGER NOT NULL, totalCount INTEGER NOT NULL, coverageCount INTEGER NOT NULL, lastError TEXT, startedAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, completedAt INTEGER NOT NULL, isActive INTEGER NOT NULL, PRIMARY KEY(taskType,generation))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_semantic_maintenance_runs_taskType_status ON semantic_maintenance_runs(taskType,status)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_semantic_maintenance_runs_taskType_isActive ON semantic_maintenance_runs(taskType,isActive)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS semantic_cluster_generations (spaceId TEXT NOT NULL, generation INTEGER NOT NULL, status TEXT NOT NULL, isActive INTEGER NOT NULL, sampleLimit INTEGER NOT NULL, sampledCount INTEGER NOT NULL, clusterCount INTEGER NOT NULL, createdAt INTEGER NOT NULL, completedAt INTEGER NOT NULL, PRIMARY KEY(spaceId,generation))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_semantic_cluster_generations_spaceId_isActive ON semantic_cluster_generations(spaceId,isActive)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS semantic_cluster_meta (spaceId TEXT NOT NULL, generation INTEGER NOT NULL, clusterId TEXT NOT NULL, status TEXT NOT NULL, centroidBlob BLOB NOT NULL, memberCount INTEGER NOT NULL, score REAL NOT NULL, title TEXT NOT NULL, createdAt INTEGER NOT NULL, PRIMARY KEY(spaceId,generation,clusterId))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_semantic_cluster_meta_spaceId_generation_status ON semantic_cluster_meta(spaceId,generation,status)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS semantic_cluster_members (spaceId TEXT NOT NULL, generation INTEGER NOT NULL, clusterId TEXT NOT NULL, rank INTEGER NOT NULL, filePath TEXT NOT NULL, PRIMARY KEY(spaceId,generation,clusterId,rank))""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_semantic_cluster_members_spaceId_generation_clusterId ON semantic_cluster_members(spaceId,generation,clusterId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_semantic_cluster_members_filePath ON semantic_cluster_members(filePath)")
            }
        }

        /** Migration 25 → 26：持久化用户删除意图、脱敏失败与租约重试控制面。 */
        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS deletion_tombstones (
                        pathKey TEXT NOT NULL PRIMARY KEY,
                        filePath TEXT NOT NULL,
                        operation TEXT NOT NULL,
                        state TEXT NOT NULL,
                        attemptCount INTEGER NOT NULL,
                        nextRetryAt INTEGER NOT NULL,
                        leaseUntil INTEGER NOT NULL,
                        leaseToken TEXT,
                        lastErrorType TEXT,
                        lastErrorCode TEXT,
                        lastErrorMessage TEXT,
                        sourceVersion TEXT NOT NULL,
                        deletedAtMs INTEGER NOT NULL,
                        firstAttemptAt INTEGER NOT NULL,
                        lastAttemptAt INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_deletion_tombstones_filePath ON deletion_tombstones(filePath)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_deletion_tombstones_state_nextRetryAt_leaseUntil ON deletion_tombstones(state,nextRetryAt,leaseUntil)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_deletion_tombstones_leaseToken ON deletion_tombstones(leaseToken)")
            }
        }

        /** Migration 26 → 27：N6 通用 generation 备份 staging；备份格式版本仍独立为 streaming v3。 */
        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS backup_import_staging (
                        generation TEXT NOT NULL,
                        entryName TEXT NOT NULL,
                        lineNumber INTEGER NOT NULL,
                        stableKey TEXT NOT NULL,
                        payload TEXT NOT NULL,
                        PRIMARY KEY(generation, entryName, lineNumber)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_backup_import_staging_generation_entryName_lineNumber ON backup_import_staging(generation, entryName, lineNumber)")
            }
        }

        /** Migration 27 → 28：增加原子发布的目录级相册快照，供冷启动直接恢复。 */
        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS album_snapshot_directories (
                        directoryPath TEXT NOT NULL PRIMARY KEY,
                        mediaCount INTEGER NOT NULL,
                        latestCapturedAtMs INTEGER NOT NULL,
                        coverThumbnailPath TEXT,
                        coverFilePath TEXT,
                        snapshotVersion INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_album_snapshot_directories_snapshotVersion ON album_snapshot_directories(snapshotVersion)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS album_snapshot_meta (
                        id INTEGER NOT NULL PRIMARY KEY,
                        activeVersion INTEGER NOT NULL,
                        updatedAtMs INTEGER NOT NULL
                    )
                """.trimIndent())
                val now = System.currentTimeMillis()
                db.execSQL("""
                    INSERT INTO album_snapshot_directories
                        (directoryPath, mediaCount, latestCapturedAtMs, coverThumbnailPath, coverFilePath, snapshotVersion)
                    SELECT parentPath, COUNT(*), MAX(capturedAtMs),
                           (SELECT m2.thumbnailPath FROM media_items m2
                            WHERE m2.parentPath = m1.parentPath AND m2.isTrashed = 0
                            ORDER BY m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1),
                           (SELECT m2.filePath FROM media_items m2
                            WHERE m2.parentPath = m1.parentPath AND m2.isTrashed = 0
                            ORDER BY m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1),
                           $now
                    FROM media_items m1 WHERE isTrashed = 0 GROUP BY parentPath
                """.trimIndent())
                db.execSQL("INSERT OR REPLACE INTO album_snapshot_meta (id, activeVersion, updatedAtMs) VALUES (1, $now, $now)")
            }
        }

        /**
         * Migration 28 → 29：持久化核心/增强扫描生命周期及分析任务归属。
         *
         * 所有新增列都有与实体默认值一致的 SQL 默认值，旧运行记录继续作为
         * legacy status 使用；NULL scanId 保留旧导入和用户手动任务的无归属语义。
         */
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scan_runs ADD COLUMN indexAvailability TEXT NOT NULL DEFAULT 'EMPTY'")
                db.execSQL("ALTER TABLE scan_runs ADD COLUMN coreScanState TEXT NOT NULL DEFAULT 'IDLE'")
                db.execSQL("ALTER TABLE scan_runs ADD COLUMN enhancementState TEXT NOT NULL DEFAULT 'NOT_SCHEDULED'")
                db.execSQL("ALTER TABLE scan_runs ADD COLUMN firstBatchCommittedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE scan_runs ADD COLUMN indexAvailableAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE scan_runs ADD COLUMN coreCompletedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE scan_runs ADD COLUMN enhancementStartedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE scan_runs ADD COLUMN enhancementCompletedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_scan_runs_coreScanState_startedAt ON scan_runs(coreScanState, startedAt)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_scan_runs_enhancementState_startedAt ON scan_runs(enhancementState, startedAt)")

                // Preserve the meaning of legacy terminal runs instead of exposing the
                // newly added default IDLE/EMPTY values after an upgrade.
                db.execSQL(
                    "UPDATE scan_runs SET indexAvailability = 'PUBLISHED', " +
                        "coreScanState = 'COMPLETED', " +
                        "indexAvailableAt = CASE WHEN completedAt = 0 THEN startedAt ELSE completedAt END, " +
                        "coreCompletedAt = CASE WHEN completedAt = 0 THEN startedAt ELSE completedAt END " +
                        "WHERE status = 'COMPLETED'",
                )
                db.execSQL(
                    "UPDATE scan_runs SET coreScanState = 'FAILED' " +
                        "WHERE status = 'FAILED'",
                )
                db.execSQL(
                    "UPDATE scan_runs SET coreScanState = 'CANCELLED' " +
                        "WHERE status = 'ABORTED'",
                )
                db.execSQL(
                    "UPDATE scan_runs SET status = 'ABORTED', " +
                        "completedAt = CASE WHEN completedAt = 0 THEN startedAt ELSE completedAt END, " +
                        "coreScanState = 'PAUSED', errorType = 'process_restarted' " +
                        "WHERE status = 'RUNNING'",
                )

                db.execSQL("ALTER TABLE analysis_tasks ADD COLUMN scanId TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_analysis_tasks_scanId_status ON analysis_tasks(scanId, status)")
            }
        }

        /** Migration 29 -> 30: durable changed-set journal and stable MediaStore identity map. */
        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS media_change_events (
                        eventKey TEXT NOT NULL PRIMARY KEY,
                        profileId TEXT NOT NULL,
                        eventType TEXT NOT NULL,
                        volumeName TEXT,
                        mediaType TEXT,
                        mediaStoreId INTEGER,
                        contentUri TEXT,
                        flags INTEGER NOT NULL,
                        firstObservedAtMs INTEGER NOT NULL,
                        observedAtMs INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        attemptCount INTEGER NOT NULL,
                        nextAttemptAt INTEGER NOT NULL,
                        leaseUntil INTEGER NOT NULL,
                        leaseToken TEXT,
                        lastError TEXT,
                        createdAtMs INTEGER NOT NULL,
                        updatedAtMs INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_change_events_profileId_status_observedAtMs " +
                        "ON media_change_events(profileId, status, observedAtMs)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_change_events_leaseToken " +
                        "ON media_change_events(leaseToken)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_change_events_eventType_status " +
                        "ON media_change_events(eventType, status)",
                )

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS media_store_references (
                        stableKey TEXT NOT NULL PRIMARY KEY,
                        profileId TEXT NOT NULL,
                        volumeName TEXT NOT NULL,
                        mediaType TEXT NOT NULL,
                        mediaStoreId INTEGER NOT NULL,
                        contentUri TEXT NOT NULL,
                        filePath TEXT NOT NULL,
                        sourceVersion TEXT NOT NULL,
                        observedAtMs INTEGER NOT NULL,
                        scanGeneration INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_media_store_references_profileId_volumeName_mediaType_mediaStoreId " +
                        "ON media_store_references(profileId, volumeName, mediaType, mediaStoreId)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_media_store_references_profileId_filePath " +
                        "ON media_store_references(profileId, filePath)",
                )
            }
        }

        /** Migration 30 -> 31: post-core enhancement handoff outbox and thumbnail ownership gate. */
        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE thumbnail_tasks ADD COLUMN scanId TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_thumbnail_tasks_scanId_status " +
                        "ON thumbnail_tasks(scanId, status)",
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS enhancement_outbox (
                        outboxId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        scanId TEXT NOT NULL,
                        profileId TEXT NOT NULL,
                        filePath TEXT NOT NULL,
                        sourceVersion TEXT NOT NULL,
                        mediaType TEXT NOT NULL,
                        pipelineScope TEXT NOT NULL,
                        enqueueAnalysis INTEGER NOT NULL,
                        enqueueThumbnail INTEGER NOT NULL,
                        parentPath TEXT NOT NULL,
                        status TEXT NOT NULL,
                        attemptCount INTEGER NOT NULL,
                        nextRetryAt INTEGER NOT NULL,
                        leaseUntil INTEGER NOT NULL,
                        leaseToken TEXT,
                        lastError TEXT,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_enhancement_outbox_scanId_status_createdAt " +
                        "ON enhancement_outbox(scanId, status, createdAt)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_enhancement_outbox_status_nextRetryAt_createdAt " +
                        "ON enhancement_outbox(status, nextRetryAt, createdAt)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_enhancement_outbox_leaseUntil " +
                        "ON enhancement_outbox(leaseUntil)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_enhancement_outbox_leaseToken " +
                        "ON enhancement_outbox(leaseToken)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_enhancement_outbox_profileId_filePath_sourceVersion_pipelineScope " +
                        "ON enhancement_outbox(profileId, filePath, sourceVersion, pipelineScope)",
                )
            }
        }

        /**
         * Migration 31 -> 32: add parentPath to FTS and typed import staging without dropping data.
         *
         * SQLite cannot ALTER an FTS4 virtual table to add a column, so the old rows are copied to
         * an ordinary migration table, the virtual table is recreated, and parentPath is backfilled
         * from the canonical media row. Typed staging is rebuilt to match Room's exact no-default
         * schema while preserving any crash-recovery generation that existed during an upgrade.
         */
        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE media_items_fts_v31_backup (
                        filePath TEXT NOT NULL,
                        fileName TEXT NOT NULL,
                        ocrText TEXT,
                        make TEXT,
                        model TEXT
                    )""".trimIndent(),
                )
                db.execSQL(
                    """INSERT INTO media_items_fts_v31_backup(filePath,fileName,ocrText,make,model)
                        SELECT filePath,fileName,ocrText,make,model FROM media_items_fts""".trimIndent(),
                )
                db.execSQL("DROP TABLE media_items_fts")
                db.execSQL(
                    """CREATE VIRTUAL TABLE IF NOT EXISTS media_items_fts USING FTS4(
                        filePath TEXT NOT NULL,
                        fileName TEXT NOT NULL,
                        parentPath TEXT NOT NULL,
                        ocrText TEXT,
                        make TEXT,
                        model TEXT,
                        tokenize=unicode61
                    )""".trimIndent(),
                )
                db.execSQL(
                    """INSERT INTO media_items_fts(filePath,fileName,parentPath,ocrText,make,model)
                        SELECT f.filePath,f.fileName,COALESCE(m.parentPath,''),f.ocrText,f.make,f.model
                        FROM media_items_fts_v31_backup f
                        LEFT JOIN media_items m ON m.filePath = f.filePath""".trimIndent(),
                )
                db.execSQL("DROP TABLE media_items_fts_v31_backup")

                db.execSQL(
                    """CREATE TABLE import_fts_staging_v32 (
                        stagingId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        generation TEXT NOT NULL,
                        filePath TEXT NOT NULL,
                        fileName TEXT NOT NULL,
                        parentPath TEXT NOT NULL,
                        ocrText TEXT,
                        make TEXT,
                        model TEXT
                    )""".trimIndent(),
                )
                db.execSQL(
                    """INSERT INTO import_fts_staging_v32(
                        stagingId,generation,filePath,fileName,parentPath,ocrText,make,model
                    ) SELECT s.stagingId,s.generation,s.filePath,s.fileName,
                        COALESCE(
                            (SELECT m.parentPath FROM import_media_staging m
                             WHERE m.generation = s.generation AND m.filePath = s.filePath LIMIT 1),
                            (SELECT m.parentPath FROM media_items m
                             WHERE m.filePath = s.filePath LIMIT 1),
                            ''
                        ),s.ocrText,s.make,s.model
                    FROM import_fts_staging s""".trimIndent(),
                )
                db.execSQL("DROP TABLE import_fts_staging")
                db.execSQL("ALTER TABLE import_fts_staging_v32 RENAME TO import_fts_staging")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_import_fts_staging_generation " +
                        "ON import_fts_staging(generation)",
                )
            }
        }

        /**
         * Migration 32 -> 33: durable pipeline/home snapshot plus full thumbnail identity and fixed
         * dual-lane level-triggered delivery. v33 is unpublished, so this edge is finalized in place.
         */
        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS library_pipeline (
                        pipelineId TEXT NOT NULL PRIMARY KEY,
                        stage TEXT NOT NULL,
                        activeRunId TEXT,
                        candidateGeneration INTEGER NOT NULL,
                        publishedGeneration INTEGER NOT NULL,
                        hasPublishedBaseline INTEGER NOT NULL,
                        rebuildRequested INTEGER NOT NULL,
                        rebuildRequired INTEGER NOT NULL,
                        rebuildReason TEXT,
                        progressCompleted INTEGER NOT NULL,
                        progressTotal INTEGER NOT NULL,
                        failureCount INTEGER NOT NULL,
                        lastError TEXT,
                        updatedAt INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS home_media_snapshot (
                        filePath TEXT NOT NULL PRIMARY KEY,
                        fileName TEXT NOT NULL,
                        mediaType TEXT NOT NULL,
                        capturedAtMs INTEGER NOT NULL,
                        modifiedAtMs INTEGER NOT NULL,
                        fileSize INTEGER NOT NULL,
                        isFavorite INTEGER NOT NULL,
                        width INTEGER NOT NULL,
                        height INTEGER NOT NULL,
                        mimeType TEXT NOT NULL,
                        durationMs INTEGER NOT NULL,
                        parentPath TEXT NOT NULL,
                        latitude REAL,
                        longitude REAL,
                        make TEXT,
                        model TEXT,
                        aperture TEXT,
                        focalLength TEXT,
                        iso TEXT,
                        exposureTime TEXT,
                        orientation INTEGER NOT NULL,
                        thumbnailPath TEXT,
                        thumbnailState TEXT NOT NULL,
                        isCorrupted INTEGER NOT NULL,
                        publishedGeneration INTEGER NOT NULL
                    )""".trimIndent(),
                )
                // Old v32 thumbnail bytes/metadata are not trusted across the identity/format edge.
                // FAILED remains a stable placeholder; RUNNING is recovered as PENDING.
                db.execSQL(
                    """CREATE TABLE thumbnail_tasks_v33 (
                        taskId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        filePath TEXT NOT NULL,sizeClass TEXT NOT NULL,sourceVersion TEXT NOT NULL,
                        mediaType TEXT NOT NULL,formatVersion INTEGER NOT NULL,priority INTEGER NOT NULL,
                        status TEXT NOT NULL,attemptCount INTEGER NOT NULL,nextRetryAt INTEGER NOT NULL,
                        leaseUntil INTEGER NOT NULL,leaseToken TEXT,lastError TEXT,createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL,scanId TEXT
                    )""".trimIndent(),
                )
                db.execSQL(
                    """INSERT OR IGNORE INTO thumbnail_tasks_v33(
                        taskId,filePath,sizeClass,sourceVersion,mediaType,formatVersion,priority,status,
                        attemptCount,nextRetryAt,leaseUntil,leaseToken,lastError,createdAt,updatedAt,scanId)
                       SELECT taskId,filePath,sizeClass,
                         CASE WHEN instr(sourceVersion,':') > 0 THEN
                           'sv1|m=' || substr(sourceVersion,1,instr(sourceVersion,':')-1) ||
                           '|s=' || substr(sourceVersion,instr(sourceVersion,':')+1) || '|f=-'
                           ELSE sourceVersion END,
                         mediaType,5,priority,CASE WHEN status='RUNNING' THEN 'PENDING' ELSE status END,
                         attemptCount,nextRetryAt,0,NULL,lastError,createdAt,updatedAt,scanId
                       FROM thumbnail_tasks WHERE status != 'DONE'""".trimIndent(),
                )
                db.execSQL("DROP TABLE thumbnail_tasks")
                db.execSQL("ALTER TABLE thumbnail_tasks_v33 RENAME TO thumbnail_tasks")
                db.execSQL("CREATE UNIQUE INDEX index_thumbnail_tasks_filePath_mediaType_sourceVersion_sizeClass_formatVersion ON thumbnail_tasks(filePath,mediaType,sourceVersion,sizeClass,formatVersion)")
                db.execSQL("CREATE INDEX index_thumbnail_tasks_status_nextRetryAt_priority ON thumbnail_tasks(status,nextRetryAt,priority)")
                db.execSQL("CREATE INDEX index_thumbnail_tasks_scanId_status ON thumbnail_tasks(scanId,status)")
                db.execSQL("CREATE INDEX index_thumbnail_tasks_leaseUntil ON thumbnail_tasks(leaseUntil)")
                db.execSQL("CREATE INDEX index_thumbnail_tasks_leaseToken ON thumbnail_tasks(leaseToken)")

                db.execSQL("DROP TABLE thumbnail_cache_entries")
                db.execSQL(
                    """CREATE TABLE thumbnail_cache_entries (
                        filePath TEXT NOT NULL,sizeClass TEXT NOT NULL,sourceVersion TEXT NOT NULL,
                        mediaType TEXT NOT NULL,formatVersion INTEGER NOT NULL,path TEXT NOT NULL,
                        byteSize INTEGER NOT NULL,lastAccessAt INTEGER NOT NULL,createdAt INTEGER NOT NULL,
                        state TEXT NOT NULL,leaseUntil INTEGER NOT NULL,deleteAttemptCount INTEGER NOT NULL,
                        PRIMARY KEY(filePath,mediaType,sourceVersion,sizeClass,formatVersion)
                    )""".trimIndent(),
                )
                db.execSQL("CREATE INDEX index_thumbnail_cache_entries_state_lastAccessAt_filePath_mediaType_sourceVersion_sizeClass_formatVersion ON thumbnail_cache_entries(state,lastAccessAt,filePath,mediaType,sourceVersion,sizeClass,formatVersion)")
                db.execSQL("CREATE INDEX index_thumbnail_cache_entries_filePath_mediaType_sourceVersion_sizeClass_formatVersion_state ON thumbnail_cache_entries(filePath,mediaType,sourceVersion,sizeClass,formatVersion,state)")
                db.execSQL("CREATE INDEX index_thumbnail_cache_entries_leaseUntil ON thumbnail_cache_entries(leaseUntil)")
                db.execSQL("CREATE UNIQUE INDEX index_thumbnail_cache_entries_path ON thumbnail_cache_entries(path)")
                db.execSQL("UPDATE media_items SET thumbnailPath = NULL")

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS thumbnail_lane_wake (
                        laneId TEXT NOT NULL PRIMARY KEY,deliveryState TEXT NOT NULL,revision INTEGER NOT NULL,
                        dispatchToken TEXT,dispatchLeaseUntil INTEGER NOT NULL,runToken TEXT,
                        runLeaseUntil INTEGER NOT NULL,notBefore INTEGER NOT NULL,
                        enqueueAttemptCount INTEGER NOT NULL,nextDispatchAt INTEGER NOT NULL,
                        lastDispatchError TEXT,updatedAt INTEGER NOT NULL
                    )""".trimIndent(),
                )
                val migrationNow = System.currentTimeMillis()
                db.execSQL(
                    """INSERT OR REPLACE INTO thumbnail_lane_wake VALUES(
                        'interactive',CASE WHEN EXISTS(SELECT 1 FROM thumbnail_tasks
                          WHERE scanId IS NULL AND status='PENDING' AND nextRetryAt <= ?)
                          THEN 'PENDING' WHEN EXISTS(SELECT 1 FROM thumbnail_tasks
                          WHERE scanId IS NULL AND status='PENDING') THEN 'DELAYED' ELSE 'QUIESCENT' END,
                        0,NULL,0,NULL,0,CASE WHEN EXISTS(SELECT 1 FROM thumbnail_tasks
                          WHERE scanId IS NULL AND status='PENDING') THEN COALESCE((SELECT MIN(nextRetryAt)
                          FROM thumbnail_tasks WHERE scanId IS NULL AND status='PENDING'),0) ELSE 0 END,
                        0,0,NULL,?)""".trimIndent(),
                    arrayOf(migrationNow,migrationNow),
                )
                db.execSQL(
                    """INSERT OR REPLACE INTO thumbnail_lane_wake VALUES(
                        'automatic',CASE WHEN EXISTS(SELECT 1 FROM thumbnail_tasks task
                          JOIN library_pipeline pipeline ON pipeline.pipelineId='default'
                          WHERE task.scanId IS NOT NULL AND task.status='PENDING'
                            AND pipeline.stage IN ('INITIAL_THUMBNAILS','INCREMENTAL_THUMBNAILS','REBUILD_THUMBNAILS')
                            AND task.scanId= pipeline.activeRunId) THEN 'PENDING' ELSE 'QUIESCENT' END,
                        0,NULL,0,NULL,0,0,0,0,NULL,?)""".trimIndent(),
                    arrayOf(migrationNow),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_home_media_snapshot_publishedGeneration ON home_media_snapshot(publishedGeneration)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_home_media_snapshot_capturedAtMs_filePath ON home_media_snapshot(capturedAtMs, filePath)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_home_media_snapshot_parentPath_capturedAtMs_filePath ON home_media_snapshot(parentPath, capturedAtMs, filePath)")

                val now = System.currentTimeMillis()
                val (visibleMediaCount, legacyMaxGeneration) = db.query(
                    "SELECT COUNT(*), COALESCE(MAX(scanGeneration), 0) " +
                        "FROM media_items WHERE isTrashed = 0",
                ).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getLong(0) to cursor.getLong(1)
                }
                val baselineGeneration = when {
                    visibleMediaCount == 0L -> 0L
                    legacyMaxGeneration > 0L -> legacyMaxGeneration
                    else -> 1L
                }
                if (visibleMediaCount > 0L && legacyMaxGeneration <= 0L) {
                    // Legacy databases could expose media while every row still used generation 0.
                    // Give those visible facts the same synthetic positive identity as the snapshot.
                    db.execSQL(
                        "UPDATE media_items SET scanGeneration = ? " +
                            "WHERE isTrashed = 0 AND scanGeneration <= 0",
                        arrayOf(baselineGeneration),
                    )
                }
                // Existing installations keep canonical media visible, but every legacy thumbnail is
                // intentionally downgraded to PLACEHOLDER and regenerated under full identity.
                db.execSQL(
                    """INSERT INTO home_media_snapshot(
                        filePath,fileName,mediaType,capturedAtMs,modifiedAtMs,fileSize,isFavorite,
                        width,height,mimeType,durationMs,parentPath,latitude,longitude,make,model,
                        aperture,focalLength,iso,exposureTime,orientation,thumbnailPath,thumbnailState,
                        isCorrupted,publishedGeneration
                    ) SELECT media.filePath,media.fileName,media.mediaType,media.capturedAtMs,
                        media.modifiedAtMs,media.fileSize,media.isFavorite,media.width,media.height,
                        media.mimeType,media.durationMs,media.parentPath,media.latitude,media.longitude,
                        media.make,media.model,media.aperture,media.focalLength,media.iso,
                        media.exposureTime,media.orientation,NULL,'PLACEHOLDER',
                        media.isCorrupted,$baselineGeneration
                    FROM media_items AS media
                    WHERE media.isTrashed = 0""".trimIndent(),
                )
                db.execSQL(
                    """INSERT OR REPLACE INTO library_pipeline(
                        pipelineId,stage,activeRunId,candidateGeneration,publishedGeneration,
                        hasPublishedBaseline,rebuildRequested,rebuildRequired,rebuildReason,
                        progressCompleted,progressTotal,failureCount,lastError,updatedAt
                    ) SELECT 'default',
                        CASE WHEN COUNT(*) > 0 THEN 'READY' ELSE 'UNINITIALIZED' END,
                        NULL,$baselineGeneration,$baselineGeneration,
                        CASE WHEN COUNT(*) > 0 THEN 1 ELSE 0 END,
                        0,0,NULL,0,0,0,NULL,$now FROM media_items WHERE isTrashed = 0""".trimIndent(),
                )
            }
        }

        /**
         * Migration 33 → 34：为 media_items 与 import_media_staging 新增零样本域分类（mediaDomain）、
         * 多标签（aiLabels）及 AIGC 生成参数（aigcPrompt/aigcModel），并为 mediaDomain 建立索引。
         */
        val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE media_items ADD COLUMN mediaDomain TEXT")
                db.execSQL("ALTER TABLE media_items ADD COLUMN aiLabels TEXT")
                db.execSQL("ALTER TABLE media_items ADD COLUMN aigcPrompt TEXT")
                db.execSQL("ALTER TABLE media_items ADD COLUMN aigcModel TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_mediaDomain ON media_items(mediaDomain)")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN mediaDomain TEXT")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN aiLabels TEXT")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN aigcPrompt TEXT")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN aigcModel TEXT")
            }
        }

        /**
         * Migration 34 → 35：索引瘦身与复合索引升级。
         * - 移除 `media_items` 上已被复合索引左前缀覆盖或无热点使用的 7 个单列索引，降低大库扫描写入放大；
         * - 新增 `media_items(mediaDomain, isTrashed, capturedAtMs)` 加速内容域筛选时间线；
         * - 用 `faces(filePath, clusterId)` 替代单列 `faces(filePath)`，直接覆盖多人合照 EXISTS 分页查询。
         */
        val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS index_media_items_parentPath")
                db.execSQL("DROP INDEX IF EXISTS index_media_items_isFavorite")
                db.execSQL("DROP INDEX IF EXISTS index_media_items_isTrashed")
                db.execSQL("DROP INDEX IF EXISTS index_media_items_mediaType")
                db.execSQL("DROP INDEX IF EXISTS index_media_items_sceneType")
                db.execSQL("DROP INDEX IF EXISTS index_media_items_isCorrupted")
                db.execSQL("DROP INDEX IF EXISTS index_media_items_mediaDomain")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_items_mediaDomain_isTrashed_capturedAtMs " +
                        "ON media_items(mediaDomain, isTrashed, capturedAtMs)",
                )
                db.execSQL("DROP INDEX IF EXISTS index_faces_filePath")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_faces_filePath_clusterId " +
                        "ON faces(filePath, clusterId)",
                )
            }
        }

        /**
         * Migration 35 → 36：新增纯索引多级自定义相册（`custom_albums`、`custom_album_media`）
         * 与用户自定义标签体系（`user_tags`、`media_tag_refs`），Full / Lite 通用，绝不改动原文件。
         */
        val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS custom_albums (
                        albumId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        parentId INTEGER,
                        name TEXT NOT NULL,
                        coverPath TEXT,
                        sortOrder INTEGER NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        updatedAtMs INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_custom_albums_parentId_sortOrder_name " +
                        "ON custom_albums(parentId, sortOrder, name)",
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS custom_album_media (
                        albumId INTEGER NOT NULL,
                        filePath TEXT NOT NULL,
                        addedAtMs INTEGER NOT NULL,
                        PRIMARY KEY(albumId, filePath)
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_custom_album_media_filePath " +
                        "ON custom_album_media(filePath)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_custom_album_media_albumId_addedAtMs " +
                        "ON custom_album_media(albumId, addedAtMs)",
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS user_tags (
                        tagId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        normalizedName TEXT NOT NULL,
                        colorHex TEXT,
                        pinned INTEGER NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        updatedAtMs INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_user_tags_normalizedName " +
                        "ON user_tags(normalizedName)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_user_tags_pinned_name " +
                        "ON user_tags(pinned, name)",
                )
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS media_tag_refs (
                        filePath TEXT NOT NULL,
                        tagId INTEGER NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        PRIMARY KEY(filePath, tagId)
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_tag_refs_tagId_filePath " +
                        "ON media_tag_refs(tagId, filePath)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_tag_refs_filePath " +
                        "ON media_tag_refs(filePath)",
                )
            }
        }

        /**
         * Migration 36 → 37：升级至 Portable NAS、跨设备 AI 多空间向量与多端增量同步架构。
         * - 新增 `library_volumes`、`video_segment_embeddings`、`face_cluster_tags`、`sync_device_cursors`、
         *   `lan_upgrade_checkpoints`、`pending_portable_deltas` 6 张表及对应索引；
         * - 扩展 `media_items` + `import_media_staging`、`home_media_snapshot`、`faces` + `import_face_staging`、
         *   `face_cluster_meta`、`custom_albums`、`user_tags`（含匹配 `@ColumnInfo(defaultValue)` 的 DEFAULT）；
         * - 重建 `media_embeddings` 为 `(filePath, spaceId)` 复合主键及 `import_embedding_staging` 为
         *   `(generation, filePath, spaceId)` 复合主键（空 `spaceId` 回填为 `'semantic:legacy:v24'`）；
         * - 回填既有 `albumUuid`、`tagUuid`、`clusterUuid`。
         */
        val MIGRATION_36_37 = object : Migration(36, 37) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS library_volumes (
                        libraryId TEXT NOT NULL PRIMARY KEY,
                        alias TEXT NOT NULL,
                        transportKind TEXT NOT NULL,
                        localRootPath TEXT,
                        safTreeUri TEXT,
                        smbHost TEXT,
                        smbPort INTEGER NOT NULL,
                        smbShare TEXT,
                        smbSubdir TEXT,
                        smbUsername TEXT,
                        smbCredentialKey TEXT,
                        localReadOnly INTEGER NOT NULL,
                        safReadOnly INTEGER NOT NULL,
                        smbReadOnly INTEGER NOT NULL,
                        isOnline INTEGER NOT NULL,
                        lastSnapshotVersion TEXT,
                        lastPatchesDigest TEXT,
                        lastDeltasDigest TEXT,
                        lastLocalFlushMs INTEGER NOT NULL,
                        clearThumbsOnDisconnect INTEGER NOT NULL,
                        lastMountedAtMs INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_library_volumes_isOnline ON library_volumes(isOnline)")

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS video_segment_embeddings (
                        filePath TEXT NOT NULL,
                        spaceId TEXT NOT NULL,
                        segmentIndex INTEGER NOT NULL,
                        startMs INTEGER NOT NULL,
                        endMs INTEGER NOT NULL,
                        embeddingBlob BLOB NOT NULL,
                        dimension INTEGER NOT NULL,
                        codecId TEXT NOT NULL,
                        formatVersion INTEGER NOT NULL,
                        modelVersion INTEGER NOT NULL,
                        syncTier TEXT NOT NULL DEFAULT 'LOCAL',
                        PRIMARY KEY(filePath, spaceId, segmentIndex)
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_video_segment_embeddings_spaceId_filePath_segmentIndex " +
                        "ON video_segment_embeddings(spaceId, filePath, segmentIndex)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_video_segment_embeddings_filePath " +
                        "ON video_segment_embeddings(filePath)",
                )

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS face_cluster_tags (
                        clusterUuid TEXT NOT NULL,
                        normalizedTag TEXT NOT NULL,
                        tagName TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL,
                        updatedAtMs INTEGER NOT NULL,
                        isDeleted INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(clusterUuid, normalizedTag)
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_face_cluster_tags_clusterUuid_isDeleted " +
                        "ON face_cluster_tags(clusterUuid, isDeleted)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_face_cluster_tags_normalizedTag " +
                        "ON face_cluster_tags(normalizedTag)",
                )

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS sync_device_cursors (
                        libraryId TEXT NOT NULL,
                        deviceId TEXT NOT NULL,
                        lastByteOffset INTEGER NOT NULL,
                        lastOpId TEXT,
                        updatedAtMs INTEGER NOT NULL,
                        PRIMARY KEY(libraryId, deviceId)
                    )""".trimIndent(),
                )

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS lan_upgrade_checkpoints (
                        filePath TEXT NOT NULL PRIMARY KEY,
                        sessionId TEXT,
                        mediaType TEXT NOT NULL,
                        stageMask INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        updatedAtMs INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_lan_upgrade_checkpoints_status_updatedAtMs " +
                        "ON lan_upgrade_checkpoints(status, updatedAtMs)",
                )

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS pending_portable_deltas (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        libraryId TEXT NOT NULL,
                        opId TEXT NOT NULL,
                        opType TEXT NOT NULL,
                        payloadJson TEXT NOT NULL,
                        createdAtMs INTEGER NOT NULL
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_pending_portable_deltas_libraryId_opId " +
                        "ON pending_portable_deltas(libraryId, opId)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_pending_portable_deltas_libraryId_createdAtMs " +
                        "ON pending_portable_deltas(libraryId, createdAtMs)",
                )

                db.execSQL("ALTER TABLE media_items ADD COLUMN libraryId TEXT")
                db.execSQL("ALTER TABLE media_items ADD COLUMN relativePath TEXT")
                db.execSQL("ALTER TABLE media_items ADD COLUMN mediaKey TEXT")
                db.execSQL("ALTER TABLE media_items ADD COLUMN isOnline INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE media_items ADD COLUMN syncTier TEXT NOT NULL DEFAULT 'LOCAL'")
                db.execSQL("ALTER TABLE media_items ADD COLUMN contentFingerprint TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_items_libraryId_isOnline_isTrashed_capturedAtMs " +
                        "ON media_items(libraryId, isOnline, isTrashed, capturedAtMs)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_items_isOnline_isTrashed_capturedAtMs " +
                        "ON media_items(isOnline, isTrashed, capturedAtMs)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_items_mediaKey ON media_items(mediaKey)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_items_fileSize_fingerprintHead " +
                        "ON media_items(fileSize, fingerprintHead)",
                )

                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN libraryId TEXT")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN relativePath TEXT")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN mediaKey TEXT")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN isOnline INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN syncTier TEXT NOT NULL DEFAULT 'LOCAL'")
                db.execSQL("ALTER TABLE import_media_staging ADD COLUMN contentFingerprint TEXT")

                db.execSQL("ALTER TABLE home_media_snapshot ADD COLUMN libraryId TEXT")
                db.execSQL("ALTER TABLE home_media_snapshot ADD COLUMN isOnline INTEGER NOT NULL DEFAULT 1")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_home_media_snapshot_isOnline_capturedAtMs_filePath " +
                        "ON home_media_snapshot(isOnline, capturedAtMs, filePath)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_home_media_snapshot_libraryId " +
                        "ON home_media_snapshot(libraryId)",
                )

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS media_embeddings_v37 (
                        filePath TEXT NOT NULL,
                        embedding TEXT NOT NULL,
                        modelVersion INTEGER NOT NULL,
                        generatedAtMs INTEGER NOT NULL,
                        source TEXT NOT NULL,
                        embeddingBlob BLOB,
                        providerId TEXT NOT NULL,
                        modelId TEXT NOT NULL,
                        dimension INTEGER NOT NULL,
                        spaceId TEXT NOT NULL DEFAULT 'semantic:legacy:v24',
                        generation INTEGER NOT NULL,
                        codecId TEXT NOT NULL,
                        formatVersion INTEGER NOT NULL,
                        mediaKey TEXT,
                        syncTier TEXT NOT NULL DEFAULT 'LOCAL',
                        PRIMARY KEY(filePath, spaceId)
                    )""".trimIndent(),
                )
                db.execSQL(
                    """INSERT OR REPLACE INTO media_embeddings_v37(
                        filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                        providerId, modelId, dimension, spaceId, generation, codecId, formatVersion,
                        mediaKey, syncTier
                    )
                    SELECT filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                        providerId, modelId, dimension,
                        COALESCE(NULLIF(spaceId, ''), 'semantic:legacy:v24'),
                        generation, codecId, formatVersion,
                        NULL, 'LOCAL'
                    FROM media_embeddings""".trimIndent(),
                )
                db.execSQL("DROP TABLE media_embeddings")
                db.execSQL("ALTER TABLE media_embeddings_v37 RENAME TO media_embeddings")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_embeddings_modelVersion ON media_embeddings(modelVersion)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_embeddings_spaceId_filePath ON media_embeddings(spaceId, filePath)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_embeddings_providerId_modelId_modelVersion " +
                        "ON media_embeddings(providerId, modelId, modelVersion)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_media_embeddings_mediaKey ON media_embeddings(mediaKey)")

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS import_embedding_staging_v37 (
                        generation TEXT NOT NULL,
                        filePath TEXT NOT NULL,
                        embedding TEXT NOT NULL,
                        modelVersion INTEGER NOT NULL,
                        generatedAtMs INTEGER NOT NULL,
                        source TEXT NOT NULL,
                        embeddingBlob BLOB,
                        providerId TEXT NOT NULL,
                        modelId TEXT NOT NULL,
                        dimension INTEGER NOT NULL,
                        spaceId TEXT NOT NULL DEFAULT 'semantic:legacy:v24',
                        vectorGeneration INTEGER NOT NULL,
                        codecId TEXT NOT NULL,
                        formatVersion INTEGER NOT NULL,
                        mediaKey TEXT,
                        syncTier TEXT NOT NULL DEFAULT 'LOCAL',
                        PRIMARY KEY(generation, filePath, spaceId)
                    )""".trimIndent(),
                )
                db.execSQL(
                    """INSERT OR REPLACE INTO import_embedding_staging_v37(
                        generation, filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                        providerId, modelId, dimension, spaceId, vectorGeneration, codecId, formatVersion,
                        mediaKey, syncTier
                    )
                    SELECT generation, filePath, embedding, modelVersion, generatedAtMs, source, embeddingBlob,
                        providerId, modelId, dimension,
                        COALESCE(NULLIF(spaceId, ''), 'semantic:legacy:v24'),
                        vectorGeneration, codecId, formatVersion,
                        NULL, 'LOCAL'
                    FROM import_embedding_staging""".trimIndent(),
                )
                db.execSQL("DROP TABLE import_embedding_staging")
                db.execSQL("ALTER TABLE import_embedding_staging_v37 RENAME TO import_embedding_staging")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_import_embedding_staging_generation " +
                        "ON import_embedding_staging(generation)",
                )

                db.execSQL("ALTER TABLE faces ADD COLUMN faceKey TEXT")
                db.execSQL("ALTER TABLE faces ADD COLUMN clusterUuid TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_faces_faceKey ON faces(faceKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_faces_clusterUuid ON faces(clusterUuid)")
                db.execSQL(
                    "UPDATE faces SET clusterUuid = 'clu-' || clusterId " +
                        "WHERE clusterId IS NOT NULL AND clusterId != '' AND (clusterUuid IS NULL OR clusterUuid = '')",
                )

                db.execSQL("ALTER TABLE import_face_staging ADD COLUMN faceKey TEXT")
                db.execSQL("ALTER TABLE import_face_staging ADD COLUMN clusterUuid TEXT")

                db.execSQL("ALTER TABLE face_cluster_meta ADD COLUMN clusterUuid TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_face_cluster_meta_clusterUuid ON face_cluster_meta(clusterUuid)",
                )
                db.execSQL(
                    "UPDATE face_cluster_meta SET clusterUuid = 'clu-' || clusterId " +
                        "WHERE clusterId IS NOT NULL AND clusterId != '' AND (clusterUuid IS NULL OR clusterUuid = '')",
                )

                db.execSQL("ALTER TABLE custom_albums ADD COLUMN albumUuid TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE custom_albums ADD COLUMN isDeleted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_custom_albums_albumUuid ON custom_albums(albumUuid)")
                db.execSQL("UPDATE custom_albums SET albumUuid = 'alb-' || albumId WHERE albumUuid = ''")

                db.execSQL("ALTER TABLE user_tags ADD COLUMN tagUuid TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE user_tags ADD COLUMN isDeleted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_user_tags_tagUuid ON user_tags(tagUuid)")
                db.execSQL("UPDATE user_tags SET tagUuid = 'tag-' || tagId WHERE tagUuid = ''")
            }
        }

        /**
         * Migration 37 → 38：新增 `remote_cache_entries` 索引表，支撑 `filesDir/remote_cache/`
         * 分级持久化路组相联缓存（Way 1 `THUMBS` 与 Way 2 `ORIGINALS`）及抗扫描 S3-FIFO/SLRU 淘汰。
         */
        val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS remote_cache_entries (
                        cacheKey TEXT NOT NULL PRIMARY KEY,
                        extPath TEXT NOT NULL,
                        libraryId TEXT NOT NULL,
                        way TEXT NOT NULL,
                        sizeClass TEXT NOT NULL,
                        relFilePath TEXT NOT NULL,
                        byteSize INTEGER NOT NULL,
                        remoteSize INTEGER NOT NULL DEFAULT -1,
                        remoteModifiedAtMs INTEGER NOT NULL DEFAULT -1,
                        queueTier INTEGER NOT NULL DEFAULT 0,
                        hitCount INTEGER NOT NULL DEFAULT 0,
                        createdAtMs INTEGER NOT NULL,
                        lastAccessAtMs INTEGER NOT NULL,
                        lastValidatedAtMs INTEGER NOT NULL,
                        state TEXT NOT NULL DEFAULT 'READY'
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_remote_cache_way_state_tier_access " +
                        "ON remote_cache_entries(way, state, queueTier, lastAccessAtMs)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_remote_cache_libraryId " +
                        "ON remote_cache_entries(libraryId)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_remote_cache_extPath " +
                        "ON remote_cache_entries(extPath)",
                )
            }
        }

        /**
         * Migration 38 → 39：新增本机专属 `media_engagement_signals` 互动信号表，
         * 并在 `media_items` 上增加两条 `qualityScore` 复合索引以支撑 10 万+ 大图库的有界精选发现。
         */
        val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS media_engagement_signals (
                        filePath TEXT NOT NULL PRIMARY KEY,
                        parentPath TEXT NOT NULL,
                        openCount INTEGER NOT NULL DEFAULT 0,
                        totalDwellMs INTEGER NOT NULL DEFAULT 0,
                        maxVideoWatchRatio REAL NOT NULL DEFAULT 0,
                        zoomCount INTEGER NOT NULL DEFAULT 0,
                        findSimilarCount INTEGER NOT NULL DEFAULT 0,
                        lastOpenedAtMs INTEGER NOT NULL DEFAULT 0,
                        exposureCount INTEGER NOT NULL DEFAULT 0,
                        lastExposedAtMs INTEGER NOT NULL DEFAULT 0,
                        dislikedAtMs INTEGER NOT NULL DEFAULT 0
                    )""".trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_engagement_lastOpenedAtMs " +
                        "ON media_engagement_signals(lastOpenedAtMs)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_engagement_lastExposedAtMs " +
                        "ON media_engagement_signals(lastExposedAtMs)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_engagement_dislikedAtMs " +
                        "ON media_engagement_signals(dislikedAtMs)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_engagement_parentPath " +
                        "ON media_engagement_signals(parentPath)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_items_mediaType_isOnline_isTrashed_qualityScore " +
                        "ON media_items(mediaType, isOnline, isTrashed, qualityScore)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_media_items_isOnline_isTrashed_qualityScore " +
                        "ON media_items(isOnline, isTrashed, qualityScore)",
                )
            }
        }

        private fun createNamedExecutor(prefix: String, threads: Int): ExecutorService {
            val nextId = AtomicInteger(1)
            return Executors.newFixedThreadPool(threads) { runnable ->
                Thread(runnable, "$prefix-${nextId.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
        }

        private fun applyConnectionPragmas(db: SupportSQLiteDatabase) {
            listOf(
                "PRAGMA cache_size = -16384",
                "PRAGMA temp_store = MEMORY",
                "PRAGMA busy_timeout = 5000",
            ).forEach { pragma ->
                runCatching { db.query(pragma).use { it.moveToFirst() } }
            }
        }

        /**
         * 数据库单例入口（double-checked locking，进程内唯一实例，库名 `local_album_db`）。
         *
         * 注册了 MIGRATION_8_9 至 MIGRATION_36_37 的完整迁移链；升级缺失迁移时抛异常，
         * 仅降级时允许销毁重建（fallbackToDestructiveMigrationOnDowngrade）。
         *
         * @param context 任意 Context，内部取 applicationContext，持有进程级单例安全
         * @return 进程唯一的 [AppDatabase] 实例
         */
        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "local_album_db"
                )
                    .setQueryExecutor(createNamedExecutor("room-query", threads = 8))
                    .setTransactionExecutor(createNamedExecutor("room-tx", threads = 2))
                    .addCallback(
                        object : Callback() {
                            override fun onOpen(db: SupportSQLiteDatabase) {
                                super.onOpen(db)
                                applyConnectionPragmas(db)
                            }
                        },
                    )
                    .addMigrations(
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12,
                        MIGRATION_12_13,
                        MIGRATION_13_14,
                        MIGRATION_14_15,
                        MIGRATION_15_16,
                        MIGRATION_16_17,
                        MIGRATION_17_18,
                        MIGRATION_18_19,
                        MIGRATION_19_20,
                        MIGRATION_20_21,
                        MIGRATION_21_22,
                        MIGRATION_22_23,
                        MIGRATION_23_24,
                        MIGRATION_24_25,
                        MIGRATION_25_26,
                        MIGRATION_26_27,
                        MIGRATION_27_28,
                        MIGRATION_28_29,
                        MIGRATION_29_30,
                        MIGRATION_30_31,
                        MIGRATION_31_32,
                        MIGRATION_32_33,
                        MIGRATION_33_34,
                        MIGRATION_34_35,
                        MIGRATION_35_36,
                        MIGRATION_36_37,
                        MIGRATION_37_38,
                        MIGRATION_38_39,
                    )
                    // 1.2: 仅在降级时销毁数据；升级缺失迁移时抛异常而非静默清库
                    .fallbackToDestructiveMigrationOnDowngrade()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}