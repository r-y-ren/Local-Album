package com.renyxin.localalbum.core.analysis

import androidx.room.withTransaction
import com.renyxin.localalbum.data.db.dao.FaceClusterDao
import com.renyxin.localalbum.data.db.dao.FaceDao
import com.renyxin.localalbum.data.db.dao.MediaDao
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.FaceClusterPrototypeEntity
import com.renyxin.localalbum.data.db.entity.FaceEntity
import java.util.UUID

/**
 * 常规扫描使用的有界人物归类器。
 *
 * 只读取 active generation 原型，不再从 faces 动态聚合代表。每个当前人脸批次按原型 keyset
 * 流式扫过全部 active 原型页，只保留每张脸的当前最近候选：内存上界为 500 张脸解析向量、
 * 512 个原型及 500 个最近候选，与历史 faces 数量和人物簇数量无关。
 */
class IncrementalFaceClusterAssigner(
    private val mediaDao: MediaDao,
    private val faceDao: FaceDao,
    private val faceClusterDao: FaceClusterDao,
    private val providerScope: String,
    private val modelScope: String,
    private val faceClusterer: FaceClusterer = FaceClusterer(),
    private val matchEps: Float = FacePrototypePolicy.MATCH_EPS,
    private val database: com.renyxin.localalbum.data.db.AppDatabase? = null,
) {
    data class AssignmentResult(
        val matchedClusterCount: Int,
        val pendingFaceCount: Int,
    )

    private data class ParsedFace(val face: FaceEntity, val embedding: FloatArray)
    private data class Candidate(val clusterId: String, val distance: Float)

    suspend fun assign(filePaths: List<String>): AssignmentResult {
        if (filePaths.isEmpty()) return AssignmentResult(0, 0)
        val matchedClusterIds = linkedSetOf<String>()
        var pendingCount = 0

        filePaths.chunked(DATABASE_BATCH_SIZE).forEach { pathBatch ->
            val parsed = faceDao.getByFilePaths(pathBatch).mapNotNull { face ->
                runCatching {
                    val vector = faceClusterer.parseEmbedding(face.embedding)
                    if (FacePrototypePolicy.isValidEmbedding(vector)) ParsedFace(face, vector) else null
                }.getOrNull()
            }
            if (parsed.isEmpty()) return@forEach

            val chunkBlock: suspend () -> Unit = {
                // 首次扫描无 active generation 时由首个有效批次原子创建并激活，避免按批次产生碎片簇；
                // 每个有界块重新解析 active generation，确保跨块/并发发布后始终写入当前有效代次。
                val activeGeneration = faceClusterDao.activeRun()?.generation
                    ?: faceClusterDao.ensureActiveGeneration()
                val candidates = findCandidates(parsed)
                val assignedByFaceId = LinkedHashMap<Long, String>(parsed.size)
                val unmatched = mutableListOf<ParsedFace>()
                val ensuredMetaClusters = HashSet<String>()

                // 多人合照中每张人脸独立归类到对应人物簇，使合照同时出现在所有出镜人物的相册中；
                // media_items.faceClusterId 则保留面积最大人脸的主聚类 ID 以保持旧索引兼容。
                parsed.forEach { item ->
                    val candidate = candidates[item.face.faceId]
                    if (candidate == null || candidate.distance > matchEps) {
                        unmatched += item
                    } else {
                        assignedByFaceId[item.face.faceId] = candidate.clusterId
                        updateActivePrototype(activeGeneration, candidate.clusterId, item.embedding)
                        ensureClusterMeta(activeGeneration, candidate.clusterId, ensuredMetaClusters)
                        matchedClusterIds += candidate.clusterId
                    }
                }

                // 未命中 active 原型的人脸先在当前有界批次内聚类，再写入 active generation，
                // 使后续批次也能命中同一人物。
                pendingCount += assignNewClusters(
                    unmatched = unmatched,
                    activeGeneration = activeGeneration,
                    assignedByFaceId = assignedByFaceId,
                    matchedClusterIds = matchedClusterIds,
                    ensuredMetaClusters = ensuredMetaClusters,
                )
                persistFaceAssignments(parsed, assignedByFaceId)
            }

            val db = database
            if (db != null) {
                db.withTransaction { chunkBlock() }
            } else {
                chunkBlock()
            }
        }
        return AssignmentResult(matchedClusterIds.size, pendingCount)
    }

    private suspend fun assignNewClusters(
        unmatched: List<ParsedFace>,
        activeGeneration: Long,
        assignedByFaceId: MutableMap<Long, String>,
        matchedClusterIds: MutableSet<String>,
        ensuredMetaClusters: MutableSet<String>,
    ): Int {
        if (unmatched.isEmpty()) return 0
        val result = faceClusterer.cluster(
            unmatched.map { FaceClusterer.FaceSample(it.face.faceId, it.embedding) },
        )
        val clusterByFace = buildMap<Long, String> {
            result.clusters.forEach { cluster ->
                cluster.sampleIds.forEach { put(it, cluster.clusterId) }
            }
            // 单张人脸同样应在人物页可见并持久化原型，使后续批次能够命中同一人物。
            result.noise.forEach { put(it, UUID.randomUUID().toString()) }
        }
        unmatched.forEach { item ->
            val clusterId = clusterByFace[item.face.faceId] ?: return@forEach
            assignedByFaceId[item.face.faceId] = clusterId
            updateActivePrototype(activeGeneration, clusterId, item.embedding)
            ensureClusterMeta(activeGeneration, clusterId, ensuredMetaClusters)
            matchedClusterIds += clusterId
        }
        return result.noiseCount
    }

    private suspend fun ensureClusterMeta(
        generation: Long,
        clusterId: String,
        ensuredClusters: MutableSet<String>,
    ) {
        if (!ensuredClusters.add(clusterId)) return
        if (faceClusterDao.getMeta(generation, clusterId) != null) return
        val now = System.currentTimeMillis()
        faceClusterDao.upsertMeta(
            FaceClusterMetaEntity(
                generation = generation,
                clusterId = clusterId,
                personName = faceClusterDao.latestPersonName(clusterId),
                status = faceClusterDao.latestStatus(clusterId) ?: FaceClusterMetaEntity.STATUS_ACTIVE,
                providerScope = providerScope,
                modelScope = modelScope,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    private suspend fun persistFaceAssignments(
        parsed: List<ParsedFace>,
        clusterByFaceId: Map<Long, String>,
    ) {
        if (clusterByFaceId.isEmpty()) return
        val faceIdsByCluster = LinkedHashMap<String, MutableList<Long>>()
        parsed.forEach { item ->
            val cid = clusterByFaceId[item.face.faceId] ?: return@forEach
            faceIdsByCluster.getOrPut(cid) { mutableListOf() }.add(item.face.faceId)
        }
        // 每张照片选取面积最大的人脸对应聚类作为 media_items.faceClusterId 兼容主值
        val primaryClusterByPath = LinkedHashMap<String, String>()
        parsed.groupBy { it.face.filePath }.forEach { (path, faces) ->
            val primary = faces.maxByOrNull(::faceArea) ?: return@forEach
            val cid = clusterByFaceId[primary.face.faceId] ?: return@forEach
            primaryClusterByPath[path] = cid
        }

        faceIdsByCluster.forEach { (clusterId, faceIds) ->
            faceIds.chunked(DATABASE_BATCH_SIZE).forEach { chunk ->
                faceDao.updateClusterIds(chunk, clusterId)
            }
        }
        primaryClusterByPath.forEach { (path, clusterId) ->
            mediaDao.setFaceClusterId(path, clusterId)
        }
    }

    private fun faceArea(item: ParsedFace): Float =
        (item.face.boxRight - item.face.boxLeft).coerceAtLeast(0f) *
            (item.face.boxBottom - item.face.boxTop).coerceAtLeast(0f)

    private suspend fun findCandidates(faces: List<ParsedFace>): Map<Long, Candidate> {
        if (faces.isEmpty()) return emptyMap()
        val nearest = mutableMapOf<Long, Candidate>()
        var afterClusterId = ""
        var afterPrototypeIndex = -1
        while (true) {
            val page = faceClusterDao.activePrototypesAfter(
                providerScope = providerScope,
                modelScope = modelScope,
                afterClusterId = afterClusterId,
                afterPrototypeIndex = afterPrototypeIndex,
                limit = PROTOTYPE_PAGE_SIZE,
            )
            if (page.isEmpty()) break
            val parsedPrototypes = page.mapNotNull { entity ->
                runCatching {
                    val vector = faceClusterer.parseEmbedding(entity.embedding)
                    if (FacePrototypePolicy.isValidEmbedding(vector)) entity.clusterId to vector else null
                }.getOrNull()
            }
            faces.forEach { face ->
                parsedPrototypes.forEach { (clusterId, prototype) ->
                    val distance = FacePrototypePolicy.cosineDistance(face.embedding, prototype)
                    val old = nearest[face.face.faceId]
                    if (old == null || distance < old.distance) {
                        nearest[face.face.faceId] = Candidate(clusterId, distance)
                    }
                }
            }
            val last = page.last()
            afterClusterId = last.clusterId
            afterPrototypeIndex = last.prototypeIndex
            if (page.size < PROTOTYPE_PAGE_SIZE) break
        }
        return nearest
    }

    private suspend fun updateActivePrototype(generation: Long, clusterId: String, sample: FloatArray) {
        val entities = faceClusterDao.prototypesForCluster(
            generation,
            clusterId,
            FacePrototypePolicy.MAX_PROTOTYPES_PER_CLUSTER,
        )
        val current = entities.mapNotNull { entity ->
            runCatching {
                val vector = faceClusterer.parseEmbedding(entity.embedding)
                if (FacePrototypePolicy.isValidEmbedding(vector)) {
                    FacePrototypePolicy.Prototype(
                        entity.prototypeIndex,
                        vector,
                        entity.sampleCount,
                    )
                } else {
                    null
                }
            }.getOrNull()
        }
        val update = FacePrototypePolicy.update(sample, current)
        val changed = update.updatedIndex ?: return
        val prototype = requireNotNull(update.prototypes.firstOrNull { it.index == changed })
        faceClusterDao.upsertPrototype(
            FaceClusterPrototypeEntity(
                generation = generation,
                clusterId = clusterId,
                prototypeIndex = prototype.index,
                embedding = faceClusterer.serializeEmbedding(prototype.embedding),
                sampleCount = prototype.sampleCount,
                providerScope = providerScope,
                modelScope = modelScope,
            ),
        )
    }

    companion object {
        private const val DATABASE_BATCH_SIZE = 500
        private const val PROTOTYPE_PAGE_SIZE = 512
    }
}
