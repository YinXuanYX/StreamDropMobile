package dev.streamdroplet.queue

import dev.streamdroplet.data.GroupEntity
import dev.streamdroplet.data.GroupKind
import dev.streamdroplet.data.JobEntity
import dev.streamdroplet.data.QueueWriter
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.LinkReviewState
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.storage.savedFirstPlaylistItem
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BatchQueueTest {
    @get:Rule val temp = TemporaryFolder()

    private val batch = LinkReviewState(
        Links.parse(
            checkNotNull(javaClass.getResourceAsStream("/fixtures/batch-6-lines.txt")) {
                "Missing test fixture /fixtures/batch-6-lines.txt"
            }.bufferedReader().use { it.readText() }
        )
    )
    private val queue = TestQueue()

    @Test
    fun sixLinesQueueFourDistinctDownloadsInOrderUnderOneGroup() = runBlocking {
        val results = queue.enqueueBatch(batch.requests)
        assertEquals(4, results.size)
        assertTrue(results.all { it.created })
        val group = queue.groups.single()
        assertEquals(GroupKind.BATCH, group.kind)
        assertEquals(listOf(1L, 2L, 3L, 4L), queue.jobs.map { it.queueOrder })
        assertEquals(batch.sources.map { it.input }, queue.jobs.map { it.sourceUrl })
        assertEquals(4, queue.jobs.map { it.jobId }.distinct().size)
        for (job in queue.jobs) {
            assertEquals(group.groupId, job.groupId)
            assertEquals(JobStage.QUEUED, job.stage)
            val request = Requests.decode(job.requestJson)
            assertNull(request.streams)
            assertEquals(batch.output, request.output)
            assertEquals(Requests.activeKey(request), job.activeKey)
        }
    }

    @Test
    fun repeatConfirmationReturnsExistingJobsWithoutAnEmptyGroup() = runBlocking {
        val first = queue.enqueueBatch(batch.requests)
        val again = queue.enqueueBatch(batch.requests)
        assertTrue(again.none { it.created })
        assertEquals(first.map { it.job.jobId }, again.map { it.job.jobId })
        assertEquals(1, queue.groups.size)
        assertEquals(4, queue.jobs.size)
    }

    @Test
    fun existingSingleStaysInPlaceAndOnlyNewJobsJoinTheBatch() = runBlocking {
        val single = queue.enqueue(batch.requests[1]).job
        val active = setOf(checkNotNull(single.activeKey))
        assertEquals(3, batch.pending(active).size)
        val result = queue.enqueueBatch(batch.requests)
        assertEquals(Enqueued(single, created = false), result[1])
        assertNull(queue.jobs.first().groupId)
        assertEquals(listOf(2L, 3L, 4L), queue.jobs.drop(1).map { it.queueOrder })
        assertEquals(batch.pending(active), queue.jobs.drop(1).map { Requests.decode(it.requestJson) })
        assertEquals(3, queue.jobs.count { it.groupId == queue.groups.single().groupId })
    }

    @Test
    fun outputChangesRecomputeActiveMatchesAndRemovalAndPlaylistSkipsAreRespected() = runBlocking {
        val state = LinkReviewState(Links.parse(
            "https://youtube.com/playlist?list=PL123\nhttps://youtu.be/aqz-KE-bpKQ\nhttps://example.com/other"
        ))
        val reduced = state.remove(state.sources.last().key)
        val active = setOf(Requests.activeKey(batch.requests.last()))
        assertTrue(reduced.pending(active).isEmpty())
        queue.enqueueBatch(reduced.pending(active))
        assertTrue(queue.groups.isEmpty())
        val audio = reduced.copy(output = OutputChoice.Audio(AudioFormat.MP3, 192))
        val added = queue.enqueueBatch(audio.pending(active)).single()
        val request = Requests.decode(added.job.requestJson)
        assertEquals("youtube:aqz-KE-bpKQ", request.source.key.value)
        assertEquals(audio.output, request.output)
        assertTrue(request.embedCover)
        assertNull(request.streams)
    }

    @Test
    fun firstItemNoteRequiresAnActualFirstIndexFromTheLatestDownload() {
        val dir = temp.newFolder()
        val marker = File(dir, "playlist-index.txt")
        assertFalse(savedFirstPlaylistItem(dir))
        marker.writeText("1\n")
        assertTrue(savedFirstPlaylistItem(dir))
        marker.appendText("NA\n")
        assertFalse(savedFirstPlaylistItem(dir))
        marker.writeText("2\n")
        assertFalse(savedFirstPlaylistItem(dir))
    }

    @Test
    fun playlistGroupKeepsSourceOrderTitlesAndSkipsActiveItems() = runBlocking {
        val single = queue.enqueue(batch.requests[0]).job
        val items = batch.requests.mapIndexed { i, request -> GroupItem(request, JobLabel("Item $i", null, "https://i/$i.jpg", i * 10.0)) }
        val group = GroupSpec(GroupKind.PLAYLIST, "Short videos", "https://www.youtube.com/playlist?list=PL1")

        val results = queue.enqueueGroup(group, items)

        assertEquals(listOf(false, true, true, true), results.map { it.created })
        assertEquals(single, results.first().job)
        val playlist = queue.groups.single()
        assertEquals(GroupEntity(playlist.groupId, GroupKind.PLAYLIST, group.title, group.sourceUrl, playlist.createdAt), playlist)
        val children = queue.jobs.filter { it.groupId == playlist.groupId }
        assertEquals(listOf(2L, 3L, 4L), children.map { it.queueOrder })
        assertEquals(listOf("Item 1", "Item 2", "Item 3"), children.map { it.title })
        assertEquals(listOf("https://i/1.jpg", "https://i/2.jpg", "https://i/3.jpg"), children.map { it.thumbnailUrl })
        assertEquals(listOf(10.0, 20.0, 30.0), children.map { it.durationSec })
        assertEquals(batch.requests.drop(1), children.map { Requests.decode(it.requestJson) })
        assertNull(single.groupId)
    }

    private suspend fun QueueWriter.enqueueBatch(requests: List<DownloadRequest>) =
        enqueueGroup(GroupSpec(GroupKind.BATCH), requests.map(::GroupItem))

    private class TestQueue : QueueWriter {
        val jobs = mutableListOf<JobEntity>()
        val groups = mutableListOf<GroupEntity>()

        override suspend fun maxQueueOrder() = jobs.maxOfOrNull { it.queueOrder }
        override suspend fun findByActiveKey(activeKey: String) = jobs.find { it.activeKey == activeKey }

        override suspend fun insertGroup(group: GroupEntity) {
            groups.add(group)
        }

        override suspend fun insert(job: JobEntity): Long {
            check(jobs.none { it.activeKey == job.activeKey })
            jobs.add(job)
            return jobs.size.toLong()
        }
    }
}
