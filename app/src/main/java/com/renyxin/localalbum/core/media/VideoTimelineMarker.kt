package com.renyxin.localalbum.core.media

import org.json.JSONArray
import org.json.JSONObject

/**
 * 视频时间轴关键帧/语义事件标记（对应 PC 端 `video_pipeline.py` 的 `video:timeline_markers` 载荷）。
 */
data class VideoTimelineMarker(
    val timestampMs: Long,
    val kind: String,
    val label: String,
    val faceKey: String? = null,
) {
    companion object {
        const val PLUGIN_ID_TIMELINE_MARKERS = "video:timeline_markers"

        fun parseFromJson(raw: String): List<VideoTimelineMarker> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return emptyList()
            val array = runCatching {
                when {
                    trimmed.startsWith("[") -> JSONArray(trimmed)
                    trimmed.startsWith("{") -> {
                        val obj = JSONObject(trimmed)
                        obj.optJSONArray("markers")
                            ?: obj.optJSONArray("timelineMarkers")
                            ?: obj.optJSONArray("items")
                    }
                    else -> null
                }
            }.getOrNull() ?: return emptyList()

            val result = ArrayList<VideoTimelineMarker>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val ts = obj.optLong("timestampMs", -1L)
                val label = optNullableString(obj, "label") ?: continue
                if (ts < 0L) continue
                val kind = optNullableString(obj, "kind") ?: "vlm"
                val faceKey = optNullableString(obj, "faceKey")
                result.add(
                    VideoTimelineMarker(
                        timestampMs = ts,
                        kind = kind,
                        label = label,
                        faceKey = faceKey,
                    ),
                )
            }
            return result.sortedBy { it.timestampMs }
        }

        private fun optNullableString(obj: JSONObject, key: String): String? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val trimmed = obj.optString(key, "").trim()
            return trimmed.ifEmpty { null }
        }
    }
}
