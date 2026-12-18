package dev.streamdroplet.queue

import dev.streamdroplet.domain.JobEvent
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.Jobs.isTerminal

/** Why the service stopped a running engine without a cancel, and the event that moves the job on. */
internal enum class Interruption(val event: JobEvent) {
    /** Wi-Fi only is on and the network became metered. The job waits and keeps its .part files. */
    WIFI_LOST(JobEvent.NETWORK_FAILED),

    /** Android ended the dataSync time budget. The job goes back to the queue. */
    TIMEOUT(JobEvent.PROCESS_DIED),
}

private val transferStages = setOf(JobStage.FETCHING, JobStage.DOWNLOADING)

/** A metered network pauses a job that still transfers. An offline blip does not, because the engine retries it. */
internal fun pausesForWifi(stage: JobStage, wifiOnly: Boolean, network: NetworkState): Boolean =
    wifiOnly && network.connected && !network.unmetered && stage in transferStages

/**
 * A work directory whose job is saved, canceled, or cleared from the list holds nothing a later attempt needs. A retry
 * after a cancel starts in a fresh directory, and a failed job keeps its .part files for its retry.
 */
internal fun workDirOrphaned(stage: JobStage?): Boolean = stage == null || stage == JobStage.SAVED || stage == JobStage.CANCELED

/** Stages that still need the service: queued, waiting, running, saving, or canceling. */
internal val unfinishedStages: List<JobStage> = JobStage.entries.filterNot { it.isTerminal }
