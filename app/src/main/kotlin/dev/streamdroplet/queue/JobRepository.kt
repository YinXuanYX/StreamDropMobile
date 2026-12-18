package dev.streamdroplet.queue

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import dev.streamdroplet.data.AppDatabase
import dev.streamdroplet.data.JobEntity
import dev.streamdroplet.data.SavedFileEntity
import dev.streamdroplet.domain.CancelEffect
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.EngineVersion
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.Failures
import dev.streamdroplet.domain.JobEvent
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.Jobs
import dev.streamdroplet.domain.Jobs.isTerminal
import dev.streamdroplet.domain.MediaInfo
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.storage.PublishedFile

internal data class Enqueued(val job: JobEntity, val created: Boolean)

internal sealed interface CancelResult {
    /** The job was queued or waiting and is now CANCELED. */
    data class Canceled(val job: JobEntity) : CancelResult

    /** The job is now CANCELING. Its process must stop before [JobRepository.finishCancel]. */
    data class Canceling(val job: JobEntity) : CancelResult

    /** A second tap, an old notification, a job that is saving, or a finished job. */
    data object Ignored : CancelResult
}

internal sealed interface RetryResult {
    data class Queued(val job: JobEntity) : RetryResult

    /** Another job already holds the same link and output, so this one stays as it was. */
    data class AlreadyQueued(val holder: JobEntity) : RetryResult

    /** The job is gone, or it is not failed or canceled. */
    data object Ignored : RetryResult
}

internal class JobRepository private constructor(private val db: AppDatabase) {
    suspend fun enqueue(request: DownloadRequest, info: MediaInfo?, expectedBytes: Long? = null): Enqueued {
        val enqueued = db.withTransaction { db.jobs().enqueue(request, info?.label, expectedBytes) }
        logEnqueued(enqueued)
        return enqueued
    }

    suspend fun enqueueGroup(group: GroupSpec, items: List<GroupItem>): List<Enqueued> {
        val results = db.withTransaction { db.jobs().enqueueGroup(group, items) }
        results.forEach(::logEnqueued)
        return results
    }

    private fun logEnqueued(enqueued: Enqueued) {
        Log.i("StreamDroplet", "enqueue created=${enqueued.created} order=${enqueued.job.queueOrder} stage=${enqueued.job.stage}")
        if (enqueued.created) logStage(enqueued.job.jobId, enqueued.job.attempt, enqueued.job.stage)
    }

    /** Requeues jobs whose process died, and returns the CANCELING jobs whose cleanup the caller must finish. */
    suspend fun reconcileOnStart(): List<JobEntity> {
        val interrupted = JobStage.entries.filter { Jobs.next(it, JobEvent.PROCESS_DIED) == JobStage.QUEUED }
        val reset = db.jobs().resetStages(interrupted, JobStage.QUEUED, System.currentTimeMillis())
        if (reset > 0) Log.i("StreamDroplet", "reconcile requeued=$reset")
        return db.jobs().allInStage(JobStage.CANCELING)
    }

    suspend fun cancel(jobId: String, attempt: Int): CancelResult {
        val result = db.withTransaction {
            val dao = db.jobs()
            val job = dao.find(jobId) ?: return@withTransaction CancelResult.Ignored
            val now = System.currentTimeMillis()
            when (Jobs.cancelEffect(job.stage, job.attempt, attempt)) {
                CancelEffect.CANCEL_NOW -> {
                    val to = checkNotNull(Jobs.next(job.stage, JobEvent.CANCEL))
                    if (dao.endCanceled(jobId, attempt, job.stage, to, now) != 1) return@withTransaction CancelResult.Ignored
                    CancelResult.Canceled(job.copy(stage = to, activeKey = null, pendingUri = null, updatedAt = now))
                }
                CancelEffect.STOP_PROCESS -> {
                    val to = checkNotNull(Jobs.next(job.stage, JobEvent.CANCEL))
                    if (dao.transitionStage(jobId, attempt, job.stage, to, now) != 1) return@withTransaction CancelResult.Ignored
                    CancelResult.Canceling(job.copy(stage = to, updatedAt = now))
                }
                CancelEffect.IGNORE -> {
                    Log.i("StreamDroplet", "cancel ignored job=$jobId attempt=$attempt current=${job.attempt} stage=${job.stage}")
                    CancelResult.Ignored
                }
            }
        }
        when (result) {
            is CancelResult.Canceled -> logStage(jobId, attempt, result.job.stage)
            is CancelResult.Canceling -> logStage(jobId, attempt, result.job.stage)
            CancelResult.Ignored -> Unit
        }
        return result
    }

    /** Ends a CANCELING job once no process holds its work directory and the directory is gone. */
    suspend fun finishCancel(jobId: String, attempt: Int): Boolean {
        val from = JobStage.CANCELING
        val to = checkNotNull(Jobs.next(from, JobEvent.PROCESS_GONE))
        if (db.jobs().endCanceled(jobId, attempt, from, to, System.currentTimeMillis()) != 1) return false
        logStage(jobId, attempt, to)
        return true
    }

    suspend fun find(jobId: String): JobEntity? = db.jobs().find(jobId)

    suspend fun retry(jobId: String): RetryResult {
        val result = db.withTransaction {
            val dao = db.jobs()
            val job = dao.find(jobId) ?: return@withTransaction RetryResult.Ignored
            val to = Jobs.next(job.stage, JobEvent.RETRY) ?: return@withTransaction RetryResult.Ignored
            val activeKey = Requests.activeKey(Requests.decode(job.requestJson))
            dao.findByActiveKey(activeKey)?.let { return@withTransaction RetryResult.AlreadyQueued(it) }
            val now = System.currentTimeMillis()
            if (dao.retry(jobId, job.attempt, job.stage, to, activeKey, now) != 1) return@withTransaction RetryResult.Ignored
            RetryResult.Queued(job.copy(stage = to, activeKey = activeKey, failureKind = null, failureDetail = null, updatedAt = now))
        }
        if (result is RetryResult.Queued) logStage(jobId, result.job.attempt, result.job.stage, " retry")
        return result
    }

    /** Queues again every failed YouTube job whose failure asked for a sign-in. Returns how many went back. */
    suspend fun retryAfterSignIn(): Int {
        val failed = db.jobs().allInStage(JobStage.FAILED).filter { job ->
            val kind = job.failureKind ?: return@filter false
            Failures.retriesAfterSignIn(kind, Requests.decode(job.requestJson).source)
        }
        val queued = failed.count { retry(it.jobId) is RetryResult.Queued }
        Log.i("StreamDroplet", "sign-in retry queued=$queued of ${failed.size}")
        return queued
    }

    suspend fun clearFinished(): Int {
        val removed = db.withTransaction {
            val dao = db.jobs()
            val ids = Jobs.finishedToClear(dao.all(), JobEntity::groupId, JobEntity::stage).map(JobEntity::jobId)
            // SQLite caps bound parameters per statement.
            val count = ids.chunked(500).sumOf { dao.delete(it) }
            dao.deleteEmptyGroups()
            count
        }
        Log.i("StreamDroplet", "clear finished removed=$removed")
        return removed
    }

    suspend fun failNextOnStartup(detail: String): JobEntity? = db.withTransaction {
        val next = db.jobs().nextInStage(JobStage.QUEUED) ?: return@withTransaction null
        next.takeIf { fail(it.jobId, it.attempt, it.stage, FailureKind.ENGINE_UNAVAILABLE, detail) }
    }

    suspend fun claimNext(engineVersion: EngineVersion): JobEntity? {
        val claimed = db.withTransaction {
            val dao = db.jobs()
            val queued = dao.nextInStage(JobStage.QUEUED) ?: return@withTransaction null
            val job = queued.copy(
                stage = checkNotNull(Jobs.next(queued.stage, JobEvent.CLAIM)),
                attempt = queued.attempt + 1,
                engineVersion = engineVersion.value,
                updatedAt = System.currentTimeMillis()
            )
            val rows = dao.claim(job.jobId, queued.attempt, queued.stage, job.stage, job.attempt, engineVersion.value, job.updatedAt)
            check(rows == 1) { "Claim lost inside its transaction" }
            job
        }
        if (claimed != null) logStage(claimed.jobId, claimed.attempt, claimed.stage)
        return claimed
    }

    suspend fun transition(jobId: String, attempt: Int, from: JobStage, event: JobEvent): JobStage? {
        val to = Jobs.next(from, event)?.takeUnless { it.isTerminal } ?: return null
        if (db.jobs().transitionStage(jobId, attempt, from, to, System.currentTimeMillis()) != 1) return null
        logStage(jobId, attempt, to)
        return to
    }

    suspend fun updateProgress(jobId: String, attempt: Int, bytesDone: Long?, bytesTotal: Long?) {
        db.jobs().updateProgress(jobId, attempt, bytesDone, bytesTotal, System.currentTimeMillis())
    }

    suspend fun waitingCount(): Int = db.jobs().countWaiting()

    suspend fun waitingForNetworkCount(): Int = db.jobs().countInStage(JobStage.WAITING_FOR_NETWORK)

    suspend fun hasUnfinished(): Boolean = db.jobs().countInStages(unfinishedStages) > 0

    /**
     * Holds queued jobs while the network cannot carry downloads, offline or metered with Wi-Fi only on, and returns
     * waiting jobs to the queue once it can.
     */
    suspend fun applyNetwork(allowed: Boolean): Int {
        val (from, event) = if (allowed) {
            JobStage.WAITING_FOR_NETWORK to JobEvent.NETWORK_AVAILABLE
        } else {
            JobStage.QUEUED to JobEvent.NETWORK_UNAVAILABLE
        }
        val to = checkNotNull(Jobs.next(from, event))
        val moved = db.jobs().resetStages(listOf(from), to, System.currentTimeMillis())
        if (moved > 0) Log.i("StreamDroplet", "network allowed=$allowed moved=$moved stage=$to")
        return moved
    }

    suspend fun nextPublishing(): JobEntity? = db.jobs().nextInStage(JobStage.PUBLISHING)

    suspend fun setPendingUri(jobId: String, attempt: Int, pendingUri: String?): Boolean =
        db.jobs().setPendingUri(jobId, attempt, JobStage.PUBLISHING, pendingUri, System.currentTimeMillis()) == 1

    suspend fun requeueFromPublishing(jobId: String, attempt: Int): Boolean {
        val from = JobStage.PUBLISHING
        val to = checkNotNull(Jobs.next(from, JobEvent.OUTPUT_MISSING))
        if (db.jobs().requeueFromPublishing(jobId, attempt, from, to, System.currentTimeMillis()) != 1) return false
        logStage(jobId, attempt, to)
        return true
    }

    suspend fun commitSaved(job: JobEntity, published: PublishedFile, formatLabel: String): Boolean {
        val from = JobStage.PUBLISHING
        val to = checkNotNull(Jobs.next(from, JobEvent.PUBLISHED))
        val committed = db.withTransaction {
            val now = System.currentTimeMillis()
            val updated = db.jobs().commitSaved(
                job.jobId, job.attempt, from, to, published.uri, published.firstPlaylistItem, published.displayName, now
            )
            if (updated != 1) return@withTransaction false
            db.savedFiles().insert(
                SavedFileEntity(
                    jobId = job.jobId,
                    uri = published.uri,
                    displayName = published.displayName,
                    mimeType = published.mimeType,
                    sizeBytes = published.sizeBytes,
                    relativePath = published.relativePath,
                    mediaKind = published.mediaKind,
                    title = job.title ?: published.displayName,
                    uploader = job.uploader,
                    sourceUrl = job.sourceUrl,
                    formatLabel = formatLabel,
                    durationSec = job.durationSec,
                    thumbnailUrl = job.thumbnailUrl,
                    savedAt = now,
                )
            )
            true
        }
        if (committed) logStage(job.jobId, job.attempt, to)
        return committed
    }

    suspend fun fail(jobId: String, attempt: Int, from: JobStage, kind: FailureKind, detail: String?): Boolean {
        val to = Jobs.next(from, JobEvent.FAILED) ?: return false
        if (db.jobs().fail(jobId, attempt, from, to, kind, detail, System.currentTimeMillis()) != 1) return false
        logStage(jobId, attempt, to, " kind=$kind")
        return true
    }

    private fun logStage(jobId: String, attempt: Int, stage: JobStage, suffix: String = "") {
        Log.i("StreamDroplet", "job id=$jobId attempt=$attempt stage=$stage$suffix")
    }

    companion object {
        @Volatile private var instance: JobRepository? = null

        fun get(context: Context): JobRepository = instance ?: synchronized(this) {
            instance ?: JobRepository(AppDatabase.get(context)).also { instance = it }
        }
    }
}
