package com.renyxin.localalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterPrototypeEntity
import com.renyxin.localalbum.data.db.entity.MaintenanceRunEntity

/** v23 人物原型与 generation 发布边界。所有常规读取必须通过 active run 关联。 */
@Dao
abstract class FaceClusterDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertRun(run: MaintenanceRunEntity)

    @Query("SELECT COALESCE(MAX(generation), 0) FROM maintenance_runs WHERE taskType = :taskType")
    abstract suspend fun maxGeneration(taskType: String): Long

    @Query("SELECT * FROM maintenance_runs WHERE taskType = :taskType AND status IN ('RUNNING','FINALIZING') ORDER BY generation DESC LIMIT 1")
    abstract suspend fun resumableRun(taskType: String = MaintenanceRunEntity.TASK_FACE_PROTOTYPES): MaintenanceRunEntity?

    @Query("SELECT * FROM maintenance_runs WHERE taskType = :taskType AND isActive = 1 ORDER BY generation DESC LIMIT 1")
    abstract suspend fun activeRun(taskType: String = MaintenanceRunEntity.TASK_FACE_PROTOTYPES): MaintenanceRunEntity?

    @Query("""
        SELECT * FROM face_cluster_prototypes
        WHERE generation = :generation
          AND providerScope = :providerScope AND modelScope = :modelScope
          AND (clusterId > :afterClusterId OR (clusterId = :afterClusterId AND prototypeIndex > :afterPrototypeIndex))
        ORDER BY clusterId, prototypeIndex LIMIT :limit
    """)
    protected abstract suspend fun generationScopedPrototypesAfter(
        generation: Long,
        providerScope: String,
        modelScope: String,
        afterClusterId: String,
        afterPrototypeIndex: Int,
        limit: Int,
    ): List<FaceClusterPrototypeEntity>

    /** 单页上限由调用者限制为 MAX_PROTOTYPES_IN_MEMORY；禁止一次读完整 generation。 */
    open suspend fun activePrototypesAfter(
        providerScope: String,
        modelScope: String,
        afterClusterId: String,
        afterPrototypeIndex: Int,
        limit: Int,
        taskType: String = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
    ): List<FaceClusterPrototypeEntity> {
        val generation = activeRun(taskType)?.generation ?: return emptyList()
        return generationScopedPrototypesAfter(
            generation = generation,
            providerScope = providerScope,
            modelScope = modelScope,
            afterClusterId = afterClusterId,
            afterPrototypeIndex = afterPrototypeIndex,
            limit = limit,
        )
    }

    @Query("""
        SELECT * FROM face_cluster_prototypes
        WHERE generation = :generation
          AND (clusterId > :afterClusterId OR (clusterId = :afterClusterId AND prototypeIndex > :afterPrototypeIndex))
        ORDER BY clusterId, prototypeIndex LIMIT :limit
    """)
    abstract suspend fun generationPrototypesAfter(
        generation: Long,
        afterClusterId: String,
        afterPrototypeIndex: Int,
        limit: Int,
    ): List<FaceClusterPrototypeEntity>

    @Query("SELECT * FROM face_cluster_prototypes WHERE generation = :generation AND clusterId = :clusterId ORDER BY prototypeIndex LIMIT :limit")
    abstract suspend fun prototypesForCluster(generation: Long, clusterId: String, limit: Int): List<FaceClusterPrototypeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertPrototype(prototype: FaceClusterPrototypeEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertPrototypes(prototypes: List<FaceClusterPrototypeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertMeta(meta: FaceClusterMetaEntity)

    @Query("SELECT * FROM face_cluster_meta WHERE generation = :generation AND clusterId = :clusterId LIMIT 1")
    abstract suspend fun getMeta(generation: Long, clusterId: String): FaceClusterMetaEntity?

    @Query("SELECT personName FROM face_cluster_meta WHERE clusterId = :clusterId AND personName IS NOT NULL ORDER BY generation DESC LIMIT 1")
    abstract suspend fun latestPersonName(clusterId: String): String?

    @Query("SELECT personName FROM faces WHERE clusterId = :clusterId AND personName IS NOT NULL AND personName != '' LIMIT 1")
    protected abstract suspend fun latestFacePersonName(clusterId: String): String?

    @Query("SELECT status FROM face_cluster_meta WHERE clusterId = :clusterId ORDER BY generation DESC LIMIT 1")
    abstract suspend fun latestStatus(clusterId: String): String?

    @Query("""
        SELECT COALESCE(
            (SELECT clusterUuid FROM face_cluster_meta WHERE clusterId = :clusterId AND clusterUuid IS NOT NULL AND clusterUuid != '' ORDER BY generation DESC LIMIT 1),
            (SELECT clusterUuid FROM faces WHERE clusterId = :clusterId AND clusterUuid IS NOT NULL AND clusterUuid != '' LIMIT 1)
        )
    """)
    abstract suspend fun latestClusterUuid(clusterId: String): String?

    @Query("UPDATE face_cluster_meta SET clusterUuid = :clusterUuid, updatedAt = :now WHERE clusterId = :clusterId AND (clusterUuid IS NULL OR clusterUuid = '')")
    protected abstract suspend fun backfillClusterUuidInMeta(clusterId: String, clusterUuid: String, now: Long): Int

    @Query("UPDATE faces SET clusterUuid = :clusterUuid WHERE clusterId = :clusterId AND (clusterUuid IS NULL OR clusterUuid = '')")
    protected abstract suspend fun backfillClusterUuidInFaces(clusterId: String, clusterUuid: String): Int

    @Query("UPDATE face_cluster_meta SET personName = :name, clusterUuid = COALESCE(NULLIF(clusterUuid, ''), 'clu-' || clusterId), updatedAt = :now WHERE clusterId = :clusterId")
    protected abstract suspend fun updateNameInAllGenerations(clusterId: String, name: String?, now: Long): Int

    @Query("UPDATE face_cluster_meta SET status = :status, clusterUuid = COALESCE(NULLIF(clusterUuid, ''), 'clu-' || clusterId), updatedAt = :now WHERE clusterId = :clusterId")
    protected abstract suspend fun updateStatusInAllGenerations(clusterId: String, status: String, now: Long): Int

    @Query("UPDATE faces SET personName = :name WHERE clusterId = :clusterId")
    protected abstract suspend fun updateLegacyFaceNames(clusterId: String, name: String?)

    @Query("DELETE FROM face_cluster_prototypes WHERE clusterId = :clusterId")
    abstract suspend fun deletePrototypesForCluster(clusterId: String)

    @Query("DELETE FROM face_cluster_meta WHERE clusterId = :clusterId")
    abstract suspend fun deleteMetaForCluster(clusterId: String)

    /**
     * 返回当前 active generation；若尚无已发布 generation（如全新安装首次扫描），
     * 在单事务内原子创建并激活一个初始 COMPLETED generation，避免首次扫描按批次碎片化。
     */
    @Transaction
    open suspend fun ensureActiveGeneration(now: Long = System.currentTimeMillis()): Long {
        activeRun()?.let { return it.generation }
        val nextGeneration = maxGeneration(MaintenanceRunEntity.TASK_FACE_PROTOTYPES) + 1L
        insertRun(
            MaintenanceRunEntity(
                taskType = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
                generation = nextGeneration,
                status = MaintenanceRunEntity.STATUS_COMPLETED,
                startedAt = now,
                updatedAt = now,
                completedAt = now,
                isActive = true,
            ),
        )
        return nextGeneration
    }

    /** 写入或更新人物簇元数据并确保 deterministic `clusterUuid`。 */
    open suspend fun upsertMetaWithClusterUuid(meta: FaceClusterMetaEntity) {
        val resolvedUuid = meta.clusterUuid?.takeIf { it.isNotBlank() } ?: defaultClusterUuid(meta.clusterId)
        upsertMeta(meta.copy(clusterUuid = resolvedUuid))
    }

    /** 保证指定 clusterId 拥有非空 `clusterUuid` 并同步回填至 `face_cluster_meta` 与 `faces`。 */
    @Transaction
    open suspend fun ensureClusterUuid(clusterId: String, now: Long = System.currentTimeMillis()): String {
        val resolvedUuid = latestClusterUuid(clusterId)?.takeIf { it.isNotBlank() }
            ?: defaultClusterUuid(clusterId)
        val updated = backfillClusterUuidInMeta(clusterId, resolvedUuid, now)
        if (updated == 0) {
            val gen = activeRun()?.generation ?: 0L
            if (getMeta(gen, clusterId) == null) {
                val inheritedName = latestPersonName(clusterId)?.takeIf { it.isNotBlank() }
                    ?: latestFacePersonName(clusterId)?.takeIf { it.isNotBlank() }
                upsertMeta(
                    FaceClusterMetaEntity(
                        generation = gen,
                        clusterId = clusterId,
                        personName = inheritedName,
                        status = latestStatus(clusterId) ?: FaceClusterMetaEntity.STATUS_ACTIVE,
                        providerScope = "manual",
                        modelScope = "manual",
                        createdAt = now,
                        updatedAt = now,
                        clusterUuid = resolvedUuid,
                    ),
                )
            }
        }
        backfillClusterUuidInFaces(clusterId, resolvedUuid)
        return resolvedUuid
    }

    /** 人工名称双写稳定 metadata 与 v22 faces 兼容字段；若尚无 metadata 行（首次维护前）则补写一条记录。 */
    @Transaction
    open suspend fun setPersonName(clusterId: String, name: String?, now: Long = System.currentTimeMillis()) {
        val updated = updateNameInAllGenerations(clusterId, name, now)
        if (updated > 0) {
            val resolvedUuid = latestClusterUuid(clusterId)?.takeIf { it.isNotBlank() }
                ?: defaultClusterUuid(clusterId)
            backfillClusterUuidInFaces(clusterId, resolvedUuid)
        } else if (name != null) {
            val gen = activeRun()?.generation ?: 0L
            val resolvedUuid = latestClusterUuid(clusterId)?.takeIf { it.isNotBlank() }
                ?: defaultClusterUuid(clusterId)
            upsertMeta(
                FaceClusterMetaEntity(
                    generation = gen,
                    clusterId = clusterId,
                    personName = name,
                    status = latestStatus(clusterId) ?: FaceClusterMetaEntity.STATUS_ACTIVE,
                    providerScope = "manual",
                    modelScope = "manual",
                    createdAt = now,
                    updatedAt = now,
                    clusterUuid = resolvedUuid,
                ),
            )
            backfillClusterUuidInFaces(clusterId, resolvedUuid)
        }
        updateLegacyFaceNames(clusterId, name)
    }

    /** 隐藏/恢复人物聚类；若尚无 metadata 行（首次维护前）则立即补写一条默认记录，保证即时生效。 */
    @Transaction
    open suspend fun setClusterStatus(
        clusterId: String,
        status: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val updated = updateStatusInAllGenerations(clusterId, status, now)
        val resolvedUuid = latestClusterUuid(clusterId)?.takeIf { it.isNotBlank() }
            ?: defaultClusterUuid(clusterId)
        if (updated == 0) {
            val gen = activeRun()?.generation ?: 0L
            val inheritedName = latestPersonName(clusterId)?.takeIf { it.isNotBlank() }
                ?: latestFacePersonName(clusterId)?.takeIf { it.isNotBlank() }
            upsertMeta(
                FaceClusterMetaEntity(
                    generation = gen,
                    clusterId = clusterId,
                    personName = inheritedName,
                    status = status,
                    providerScope = "manual",
                    modelScope = "manual",
                    createdAt = now,
                    updatedAt = now,
                    clusterUuid = resolvedUuid,
                ),
            )
        }
        backfillClusterUuidInFaces(clusterId, resolvedUuid)
    }

    @Query("""
        UPDATE maintenance_runs SET cursorPath = :cursorFaceId,
          scannedCount = scannedCount + :scanned, eligibleCount = eligibleCount + :eligible,
          failedCount = failedCount + :failed, updatedAt = :now, error = NULL
        WHERE taskType = :taskType AND generation = :generation AND status = 'RUNNING'
    """)
    abstract suspend fun advanceCursor(
        generation: Long,
        cursorFaceId: String,
        scanned: Int,
        eligible: Int,
        failed: Int,
        now: Long,
        taskType: String = MaintenanceRunEntity.TASK_FACE_PROTOTYPES,
    ): Int

    @Query("UPDATE maintenance_runs SET status = 'FINALIZING', updatedAt = :now WHERE taskType = :taskType AND generation = :generation AND status = 'RUNNING'")
    abstract suspend fun markFinalizing(generation: Long, now: Long, taskType: String = MaintenanceRunEntity.TASK_FACE_PROTOTYPES): Int

    @Query("UPDATE maintenance_runs SET status = 'FAILED', error = :error, updatedAt = :now WHERE taskType = :taskType AND generation = :generation AND status IN ('RUNNING','FINALIZING')")
    abstract suspend fun markFailed(generation: Long, error: String, now: Long, taskType: String = MaintenanceRunEntity.TASK_FACE_PROTOTYPES): Int

    @Query("UPDATE maintenance_runs SET isActive = 0 WHERE taskType = :taskType AND isActive = 1 AND generation != :activeGeneration")
    protected abstract suspend fun deactivateOtherActive(taskType: String, activeGeneration: Long)

    @Query("""
        UPDATE maintenance_runs SET status = 'COMPLETED', isActive = 1, error = NULL,
          updatedAt = :now, completedAt = :now
        WHERE taskType = :taskType AND generation = :generation AND status = 'FINALIZING'
    """)
    protected abstract suspend fun activate(generation: Long, now: Long, taskType: String): Int

    /** 短事务原子切换 active generation；先校验新 generation 激活成功再停用旧 active，避免发布失败导致无 active run。 */
    @Transaction
    open suspend fun publish(generation: Long, now: Long = System.currentTimeMillis()): Boolean {
        val taskType = MaintenanceRunEntity.TASK_FACE_PROTOTYPES
        if (activate(generation, now, taskType) != 1) return false
        deactivateOtherActive(taskType, generation)
        return true
    }

    companion object {
        fun defaultClusterUuid(clusterId: String): String = "clu-$clusterId"
    }
}
