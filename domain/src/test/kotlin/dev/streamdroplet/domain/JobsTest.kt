package dev.streamdroplet.domain

import dev.streamdroplet.domain.Jobs.isTerminal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobsTest {
    private val froms: List<JobStage?> = listOf(null) + JobStage.entries

    @Test
    fun engineStartupFailureBeforeClaimCanBeRetried() {
        val failed = Jobs.next(JobStage.QUEUED, JobEvent.FAILED)
        assertEquals(JobStage.FAILED, failed)
        assertEquals(NextAction.RETRY, Failures.action(FailureKind.ENGINE_UNAVAILABLE, signedIn = false))
        assertEquals(JobStage.QUEUED, Jobs.next(failed, JobEvent.RETRY))
    }

    @Test
    fun skippedCoverDistinguishesMissingArtFromEncoderFallback() {
        assertTrue(Jobs.skippedCover("[EmbedThumbnail] There aren't any thumbnails to embed"))
        assertTrue(Jobs.skippedCover("[EmbedThumbnail] There are no thumbnails on disk"))
        assertTrue(Jobs.skippedCover("WARNING: [EmbedThumbnail] Skipping embedding the thumbnail because the file is missing."))
        assertEquals(false, Jobs.skippedCover("[EmbedThumbnail] Neither mutagen nor AtomicParsley was found. Falling back to ffmpeg"))
    }

    @Test
    fun everyRowLeadsToItsTarget() {
        Jobs.table.forEach { row -> assertEquals(row.toString(), row.to, Jobs.next(row.from, row.event)) }
    }

    @Test
    fun noStageAndEventPairAppearsTwice() {
        val pairs = Jobs.table.map { it.from to it.event }
        assertEquals(pairs.groupBy { it }.filterValues { it.size > 1 }.keys.toString(), pairs.size, pairs.toSet().size)
    }

    @Test
    fun everyPairOutsideTheTableIsRejected() {
        val listed = Jobs.table.map { it.from to it.event }.toSet()
        froms.forEach { from ->
            JobEvent.entries.filter { (from to it) !in listed }.forEach { event -> assertNull("$from + $event", Jobs.next(from, event)) }
        }
    }

    @Test
    fun onlyConfirmStartsAJob() {
        assertEquals(listOf(Transition(null, JobEvent.CONFIRM, JobStage.QUEUED)), Jobs.table.filter { it.from == null })
    }

    @Test
    fun terminalStagesMoveOnlyOnRetryAndOnlyFailedAndCanceledRetry() {
        assertEquals(setOf(JobStage.SAVED, JobStage.FAILED, JobStage.CANCELED), JobStage.entries.filter { it.isTerminal }.toSet())
        assertTrue(Jobs.table.filter { it.from?.isTerminal == true }.all { it.event == JobEvent.RETRY })
        assertEquals(setOf(JobStage.FAILED, JobStage.CANCELED), Jobs.table.filter { it.event == JobEvent.RETRY }.map { it.from }.toSet())
        assertTrue(Jobs.table.none { it.from == JobStage.SAVED })
    }

    @Test
    fun activeStagesFailToFailedOrWaitForNetwork() {
        listOf(JobStage.FETCHING, JobStage.DOWNLOADING, JobStage.PROCESSING, JobStage.PUBLISHING).forEach { stage ->
            assertEquals(JobStage.FAILED, Jobs.next(stage, JobEvent.FAILED))
            assertEquals(JobStage.WAITING_FOR_NETWORK, Jobs.next(stage, JobEvent.NETWORK_FAILED))
        }
    }

    @Test
    fun cancelDuringPublishingKeepsPublishing() {
        assertEquals(JobStage.PUBLISHING, Jobs.next(JobStage.PUBLISHING, JobEvent.CANCEL))
    }

    @Test
    fun cancelEndsQueuedAndWaitingJobsAtOnce() {
        listOf(JobStage.QUEUED, JobStage.WAITING_FOR_NETWORK).forEach { stage ->
            assertEquals(JobStage.CANCELED, Jobs.next(stage, JobEvent.CANCEL))
            assertEquals(CancelEffect.CANCEL_NOW, Jobs.cancelEffect(stage, currentAttempt = 0, requestedAttempt = 0))
            assertEquals(CancelEffect.CANCEL_NOW, Jobs.cancelEffect(stage, currentAttempt = 2, requestedAttempt = 2))
        }
    }

    @Test
    fun cancelStopsTheProcessOfARunningJobBeforeItEnds() {
        listOf(JobStage.FETCHING, JobStage.DOWNLOADING, JobStage.PROCESSING).forEach { stage ->
            assertEquals(JobStage.CANCELING, Jobs.next(stage, JobEvent.CANCEL))
            assertEquals(CancelEffect.STOP_PROCESS, Jobs.cancelEffect(stage, currentAttempt = 1, requestedAttempt = 1))
        }
        assertEquals(JobStage.CANCELED, Jobs.next(JobStage.CANCELING, JobEvent.PROCESS_GONE))
        assertEquals(listOf(JobStage.CANCELING), froms.filter { Jobs.next(it, JobEvent.PROCESS_GONE) != null })
    }

    @Test
    fun cancelDuringPublishingChangesNothing() {
        assertEquals(CancelEffect.IGNORE, Jobs.cancelEffect(JobStage.PUBLISHING, currentAttempt = 1, requestedAttempt = 1))
        assertEquals(JobStage.SAVED, Jobs.next(Jobs.next(JobStage.PUBLISHING, JobEvent.CANCEL), JobEvent.PUBLISHED))
    }

    @Test
    fun aSecondCancelChangesNothing() {
        val first = checkNotNull(Jobs.next(JobStage.DOWNLOADING, JobEvent.CANCEL))
        assertEquals(CancelEffect.IGNORE, Jobs.cancelEffect(first, currentAttempt = 1, requestedAttempt = 1))
        val queued = checkNotNull(Jobs.next(JobStage.QUEUED, JobEvent.CANCEL))
        assertEquals(CancelEffect.IGNORE, Jobs.cancelEffect(queued, currentAttempt = 0, requestedAttempt = 0))
        assertNull(Jobs.next(JobStage.CANCELING, JobEvent.CANCEL))
        assertNull(Jobs.next(JobStage.CANCELED, JobEvent.CANCEL))
    }

    @Test
    fun aCancelForAnotherAttemptChangesNothing() {
        JobStage.entries.forEach { stage ->
            assertEquals("$stage older", CancelEffect.IGNORE, Jobs.cancelEffect(stage, currentAttempt = 2, requestedAttempt = 1))
            assertEquals("$stage newer", CancelEffect.IGNORE, Jobs.cancelEffect(stage, currentAttempt = 1, requestedAttempt = 2))
        }
        // A queued job that the service has just claimed is a new attempt, so a Cancel for the queued row misses it.
        val claimed = checkNotNull(Jobs.next(JobStage.QUEUED, JobEvent.CLAIM))
        assertEquals(CancelEffect.IGNORE, Jobs.cancelEffect(claimed, currentAttempt = 1, requestedAttempt = 0))
    }

    @Test
    fun finishedStagesNeverCancel() {
        listOf(JobStage.SAVED, JobStage.FAILED, JobStage.CANCELED).forEach { stage ->
            assertEquals(CancelEffect.IGNORE, Jobs.cancelEffect(stage, currentAttempt = 1, requestedAttempt = 1))
        }
    }

    @Test
    fun cancelButtonsShowOnlyWhereCancelChangesTheJob() {
        assertEquals(
            setOf(JobStage.QUEUED, JobStage.WAITING_FOR_NETWORK, JobStage.FETCHING, JobStage.DOWNLOADING, JobStage.PROCESSING),
            Jobs.cancelable
        )
    }

    @Test
    fun clearFinishedRemovesSavedAndCanceledOnly() {
        assertEquals(setOf(JobStage.SAVED, JobStage.CANCELED), Jobs.clearable)
        assertTrue(Jobs.clearable.all { it.isTerminal })
        assertTrue(JobStage.FAILED !in Jobs.clearable)
    }

    @Test
    fun clearFinishedTakesAGroupOnlyWhenEveryMemberIsFinished() {
        data class Row(val id: String, val group: String?, val stage: JobStage)
        val rows = listOf(
            Row("single-saved", null, JobStage.SAVED),
            Row("single-failed", null, JobStage.FAILED),
            Row("single-canceled", null, JobStage.CANCELED),
            Row("done-1", "done", JobStage.SAVED),
            Row("done-2", "done", JobStage.CANCELED),
            Row("open-1", "open", JobStage.SAVED),
            Row("open-2", "open", JobStage.DOWNLOADING),
            Row("failed-1", "failed", JobStage.SAVED),
            Row("failed-2", "failed", JobStage.FAILED),
        )
        val cleared = Jobs.finishedToClear(rows, Row::group, Row::stage).map(Row::id)
        assertEquals(listOf("single-saved", "single-canceled", "done-1", "done-2"), cleared)
    }

    @Test
    fun aLostConnectionWaitsAndAnOnlineErrorFails() {
        assertEquals(JobEvent.NETWORK_FAILED, Jobs.failureEvent(FailureKind.NETWORK, connected = false))
        assertEquals(JobEvent.FAILED, Jobs.failureEvent(FailureKind.NETWORK, connected = true))
        FailureKind.entries.filter { it != FailureKind.NETWORK }.forEach { kind ->
            assertEquals(kind.name, JobEvent.FAILED, Jobs.failureEvent(kind, connected = false))
        }
        val waiting = checkNotNull(Jobs.next(JobStage.DOWNLOADING, Jobs.failureEvent(FailureKind.NETWORK, connected = false)))
        assertEquals(JobStage.WAITING_FOR_NETWORK, waiting)
        assertTrue(Jobs.holdsActiveKey(waiting))
        assertEquals(JobStage.QUEUED, Jobs.next(waiting, JobEvent.NETWORK_AVAILABLE))
        assertEquals(JobStage.WAITING_FOR_NETWORK, Jobs.next(JobStage.QUEUED, JobEvent.NETWORK_UNAVAILABLE))
    }

    @Test
    fun retryQueuesFailedAndCanceledJobsOnly() {
        JobStage.entries.forEach { stage ->
            val expected = if (stage == JobStage.FAILED || stage == JobStage.CANCELED) JobStage.QUEUED else null
            assertEquals(stage.name, expected, Jobs.next(stage, JobEvent.RETRY))
        }
    }

    @Test
    fun aMissingOutputRequeuesOnlyWhilePublishing() {
        assertEquals(JobStage.QUEUED, Jobs.next(JobStage.PUBLISHING, JobEvent.OUTPUT_MISSING))
        assertEquals(listOf(JobStage.PUBLISHING), froms.filter { Jobs.next(it, JobEvent.OUTPUT_MISSING) != null })
    }

    @Test
    fun everyNonTerminalStageIsReachableFromConfirm() {
        val reached = mutableSetOf<JobStage>()
        val pending = ArrayDeque(listOfNotNull(Jobs.next(null, JobEvent.CONFIRM)))
        while (pending.isNotEmpty()) {
            val stage = pending.removeFirst()
            if (reached.add(stage)) pending += Jobs.table.filter { it.from == stage }.map { it.to }
        }

        assertTrue(reached.toString(), reached.containsAll(JobStage.entries.filterNot { it.isTerminal }))
    }

    @Test
    fun activeKeyIsHeldExactlyInNonTerminalStages() {
        val holders = listOf(
            JobStage.QUEUED, JobStage.WAITING_FOR_NETWORK, JobStage.FETCHING, JobStage.DOWNLOADING,
            JobStage.PROCESSING, JobStage.PUBLISHING, JobStage.CANCELING
        )
        assertEquals(holders, JobStage.entries.filter(Jobs::holdsActiveKey))
    }

    @Test
    fun progressAndConverterLinesDriveTheStage() {
        assertEquals(JobEvent.FIRST_PROGRESS, Jobs.stageEventForLine("[sd] downloading 1024 2048 NA 512.0 2 299"))
        assertEquals(JobEvent.FIRST_PROGRESS, Jobs.stageEventForLine("  [sd] finished 2048 2048 NA NA NA 299"))
        assertEquals(JobEvent.POSTPROCESS_STARTED, Jobs.stageEventForLine("[sdpp] Merger started"))
        assertEquals(JobEvent.POSTPROCESS_STARTED, Jobs.stageEventForLine("[Merger] Merging formats into \"a.mp4\""))
        assertEquals(JobEvent.POSTPROCESS_STARTED, Jobs.stageEventForLine("[ExtractAudio] Destination: a.mp3"))
    }

    @Test
    fun otherEngineLinesKeepTheStage() {
        listOf(
            "",
            "[youtube] aqz-KE-bpKQ: Downloading webpage",
            "[info] aqz-KE-bpKQ: Downloading 1 format(s): 299+258",
            "[download] Destination: [sd] clip.mp4",
            "[sdcard] mounted"
        ).forEach { line -> assertNull(line, Jobs.stageEventForLine(line)) }
    }

    @Test
    fun fallbackTransferReturnsDownloadingAndProcessingToFetching() {
        assertEquals(JobStage.FETCHING, Jobs.next(JobStage.DOWNLOADING, JobEvent.FALLBACK_TRANSFER))
        assertEquals(JobStage.FETCHING, Jobs.next(JobStage.PROCESSING, JobEvent.FALLBACK_TRANSFER))
        val allowed = setOf(JobStage.DOWNLOADING, JobStage.PROCESSING)
        froms.filter { it !in allowed }.forEach { stage ->
            assertNull("$stage", Jobs.next(stage, JobEvent.FALLBACK_TRANSFER))
        }
    }
}
