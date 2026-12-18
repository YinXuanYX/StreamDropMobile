package dev.streamdroplet.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.MediaKind
import kotlinx.coroutines.flow.Flow

internal interface QueueWriter {
    suspend fun insertGroup(group: GroupEntity)
    suspend fun insert(job: JobEntity): Long
    suspend fun findByActiveKey(activeKey: String): JobEntity?
    suspend fun maxQueueOrder(): Long?
}

@Dao
internal interface JobDao : QueueWriter {
    @Insert
    override suspend fun insertGroup(group: GroupEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    override suspend fun insert(job: JobEntity): Long

    @Query("SELECT * FROM download_jobs WHERE active_key = :activeKey")
    override suspend fun findByActiveKey(activeKey: String): JobEntity?

    @Query("SELECT * FROM download_jobs WHERE job_id = :jobId")
    suspend fun find(jobId: String): JobEntity?

    @Query("SELECT * FROM download_jobs WHERE stage = :stage ORDER BY queue_order, created_at")
    suspend fun allInStage(stage: JobStage): List<JobEntity>

    @Query("SELECT MAX(queue_order) FROM download_jobs")
    override suspend fun maxQueueOrder(): Long?

    @Query("SELECT active_key FROM download_jobs WHERE active_key IS NOT NULL")
    fun observeActiveKeys(): Flow<List<String>>

    @Query("SELECT * FROM download_groups")
    fun observeGroups(): Flow<List<GroupEntity>>

    @Query("SELECT * FROM download_jobs ORDER BY queue_order, created_at")
    fun observeAll(): Flow<List<JobEntity>>

    @Query("SELECT * FROM download_jobs WHERE stage = :stage ORDER BY queue_order ASC, created_at ASC LIMIT 1")
    suspend fun nextInStage(stage: JobStage): JobEntity?

    @Query(
        "UPDATE download_jobs SET stage = :toStage, attempt = :nextAttempt, engine_version = :engineVersion, updated_at = :updatedAt " +
            "WHERE job_id = :jobId AND attempt = :expectedAttempt AND stage = :fromStage"
    )
    suspend fun claim(
        jobId: String,
        expectedAttempt: Int,
        fromStage: JobStage,
        toStage: JobStage,
        nextAttempt: Int,
        engineVersion: String,
        updatedAt: Long
    ): Int

    @Query(
        "UPDATE download_jobs SET stage = :toStage, updated_at = :updatedAt " +
            "WHERE job_id = :jobId AND attempt = :attempt AND stage = :fromStage"
    )
    suspend fun transitionStage(jobId: String, attempt: Int, fromStage: JobStage, toStage: JobStage, updatedAt: Long): Int

    @Query(
        "UPDATE download_jobs SET bytes_done = :bytesDone, bytes_total = :bytesTotal, updated_at = :updatedAt " +
            "WHERE job_id = :jobId AND attempt = :attempt AND stage NOT IN ('SAVED', 'FAILED', 'CANCELED')"
    )
    suspend fun updateProgress(jobId: String, attempt: Int, bytesDone: Long?, bytesTotal: Long?, updatedAt: Long): Int

    @Query("SELECT COUNT(*) FROM download_jobs WHERE stage IN ('QUEUED', 'WAITING_FOR_NETWORK')")
    suspend fun countWaiting(): Int

    @Query("SELECT COUNT(*) FROM download_jobs WHERE stage = :stage")
    suspend fun countInStage(stage: JobStage): Int

    @Query("SELECT COUNT(*) FROM download_jobs WHERE stage IN (:stages)")
    suspend fun countInStages(stages: List<JobStage>): Int

    @Query(
        "UPDATE download_jobs SET pending_uri = :pendingUri, updated_at = :updatedAt " +
            "WHERE job_id = :jobId AND attempt = :attempt AND stage = :stage"
    )
    suspend fun setPendingUri(jobId: String, attempt: Int, stage: JobStage, pendingUri: String?, updatedAt: Long): Int

    @Query(
        "UPDATE download_jobs SET stage = :toStage, pending_uri = NULL, updated_at = :updatedAt " +
            "WHERE job_id = :jobId AND attempt = :attempt AND stage = :fromStage"
    )
    suspend fun requeueFromPublishing(jobId: String, attempt: Int, fromStage: JobStage, toStage: JobStage, updatedAt: Long): Int

    @Query(
        "UPDATE download_jobs SET stage = :toStage, active_key = NULL, pending_uri = NULL, output_uri = :outputUri, " +
            "first_playlist_item = :firstPlaylistItem, title = COALESCE(title, :displayName), updated_at = :updatedAt " +
            "WHERE job_id = :jobId AND attempt = :attempt AND stage = :fromStage"
    )
    suspend fun commitSaved(
        jobId: String,
        attempt: Int,
        fromStage: JobStage,
        toStage: JobStage,
        outputUri: String,
        firstPlaylistItem: Boolean,
        displayName: String,
        updatedAt: Long
    ): Int

    @Query(
        "UPDATE download_jobs SET stage = :toStage, active_key = NULL, failure_kind = :failureKind, " +
            "failure_detail = :failureDetail, updated_at = :updatedAt " +
            "WHERE job_id = :jobId AND attempt = :attempt AND stage = :fromStage"
    )
    suspend fun fail(
        jobId: String,
        attempt: Int,
        fromStage: JobStage,
        toStage: JobStage,
        failureKind: FailureKind,
        failureDetail: String?,
        updatedAt: Long
    ): Int

    /** Returns a finished job to the queue. Its failure clears and it takes its active_key again. */
    @Query(
        "UPDATE download_jobs SET stage = :toStage, active_key = :activeKey, failure_kind = NULL, failure_detail = NULL, " +
            "updated_at = :updatedAt WHERE job_id = :jobId AND attempt = :attempt AND stage = :fromStage"
    )
    suspend fun retry(jobId: String, attempt: Int, fromStage: JobStage, toStage: JobStage, activeKey: String, updatedAt: Long): Int

    @Query("UPDATE download_jobs SET stage = :toStage, updated_at = :updatedAt WHERE stage IN (:fromStages)")
    suspend fun resetStages(fromStages: List<JobStage>, toStage: JobStage, updatedAt: Long): Int

    /** Ends a job without a file. The work directory is the caller's to delete. */
    @Query(
        "UPDATE download_jobs SET stage = :toStage, active_key = NULL, pending_uri = NULL, updated_at = :updatedAt " +
            "WHERE job_id = :jobId AND attempt = :attempt AND stage = :fromStage"
    )
    suspend fun endCanceled(jobId: String, attempt: Int, fromStage: JobStage, toStage: JobStage, updatedAt: Long): Int

    @Query("SELECT * FROM download_jobs")
    suspend fun all(): List<JobEntity>

    /** Removes rows from the list only. Saved files and their saved_files rows stay. */
    @Query("DELETE FROM download_jobs WHERE job_id IN (:jobIds)")
    suspend fun delete(jobIds: List<String>): Int

    @Query("DELETE FROM download_groups WHERE group_id NOT IN (SELECT group_id FROM download_jobs WHERE group_id IS NOT NULL)")
    suspend fun deleteEmptyGroups(): Int
}

@Dao
internal interface SavedFileDao {
    @Query("SELECT * FROM saved_files ORDER BY saved_at DESC, id DESC LIMIT 5")
    fun observeRecent(): Flow<List<SavedFileEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(file: SavedFileEntity): Long

    @Query("SELECT * FROM saved_files WHERE job_id = :jobId")
    suspend fun findByJobId(jobId: String): SavedFileEntity?

    /** Matches the query as it was typed, so % and _ are not wildcards. A null kind matches every file. */
    fun search(query: String, kind: MediaKind?): Flow<List<SavedFileEntity>> =
        searchLike(query.replace(likeSpecial) { "\\" + it.value }, kind)

    @Query(
        "SELECT * FROM saved_files WHERE (:kind IS NULL OR media_kind = :kind) " +
            "AND (title LIKE '%' || :escapedQuery || '%' ESCAPE '\\' OR uploader LIKE '%' || :escapedQuery || '%' ESCAPE '\\') " +
            "ORDER BY saved_at DESC, id DESC"
    )
    fun searchLike(escapedQuery: String, kind: MediaKind?): Flow<List<SavedFileEntity>>

    @Query("DELETE FROM saved_files WHERE id IN (:ids)")
    suspend fun deleteAll(ids: List<Long>)
}

private val likeSpecial = Regex("""[\\%_]""")
