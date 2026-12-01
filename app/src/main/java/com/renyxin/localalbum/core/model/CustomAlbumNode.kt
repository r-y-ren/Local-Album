package com.renyxin.localalbum.core.model

import com.renyxin.localalbum.data.db.dao.CustomAlbumDao
import com.renyxin.localalbum.data.db.entity.CustomAlbumEntity

/**
 * 自定义多级相册树节点（纯内存轻量树，不持有全量媒体实体）。
 */
data class CustomAlbumNode(
    val albumId: Long,
    val parentId: Long?,
    val name: String,
    val coverPath: String?,
    val sortOrder: Int = 0,
    val depth: Int = 0,
    val directMediaCount: Int = 0,
    val totalMediaCount: Int = 0,
    val latestCapturedAtMs: Long = 0L,
    val summaryCoverPaths: List<String> = emptyList(),
    val children: List<CustomAlbumNode> = emptyList(),
) {
    val isLeaf: Boolean get() = children.isEmpty()

    val childAlbumCount: Int
        get() = children.size + children.sumOf { it.childAlbumCount }

    val displayCoverPaths: List<String>
        get() = buildList {
            coverPath?.takeIf { it.isNotBlank() }?.let { add(it) }
            summaryCoverPaths.forEach { if (it.isNotBlank() && it !in this) add(it) }
            children.forEach { child ->
                child.displayCoverPaths.forEach { path ->
                    if (path !in this && size < 4) add(path)
                }
            }
        }.take(4)
}

/** 批量打标/批量归类的三态选择值。 */
enum class BatchSelectionState {
    OFF,
    INDETERMINATE,
    ON,
}

/**
 * 统一标签体系中的「智能标签」（来源于 AI 内容域或 AIGC 元数据，只读自动维护）。
 *
 * 与用户自定义标签共同呈现在首页快捷标签条、搜索筛选面板与查看器中；
 * 仅在当前相册中存在命中项（count > 0）时展示，避免 Lite 版或未扫描库出现大量空芯片。
 */
enum class SmartTagKey(
    val label: String,
    val mediaDomain: String? = null,
    val onlyAigc: Boolean = false,
) {
    PHOTO("实拍", mediaDomain = "photo"),
    ILLUSTRATION("插画", mediaDomain = "illustration"),
    COMIC("漫画", mediaDomain = "comic"),
    COSPLAY("Cosplay", mediaDomain = "cosplay"),
    RENDER3D("3D渲染", mediaDomain = "render3d"),
    SCREENSHOT("截图", mediaDomain = "screenshot"),
    DOCUMENT("文档", mediaDomain = "document"),
    AIGC("AIGC", onlyAigc = true),
    ;

    companion object {
        /** 首页快捷条默认推荐展示的智能标签（截图/文档偏向“隐藏截图”反向过滤，留在搜索页筛选）。 */
        val HOME_BAR_ORDER: List<SmartTagKey> = listOf(
            PHOTO, ILLUSTRATION, COMIC, COSPLAY, RENDER3D, AIGC,
        )

        val SEARCH_PANEL_ORDER: List<SmartTagKey> = entries.toList()

        fun fromDomain(domain: String?): SmartTagKey? {
            val normalized = domain?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.mediaDomain == normalized }
        }
    }
}

/** 当前图库各智能标签的实际命中数量（空图库或 Lite 版全为 0）。 */
data class SmartTagAvailability(
    val countsByKey: Map<SmartTagKey, Int> = emptyMap(),
) {
    fun countOf(key: SmartTagKey): Int = countsByKey[key] ?: 0
    fun isAvailable(key: SmartTagKey): Boolean = countOf(key) > 0

    fun availableHomeTags(): List<SmartTagKey> =
        SmartTagKey.HOME_BAR_ORDER.filter(::isAvailable)

    fun availableSearchTags(): List<SmartTagKey> =
        SmartTagKey.SEARCH_PANEL_ORDER.filter(::isAvailable)
}

/**
 * 自定义多级相册树构建、防环校验与子树 ID 收集工具（纯 Kotlin，便于独立单测）。
 */
object CustomAlbumTreeBuilder {

    fun buildTree(
        albums: List<CustomAlbumEntity>,
        directStats: List<CustomAlbumDao.DirectAlbumStat>,
        sortMode: Int = 0,
        subtreeCounts: Map<Long, Int> = emptyMap(),
    ): List<CustomAlbumNode> {
        if (albums.isEmpty()) return emptyList()
        val byId = albums.associateBy { it.albumId }
        val statById = directStats.associateBy { it.albumId }
        val childrenByParent = LinkedHashMap<Long?, MutableList<CustomAlbumEntity>>()
        albums.forEach { album ->
            // 孤立父引用（父记录已不存在或自引用）安全提升为根节点，绝不丢数据或死循环
            val safeParent = album.parentId?.takeIf { it != album.albumId && it in byId }
            childrenByParent.getOrPut(safeParent) { mutableListOf() }.add(album)
        }

        val comparator = nodeComparator(sortMode)
        val visited = HashSet<Long>(albums.size)

        fun buildNode(entity: CustomAlbumEntity, depth: Int): CustomAlbumNode {
            visited += entity.albumId
            val rawChildren = childrenByParent[entity.albumId].orEmpty()
                .filter { it.albumId !in visited }
            val childNodes = rawChildren
                .map { buildNode(it, depth + 1) }
                .sortedWith(comparator)
            val stat = statById[entity.albumId]
            val directCount = stat?.directMediaCount ?: 0
            val summedCount = directCount + childNodes.sumOf { it.totalMediaCount }
            val totalCount = if (subtreeCounts.isNotEmpty()) {
                subtreeCounts[entity.albumId] ?: 0
            } else {
                summedCount
            }
            val latestMs = maxOf(
                stat?.latestCapturedAtMs ?: 0L,
                childNodes.maxOfOrNull { it.latestCapturedAtMs } ?: 0L,
            )
            val covers = buildList {
                entity.coverPath?.takeIf { it.isNotBlank() }?.let { add(it) }
                stat?.latestCoverPath?.takeIf { it.isNotBlank() && it !in this }?.let { add(it) }
                childNodes.forEach { child ->
                    child.displayCoverPaths.forEach { path ->
                        if (path !in this && size < 4) add(path)
                    }
                }
            }.take(4)

            return CustomAlbumNode(
                albumId = entity.albumId,
                parentId = entity.parentId?.takeIf { it != entity.albumId && it in byId },
                name = entity.name,
                coverPath = entity.coverPath,
                sortOrder = entity.sortOrder,
                depth = depth,
                directMediaCount = directCount,
                totalMediaCount = totalCount,
                latestCapturedAtMs = latestMs,
                summaryCoverPaths = covers,
                children = childNodes,
            )
        }

        val roots = childrenByParent[null].orEmpty()
            .filter { it.albumId !in visited }
            .map { buildNode(it, 0) }
            .toMutableList()
        // 万一存在历史纯环孤岛，补挂到根部确保用户可见可修复
        albums.forEach { entity ->
            if (entity.albumId !in visited) {
                roots += buildNode(entity, 0)
            }
        }
        return roots.sortedWith(comparator)
    }

    /** 校验将 [movingAlbumId] 移动到 [targetParentId] 下是否会形成环（含自身作为父级）。 */
    fun wouldCreateCycle(
        albums: List<CustomAlbumEntity>,
        movingAlbumId: Long,
        targetParentId: Long?,
    ): Boolean {
        if (targetParentId == null) return false
        if (targetParentId == movingAlbumId) return true
        val parentMap = albums.associate { it.albumId to it.parentId }
        val seen = HashSet<Long>()
        var cursor: Long? = targetParentId
        while (cursor != null) {
            if (cursor == movingAlbumId) return true
            if (!seen.add(cursor)) return true
            cursor = parentMap[cursor]
        }
        return false
    }

    /** 收集以 [rootAlbumId] 为根的整棵子树相册 ID（含自身，循环安全）。 */
    fun collectSubtreeIds(
        rootAlbumId: Long,
        albums: List<CustomAlbumEntity>,
    ): List<Long> {
        val childrenByParent = albums.groupBy { it.parentId }
        val result = ArrayList<Long>()
        val visited = HashSet<Long>()
        val queue = ArrayDeque<Long>()
        queue.add(rootAlbumId)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            result += current
            childrenByParent[current].orEmpty().forEach { child ->
                if (child.albumId !in visited) queue.add(child.albumId)
            }
        }
        return result
    }

    /** 在树中查找目标节点及其从根到该节点的面包屑路径。 */
    fun findPathToNode(roots: List<CustomAlbumNode>, targetAlbumId: Long): List<CustomAlbumNode> {
        val stack = ArrayList<CustomAlbumNode>()
        fun dfs(nodes: List<CustomAlbumNode>): Boolean {
            for (node in nodes) {
                stack += node
                if (node.albumId == targetAlbumId) return true
                if (dfs(node.children)) return true
                stack.removeAt(stack.lastIndex)
            }
            return false
        }
        return if (dfs(roots)) stack else emptyList()
    }

    /** 将树按前序扁平化（带深度），用于移动父级选择器与树形展示。 */
    fun flattenPreOrder(roots: List<CustomAlbumNode>): List<CustomAlbumNode> {
        val out = ArrayList<CustomAlbumNode>()
        fun visit(nodes: List<CustomAlbumNode>) {
            nodes.forEach { node ->
                out += node
                visit(node.children)
            }
        }
        visit(roots)
        return out
    }

    private fun nodeComparator(sortMode: Int): Comparator<CustomAlbumNode> = when (sortMode) {
        1 -> compareByDescending<CustomAlbumNode> { it.latestCapturedAtMs }
            .thenBy { it.name.lowercase() }
        2, 3 -> compareByDescending<CustomAlbumNode> { it.totalMediaCount }
            .thenBy { it.name.lowercase() }
        else -> compareBy<CustomAlbumNode> { it.sortOrder }
            .thenBy { it.name.lowercase() }
            .thenBy { it.albumId }
    }
}
