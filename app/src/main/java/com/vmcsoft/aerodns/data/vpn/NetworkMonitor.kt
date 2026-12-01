package com.vmcsoft.aerodns.data.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject
import javax.inject.Singleton

sealed class NetworkState {
    /**
     * [initial] marks registration deliveries for networks already validated when observation
     * began. They are a baseline for later changes, not a physical-network handover.
     */
    data class Available(val networks: Set<Network>, val initial: Boolean = false) : NetworkState()
    object Lost : NetworkState()
}

@Singleton
class NetworkMonitor @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    companion object {
        private const val TAG = "NetworkMonitor"
    }

    val networkState: Flow<NetworkState> = callbackFlow {
        // Callback membership already means INTERNET + VALIDATED + NOT_VPN.
        // Capability notifications (including those immediately following onAvailable)
        // do not imply another physical-network arrival.
        val networks = linkedSetOf<Network>()
        // Registration replays every already-matching network, possibly several, as
        // onAvailable. Those deliveries form the baseline; the first other membership
        // change ends it, so a later return of a baseline network is still a change.
        val registrationBaseline = validatedPhysicalNetworks().toMutableSet()
        // Callbacks arrive on the connectivity thread; reconciliation runs on the collector.
        val lock = Any()
        fun publish(initial: Boolean) {
            if (!initial) registrationBaseline.clear()
            trySend(if (networks.isEmpty()) NetworkState.Lost else NetworkState.Available(networks.toSet(), initial))
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.d(TAG, "Physical network available: $network")
                synchronized(lock) {
                    val initial = registrationBaseline.remove(network)
                    if (networks.add(network)) publish(initial)
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                // Still satisfies the request. Validation loss/recovery is delivered as
                // onLost/onAvailable; bandwidth or metering changes need no VPN restart.
            }

            override fun onLost(network: Network) {
                Log.d(TAG, "Physical network lost: $network")
                synchronized(lock) {
                    if (networks.remove(network)) publish(initial = false)
                }
            }
        }

        val networkRequest = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        publish(initial = true)
        // Registration delivers onAvailable for existing matching networks too.
        // Do not seed from activeNetwork: it may be the VPN itself.
        connectivityManager.registerNetworkCallback(networkRequest, callback)
        try {
            // A network lost before registration is never delivered, so its later return
            // would otherwise look like a baseline replay. Only networks matching both
            // before and after registration form the baseline; one first seen in the
            // second snapshot arrived after observation began and is a real change.
            synchronized(lock) {
                registrationBaseline.retainAll(validatedPhysicalNetworks().toSet())
            }
            awaitClose()
        } finally {
            Log.d(TAG, "Unregistering network callback")
            connectivityManager.unregisterNetworkCallback(callback)
        }
    }.distinctUntilChanged()

    /** Networks currently matching the callback request. */
    @Suppress("DEPRECATION")
    private fun validatedPhysicalNetworks(): List<Network> = connectivityManager.allNetworks.filter { network ->
        val capabilities = connectivityManager.getNetworkCapabilities(network)
        capabilities != null &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    @Suppress("DEPRECATION")
    fun isNetworkAvailable(): Boolean = connectivityManager.allNetworks.any { network ->
        val capabilities = connectivityManager.getNetworkCapabilities(network)
        capabilities != null &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
