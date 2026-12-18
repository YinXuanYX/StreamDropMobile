package dev.streamdroplet.ui.components

import dev.streamdroplet.R
import dev.streamdroplet.domain.JobStage
import org.junit.Assert.assertEquals
import org.junit.Test

class StageLabelTest {
    @Test
    fun aNetworkWaitReadsAsWaitingForWifiOnlyWithWifiOnlyOn() {
        assertEquals(R.string.stage_waiting_for_wifi, JobStage.WAITING_FOR_NETWORK.labelFor(wifiOnly = true))
        assertEquals(R.string.stage_waiting_for_network, JobStage.WAITING_FOR_NETWORK.labelFor(wifiOnly = false))
        JobStage.entries.filter { it != JobStage.WAITING_FOR_NETWORK }.forEach {
            assertEquals(it.name, it.label, it.labelFor(wifiOnly = true))
        }
    }
}
