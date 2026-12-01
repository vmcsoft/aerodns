package com.vmcsoft.aerodns.domain.repository

import com.vmcsoft.aerodns.domain.model.DnsServer
import com.vmcsoft.aerodns.domain.model.DnsProtocol

interface SettingsRepository {
    suspend fun getSelectedDnsId(): String?
    suspend fun setSelectedDnsId(id: String)
    suspend fun getSelectedDnsProtocol(): DnsProtocol
    suspend fun setSelectedDnsProtocol(protocol: DnsProtocol)
    suspend fun setSelectedResolver(id: String, protocol: DnsProtocol)
    suspend fun getLastConnectedDnsId(): String?
    suspend fun setLastConnectedDnsId(id: String)
    suspend fun getSelectedResolver(): Pair<DnsServer, DnsProtocol>?
    /** The saved resolver with this ID, independent of the current selection. */
    suspend fun getStoredResolver(id: String): DnsServer?
    suspend fun isExperimentalPacketLoopEnabled(): Boolean
    suspend fun setExperimentalPacketLoopEnabled(enabled: Boolean)
}
