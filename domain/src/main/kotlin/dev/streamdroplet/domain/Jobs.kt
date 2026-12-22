package dev.streamdroplet.domain

import dev.streamdroplet.domain.JobEvent.CANCEL
import dev.streamdroplet.domain.JobEvent.CLAIM
import dev.streamdroplet.domain.JobEvent.CONFIRM
import dev.streamdroplet.domain.JobEvent.EXITED_OK
import dev.streamdroplet.domain.JobEvent.FIRST_PROGRESS
import dev.streamdroplet.domain.JobEvent.NETWORK_AVAILABLE
import dev.streamdroplet.domain.JobEvent.NETWORK_FAILED
import dev.streamdroplet.domain.JobEvent.NETWORK_UNAVAILABLE
import dev.streamdroplet.domain.JobEvent.OUTPUT_MISSING
import dev.streamdroplet.domain.JobEvent.POSTPROCESS_STARTED
import dev.streamdroplet.domain.JobEvent.PROCESS_DIED
import dev.streamdroplet.domain.JobEvent.PROCESS_GONE
import dev.streamdroplet.domain.JobEvent.PUBLISHED
import dev.streamdroplet.domain.JobEvent.RETRY
import dev.streamdroplet.domain.JobStage.CANCELED
import dev.streamdroplet.domain.JobStage.CANCELING
import dev.streamdroplet.domain.JobStage.DOWNLOADING
import dev.streamdroplet.domain.JobStage.FETCHING
import dev.streamdroplet.domain.JobStage.PROCESSING
import dev.streamdroplet.domain.JobStage.PUBLISHING
import dev.streamdroplet.domain.JobStage.QUEUED
import dev.streamdroplet.domain.JobStage.SAVED
import dev.streamdroplet.domain.JobStage.WAITING_FOR_NETWORK

enum class JobStage { QUEUED, WAITING_FOR_NETWORK, FETCHING, DOWNLOADING, PROCESSING, PUBLISHING, CANCELING, SAVED, FAILED, CANCELED }

enum class JobEvent {
    CONFIRM,
    NETWORK_UNAVAILABLE,
    NETWORK_AVAILABLE,
    CLAIM,
    FIRST_PROGRESS,
    POSTPROCESS_STARTED,
    FALLBACK_TRANSFER,
    EXITED_OK,
    PUBLISHED,
    OUTPUT_MISSING,
    NETWORK_FAILED,
    FAILED,
    CANCEL,
    PROCESS_GONE,
    RETRY,
    PROCESS_DIED
}

data class Transition(val from: JobStage?, val event: JobEvent, val to: JobStage)

/** What a Cancel aimed at one attempt does to a job. */
enum class CancelEffect {
    /** Queued or waiting. The job becomes CANCELED at once. */
    CANCEL_NOW,

    /** The engine runs. The job becomes CANCELING until no process holds its work directory. */
    STOP_PROCESS,

    /** Saving, already canceling, finished, or a stale attempt. Nothing changes. */
    IGNORE
}

object Jobs {
    private val running = listOf(FETCHING, DOWNLOADING, PROCESSING)
    private val active = running + PUBLISHING

    val table: List<Transition> = buildList {
        fun row(from: List<JobStage?>, event: JobEvent, to: JobStage) = from.forEach { add(Transition(it, event, to)) }

        row(listOf(null), CONFIRM, QUEUED)
        row(listOf(QUEUED), NETWORK_UNAVAILABLE, WAITING_FOR_NETWORK)
        row(listOf(WAITING_FOR_NETWORK), NETWORK_AVAILABLE, QUEUED)
        row(listOf(QUEUED), CLAIM, FETCHING)
        row(listOf(FETCHING), FIRST_PROGRESS, DOWNLOADING)
        row(listOf(DOWNLOADING), POSTPROCESS_STARTED, PROCESSING)
        row(listOf(DOWNLOADING, PROCESSING), JobEvent.FALLBACK_TRANSFER, FETCHING)
        row(running, EXITED_OK, PUBLISHING)
        row(listOf(PUBLISHING), PUBLISHED, SAVED)
        row(listOf(PUBLISHING), OUTPUT_MISSING, QUEUED)
        row(active, NETWORK_FAILED, WAITING_FOR_NETWORK)
        row(active + QUEUED, JobEvent.FAILED, JobStage.FAILED)
        row(listOf(QUEUED, WAITING_FOR_NETWORK), CANCEL, CANCELED)
        row(running, CANCEL, CANCELING)
        row(listOf(CANCELING), PROCESS_GONE, CANCELED)
        row(listOf(PUBLISHING), CANCEL, PUBLISHING)
        row(listOf(JobStage.FAILED, CANCELED), RETRY, QUEUED)
        row(running, PROCESS_DIED, QUEUED)
        row(listOf(PUBLISHING), PROCESS_DIED, PUBLISHING)
    }

    private val targets = table.associate { (it.from to it.event) to it.to }

    fun next(from: JobStage?, event: JobEvent): JobStage? = targets[from to event]

    /** A Cancel for any attempt but the current one comes from an old notification and changes nothing. */
    fun cancelEffect(stage: JobStage, currentAttempt: Int, requestedAttempt: Int): CancelEffect = when {
        currentAttempt != requestedAttempt -> CancelEffect.IGNORE
        next(stage, CANCEL) == CANCELED -> CancelEffect.CANCEL_NOW
        next(stage, CANCEL) == CANCELING -> CancelEffect.STOP_PROCESS
        else -> CancelEffect.IGNORE
    }

    /**
     * The event a failure sends. A lost connection waits for the network and keeps the .part files. The same error
     * while online is an ordinary failure, so a site that drops connections cannot loop the job.
     */
    fun failureEvent(kind: FailureKind, connected: Boolean): JobEvent =
        if (kind == FailureKind.NETWORK && !connected) NETWORK_FAILED else JobEvent.FAILED

    /** Stages that show a Cancel button. */
    val cancelable: Set<JobStage> = JobStage.entries.filter { cancelEffect(it, 0, 0) != CancelEffect.IGNORE }.toSet()

    /** Stages that Clear finished removes from the list. Failed jobs stay so they can be retried. */
    val clearable: Set<JobStage> = setOf(SAVED, CANCELED)

    /**
     * The jobs Clear finished removes. A playlist or batch goes only as a whole, once every member is saved or
     * canceled, so a group header never counts a remainder.
     */
    fun <T> finishedToClear(jobs: List<T>, groupOf: (T) -> String?, stageOf: (T) -> JobStage): List<T> {
        val heldGroups = jobs.filter { stageOf(it) !in clearable }.mapNotNullTo(HashSet(), groupOf)
        return jobs.filter { stageOf(it) in clearable && groupOf(it) !in heldGroups }
    }

    fun skippedCover(line: String): Boolean = when (line.trim().removePrefix("WARNING: ")) {
        "[EmbedThumbnail] There aren't any thumbnails to embed",
        "[EmbedThumbnail] There are no thumbnails on disk",
        "[EmbedThumbnail] Skipping embedding the thumbnail because the file is missing." -> true
        else -> false
    }

    fun stageEventForLine(line: String): JobEvent? {
        val trimmed = line.trimStart()
        return when {
            trimmed.startsWith("[sd] ") -> FIRST_PROGRESS
            listOf("[sdpp] ", "[Merger]", "[ExtractAudio]").any(trimmed::startsWith) -> POSTPROCESS_STARTED
            else -> null
        }
    }

    val JobStage.isTerminal: Boolean
        get() = this == SAVED || this == JobStage.FAILED || this == CANCELED

    fun holdsActiveKey(stage: JobStage): Boolean = !stage.isTerminal
}
