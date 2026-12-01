package com.vmcsoft.aerodns.data.repository

import android.content.Context
import android.content.Intent
import android.net.Network
import android.util.Log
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
