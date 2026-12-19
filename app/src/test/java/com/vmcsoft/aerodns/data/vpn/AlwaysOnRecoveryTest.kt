package com.vmcsoft.aerodns.data.vpn

import com.vmcsoft.aerodns.data.local.PreferencesDataStore
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import com.vmcsoft.aerodns.domain.model.DnsServer
import com.vmcsoft.aerodns.domain.model.NetworkIpStack
import com.vmcsoft.aerodns.domain.repository.NetworkCapabilitiesRepository
import com.vmcsoft.aerodns.domain.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AlwaysOnRecoveryTest {
    private val preferences = mockk<PreferencesDataStore>()
    private val settings = mockk<SettingsRepository>()
    private val networks = mockk<NetworkCapabilitiesRepository> {
        coEvery { getActiveNetworkIpStack() } returns NetworkIpStack.IPv6_ONLY
    }
    private val recovery = AlwaysOnRecovery(preferences, settings, networks)
    private val profile = DnsServer(
        "custom", "Selected", "192.0.2.53", ipv6Primary = "2001:db8::53",
        dohUrl = "https://dns.example/dns-query", customBootstrapIp = "192.0.2.2",
        supportedProtocols = listOf(DnsProtocol.STANDARD, DnsProtocol.DOH), isCustom = true
    )

    @Test fun `missing or unsupported selection never uses another provider or protocol`() = runTest {
        coEvery { preferences.alwaysOnSelection() } returns null
        assertNull(recovery.selectedConfig())
        coEvery { preferences.alwaysOnSelection() } returns (profile.id to DnsProtocol.DOH)
        coEvery { settings.getStoredResolver(profile.id) } returns null
        assertNull(recovery.selectedConfig())
        for (invalid in listOf(profile.copy(id = "other"), profile.copy(dohUrl = null),
            profile.copy(dohUrl = "https:///missing"), profile.copy(dohUrl = "http://dns.example"),
            profile.copy(supportedProtocols = listOf(DnsProtocol.STANDARD)))) {
            coEvery { settings.getStoredResolver(profile.id) } returns invalid
            assertNull(recovery.selectedConfig())
        }
    }

    @Test fun `selection changed during network lookup never starts stale profile`() = runTest {
        coEvery { preferences.alwaysOnSelection() } returnsMany listOf(
            profile.id to DnsProtocol.DOH, profile.id to DnsProtocol.STANDARD
        )
        coEvery { settings.getStoredResolver(profile.id) } returns profile
        assertNull(recovery.selectedConfig())
    }

    @Test fun `custom DoH retains explicit bootstrap and certificate policy`() = runTest {
        coEvery { preferences.alwaysOnSelection() } returns (profile.id to DnsProtocol.DOH)
        for (untrusted in listOf(false, true)) {
            coEvery { settings.getStoredResolver(profile.id) } returns profile.copy(allowUntrustedCertificates = untrusted)
            val result = requireNotNull(recovery.selectedConfig())
            assertEquals(profile.id, result.serverId)
            assertEquals(DnsProtocol.DOH, result.protocol)
            assertEquals(profile.dohUrl, result.dohUrl)
            assertEquals(profile.customBootstrapIp, result.customBootstrapIp)
            assertEquals(untrusted, result.allowUntrustedCertificates)
            assertTrue(result.enableExperimentalPacketLoop)
        }
    }

    @Test fun `Standard keeps selected family and forwarding setting`() = runTest {
        coEvery { preferences.alwaysOnSelection() } returns (profile.id to DnsProtocol.STANDARD)
        coEvery { settings.getStoredResolver(profile.id) } returns profile
        for (enabled in listOf(false, true)) {
            coEvery { settings.isExperimentalPacketLoopEnabled() } returns enabled
            val result = requireNotNull(recovery.selectedConfig())
            assertEquals(listOf(profile.ipv6Primary), result.upstreamAddresses)
            assertEquals(enabled, result.enableExperimentalPacketLoop)
            assertEquals(DnsProtocol.STANDARD, result.protocol)
        }
    }
}
