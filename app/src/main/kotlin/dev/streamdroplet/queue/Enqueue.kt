package dev.streamdroplet.queue

import dev.streamdroplet.data.GroupEntity
import dev.streamdroplet.data.GroupKind
import dev.streamdroplet.data.JobEntity
import dev.streamdroplet.data.QueueWriter
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.MediaInfo
import dev.streamdroplet.domain.Requests
import java.util.UUID

/** The `download_groups` row that a confirmed review creates. */
internal data class GroupSpec(val kind: GroupKind, val title: String? = null, val sourceUrl: String? = null)

/** What Downloads shows for a job before it saves. */
internal data class JobLabel(val title: String?, val uploader: String?, val thumbnailUrl: String?, val durationSec: Double?)

internal data class GroupItem(val request: DownloadRequest, val label: JobLabel? = null)

internal val MediaInfo.label: JobLabel get() = JobLabel(title, uploader, thumbnailUrl, durationSec)

/** Queues the items in order under one new group. An item already active keeps its job, and an all-active list makes no group. */
internal suspend fun QueueWriter.enqueueGroup(group: GroupSpec, items: List<GroupItem>): List<Enqueued> {
    val groupId = UUID.randomUUID().toString()
    val now = System.currentTimeMillis()
    var order = maxQueueOrder() ?: 0L
    val results = items.map { item ->
        enqueue(item.request, item.label, groupId = groupId, order = order + 1, now = now).also {
            if (it.created) order++
        }
    }
    if (results.any { it.created }) {
        insertGroup(GroupEntity(groupId, group.kind, group.title, group.sourceUrl, createdAt = now))
    }
    return results
}

internal suspend fun QueueWriter.enqueue(
    request: DownloadRequest,
    label: JobLabel? = null,
    expectedBytes: Long? = null,
    groupId: String? = null,
    order: Long? = null,
    now: Long = System.currentTimeMillis()
): Enqueued {
    val activeKey = Requests.activeKey(request)
    findByActiveKey(activeKey)?.let { return Enqueued(it, created = false) }
    val job = JobEntity(
        jobId = UUID.randomUUID().toString(),
        createdAt = now,
        queueOrder = order ?: ((maxQueueOrder() ?: 0) + 1),
        groupId = groupId,
        sourceUrl = request.source.input,
        sourceKey = request.source.key.value,
        requestJson = Requests.encode(request),
        activeKey = activeKey,
        stage = JobStage.QUEUED,
        attempt = 0,
        title = label?.title,
        uploader = label?.uploader,
        thumbnailUrl = label?.thumbnailUrl,
        durationSec = label?.durationSec,
        bytesDone = null,
        bytesTotal = expectedBytes,
        failureKind = null,
        failureDetail = null,
        engineVersion = null,
        pendingUri = null,
        outputUri = null,
        updatedAt = now,
    )
    if (insert(job) != -1L) return Enqueued(job, created = true)
    val holder = checkNotNull(findByActiveKey(activeKey)) { "Insert ignored without an active_key holder" }
    return Enqueued(holder, created = false)
}
