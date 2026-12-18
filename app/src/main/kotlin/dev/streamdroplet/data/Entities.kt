package dev.streamdroplet.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.MediaKind

@Entity(
    tableName = "download_jobs",
    indices = [Index("stage"), Index("queue_order"), Index("group_id"), Index(value = ["active_key"], unique = true)]
)
internal data class JobEntity(
    @PrimaryKey @ColumnInfo("job_id") val jobId: String,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("queue_order") val queueOrder: Long,
    @ColumnInfo("group_id") val groupId: String?,
    @ColumnInfo("source_url") val sourceUrl: String,
    @ColumnInfo("source_key") val sourceKey: String,
    @ColumnInfo("request_json") val requestJson: String,
    @ColumnInfo("active_key") val activeKey: String?,
    val stage: JobStage,
    val attempt: Int,
    val title: String?,
    val uploader: String?,
    @ColumnInfo("thumbnail_url") val thumbnailUrl: String?,
    @ColumnInfo("duration_sec") val durationSec: Double?,
    @ColumnInfo("bytes_done") val bytesDone: Long?,
    @ColumnInfo("bytes_total") val bytesTotal: Long?,
    @ColumnInfo("failure_kind") val failureKind: FailureKind?,
    @ColumnInfo("failure_detail") val failureDetail: String?,
    @ColumnInfo("engine_version") val engineVersion: String?,
    @ColumnInfo("pending_uri") val pendingUri: String?,
    @ColumnInfo("output_uri") val outputUri: String?,
    @ColumnInfo("updated_at") val updatedAt: Long,
    @ColumnInfo(name = "first_playlist_item", defaultValue = "0") val firstPlaylistItem: Boolean = false,
)

internal enum class GroupKind { PLAYLIST, BATCH }

@Entity(tableName = "download_groups")
internal data class GroupEntity(
    @PrimaryKey @ColumnInfo("group_id") val groupId: String,
    val kind: GroupKind,
    val title: String?,
    @ColumnInfo("source_url") val sourceUrl: String?,
    @ColumnInfo("created_at") val createdAt: Long,
)

@Entity(tableName = "saved_files", indices = [Index(value = ["job_id"], unique = true), Index("saved_at")])
internal data class SavedFileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo("job_id") val jobId: String?,
    val uri: String,
    @ColumnInfo("display_name") val displayName: String,
    @ColumnInfo("mime_type") val mimeType: String,
    @ColumnInfo("size_bytes") val sizeBytes: Long,
    @ColumnInfo("relative_path") val relativePath: String,
    @ColumnInfo("media_kind") val mediaKind: MediaKind,
    val title: String,
    val uploader: String?,
    @ColumnInfo("source_url") val sourceUrl: String,
    @ColumnInfo("format_label") val formatLabel: String,
    @ColumnInfo("duration_sec") val durationSec: Double?,
    @ColumnInfo("thumbnail_url") val thumbnailUrl: String?,
    @ColumnInfo("saved_at") val savedAt: Long,
)

internal enum class SessionStatus { SIGNED_IN, SIGNED_OUT }

@Entity(tableName = "site_sessions", primaryKeys = ["site_key", "account_id"])
internal data class SiteSessionEntity(
    @ColumnInfo("site_key") val siteKey: String,
    @ColumnInfo("account_id") val accountId: String,
    val status: SessionStatus,
    val revision: Long,
    @ColumnInfo("signed_in_at") val signedInAt: Long?,
    @ColumnInfo("cookie_file") val cookieFile: String,
)
