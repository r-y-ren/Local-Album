package com.renyxin.localalbum.core.saf

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore

/** 为 Android 11+ 共享媒体构造系统永久删除授权请求。 */
object MediaStoreDeleteRequest {

    internal const val QUERY_CHUNK_SIZE = 200

    /** 系统删除请求及其未能解析成媒体 URI 的路径（继续走应用内删除链路并如实上报）。 */
    data class DeleteRequest(
        val intentSender: android.content.IntentSender,
        val unresolvedPaths: List<String>,
    )

    /**
     * 只处理 MediaStore 中能按绝对路径解析到的媒体（图片/视频/音频）；非媒体行（MEDIA_TYPE_NONE）
     * 与解析不到的路径通过 [DeleteRequest.unresolvedPaths] 交还给调用方，避免单条非媒体 URI 导致
     * 整批 [MediaStore.createDeleteRequest] 抛出 [IllegalArgumentException]。
     */
    fun create(context: Context, paths: Collection<String>): DeleteRequest? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || paths.isEmpty()) return null
        val resolver = context.contentResolver
        val distinct = paths.distinct()
        val resolvedByPath = resolveUrisChunked(resolver, distinct)
        val uris = mutableListOf<Uri>()
        val unresolved = mutableListOf<String>()
        distinct.forEach { path ->
            val uri = resolvedByPath[path]
            if (uri != null) uris += uri else unresolved += path
        }
        if (uris.isEmpty()) return null
        val pendingIntent = runCatching {
            MediaStore.createDeleteRequest(resolver, uris)
        }.getOrNull() ?: return null
        return DeleteRequest(pendingIntent.intentSender, unresolved)
    }

    internal fun chunkPathsForQuery(
        paths: Collection<String>,
        chunkSize: Int = QUERY_CHUNK_SIZE,
    ): List<List<String>> {
        require(chunkSize > 0)
        return paths.distinct().chunked(chunkSize)
    }

    internal enum class DeletableMediaCollection { IMAGE, VIDEO, AUDIO }

    internal fun collectionKindForMediaType(mediaType: Int): DeletableMediaCollection? = when (mediaType) {
        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> DeletableMediaCollection.IMAGE
        MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> DeletableMediaCollection.VIDEO
        MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> DeletableMediaCollection.AUDIO
        else -> null
    }

    internal fun mediaCollectionUriForType(mediaType: Int): Uri? = when (collectionKindForMediaType(mediaType)) {
        DeletableMediaCollection.IMAGE ->
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        DeletableMediaCollection.VIDEO ->
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        DeletableMediaCollection.AUDIO ->
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        null -> null
    }

    internal fun resolveUrisChunked(
        resolver: ContentResolver,
        distinctPaths: List<String>,
    ): Map<String, Uri> {
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
        )
        val result = LinkedHashMap<String, Uri>()
        chunkPathsForQuery(distinctPaths).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val queryArgs = Bundle().apply {
                putString(
                    ContentResolver.QUERY_ARG_SQL_SELECTION,
                    "${MediaStore.MediaColumns.DATA} IN ($placeholders)",
                )
                putStringArray(
                    ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                    chunk.toTypedArray(),
                )
                // 默认查询会排除已被系统移入回收站（IS_TRASHED=1）的行；不包含它们会让
                // 这些文件解析失败并落入注定失败的 File.delete() 兜底。
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            }
            val chunkSucceeded = runCatching {
                val cursor = resolver.query(collection, projection, queryArgs, null)
                    ?: return@runCatching false
                cursor.use {
                    val idIdx = it.getColumnIndex(MediaStore.MediaColumns._ID)
                    val dataIdx = it.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val typeIdx = it.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
                    if (idIdx < 0 || dataIdx < 0 || typeIdx < 0) return@use false
                    while (it.moveToNext()) {
                        val rowPath = it.getString(dataIdx) ?: continue
                        if (rowPath in result) continue
                        val typedCollection = mediaCollectionUriForType(it.getInt(typeIdx)) ?: continue
                        result[rowPath] = ContentUris.withAppendedId(typedCollection, it.getLong(idIdx))
                    }
                    true
                }
            }.getOrDefault(false)
            if (!chunkSucceeded) {
                chunk.forEach { path ->
                    if (path !in result) {
                        resolveSingleUri(resolver, collection, projection, path)?.let { result[path] = it }
                    }
                }
            }
        }
        return result
    }

    private fun resolveSingleUri(
        resolver: ContentResolver,
        collection: Uri,
        projection: Array<String>,
        path: String,
    ): Uri? = runCatching {
        val queryArgs = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DATA} = ?")
            putStringArray(
                ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                arrayOf(path),
            )
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        resolver.query(collection, projection, queryArgs, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
            val typeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
            if (idIdx < 0 || typeIdx < 0) return@use null
            while (cursor.moveToNext()) {
                val typedCollection = mediaCollectionUriForType(cursor.getInt(typeIdx)) ?: continue
                return@use ContentUris.withAppendedId(typedCollection, cursor.getLong(idIdx))
            }
            null
        }
    }.getOrNull()
}
