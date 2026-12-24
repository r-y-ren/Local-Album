package com.renyxin.localalbum.core.recommendation

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 推荐批次快照的文件持久化（org.json，文件落 filesDir）。
 *
 * 推荐池与游标此前只存在于进程内存：冷启动推荐页空白、重启后刷新又从确定性
 * 排序的第一批重放（表现为"刷新永远推荐同样的内容"）。本类把"当前展示批次 +
 * 轮换游标"以紧凑 JSON 持久化——批次只存元数据与文件路径列表，MediaItem
 * 恢复时按路径回查数据库，避免把整库元数据快照到磁盘。
 *
 * 快照与推荐池是两个层次：池不持久化（重建确定性近似不变），游标持久化保证
 * 重启后的下一次刷新从上次断点继续轮换而不是重放第一批。
 */
class RecommendationSnapshotStore(private val file: File) {

    data class Entry(
        val albumId: String,
        val albumName: String,
        val directoryPath: String,
        val windowStartMs: Long,
        val windowEndMs: Long,
        val reason: String,
        val score: Double,
        val category: RecommendationCategory,
        val paths: List<String>,
    )

    data class Snapshot(
        val cursor: Int,
        val savedAtMs: Long,
        val entries: List<Entry>,
    )

    /** 读取快照；文件缺失或损坏（版本不符/解析失败）返回 null 并清理残骸。 */
    fun load(): Snapshot? {
        if (!file.isFile) return null
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            if (json.optInt(KEY_VERSION) != VERSION) {
                file.delete()
                null
            } else {
                val entriesJson = json.optJSONArray(KEY_ENTRIES) ?: JSONArray()
                val entries = (0 until entriesJson.length()).mapNotNull { i ->
                    entriesJson.optJSONObject(i)?.let(::parseEntry)
                }
                Snapshot(
                    cursor = json.optInt(KEY_CURSOR, 0),
                    savedAtMs = json.optLong(KEY_SAVED_AT, 0L),
                    entries = entries,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "推荐快照读取失败，按缺失处理", e)
            file.delete()
            null
        }
    }

    /** 原子写入（临时文件 + rename），失败只告警不影响推荐流。 */
    fun save(cursor: Int, batch: List<Recommendation>) {
        try {
            val entries = JSONArray()
            batch.forEach { rec ->
                entries.put(
                    JSONObject()
                        .put(KEY_ALBUM_ID, rec.albumId)
                        .put(KEY_ALBUM_NAME, rec.albumName)
                        .put(KEY_DIRECTORY, rec.directoryPath)
                        .put(KEY_WINDOW_START, rec.windowStart.toEpochMilli())
                        .put(KEY_WINDOW_END, rec.windowEnd.toEpochMilli())
                        .put(KEY_REASON, rec.reason)
                        .put(KEY_SCORE, rec.score)
                        .put(KEY_CATEGORY, rec.category.name)
                        .put(KEY_PATHS, JSONArray(rec.mediaItems.map { it.filePath })),
                )
            }
            val json = JSONObject()
                .put(KEY_VERSION, VERSION)
                .put(KEY_SAVED_AT, System.currentTimeMillis())
                .put(KEY_CURSOR, cursor)
                .put(KEY_ENTRIES, entries)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                // 跨文件系统或目标被占用时的回退：直接覆写目标文件
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "推荐快照写入失败", e)
        }
    }

    /** 清除磁盘上的推荐快照及其临时文件。 */
    fun clear() {
        runCatching { file.delete() }
        runCatching { File(file.parentFile, file.name + ".tmp").delete() }
    }

    /** v2：读取双区精选推荐快照；遇旧版 v1 或损坏文件直接丢弃并清理。 */
    fun loadDiscovery(): DiscoverySnapshotV2? {
        if (!file.isFile) return null
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            if (json.optInt(KEY_VERSION) != VERSION_DISCOVERY_V2) {
                file.delete()
                null
            } else {
                val themesArr = json.optJSONArray(KEY_THEMES) ?: JSONArray()
                val themes = (0 until themesArr.length()).mapNotNull { i ->
                    themesArr.optJSONObject(i)?.let { obj ->
                        val pathsArr = obj.optJSONArray(KEY_PATHS) ?: JSONArray()
                        DiscoverySnapshotV2.ThemeSnapshotEntry(
                            id = obj.optString(KEY_ID),
                            title = obj.optString(KEY_TITLE),
                            subtitle = obj.optString(KEY_SUBTITLE),
                            category = runCatching {
                                RecommendationCategory.valueOf(obj.optString(KEY_CATEGORY))
                            }.getOrDefault(RecommendationCategory.TASTE_DISCOVERY),
                            badgeLabel = obj.optString(KEY_BADGE).takeIf { it.isNotBlank() },
                            paths = (0 until pathsArr.length()).map { pathsArr.optString(it) },
                        )
                    }
                }
                val feedArr = json.optJSONArray(KEY_FEED_PATHS) ?: JSONArray()
                val feedPaths = (0 until feedArr.length()).map { feedArr.optString(it) }
                DiscoverySnapshotV2(
                    x = json.optDouble(KEY_QUAD_X, 0.0).toFloat().coerceIn(-1f, 1f),
                    y = json.optDouble(KEY_QUAD_Y, 0.0).toFloat().coerceIn(-1f, 1f),
                    mediaFilter = DiscoveryMediaFilter.fromPersistedValue(json.optInt(KEY_MEDIA_FILTER, 0)),
                    hideUtilityMedia = json.optBoolean(KEY_HIDE_UTILITY, true),
                    refreshEpoch = json.optInt(KEY_REFRESH_EPOCH, 0),
                    savedAtMs = json.optLong(KEY_SAVED_AT, 0L),
                    themes = themes,
                    feedPaths = feedPaths,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "发现推荐快照 v2 读取失败，按缺失处理", e)
            file.delete()
            null
        }
    }

    /** v2：原子写入顶部主题卡与首屏/最近探索路径（最多 108 条）。 */
    fun saveDiscovery(snapshot: DiscoverySnapshotV2) {
        try {
            val themesArr = JSONArray()
            snapshot.themes.take(8).forEach { theme ->
                themesArr.put(
                    JSONObject()
                        .put(KEY_ID, theme.id)
                        .put(KEY_TITLE, theme.title)
                        .put(KEY_SUBTITLE, theme.subtitle)
                        .put(KEY_CATEGORY, theme.category.name)
                        .put(KEY_BADGE, theme.badgeLabel.orEmpty())
                        .put(KEY_PATHS, JSONArray(theme.paths.take(20))),
                )
            }
            val json = JSONObject()
                .put(KEY_VERSION, VERSION_DISCOVERY_V2)
                .put(KEY_SAVED_AT, snapshot.savedAtMs)
                .put(KEY_QUAD_X, snapshot.x.toDouble())
                .put(KEY_QUAD_Y, snapshot.y.toDouble())
                .put(KEY_MEDIA_FILTER, snapshot.mediaFilter.persistedValue)
                .put(KEY_HIDE_UTILITY, snapshot.hideUtilityMedia)
                .put(KEY_REFRESH_EPOCH, snapshot.refreshEpoch)
                .put(KEY_THEMES, themesArr)
                .put(KEY_FEED_PATHS, JSONArray(snapshot.feedPaths.take(MAX_FEED_SNAPSHOT_PATHS)))
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "发现推荐快照 v2 写入失败", e)
        }
    }

    private fun parseEntry(o: JSONObject): Entry {
        val pathsJson = o.optJSONArray(KEY_PATHS) ?: JSONArray()
        return Entry(
            albumId = o.optString(KEY_ALBUM_ID),
            albumName = o.optString(KEY_ALBUM_NAME),
            directoryPath = o.optString(KEY_DIRECTORY),
            windowStartMs = o.optLong(KEY_WINDOW_START, 0L),
            windowEndMs = o.optLong(KEY_WINDOW_END, 0L),
            reason = o.optString(KEY_REASON),
            score = o.optDouble(KEY_SCORE, 0.0),
            category = runCatching { RecommendationCategory.valueOf(o.optString(KEY_CATEGORY)) }
                .getOrDefault(RecommendationCategory.WHOLE_ALBUM),
            paths = (0 until pathsJson.length()).map { pathsJson.optString(it) },
        )
    }

    private companion object {
        private const val TAG = "RecSnapshot"
        private const val VERSION = 1
        private const val VERSION_DISCOVERY_V2 = 2
        private const val MAX_FEED_SNAPSHOT_PATHS = 108
        private const val KEY_VERSION = "version"
        private const val KEY_SAVED_AT = "savedAtMs"
        private const val KEY_CURSOR = "cursor"
        private const val KEY_ENTRIES = "batch"
        private const val KEY_ALBUM_ID = "albumId"
        private const val KEY_ALBUM_NAME = "albumName"
        private const val KEY_DIRECTORY = "directoryPath"
        private const val KEY_WINDOW_START = "windowStartMs"
        private const val KEY_WINDOW_END = "windowEndMs"
        private const val KEY_REASON = "reason"
        private const val KEY_SCORE = "score"
        private const val KEY_CATEGORY = "category"
        private const val KEY_PATHS = "paths"
        private const val KEY_QUAD_X = "quadX"
        private const val KEY_QUAD_Y = "quadY"
        private const val KEY_MEDIA_FILTER = "mediaFilter"
        private const val KEY_HIDE_UTILITY = "hideUtilityMedia"
        private const val KEY_REFRESH_EPOCH = "refreshEpoch"
        private const val KEY_THEMES = "themes"
        private const val KEY_FEED_PATHS = "feedPaths"
        private const val KEY_ID = "id"
        private const val KEY_TITLE = "title"
        private const val KEY_SUBTITLE = "subtitle"
        private const val KEY_BADGE = "badge"
    }
}
