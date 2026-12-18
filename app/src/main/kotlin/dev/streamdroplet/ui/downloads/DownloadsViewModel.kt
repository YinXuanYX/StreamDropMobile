package dev.streamdroplet.ui.downloads

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.streamdroplet.data.JobDao
import dev.streamdroplet.data.JobEntity
import dev.streamdroplet.data.SavedFileDao
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.Jobs
import dev.streamdroplet.domain.Jobs.isTerminal
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.ParsedText
import dev.streamdroplet.domain.Progress
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.domain.TransferProgress
import dev.streamdroplet.domain.mimeType
import dev.streamdroplet.queue.DownloadProgress
import dev.streamdroplet.queue.JobRepository
import dev.streamdroplet.queue.RetryResult
import dev.streamdroplet.storage.Publisher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class JobRow(
    val jobId: String,
    val attempt: Int,
    val title: String,
    val thumbnailUrl: String?,
    val format: String?,
    val mimeType: String?,
    val outputUri: String?,
    val stage: JobStage,
    val groupId: String?,
    val queueOrder: Long,
    val firstPlaylistItem: Boolean,
    val showProgress: Boolean,
    val fraction: Float?,
    val metrics: String?,
    val sourceUrl: String,
    val failureKind: FailureKind? = null,
    val failureDetail: String? = null,
    val canCancel: Boolean = stage in Jobs.cancelable,
)

internal data class OpenTarget(val uri: String, val mimeType: String)

internal class DownloadsViewModel(
    dao: JobDao,
    private val savedFiles: SavedFileDao,
    private val repository: JobRepository,
    private val publisher: Publisher,
    private val onCancel: (jobId: String, attempt: Int) -> Unit,
    private val startDownloads: () -> Unit,
) : ViewModel() {
    var rows by mutableStateOf<List<JobRow>?>(null)
        private set

    /** The link the download sheet checks again after Choose quality. */
    var draft by mutableStateOf<ParsedText?>(null)
        private set

    val hasClearable: Boolean
        get() = rows?.let { Jobs.finishedToClear(it, JobRow::groupId, JobRow::stage).isNotEmpty() } == true

    private val outputs = HashMap<String, ParsedOutput?>()

    val groups = dao.observeGroups().map { groups -> groups.associateBy { it.groupId } }

    init {
        viewModelScope.launch {
            combine(dao.observeAll(), DownloadProgress.active) { jobs, active ->
                jobs.map { row(it, active[it.jobId]) }.sortedBy { rank(it.stage) }
            }
                .flowOn(Dispatchers.Default)
                .collect { rows = it }
        }
    }

    fun cancel(row: JobRow) {
        if (row.canCancel) onCancel(row.jobId, row.attempt)
    }

    /** Returns true when the job is queued again, and false when another job already holds its link and output. */
    suspend fun retry(row: JobRow): Boolean = when (repository.retry(row.jobId)) {
        is RetryResult.Queued -> {
            startDownloads()
            true
        }
        is RetryResult.AlreadyQueued -> false
        RetryResult.Ignored -> true
    }

    fun chooseQuality(row: JobRow) {
        draft = Links.parse(row.sourceUrl)
    }

    fun onSheetDismiss() {
        draft = null
    }

    fun clearFinished() {
        viewModelScope.launch { repository.clearFinished() }
    }

    suspend fun openTarget(row: JobRow): OpenTarget? {
        if (row.stage != JobStage.SAVED) return null
        val saved = savedFiles.findByJobId(row.jobId)
        val uri = saved?.uri ?: row.outputUri ?: return null
        val mimeType = saved?.mimeType ?: row.mimeType ?: return null
        if (publisher.isMissing(uri)) return null
        return OpenTarget(uri, mimeType)
    }

    private fun row(job: JobEntity, live: TransferProgress?): JobRow {
        val downloading = job.stage == JobStage.DOWNLOADING
        val parsed = outputs.getOrPut(job.jobId) { parseOutput(job.requestJson) }
        return JobRow(
            jobId = job.jobId,
            attempt = job.attempt,
            title = job.title ?: Uri.parse(job.sourceUrl).host ?: job.sourceUrl,
            thumbnailUrl = job.thumbnailUrl,
            format = parsed?.format,
            mimeType = parsed?.mimeType,
            outputUri = job.outputUri,
            stage = job.stage,
            groupId = job.groupId,
            queueOrder = job.queueOrder,
            firstPlaylistItem = job.firstPlaylistItem,
            showProgress = job.stage in progressStages,
            fraction = when {
                !downloading -> null
                live != null -> live.fraction
                else -> storedFraction(job)
            },
            metrics = if (downloading) live?.let(Progress::formatMetrics) else null,
            sourceUrl = job.sourceUrl,
            failureKind = job.failureKind.takeIf { job.stage == JobStage.FAILED },
            failureDetail = job.failureDetail.takeIf { job.stage == JobStage.FAILED },
        )
    }

    private fun storedFraction(job: JobEntity): Float? {
        val done = job.bytesDone ?: return null
        val total = job.bytesTotal?.takeIf { it > 0 } ?: return null
        return (done.toDouble() / total).toFloat().coerceIn(0f, 1f)
    }

    private fun parseOutput(requestJson: String): ParsedOutput? = try {
        val output = Requests.decode(requestJson).output
        ParsedOutput(Requests.formatLabel(output), output.mimeType)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun rank(stage: JobStage): Int = when {
        !stage.isTerminal -> 0
        stage == JobStage.FAILED -> 1
        else -> 2
    }

    private data class ParsedOutput(val format: String, val mimeType: String)

    private companion object {
        val progressStages = setOf(JobStage.FETCHING, JobStage.DOWNLOADING, JobStage.PROCESSING, JobStage.PUBLISHING)
    }
}
