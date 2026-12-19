package com.vmcsoft.aerodns.domain.repository

import com.vmcsoft.aerodns.domain.model.ConnectionState
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import com.vmcsoft.aerodns.domain.model.DnsServer
import kotlinx.coroutines.flow.StateFlow

/** Opaque, one-use ownership of a connection temporarily stopped for measurement. */
class SpeedTestPause

interface VpnRepository {
    val connectionState: StateFlow<ConnectionState>
    suspend fun connect(server: DnsServer)
    /** Start the committed resolver after pending selection writes. Returns false when no resolver exists. */
    suspend fun connectSelected(fallback: DnsServer? = null): Boolean
    suspend fun disconnect()
    fun selectResolver(server: DnsServer, protocol: DnsProtocol, startIfDisconnected: Boolean = false)
    /** Save and connect if prepared. Otherwise invoke the returned action only after VPN consent.
     * A newer request invalidates the action. */
    suspend fun saveResolverForConnection(
        protocol: DnsProtocol,
        save: suspend () -> DnsServer?,
        onSelectionSaved: (DnsServer, DnsProtocol) -> Unit
    ): (() -> Unit)?
    fun invalidateSpeedTestRestoration()
    suspend fun pauseForSpeedTest(): SpeedTestPause?
    suspend fun restoreAfterSpeedTest(pause: SpeedTestPause)
    fun isVpnPrepared(): Boolean
}
