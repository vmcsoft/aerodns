package com.vmcsoft.aerodns.data.repository

import android.content.Context
import android.content.Intent
import android.net.Network
import android.util.Log
import com.vmcsoft.aerodns.data.local.DnsProviderData
import com.vmcsoft.aerodns.data.vpn.*
import com.vmcsoft.aerodns.domain.model.*
import com.vmcsoft.aerodns.domain.repository.*
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.io.Serializable

/** A repository first created by a service-only restore, with no dashboard or tile. */
@OptIn(ExperimentalCoroutinesApi::class)
class VpnRepositoryRestoredReconnectTest {
    private val events = MutableSharedFlow<DnsVpnServiceEvent>(replay = 1, extraBufferCapacity = 32)
    private val networks = MutableSharedFlow<NetworkState>(extraBufferCapacity = 8)
    private val monitor = mockk<NetworkMonitor> {
        every { networkState } returns networks
        every { isNetworkAvailable() } returns true
    }
    private val context = mockk<Context>()
    private val capabilities = mockk<NetworkCapabilitiesRepository>()
    private val settings = mockk<SettingsRepository>()
    // The record kept only the IPv4 pair chosen on IPv4-only cellular.
    private val profile = DnsServer("custom-office", "Office", "192.0.2.10", "192.0.2.11",
        "2001:db8::10", "2001:db8::11", isCustom = true)
    private val restored = DnsConnectionConfig(profile.id, profile.name, DnsProtocol.STANDARD,
        listOf("192.0.2.10", "192.0.2.11"), connectionRequestId = "restored-1")
    private val restoredDoh = DnsConnectionConfig("custom-lab", "Lab", DnsProtocol.DOH, listOf("192.0.2.53"),
        "https://lab.example/dns-query", "192.0.2.53", true,
        connectionRequestId = "restored-2", enableExperimentalPacketLoop = true)
    private var active: DnsConnectionConfig? = null
    private var recovery: DnsConnectionConfig? = null
    private var pending: DnsConnectionConfig? = null
    private var action: String? = null
    private val commands = mutableListOf<String?>()

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        mockkObject(DnsVpnServiceEvents)
        every { DnsVpnServiceEvents.events } returns events
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setAction(any()) } answers { action = firstArg(); self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Boolean>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Serializable>()) } answers {
            if (firstArg<String>() == DnsVpnService.EXTRA_DNS_CONFIG) pending = secondArg()
            self as Intent
        }
        every { context.startService(any()) } answers { deliver(); mockk() }
        every { context.startForegroundService(any()) } answers { deliver(); mockk() }
        every { context.getSharedPreferences(any(), any()) } returns mockk()
        mockkConstructor(VpnRecoveryStore::class)
        every { anyConstructed<VpnRecoveryStore>().load() } answers { recovery }
        every { anyConstructed<VpnRecoveryStore>().startGeneration() } returns "test-generation"
        coEvery { capabilities.getActiveNetworkIpStack() } returns NetworkIpStack.DUAL_STACK
        coEvery { settings.getStoredResolver(profile.id) } returns profile
    }

    @After fun cleanup() {
        unmockkConstructor(VpnRecoveryStore::class)
        unmockkConstructor(Intent::class)
        unmockkObject(DnsVpnServiceEvents)
        unmockkStatic(Log::class)
    }

    private fun deliver() {
        commands += action
        when (action) {
            DnsVpnService.ACTION_CONNECT -> {
                val config = requireNotNull(pending)
                active = config
                recovery = config
                check(events.tryEmit(DnsVpnServiceEvent.Established(config)))
            }
            // Automatic reconnect preserves the recovery record.
            DnsVpnService.ACTION_DISCONNECT -> {
                check(events.tryEmit(DnsVpnServiceEvent.Stopped(active)))
                active = null
            }
        }
    }

    private fun TestScope.restoredRepository(config: DnsConnectionConfig): VpnRepositoryImpl {
        // The service emits Established before it creates the shared repository.
        active = config
        recovery = config
        check(events.tryEmit(DnsVpnServiceEvent.Established(config)))
        return VpnRepositoryImpl(context, monitor, capabilities, settings, backgroundScope).also { runCurrent() }
    }

    /**
     * Repository work runs in backgroundScope, which advanceUntilIdle does not drain. Step
     * through the stabilization delay and the delay between Stop and the replacement start.
     */
    private fun TestScope.stepReconnect() {
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
    }

    /** The exact stop/start pair, with a newly issued request replacing the record. */
    private fun assertReplaced(record: DnsConnectionConfig): DnsConnectionConfig {
        assertEquals(listOf(DnsVpnService.ACTION_DISCONNECT, DnsVpnService.ACTION_CONNECT), commands)
        val rebuilt = requireNotNull(active)
        assertNotEquals(record.connectionRequestId, rebuilt.connectionRequestId)
        return rebuilt
    }

    /** One validated handover onto [stack]; the replacement is also the written recovery record. */
    private suspend fun TestScope.handover(stack: NetworkIpStack, record: DnsConnectionConfig): DnsConnectionConfig {
        coEvery { capabilities.getActiveNetworkIpStack() } returns stack
        commands.clear()
        networks.emit(NetworkState.Available(setOf(mockk())))
        stepReconnect()
        val rebuilt = assertReplaced(record)
        assertEquals(rebuilt, recovery)
        return rebuilt
    }

    private val dualRestored = restored.copy(
        upstreamAddresses = listOf("2001:db8::10", "2001:db8::11", "192.0.2.10", "192.0.2.11"))

    @Test fun `save-only reorder cannot replace a family filtered by an earlier handover`() = runTest {
        // Save-only edit: IPv4 reversed from the running record on both handovers.
        coEvery { settings.getStoredResolver(profile.id) } returns
            profile.copy(primary = "192.0.2.11", secondary = "192.0.2.10")
        val repository = restoredRepository(dualRestored)

        val ipv6Only = handover(NetworkIpStack.IPv6_ONLY, dualRestored)
        assertEquals(listOf("2001:db8::10", "2001:db8::11"), ipv6Only.upstreamAddresses)
        val rebuilt = handover(NetworkIpStack.DUAL_STACK, ipv6Only)

        assertEquals(dualRestored.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
        assertEquals(rebuilt, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `merged saved family stays in memory when a later handover filters it`() = runTest {
        val repository = restoredRepository(restored)
        // The matching profile supplies the IPv6 pair the IPv4-only record lacks.
        val ipv6Only = handover(NetworkIpStack.IPv6_ONLY, restored)
        assertEquals(listOf("2001:db8::10", "2001:db8::11"), ipv6Only.upstreamAddresses)

        // A later save-only reorder cannot change the running intent's IPv4 priority.
        coEvery { settings.getStoredResolver(profile.id) } returns
            profile.copy(primary = "192.0.2.11", secondary = "192.0.2.10")
        val rebuilt = handover(NetworkIpStack.DUAL_STACK, ipv6Only)

        assertEquals(dualRestored.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
        assertEquals(rebuilt, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `legacy record with three IPv4 addresses keeps every address across handovers`() = runTest {
        val legacy = restored.copy(upstreamAddresses = listOf("192.0.2.10", "192.0.2.11", "192.0.2.12"))
        val repository = restoredRepository(legacy)

        // No IPv6 is known, so the IPv6-only network falls back to the complete IPv4 list.
        val first = handover(NetworkIpStack.IPv6_ONLY, legacy)
        assertEquals(legacy.upstreamAddresses, first.upstreamAddresses)
        val second = handover(NetworkIpStack.DUAL_STACK, first)

        assertEquals(legacy.copy(connectionRequestId = ""), second.copy(connectionRequestId = ""))
        assertEquals(second, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `legacy dual-family record restores its complete list after an IPv6-only handover`() = runTest {
        val legacy = restored.copy(upstreamAddresses = listOf("2001:db8::10", "2001:db8::11", "2001:db8::12",
            "192.0.2.10", "192.0.2.11", "192.0.2.12"))
        restoredRepository(legacy)

        val ipv6Only = handover(NetworkIpStack.IPv6_ONLY, legacy)
        assertEquals(listOf("2001:db8::10", "2001:db8::11", "2001:db8::12"), ipv6Only.upstreamAddresses)
        val rebuilt = handover(NetworkIpStack.DUAL_STACK, ipv6Only)

        assertEquals(legacy.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
    }

    private val cloudflare = DnsProviderData.providers.first { it.id == "cloudflare_public" }

    @Test fun `legacy built-in record with an extra address keeps every address and its policy`() = runTest {
        // Schema-1 legacy: built-in ID plus explicit EXTRA_DNS_ADDRESSES with an extra IPv4.
        coEvery { settings.getStoredResolver(cloudflare.id) } returns cloudflare
        val legacy = DnsConnectionConfig(cloudflare.id, cloudflare.name, DnsProtocol.DOT,
            listOf("1.1.1.1", "1.0.0.1", "192.0.2.99"), dotHostname = "cloudflare-dns.com",
            connectionRequestId = "legacy-cloudflare", enableExperimentalPacketLoop = true)
        val repository = restoredRepository(legacy)

        val rebuilt = handover(NetworkIpStack.DUAL_STACK, legacy)

        assertEquals(listOf("1.1.1.1", "1.0.0.1", "192.0.2.99"), rebuilt.upstreamAddresses)
        assertEquals(legacy.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
        assertEquals(legacy.upstreamAddresses, requireNotNull(recovery).upstreamAddresses)
        assertEquals(rebuilt, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `canonical filtered built-in record still recovers the provider's IPv6 pair`() = runTest {
        val canonical = DnsConnectionConfig(cloudflare.id, cloudflare.name, DnsProtocol.STANDARD,
            listOf("1.1.1.1", "1.0.0.1"), connectionRequestId = "canonical-cloudflare")
        val repository = restoredRepository(canonical)

        val rebuilt = handover(NetworkIpStack.DUAL_STACK, canonical)

        assertEquals(listOf("2606:4700:4700::1111", "2606:4700:4700::1001", "1.1.1.1", "1.0.0.1"),
            rebuilt.upstreamAddresses)
        assertSame(cloudflare, (repository.connectionState.value as ConnectionState.Connected).server)
    }

    @Test fun `new user connection supersedes the restored address list`() = runTest {
        coEvery { settings.getSelectedDnsProtocol() } returns DnsProtocol.STANDARD
        coEvery { settings.isExperimentalPacketLoopEnabled() } returns false
        val legacy = restored.copy(upstreamAddresses = listOf("192.0.2.10", "192.0.2.11", "192.0.2.12"))
        val repository = restoredRepository(legacy)
        repository.connect(profile)
        runCurrent()
        val chosen = requireNotNull(active)
        assertEquals(listOf("2001:db8::10", "2001:db8::11", "192.0.2.10", "192.0.2.11"), chosen.upstreamAddresses)

        val rebuilt = handover(NetworkIpStack.DUAL_STACK, chosen)
        assertEquals(chosen.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
        assertSame(profile, (repository.connectionState.value as ConnectionState.Connected).server)
    }

    @Test fun `built-in DoH restore with canonical IPv4 and custom endpoint keeps its config without catalog IPv6`() = runTest {
        coEvery { settings.getStoredResolver(cloudflare.id) } returns cloudflare
        val customBuiltIn = DnsConnectionConfig(
            cloudflare.id, cloudflare.name, DnsProtocol.DOH,
            listOf("1.1.1.1", "1.0.0.1"),
            dohUrl = "https://lab.example/dns-query",
            customBootstrapIp = "192.0.2.53",
            allowUntrustedCertificates = true,
            connectionRequestId = "custom-builtin-doh-ipv4",
            enableExperimentalPacketLoop = true
        )
        val repository = restoredRepository(customBuiltIn)

        val rebuilt = handover(NetworkIpStack.DUAL_STACK, customBuiltIn)

        assertEquals(listOf("1.1.1.1", "1.0.0.1"), rebuilt.upstreamAddresses)
        assertEquals(customBuiltIn.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
        assertNotSame(cloudflare, (repository.connectionState.value as ConnectionState.Connected).server)
        assertEquals(rebuilt, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `built-in URL-only DoH restore keeps empty addresses and its persisted config`() = runTest {
        coEvery { settings.getStoredResolver(cloudflare.id) } returns cloudflare
        val urlOnly = DnsConnectionConfig(
            cloudflare.id, cloudflare.name, DnsProtocol.DOH,
            emptyList(),
            dohUrl = "https://lab.example/dns-query",
            customBootstrapIp = "192.0.2.53",
            allowUntrustedCertificates = true,
            connectionRequestId = "custom-builtin-doh-url-only",
            enableExperimentalPacketLoop = true
        )
        val repository = restoredRepository(urlOnly)

        val rebuilt = handover(NetworkIpStack.DUAL_STACK, urlOnly)

        assertEquals(emptyList<String>(), rebuilt.upstreamAddresses)
        assertEquals(urlOnly.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
        assertNotSame(cloudflare, (repository.connectionState.value as ConnectionState.Connected).server)
        assertEquals(rebuilt, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `newer independently emitted Established request with same ID replaces snapshot addresses before handover`() = runTest {
        val repository = restoredRepository(restored)
        val independent = restored.copy(
            upstreamAddresses = listOf("192.0.2.99", "192.0.2.100"),
            connectionRequestId = "independent-2"
        )
        active = independent
        recovery = independent
        check(events.tryEmit(DnsVpnServiceEvent.Established(independent)))
        runCurrent()

        val connectedBefore = repository.connectionState.value as ConnectionState.Connected
        assertEquals(independent, connectedBefore.activeConfig)
        assertEquals("192.0.2.99", connectedBefore.server.primary)
        assertEquals("192.0.2.100", connectedBefore.server.secondary)

        val rebuilt = handover(NetworkIpStack.DUAL_STACK, independent)

        assertEquals(listOf("192.0.2.99", "192.0.2.100"), rebuilt.upstreamAddresses)
        assertEquals(independent.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
        val connectedAfter = repository.connectionState.value as ConnectionState.Connected
        assertEquals(rebuilt, connectedAfter.activeConfig)
        assertEquals("192.0.2.99", connectedAfter.server.primary)
        assertEquals("192.0.2.100", connectedAfter.server.secondary)
        assertNull(connectedAfter.server.ipv6Primary)
    }

    @Test fun `registration baseline is ignored and a handover restores every saved address`() = runTest {
        val repository = restoredRepository(restored)
        val cellular = mockk<Network>()
        val wifi = mockk<Network>()
        networks.emit(NetworkState.Lost)
        networks.emit(NetworkState.Available(setOf(cellular), initial = true))
        networks.emit(NetworkState.Available(setOf(cellular, wifi), initial = true))
        stepReconnect()
        assertEquals("Registration must not restart the restored VPN", emptyList<String?>(), commands)
        assertEquals(restored, (repository.connectionState.value as ConnectionState.Connected).activeConfig)

        networks.emit(NetworkState.Available(setOf(wifi)))
        stepReconnect()

        val rebuilt = assertReplaced(restored)
        assertEquals(listOf("2001:db8::10", "2001:db8::11", "192.0.2.10", "192.0.2.11"), rebuilt.upstreamAddresses)
        assertEquals(restored.copy(upstreamAddresses = rebuilt.upstreamAddresses, connectionRequestId = ""),
            rebuilt.copy(connectionRequestId = ""))
        assertEquals(rebuilt, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
        coVerify(exactly = 0) { settings.getSelectedResolver() }
    }

    @Test fun `failed network registration leaves the restored connection adopted`() = runTest {
        every { monitor.networkState } returns flow<NetworkState> { throw SecurityException("callback registration refused") }
        val repository = restoredRepository(restored)
        stepReconnect()
        assertEquals(emptyList<String?>(), commands)
        assertEquals(restored, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `reordered saved addresses keep the running record order and family`() = runTest {
        // Save-only edit: IPv4 order reversed while the alternate IPv6 pair is still saved.
        coEvery { settings.getStoredResolver(profile.id) } returns
            profile.copy(primary = "192.0.2.11", secondary = "192.0.2.10")
        val repository = restoredRepository(restored)
        networks.emit(NetworkState.Available(setOf(mockk())))
        stepReconnect()

        val rebuilt = assertReplaced(restored)
        assertEquals(restored.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
        assertEquals(rebuilt, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `unreadable saved profile reconnects the record with its protocol endpoint and TLS policy`() = runTest {
        coEvery { settings.getStoredResolver(restoredDoh.serverId) } throws IOException("unreadable")
        restoredRepository(restoredDoh)
        networks.emit(NetworkState.Available(setOf(mockk())))
        stepReconnect()
        val rebuilt = assertReplaced(restoredDoh)
        assertEquals(restoredDoh.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
    }

    @Test fun `profile edited after start does not change the running endpoint`() = runTest {
        coEvery { settings.getStoredResolver(restoredDoh.serverId) } returns DnsServer(restoredDoh.serverId, "Lab",
            "192.0.2.53", ipv6Primary = "2001:db8::53", dohUrl = "https://edited.example/dns-query",
            customBootstrapIp = "192.0.2.53", allowUntrustedCertificates = false,
            supportedProtocols = listOf(DnsProtocol.STANDARD, DnsProtocol.DOH), isCustom = true)
        restoredRepository(restoredDoh)
        networks.emit(NetworkState.Available(setOf(mockk())))
        stepReconnect()
        val rebuilt = assertReplaced(restoredDoh)
        assertEquals(restoredDoh.copy(connectionRequestId = ""), rebuilt.copy(connectionRequestId = ""))
    }

    @Test fun `recovery record replaced during the saved profile read sends no stop`() = runTest {
        val read = CompletableDeferred<DnsServer?>()
        coEvery { settings.getStoredResolver(profile.id) } coAnswers { read.await() }
        val repository = restoredRepository(restored)
        networks.emit(NetworkState.Available(setOf(mockk())))
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        coVerify { settings.getStoredResolver(profile.id) }

        // A newer start persisted its record before its Established event arrived.
        recovery = restored.copy(connectionRequestId = "newer-start")
        read.complete(profile)
        stepReconnect()

        assertEquals(emptyList<String?>(), commands)
        assertEquals(restored, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }

    @Test fun `stop during the saved profile read sends no stale restart`() = runTest {
        val read = CompletableDeferred<DnsServer?>()
        coEvery { settings.getStoredResolver(profile.id) } coAnswers { read.await() }
        val repository = restoredRepository(restored)
        networks.emit(NetworkState.Available(setOf(mockk())))
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        coVerify { settings.getStoredResolver(profile.id) }

        // Notification Stop arrives while the reconnect awaits preferences.
        events.emit(DnsVpnServiceEvent.Stopped(active, externalStop = true))
        active = null
        recovery = null
        runCurrent()
        read.complete(profile)
        // Resume the reconnect after the read, then cover both of its delays.
        stepReconnect()

        assertEquals(emptyList<String?>(), commands)
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
    }
}
