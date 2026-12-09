package com.renyxin.localalbum.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.renyxin.localalbum.core.search.EmbeddingCodec
import java.util.Locale

@Entity(
    tableName = "library_volumes",
    indices = [
        Index(value = ["isOnline"]),
    ],
)
data class LibraryVolumeEntity(
    @PrimaryKey val libraryId: String,
    val alias: String,
    val transportKind: String,
    val localRootPath: String? = null,
    val safTreeUri: String? = null,
    val smbHost: String? = null,
    val smbPort: Int = 445,
    val smbShare: String? = null,
    val smbSubdir: String? = null,
    val smbUsername: String? = null,
    val smbCredentialKey: String? = null,
    val localReadOnly: Boolean = false,
    val safReadOnly: Boolean = false,
    val smbReadOnly: Boolean = false,
    val isOnline: Boolean = false,
    val lastSnapshotVersion: String? = null,
    val lastPatchesDigest: String? = null,
    val lastDeltasDigest: String? = null,
    val lastLocalFlushMs: Long = 0L,
    val clearThumbsOnDisconnect: Boolean = false,
    val lastMountedAtMs: Long = 0L,
) {
    fun isReadOnlyFor(kind: String): Boolean = when (kind.uppercase(Locale.ROOT)) {
        TRANSPORT_LOCAL -> localReadOnly
        TRANSPORT_SAF -> safReadOnly
        TRANSPORT_SMB -> smbReadOnly
        else -> true
    }

    companion object {
        const val TRANSPORT_LOCAL = "LOCAL"
        const val TRANSPORT_SAF = "SAF"
        const val TRANSPORT_SMB = "SMB"
    }
}

@Entity(
    tableName = "video_segment_embeddings",
    primaryKeys = ["filePath", "spaceId", "segmentIndex"],
    indices = [
        Index(value = ["spaceId", "filePath", "segmentIndex"]),
        Index(value = ["filePath"]),
    ],
)
data class VideoSegmentEmbeddingEntity(
    val filePath: String,
    val spaceId: String,
    val segmentIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val embeddingBlob: ByteArray,
    val dimension: Int,
    val codecId: String = EmbeddingCodec.CODEC_ID_SQ8,
    val formatVersion: Int = EmbeddingCodec.FORMAT_VERSION,
    val modelVersion: Int = 1,
    @ColumnInfo(defaultValue = "'LOCAL'") val syncTier: String = "LOCAL",
)

@Entity(
    tableName = "face_cluster_tags",
    primaryKeys = ["clusterUuid", "normalizedTag"],
    indices = [
        Index(value = ["clusterUuid", "isDeleted"]),
        Index(value = ["normalizedTag"]),
    ],
)
data class FaceClusterTagEntity(
    val clusterUuid: String,
    val normalizedTag: String,
    val tagName: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "0") val isDeleted: Boolean = false,
)

@Entity(
    tableName = "sync_device_cursors",
    primaryKeys = ["libraryId", "deviceId"],
)
data class SyncDeviceCursorEntity(
    val libraryId: String,
    val deviceId: String,
    val lastByteOffset: Long = 0L,
    val lastOpId: String? = null,
    val updatedAtMs: Long = 0L,
)

@Entity(
    tableName = "lan_upgrade_checkpoints",
    indices = [
        Index(value = ["status", "updatedAtMs"]),
    ],
)
data class LanUpgradeCheckpointEntity(
    @PrimaryKey val filePath: String,
    val sessionId: String? = null,
    val mediaType: String,
    val stageMask: Int = 0,
    val status: String,
    val updatedAtMs: Long = 0L,
)

@Entity(
    tableName = "pending_portable_deltas",
    indices = [
        Index(value = ["libraryId", "opId"], unique = true),
        Index(value = ["libraryId", "createdAtMs"]),
    ],
)
data class PendingPortableDeltaEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val libraryId: String,
    val opId: String,
    val opType: String,
    val payloadJson: String,
    val createdAtMs: Long,
)
