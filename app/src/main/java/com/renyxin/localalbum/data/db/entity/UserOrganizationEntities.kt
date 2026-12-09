package com.renyxin.localalbum.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 纯索引自定义多级相册（逻辑虚拟分类）。
 *
 * 仅在数据库内维护父子层级与展示元数据，绝不移动、复制或修改磁盘上的原始媒体文件。
 *
 * @property albumId 唯一相册 ID
 * @property parentId 父分类 ID，null 表示顶层自定义分类
 * @property name 分类显示名称
 * @property coverPath 用户手动指定的封面路径（为空时动态取最新成员封面）
 * @property sortOrder 同级自定义排序权重
 */
@Entity(
    tableName = "custom_albums",
    indices = [
        Index(value = ["parentId", "sortOrder", "name"]),
        Index(value = ["albumUuid"]),
    ],
)
data class CustomAlbumEntity(
    @PrimaryKey(autoGenerate = true)
    val albumId: Long = 0L,
    val parentId: Long? = null,
    val name: String,
    val coverPath: String? = null,
    val sortOrder: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    @androidx.room.ColumnInfo(defaultValue = "''") val albumUuid: String = "",
    @androidx.room.ColumnInfo(defaultValue = "0") val isDeleted: Boolean = false,
)

/**
 * 自定义多级相册与媒体的多对多关联表。
 *
 * 同一照片或视频可同时加入多个分类（零磁盘副本），移出或删除分类只清理此关联表。
 */
@Entity(
    tableName = "custom_album_media",
    primaryKeys = ["albumId", "filePath"],
    indices = [
        Index(value = ["filePath"]),
        Index(value = ["albumId", "addedAtMs"]),
    ],
)
data class CustomAlbumMediaEntity(
    val albumId: Long,
    val filePath: String,
    val addedAtMs: Long = System.currentTimeMillis(),
)

/**
 * 用户自定义标签字典表（Full / Lite 通用，永久保留，不受 AI 重扫或模型切换覆盖）。
 *
 * @property normalizedName 去空白并小写的规范化名称（唯一索引），防止重复建标签
 * @property colorHex 可选色点（如 `#42A5F5`）
 * @property pinned 是否置顶展示在首页快捷标签条前排
 */
@Entity(
    tableName = "user_tags",
    indices = [
        Index(value = ["normalizedName"], unique = true),
        Index(value = ["pinned", "name"]),
        Index(value = ["tagUuid"]),
    ],
)
data class UserTagEntity(
    @PrimaryKey(autoGenerate = true)
    val tagId: Long = 0L,
    val name: String,
    val normalizedName: String,
    val colorHex: String? = null,
    val pinned: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    @androidx.room.ColumnInfo(defaultValue = "''") val tagUuid: String = "",
    @androidx.room.ColumnInfo(defaultValue = "0") val isDeleted: Boolean = false,
) {
    companion object {
        fun displayName(raw: String): String =
            raw.trim().trimStart { it == '#' || it.isWhitespace() }.trim()

        fun normalizeName(raw: String): String =
            displayName(raw).lowercase()
    }
}

/**
 * 媒体与用户自定义标签的多对多关联表（同时支持图片和视频）。
 */
@Entity(
    tableName = "media_tag_refs",
    primaryKeys = ["filePath", "tagId"],
    indices = [
        Index(value = ["tagId", "filePath"]),
        Index(value = ["filePath"]),
    ],
)
data class MediaTagRefEntity(
    val filePath: String,
    val tagId: Long,
    val createdAtMs: Long = System.currentTimeMillis(),
)
