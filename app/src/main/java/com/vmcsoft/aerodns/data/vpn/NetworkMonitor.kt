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
        // A baseline network that vanished between snapshots may either never report its
        // loss or already have a stale onAvailable/onLost pair queued on the connectivity
        // thread. The next publication of survivors is one handover; further survivor
        // replays remain baseline. Vanished handles are reconciled once per queued
        // availability/loss against current framework membership.
        var baselineVanished = false
        val vanishedBaseline = mutableSetOf<Network>()
        // Callbacks arrive on the connectivity thread; registration and reconciliation run
        // on the collector. Every membership change and publication holds this lock.
        val lock = Any()
        fun publish(initial: Boolean) {
            val replay = initial && !(baselineVanished && networks.isNotEmpty())
            if (!initial) registrationBaseline.clear()
            if (!replay) baselineVanished = false
            trySend(if (networks.isEmpty()) NetworkState.Lost else NetworkState.Available(networks.toSet(), replay))
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.d(TAG, "Physical network available: $network")
                synchronized(lock) {
                    if (network !in networks) {
                        if (network in vanishedBaseline && !isValidatedPhysicalNetwork(network)) {
                            vanishedBaseline.remove(network)
                        } else {
                            val initial = registrationBaseline.remove(network)
                            if (networks.add(network)) publish(initial)
                        }
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                // Still satisfies the request. Validation loss/recovery is delivered as
                // onLost/onAvailable; bandwidth or metering changes need no VPN restart.
            }

            override fun onLost(network: Network) {
                Log.d(TAG, "Physical network lost: $network")
                synchronized(lock) {
                    val ignoreStaleLoss = vanishedBaseline.remove(network) &&
                        (network !in networks || isValidatedPhysicalNetwork(network))
                    if (!ignoreStaleLoss && networks.remove(network)) publish(initial = false)
                }
            }
        }

        val networkRequest = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        var registered = false
        try {
            // Callbacks wait until the baseline is reconciled, so none can be classified
            // against a half-built baseline.
            synchronized(lock) {
                publish(initial = true)
                // Registration delivers onAvailable for existing matching networks too.
                // Do not seed from activeNetwork: it may be the VPN itself.
                connectivityManager.registerNetworkCallback(networkRequest, callback)
                registered = true
                // A network lost before registration is never delivered, so its later return
                // would otherwise look like a baseline replay. Only networks matching both
                // before and after registration form the baseline; one first seen in the
                // second snapshot arrived after observation began and is a real change.
                // Replayed networks already left the baseline, so a removal here is a
                // baseline network that vanished without a callback.
                val postRegistration = validatedPhysicalNetworks().toSet()
                for (network in registrationBaseline) {
                    if (network !in postRegistration) vanishedBaseline += network
                }
                if (vanishedBaseline.isNotEmpty()) {
                    registrationBaseline.removeAll(vanishedBaseline)
                    baselineVanished = true
                    // Survivors already replayed were published as baseline; report them once.
                    if (networks.isNotEmpty()) publish(initial = true)
                }
            }
            awaitClose()
        } finally {
            if (registered) {
                Log.d(TAG, "Unregistering network callback")
                connectivityManager.unregisterNetworkCallback(callback)
            }
        }
    }.distinctUntilChanged()

    private fun isValidatedPhysical(capabilities: NetworkCapabilities?): Boolean =
        capabilities != null &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    /** Networks currently matching the callback request. */
    @Suppress("DEPRECATION")
    private fun validatedPhysicalNetworks(): List<Network> = connectivityManager.allNetworks.filter { network ->
        isValidatedPhysical(connectivityManager.getNetworkCapabilities(network))
    }

    @Suppress("DEPRECATION")
    private fun isValidatedPhysicalNetwork(network: Network): Boolean =
        network in connectivityManager.allNetworks &&
            isValidatedPhysical(connectivityManager.getNetworkCapabilities(network))

    @Suppress("DEPRECATION")
    fun isNetworkAvailable(): Boolean = connectivityManager.allNetworks.any { network ->
        val capabilities = connectivityManager.getNetworkCapabilities(network)
        capabilities != null &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
