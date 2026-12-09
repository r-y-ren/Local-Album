package com.renyxin.localalbum.core.saf

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.renyxin.localalbum.core.storage.MediaLocator

/**
 * SAF 树授权删除：MediaStore 解析不到的文件（.nomedia 目录、未索引的自定义扫描根）
 * 在 Android 13+ 上唯一的删除途径。
 *
 * 用户通过 ACTION_OPEN_DOCUMENT_TREE 授权文件的某个祖先目录后，沿路径分段用
 * findFile 逐级下钻定位文档节点并删除。授权持久化（takePersistableUriPermission
 * 由调用方在回调里执行），同一目录后续删除不再弹选择器。
 */
object SafTreeDelete {

    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    data class Outcome(val deleted: List<String>, val notFound: List<String>)

    internal data class VolumePath(
        val volumeId: String,
        val segments: List<String>,
    )

    /** 授权树是否覆盖该文件（按外部存储 treeDocumentId 卷与完整路径分段精确前缀匹配，零 Binder IPC）。 */
    fun covers(context: Context, treeUri: Uri, filePath: String): Boolean {
        if (MediaLocator.isExternalPath(filePath)) return false
        val treeDocId = extractExternalTreeDocumentId(treeUri) ?: return false
        return relativeSegmentsUnderTree(treeDocId, filePath) != null
    }

    /**
     * 删除授权树下的一批文件。按目录缓存 [DocumentFile.listFiles] 避免 O(N) Binder IPC；
     * 找不到的文件归入 [Outcome.notFound]（可能已被其他途径删除，调用方可按 MISSING 清库）。
     */
    fun deleteUnderTree(context: Context, treeUri: Uri, paths: List<String>): Outcome {
        val distinct = paths.distinct()
        val treeDocId = extractExternalTreeDocumentId(treeUri)
            ?: return Outcome(emptyList(), distinct)
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: return Outcome(emptyList(), distinct)
        return deleteUnderTree(treeDocId, root, distinct)
    }

    internal fun deleteUnderTree(
        treeDocumentId: String,
        root: DocumentFile,
        paths: List<String>,
    ): Outcome {
        val deleted = mutableListOf<String>()
        val notFound = mutableListOf<String>()
        val dirNodes = HashMap<List<String>, DocumentFile?>()
        val dirChildren = HashMap<List<String>, Map<String, List<DocumentFile>>>()
        dirNodes[emptyList()] = root

        fun childrenOf(dirPath: List<String>, dir: DocumentFile): Map<String, List<DocumentFile>> =
            dirChildren.getOrPut(dirPath) {
                val listed = runCatching { dir.listFiles() }.getOrNull().orEmpty()
                val grouped = HashMap<String, MutableList<DocumentFile>>()
                for (child in listed) {
                    val name = child.name ?: continue
                    grouped.getOrPut(name) { ArrayList(1) }.add(child)
                }
                grouped
            }

        fun resolveDirectory(parentSegments: List<String>): DocumentFile? {
            if (dirNodes.containsKey(parentSegments)) return dirNodes[parentSegments]
            var currentDir: DocumentFile = root
            val prefix = ArrayList<String>(parentSegments.size)
            for (segment in parentSegments) {
                val parentPrefix = prefix.toList()
                prefix += segment
                val nextKey = prefix.toList()
                if (dirNodes.containsKey(nextKey)) {
                    val cached = dirNodes[nextKey] ?: return null
                    currentDir = cached
                    continue
                }
                val children = childrenOf(parentPrefix, currentDir)
                val nextDir = children[segment]?.firstOrNull { it.isDirectory }
                dirNodes[nextKey] = nextDir
                if (nextDir == null) return null
                currentDir = nextDir
            }
            return currentDir
        }

        for (path in paths.distinct()) {
            if (MediaLocator.isExternalPath(path)) {
                notFound += path
                continue
            }
            val relativeSegments = relativeSegmentsUnderTree(treeDocumentId, path)
            if (relativeSegments.isNullOrEmpty()) {
                notFound += path
                continue
            }
            val parentSegments = relativeSegments.dropLast(1)
            val parentDir = resolveDirectory(parentSegments)
            if (parentDir == null) {
                notFound += path
                continue
            }
            val target = childrenOf(parentSegments, parentDir)[relativeSegments.last()]
                ?.firstOrNull { it.isFile }
            if (target != null && runCatching { target.delete() }.getOrDefault(false)) {
                deleted += path
            } else {
                notFound += path
            }
        }
        return Outcome(deleted, notFound)
    }

    internal fun parseTreeDocumentId(treeDocumentId: String): VolumePath? {
        val colonIdx = treeDocumentId.indexOf(':')
        if (colonIdx <= 0) return null
        val rawVolume = treeDocumentId.substring(0, colonIdx).trim()
        if (rawVolume.isEmpty() || '/' in rawVolume || '\\' in rawVolume) return null
        val rawRel = treeDocumentId.substring(colonIdx + 1)
        val relSegments = rawRel.split('/').filter { it.isNotEmpty() }
        if (relSegments.any { it == "." || it == ".." }) return null
        return when {
            rawVolume.equals("primary", ignoreCase = true) -> VolumePath("primary", relSegments)
            rawVolume.equals("home", ignoreCase = true) -> VolumePath("primary", listOf("Documents") + relSegments)
            else -> VolumePath(rawVolume, relSegments)
        }
    }

    internal fun parseStorageFilePath(filePath: String): VolumePath? {
        if (MediaLocator.isExternalPath(filePath) || !filePath.startsWith("/")) return null
        val parts = filePath.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.any { it == "." || it == ".." }) return null
        return when {
            parts.size >= 4 && parts[0] == "storage" && parts[1] == "emulated" && parts[2].all(Char::isDigit) ->
                VolumePath("primary", parts.drop(3))
            parts.size >= 4 && parts[0] == "storage" && parts[1] == "self" && parts[2] == "primary" ->
                VolumePath("primary", parts.drop(3))
            parts.size >= 2 && parts[0] == "sdcard" ->
                VolumePath("primary", parts.drop(1))
            parts.size >= 3 && parts[0] == "storage" && parts[1] != "emulated" && parts[1] != "self" ->
                VolumePath(parts[1], parts.drop(2))
            else -> null
        }
    }

    internal fun relativeSegmentsUnderTree(treeDocumentId: String, filePath: String): List<String>? {
        val tree = parseTreeDocumentId(treeDocumentId) ?: return null
        val file = parseStorageFilePath(filePath) ?: return null
        if (!tree.volumeId.equals(file.volumeId, ignoreCase = true)) return null
        // 严格要求文件位于树根之下，不匹配树根目录本身或更短路径。
        if (file.segments.size <= tree.segments.size) return null
        for (i in tree.segments.indices) {
            if (file.segments[i] != tree.segments[i]) return null
        }
        return file.segments.drop(tree.segments.size)
    }

    private fun extractExternalTreeDocumentId(treeUri: Uri): String? {
        if (treeUri.authority != EXTERNAL_STORAGE_AUTHORITY) return null
        return runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
    }

    /** 构造 ACTION_OPEN_DOCUMENT_TREE 的初始位置提示（尽力而为，失败不影响选择）。 */
    fun initialUriHint(): Uri? = runCatching {
        DocumentsContract.buildDocumentUri(
            EXTERNAL_STORAGE_AUTHORITY,
            "primary:",
        )
    }.getOrNull()
}
