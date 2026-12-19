package com.vmcsoft.aerodns.data.repository

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import androidx.lifecycle.viewModelScope
import com.vmcsoft.aerodns.data.local.PreferencesDataStore
import com.vmcsoft.aerodns.data.vpn.DnsVpnService
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvent
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvents
import com.vmcsoft.aerodns.data.vpn.NetworkMonitor
import com.vmcsoft.aerodns.data.vpn.NetworkState
import com.vmcsoft.aerodns.data.vpn.VpnRecoveryStore
import com.vmcsoft.aerodns.domain.model.ConnectionState
import com.vmcsoft.aerodns.domain.model.DnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import com.vmcsoft.aerodns.domain.model.DnsServer
import com.vmcsoft.aerodns.domain.model.NetworkIpStack
import com.vmcsoft.aerodns.domain.repository.NetworkCapabilitiesRepository
import com.vmcsoft.aerodns.domain.repository.SettingsRepository
import com.vmcsoft.aerodns.domain.usecase.GetDnsListUseCase
import com.vmcsoft.aerodns.domain.usecase.SaveCustomDnsUseCase
import com.vmcsoft.aerodns.presentation.dashboard.DashboardViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.io.Serializable

@OptIn(ExperimentalCoroutinesApi::class)
class ResolverSelectionTransitionTest {
    private val original = DnsServer("original", "Original", "192.0.2.53")
    private val replacement = DnsServer(
        id = "replacement",
        name = "Replacement",
        primary = "",
        dohUrl = "https://replacement.example/dns-query",
        customBootstrapIp = "198.51.100.53",
        supportedProtocols = listOf(DnsProtocol.DOH),
        isCustom = true
    )
    private val events = MutableSharedFlow<DnsVpnServiceEvent>(replay = 1, extraBufferCapacity = 8)
    private val networkStates = MutableSharedFlow<NetworkState>(extraBufferCapacity = 1)
    private val monitor = mockk<NetworkMonitor> {
        every { networkState } returns networkStates
        every { isNetworkAvailable() } returns true
    }
    private val context = mockk<Context>()
    private val capabilities = mockk<NetworkCapabilitiesRepository>()
    private val preferences = mockk<PreferencesDataStore>(relaxed = true)
    private val settings = mockk<SettingsRepository>()
    private val saveCustomDns = mockk<SaveCustomDnsUseCase>()
    private var savedId = original.id
    private var savedProtocol = DnsProtocol.STANDARD
    private var active: DnsConnectionConfig? = null
    private var connectConfig: DnsConnectionConfig? = null
    private var recoveryConfig: DnsConnectionConfig? = null
    private var action: String? = null
    private var acknowledgeStop = true
    private var stopPersistenceError: String? = null
    private var acknowledgeStart = true
    private val startedResolvers = mutableListOf<String>()
    private var viewModel: DashboardViewModel? = null

    @Before fun setUp() {
        mockkStatic(VpnService::class)
        every { VpnService.prepare(context) } returns null
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        mockkObject(DnsVpnServiceEvents)
        every { DnsVpnServiceEvents.events } returns events
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setAction(any()) } answers { action = firstArg(); self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Boolean>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Serializable>()) } answers {
            if (firstArg<String>() == DnsVpnService.EXTRA_DNS_CONFIG) connectConfig = secondArg()
            self as Intent
        }
        every { context.startService(any()) } answers { deliverServiceCommand(); mockk() }
        every { context.startForegroundService(any()) } answers { deliverServiceCommand(); mockk() }
        every { context.getSharedPreferences(any(), any()) } returns mockk()
        mockkConstructor(VpnRecoveryStore::class)
        every { anyConstructed<VpnRecoveryStore>().load() } answers { recoveryConfig }
        every { anyConstructed<VpnRecoveryStore>().startGeneration() } returns "test-generation"
        coEvery { capabilities.getActiveNetworkIpStack() } returns NetworkIpStack.IPv4_ONLY
        coEvery { preferences.getSelectedDnsId() } coAnswers { savedId }
        coEvery { preferences.getSelectedDnsProtocol() } coAnswers { savedProtocol }
        coEvery { preferences.setSelectedDnsId(any()) } coAnswers { savedId = firstArg() }
        coEvery { preferences.setSelectedDnsProtocol(any()) } coAnswers { savedProtocol = firstArg() }
        coEvery { settings.getSelectedDnsProtocol() } coAnswers { savedProtocol }
        coEvery { settings.getSelectedResolver() } coAnswers {
            listOf(original, replacement).find { it.id == savedId }?.let { it to savedProtocol }
        }
        coEvery { settings.isExperimentalPacketLoopEnabled() } returns false
        coEvery { settings.setSelectedResolver(any(), any()) } coAnswers {
            savedId = firstArg()
            savedProtocol = secondArg()
        }
    }

    @After fun tearDown() {
        viewModel?.viewModelScope?.cancel()
        Dispatchers.resetMain()
        unmockkConstructor(VpnRecoveryStore::class)
        unmockkConstructor(Intent::class)
        unmockkObject(DnsVpnServiceEvents)
        unmockkStatic(VpnService::class)
        unmockkStatic(Log::class)
    }

    @Test fun `selection during initial connection replaces the active resolver`() = runTest {
        val (repository, dashboard) = startDashboard()
        val networkRead = CompletableDeferred<Unit>()
        coEvery { capabilities.getActiveNetworkIpStack() } coAnswers {
            networkRead.await()
            NetworkIpStack.IPv4_ONLY
        }
        val connecting = launch { repository.connect(original) }
        runCurrent()
        assertEquals(ConnectionState.Connecting, repository.connectionState.value)

        dashboard.onDnsServerSelected(replacement)
        runCurrent()
        networkRead.complete(Unit)
        connecting.join()
        runCurrent()

        assertReplacement(repository)
        assertEquals(listOf(replacement.id), startedResolvers)
    }

    @Test fun `selection between automatic stop and restart replaces the active resolver`() = runTest {
        val (repository, dashboard) = startDashboard()
        repository.connect(original)
        assertEquals(original.id, active?.serverId)
        networkStates.emit(NetworkState.Available(setOf(mockk())))
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)

        dashboard.onDnsServerSelected(replacement)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()

        assertReplacement(repository)
        assertEquals(listOf(original.id, replacement.id), startedResolvers)
    }

    @Test fun `selection while intentionally disconnected is saved without starting the VPN`() = runTest {
        val (repository, dashboard) = startDashboard()
        dashboard.onDnsServerSelected(replacement)
        runCurrent()

        assertEquals(replacement.id, savedId)
        assertEquals(DnsProtocol.DOH, savedProtocol)
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
        assertEquals(emptyList<String>(), startedResolvers)
    }

    @Test fun `selection while explicit stop awaits acknowledgement keeps the VPN off`() = runTest {
        val (repository, dashboard) = startDashboard()
        repository.connect(original)
        acknowledgeStop = false
        val stopping = launch { repository.disconnect() }
        runCurrent()
        assertEquals(ConnectionState.Disconnecting, repository.connectionState.value)

        dashboard.onDnsServerSelected(replacement)
        runCurrent()
        events.emit(DnsVpnServiceEvent.Stopped(active))
        active = null
        stopping.join()
        runCurrent()

        assertEquals(replacement.id, savedId)
        assertEquals(DnsProtocol.DOH, savedProtocol)
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
        assertEquals(listOf(original.id), startedResolvers)
    }

    @Test fun `explicit stop supersedes a queued replacement and preserves the saved choice`() = runTest {
        val (repository, dashboard) = startDashboard()
        val networkRead = CompletableDeferred<Unit>()
        coEvery { capabilities.getActiveNetworkIpStack() } coAnswers {
            networkRead.await()
            NetworkIpStack.IPv4_ONLY
        }
        val connecting = launch { repository.connect(original) }
        runCurrent()
        dashboard.onDnsServerSelected(replacement)
        runCurrent()
        val stopping = launch { repository.disconnect() }
        runCurrent()
        networkRead.complete(Unit)
        connecting.join()
        stopping.join()
        runCurrent()

        assertEquals(replacement.id, savedId)
        assertEquals(DnsProtocol.DOH, savedProtocol)
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
        assertEquals(emptyList<String>(), startedResolvers)
    }

    @Test fun `notification stop wins while a replacement selection is being saved`() = runTest {
        val (repository, dashboard) = startDashboard()
        repository.connect(original)
        val finishWrite = holdSelectionWrite(replacement, DnsProtocol.DOH)
        dashboard.onDnsServerSelected(replacement)
        runCurrent()
        assertEquals(original.id, savedId)

        events.emit(DnsVpnServiceEvent.Stopped(active, externalStop = true))
        active = null
        recoveryConfig = null
        runCurrent()
        finishWrite.complete(Unit)
        runCurrent()

        assertEquals(replacement.id, savedId)
        assertEquals(DnsProtocol.DOH, savedProtocol)
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
        assertEquals(listOf(original.id), startedResolvers)
    }

    @Test fun `external stop without an established configuration ends the pending connect`() = runTest {
        val (repository, _) = startDashboard()
        acknowledgeStart = false
        val connecting = launch { repository.connect(original) }
        runCurrent()
        assertEquals(ConnectionState.Connecting, repository.connectionState.value)
        assertEquals(listOf(original.id), startedResolvers)

        events.emit(DnsVpnServiceEvent.Stopped(null, externalStop = true))
        runCurrent()

        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
        assertEquals(true, connecting.isCompleted)
    }

    @Test fun `choice during a speed test result activation wins with its own protocol`() = runTest {
        val (repository, dashboard) = startDashboard()
        val finishWrite = holdSelectionWrite(original, DnsProtocol.STANDARD)
        dashboard.onSelectAndConnectDns(original, DnsProtocol.STANDARD)
        runCurrent()
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)

        dashboard.onDnsServerSelected(replacement)
        runCurrent()
        finishWrite.complete(Unit)
        runCurrent()

        assertReplacement(repository)
        assertEquals(listOf(replacement.id), startedResolvers)
    }

    @Test fun `choice made while a custom resolver is being saved wins activation`() = runTest {
        val (repository, dashboard) = startDashboard()
        val finishSave = CompletableDeferred<Unit>()
        val saving = launch {
            repository.saveResolverForConnection(DnsProtocol.STANDARD, save = {
                finishSave.await()
                original
            }) { _, _ -> error("A newer choice superseded this selection") }
        }
        runCurrent()
        dashboard.onDnsServerSelected(replacement)
        runCurrent()
        finishSave.complete(Unit)
        saving.join()
        runCurrent()

        assertReplacement(repository)
        assertEquals(listOf(replacement.id), startedResolvers)
    }

    @Test fun `prepared activation completes even when the submitting dashboard goes away`() = runTest {
        val (repository, dashboard) = startDashboard()
        repository.connect(original)
        val finish = holdSelectionWrite(replacement, DnsProtocol.DOH)
        saveAndConnectReplacement(dashboard) { error("A prepared connection needs no screen") }
        runCurrent()
        dashboard.viewModelScope.cancel()
        finish.complete(Unit)
        runCurrent()
        assertReplacement(repository)
        assertEquals(listOf(original.id, replacement.id), startedResolvers)
    }

    @Test fun `selection write failure does not request permission or activate`() = runTest {
        val (repository, dashboard) = startDashboard()
        every { VpnService.prepare(context) } returns mockk()
        coEvery { settings.setSelectedResolver(replacement.id, DnsProtocol.DOH) } throws IOException("write failed")
        saveAndConnectReplacement(dashboard) { error("Uncommitted selection must not prompt") }
        runCurrent()
        assertEquals(original.id, savedId)
        assertEquals(emptyList<String>(), startedResolvers)
        assertEquals(ConnectionState.Error("Could not save resolver selection"), repository.connectionState.value)
    }

    @Test fun `denied consent leaves one saved profile and dashboard retry uses its protocol`() = runTest {
        every { VpnService.prepare(context) } returns mockk()
        val (repository, dashboard) = startDashboard()
        var prompts = 0
        saveAndConnectReplacement(dashboard) { prompts++ } // Deny: discard the activation.
        runCurrent()
        assertEquals(1, prompts)
        assertEquals(emptyList<String>(), startedResolvers)
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
        assertEquals(replacement, dashboard.selectedServer.value)
        assertEquals(replacement.id, savedId)
        assertEquals(DnsProtocol.DOH, savedProtocol)

        dashboard.onConnectToggle() // Retry after Android consent.
        runCurrent()
        assertReplacement(repository)
        assertEquals(listOf(replacement.id), startedResolvers)
        coVerify(exactly = 1) { saveCustomDns(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `repeat tap during a custom write only saves and prompts once`() = runTest {
        every { VpnService.prepare(context) } returns mockk()
        val (_, dashboard) = startDashboard()
        val finish = holdSelectionWrite(replacement, DnsProtocol.DOH)
        var prompts = 0
        saveAndConnectReplacement(dashboard) { prompts++ }
        runCurrent()
        saveAndConnectReplacement(dashboard) { prompts++ }
        finish.complete(Unit)
        runCurrent()
        assertEquals(1, prompts)
        assertEquals(emptyList<String>(), startedResolvers)
        coVerify(exactly = 1) { saveCustomDns(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `grant consumes saved activation once and never repeats the write`() = runTest {
        every { VpnService.prepare(context) } returns mockk()
        val (repository, dashboard) = startDashboard()
        lateinit var grant: () -> Unit
        saveAndConnectReplacement(dashboard) { grant = it }
        runCurrent()
        assertEquals(emptyList<String>(), startedResolvers)
        grant()
        grant()
        runCurrent()
        assertReplacement(repository)
        assertEquals(listOf(replacement.id), startedResolvers)
        coVerify(exactly = 1) { settings.setSelectedResolver(replacement.id, DnsProtocol.DOH) }
    }

    @Test fun `a newer disconnected choice invalidates an outstanding custom consent result`() = runTest {
        every { VpnService.prepare(context) } returns mockk()
        val (repository, dashboard) = startDashboard()
        lateinit var grant: () -> Unit
        saveAndConnectReplacement(dashboard) { grant = it }
        runCurrent()
        dashboard.onDnsServerSelected(original)
        runCurrent()
        grant()
        runCurrent()
        assertEquals(original.id, savedId)
        assertEquals(emptyList<String>(), startedResolvers)
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
    }

    @Test fun `stop while permission is pending prevents a late grant from connecting`() = runTest {
        every { VpnService.prepare(context) } returns mockk()
        val (repository, dashboard) = startDashboard()
        lateinit var grant: () -> Unit
        saveAndConnectReplacement(dashboard) { grant = it }
        runCurrent()
        repository.disconnect()
        grant()
        runCurrent()
        assertEquals(replacement.id, savedId)
        assertEquals(emptyList<String>(), startedResolvers)
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
    }

    @Test fun `Stop cancels custom activation but the next dashboard Start uses the saved resolver`() = runTest {
        val (repository, dashboard) = startDashboard()
        repository.connect(original)
        val finishWrite = holdSelectionWrite(replacement, DnsProtocol.DOH)
        saveAndConnectReplacement(dashboard)
        runCurrent()
        assertEquals(original.id, savedId)

        events.emit(DnsVpnServiceEvent.Stopped(active, externalStop = true))
        active = null
        recoveryConfig = null
        runCurrent()
        finishWrite.complete(Unit)
        runCurrent()

        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
        assertEquals(listOf(original.id), startedResolvers)
        assertEquals(replacement.id, savedId)
        assertEquals(replacement, dashboard.selectedServer.value)
        assertEquals(DnsProtocol.DOH, dashboard.selectedProtocol.value)

        dashboard.onConnectToggle()
        runCurrent()
        assertReplacement(repository)
        assertEquals(listOf(original.id, replacement.id), startedResolvers)
    }

    @Test fun `a newer picker choice keeps the dashboard selection after an in-flight custom write`() = runTest {
        val (repository, dashboard) = startDashboard()
        repository.connect(original)
        val finishWrite = holdSelectionWrite(replacement, DnsProtocol.DOH)
        saveAndConnectReplacement(dashboard)
        runCurrent()
        val latest = original.copy(id = "latest")
        dashboard.onDnsServerSelected(latest)
        runCurrent()
        finishWrite.complete(Unit)
        runCurrent()

        assertEquals(latest.id, savedId)
        assertEquals(latest, dashboard.selectedServer.value)
        assertEquals(DnsProtocol.STANDARD, dashboard.selectedProtocol.value)
        assertEquals(latest.id, active?.serverId)
        assertEquals(listOf(original.id, latest.id), startedResolvers)
    }

    @Test fun `Start tapped during the custom selection write opens the saved resolver`() = runTest {
        val (repository, dashboard) = startDashboard()
        repository.connect(original)
        val finishWrite = holdSelectionWrite(replacement, DnsProtocol.DOH)
        saveAndConnectReplacement(dashboard)
        runCurrent()

        events.emit(DnsVpnServiceEvent.Stopped(active, externalStop = true))
        active = null
        recoveryConfig = null
        runCurrent()
        assertEquals(ConnectionState.Disconnected, repository.connectionState.value)
        assertEquals(original, dashboard.selectedServer.value)

        dashboard.onConnectToggle()
        runCurrent()
        assertEquals(listOf(original.id), startedResolvers)
        finishWrite.complete(Unit)
        runCurrent()

        assertEquals(replacement, dashboard.selectedServer.value)
        assertEquals(DnsProtocol.DOH, dashboard.selectedProtocol.value)
        assertReplacement(repository)
        assertEquals(listOf(original.id, replacement.id), startedResolvers)
    }

    @Test fun `a Stop with a persistence error leaves the VPN off and the dashboard shows the error`() = runTest {
        val (repository, dashboard) = startDashboard()
        repository.connect(original)
        val message = "VPN stopped. Could not clear its saved state."
        stopPersistenceError = message

        dashboard.onConnectToggle()
        runCurrent()

        assertEquals(null, active)
        assertEquals(ConnectionState.Error(message), repository.connectionState.value)
        assertEquals(ConnectionState.Error(message), dashboard.connectionState.value)
    }

    private fun saveAndConnectReplacement(
        dashboard: DashboardViewModel, withPermission: (() -> Unit) -> Unit = { it() }
    ) {
        coEvery { saveCustomDns(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(replacement)
        dashboard.onSaveAndConnectCustomDns(
            replacement.name, "", null, replacement.dohUrl, DnsProtocol.DOH, replacement.customBootstrapIp, false, withPermission
        )
    }

    private fun holdSelectionWrite(server: DnsServer, protocol: DnsProtocol): CompletableDeferred<Unit> {
        val finish = CompletableDeferred<Unit>()
        coEvery { settings.setSelectedResolver(server.id, protocol) } coAnswers {
            finish.await()
            savedId = server.id
            savedProtocol = protocol
        }
        return finish
    }

    private fun TestScope.startDashboard(): Pair<VpnRepositoryImpl, DashboardViewModel> {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repository = VpnRepositoryImpl(context, monitor, capabilities, settings, backgroundScope)
        val list = mockk<GetDnsListUseCase>()
        coEvery { list() } returns listOf(original, replacement)
        val dashboard = DashboardViewModel(repository, list, mockk(), saveCustomDns, mockk(), mockk(), preferences)
        viewModel = dashboard
        runCurrent()
        return repository to dashboard
    }

    private fun deliverServiceCommand() {
        when (action) {
            DnsVpnService.ACTION_CONNECT -> {
                val config = requireNotNull(connectConfig)
                startedResolvers.add(config.serverId)
                if (acknowledgeStart) {
                    active = config
                    recoveryConfig = config
                    check(events.tryEmit(DnsVpnServiceEvent.Established(config)))
                }
            }
            DnsVpnService.ACTION_DISCONNECT -> if (acknowledgeStop) {
                check(events.tryEmit(DnsVpnServiceEvent.Stopped(active, persistenceError = stopPersistenceError)))
                active = null
            }
        }
    }

    private fun assertReplacement(repository: VpnRepositoryImpl) {
        assertEquals(replacement.id, savedId)
        assertEquals(DnsProtocol.DOH, savedProtocol)
        val config = requireNotNull(active)
        assertEquals("Resolver sent to the VPN service", replacement.id, config.serverId)
        assertEquals(DnsProtocol.DOH, config.protocol)
        assertEquals(replacement.dohUrl, config.dohUrl)
        assertEquals(replacement.customBootstrapIp, config.customBootstrapIp)
        assertFalse(config.allowUntrustedCertificates)
        assertEquals(config, (repository.connectionState.value as ConnectionState.Connected).activeConfig)
    }
}
