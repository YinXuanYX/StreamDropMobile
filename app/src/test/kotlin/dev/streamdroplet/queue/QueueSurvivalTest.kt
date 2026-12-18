package dev.streamdroplet.queue

import dev.streamdroplet.domain.JobEvent
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.Jobs
import dev.streamdroplet.storage.PublishStep
import dev.streamdroplet.storage.RowState
import dev.streamdroplet.storage.publishStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueSurvivalTest {
    private val running = listOf(JobStage.FETCHING, JobStage.DOWNLOADING, JobStage.PROCESSING)

    @Test
    fun aDeadProcessRequeuesRunningJobsAndKeepsPublishing() {
        val requeued = JobStage.entries.filter { Jobs.next(it, JobEvent.PROCESS_DIED) == JobStage.QUEUED }
        assertEquals(running, requeued)
        assertEquals(JobStage.PUBLISHING, Jobs.next(JobStage.PUBLISHING, JobEvent.PROCESS_DIED))
    }

    @Test
    fun theTimeBudgetReturnsTheRunningJobToTheQueue() {
        running.forEach { assertEquals(it.name, JobStage.QUEUED, Jobs.next(it, Interruption.TIMEOUT.event)) }
        // A publication cut short finishes on the next start.
        assertEquals(JobStage.PUBLISHING, Jobs.next(JobStage.PUBLISHING, Interruption.TIMEOUT.event))
    }

    @Test
    fun publicationRecoveryFollowsTheWorkFileAndTheRow() {
        assertEquals(PublishStep.REQUEUE, publishStep(sourceBytes = null, row = null))
        assertEquals(PublishStep.REQUEUE, publishStep(sourceBytes = null, row = RowState(isPending = true, sizeBytes = 10)))
        assertEquals(PublishStep.INSERT, publishStep(sourceBytes = 100, row = null))
        assertEquals(PublishStep.COPY, publishStep(sourceBytes = 100, row = RowState(isPending = true, sizeBytes = 100)))
        assertEquals(PublishStep.COPY, publishStep(sourceBytes = 100, row = RowState(isPending = true, sizeBytes = 40)))
        assertEquals(PublishStep.COPY, publishStep(sourceBytes = 100, row = RowState(isPending = false, sizeBytes = 40)))
        assertEquals(PublishStep.COMMIT, publishStep(sourceBytes = 100, row = RowState(isPending = false, sizeBytes = 100)))
    }

    @Test
    fun theSweepKeepsEveryDirectoryALaterAttemptUses() {
        assertTrue(workDirOrphaned(null))
        assertTrue(workDirOrphaned(JobStage.SAVED))
        assertTrue(workDirOrphaned(JobStage.CANCELED))
        val kept = JobStage.entries - setOf(JobStage.SAVED, JobStage.CANCELED)
        kept.forEach { assertFalse(it.name, workDirOrphaned(it)) }
    }

    @Test
    fun everyStageThatNeedsTheServiceCountsAsUnfinished() {
        assertEquals(
            setOf(
                JobStage.QUEUED, JobStage.WAITING_FOR_NETWORK, JobStage.FETCHING, JobStage.DOWNLOADING,
                JobStage.PROCESSING, JobStage.PUBLISHING, JobStage.CANCELING
            ),
            unfinishedStages.toSet()
        )
    }
}
