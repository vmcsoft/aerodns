package com.vmcsoft.aerodns.data.vpn

import com.vmcsoft.aerodns.data.local.PreferencesDataStore
import com.vmcsoft.aerodns.domain.model.DnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import com.vmcsoft.aerodns.domain.model.buildDnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.isUserSelectable
import com.vmcsoft.aerodns.domain.model.requiresPacketLoop
import com.vmcsoft.aerodns.domain.repository.NetworkCapabilitiesRepository
import com.vmcsoft.aerodns.domain.repository.SettingsRepository
import java.net.URI
import javax.inject.Inject

/** A system start cannot ask the user to approve a substitute resolver or protocol. */
class AlwaysOnRecovery @Inject constructor(
    private val preferences: PreferencesDataStore,
    private val settings: SettingsRepository,
    private val networks: NetworkCapabilitiesRepository
) {
    suspend fun selectedConfig(): DnsConnectionConfig? {
        val (id, protocol) = preferences.alwaysOnSelection() ?: return null
        val server = settings.getStoredResolver(id) ?: return null
        if (server.id != id || !protocol.isUserSelectable() || protocol !in server.supportedProtocols) return null
        val config = buildDnsConnectionConfig(server, networks.getActiveNetworkIpStack(), protocol)
            .getOrNull() ?: return null
        if (protocol == DnsProtocol.DOH) {
            val endpoint = runCatching { URI(requireNotNull(config.dohUrl)) }.getOrNull() ?: return null
            if (!endpoint.scheme.equals("https", true) || endpoint.host.isNullOrBlank()) return null
        }
        // Do not dispatch a stale profile if a newer choice was committed during a read.
        val packetLoop = protocol.requiresPacketLoop() || settings.isExperimentalPacketLoopEnabled()
        if (preferences.alwaysOnSelection() != (id to protocol)) return null
        return config.copy(
            enableExperimentalPacketLoop = packetLoop
        ).also(::validateRecoveryConfig)
    }
}
