package dev.streamdroplet.queue

import androidx.work.NetworkType
import dev.streamdroplet.domain.FailureKind
import dev.streamdroplet.domain.JobEvent
import dev.streamdroplet.domain.JobStage
import dev.streamdroplet.domain.Jobs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiOnlyTest {
    private val wifi = NetworkState(connected = true, unmetered = true)
    private val mobile = NetworkState(connected = true, unmetered = false)
    private val offline = NetworkState.NONE

    @Test
    fun wifiOnlyClaimsOnlyOnAnUnmeteredNetwork() {
        assertTrue(wifi.allowsDownloads(wifiOnly = true))
        assertFalse(mobile.allowsDownloads(wifiOnly = true))
        assertFalse(offline.allowsDownloads(wifiOnly = true))
        assertTrue(wifi.allowsDownloads(wifiOnly = false))
        assertTrue(mobile.allowsDownloads(wifiOnly = false))
        assertFalse(offline.allowsDownloads(wifiOnly = false))
        // An unmetered network without internet carries nothing.
        assertFalse(NetworkState(connected = false, unmetered = true).allowsDownloads(wifiOnly = true))
    }

    @Test
    fun aMeteredNetworkPausesOnlyATransferWithWifiOnlyOn() {
        for (stage in listOf(JobStage.FETCHING, JobStage.DOWNLOADING)) {
            assertTrue(pausesForWifi(stage, wifiOnly = true, mobile))
            assertFalse(pausesForWifi(stage, wifiOnly = false, mobile))
            assertFalse(pausesForWifi(stage, wifiOnly = true, wifi))
            // Offline is left to the engine's own retries, so a short Wi-Fi drop keeps the process.
            assertFalse(pausesForWifi(stage, wifiOnly = true, offline))
        }
        val other = JobStage.entries - setOf(JobStage.FETCHING, JobStage.DOWNLOADING)
        other.forEach { assertFalse(it.name, pausesForWifi(it, wifiOnly = true, mobile)) }
    }

    @Test
    fun aPausedTransferWaitsThenReturnsToTheQueue() {
        for (stage in listOf(JobStage.FETCHING, JobStage.DOWNLOADING)) {
            val waiting = Jobs.next(stage, Interruption.WIFI_LOST.event)
            assertEquals(JobStage.WAITING_FOR_NETWORK, waiting)
            assertEquals(JobStage.QUEUED, Jobs.next(waiting, JobEvent.NETWORK_AVAILABLE))
        }
        assertEquals(JobStage.WAITING_FOR_NETWORK, Jobs.next(JobStage.QUEUED, JobEvent.NETWORK_UNAVAILABLE))
    }

    @Test
    fun aNetworkFailureOnAMeteredNetworkWaitsForWifi() {
        assertEquals(JobEvent.NETWORK_FAILED, Jobs.failureEvent(FailureKind.NETWORK, mobile.allowsDownloads(wifiOnly = true)))
        assertEquals(JobEvent.FAILED, Jobs.failureEvent(FailureKind.NETWORK, mobile.allowsDownloads(wifiOnly = false)))
    }

    @Test
    fun theKickWaitsForTheNetworkWifiOnlyNeeds() {
        assertEquals(NetworkType.UNMETERED, QueueKickWorker.networkType(wifiOnly = true))
        assertEquals(NetworkType.CONNECTED, QueueKickWorker.networkType(wifiOnly = false))
    }

    @Test
    fun fallbackFromProcessingRestoresWifiOnlyEnforcement() {
        assertFalse(pausesForWifi(JobStage.PROCESSING, wifiOnly = true, mobile))
        val returned = checkNotNull(Jobs.next(JobStage.PROCESSING, JobEvent.FALLBACK_TRANSFER))
        assertEquals(JobStage.FETCHING, returned)
        assertTrue(pausesForWifi(returned, wifiOnly = true, mobile))
        assertEquals(JobStage.WAITING_FOR_NETWORK, Jobs.next(returned, Interruption.WIFI_LOST.event))
    }
}
