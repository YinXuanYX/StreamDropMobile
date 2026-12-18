package dev.streamdroplet.queue

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** The default network. Validation is not required for [connected], because some networks never validate. */
internal data class NetworkState(val connected: Boolean, val unmetered: Boolean) {
    /** Wi-Fi only accepts a network that reports NET_CAPABILITY_NOT_METERED. */
    fun allowsDownloads(wifiOnly: Boolean): Boolean = connected && (unmetered || !wifiOnly)

    companion object {
        val NONE = NetworkState(connected = false, unmetered = false)
    }
}

internal class NetworkMonitor(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    val current: NetworkState
        get() = manager.getNetworkCapabilities(manager.activeNetwork).toState()

    /** The current state, then every change of the default network. */
    fun states(): Flow<NetworkState> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                trySend(capabilities.toState())
            }

            override fun onLost(network: Network) {
                trySend(NetworkState.NONE)
            }
        }
        trySend(current)
        manager.registerDefaultNetworkCallback(callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

    private fun NetworkCapabilities?.toState(): NetworkState = NetworkState(
        connected = this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
        unmetered = this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true,
    )
}
