package com.vmcsoft.aerodns

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.vmcsoft.aerodns.data.dns.DohEndpointResolver
import com.vmcsoft.aerodns.data.local.PreferencesDataStore
import com.vmcsoft.aerodns.data.repository.DnsRepositoryImpl
import com.vmcsoft.aerodns.data.repository.SettingsRepositoryImpl
import com.vmcsoft.aerodns.data.repository.VpnRepositoryImpl
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.vmcsoft.aerodns.data.vpn.*
import com.vmcsoft.aerodns.domain.model.*
import com.vmcsoft.aerodns.domain.repository.NetworkCapabilitiesRepository
import com.vmcsoft.aerodns.validation.ValidationRepositories
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.junit.Before
import org.junit.Test

/** Destructive network toggles are confined to an explicitly opted-in, owned emulator. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class NetworkTransitionDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val connectivity get() = context.getSystemService(ConnectivityManager::class.java)
    private val repository get() = EntryPointAccessors.fromApplication(context, ValidationRepositories::class.java).vpnRepository()
    private val args get() = InstrumentationRegistry.getArguments()
    private var prepared = false

    @Before fun prepare() = runBlocking {
        assumeTrue("Only run on an explicitly opted-in disposable emulator", args.getString("ownedNetworkEmulator") == "true")
        check(shell("getprop ro.kernel.qemu").trim() == "1")
        assertNull(VpnService.prepare(context))
        assertFalse(hasVpn())
        prepared = true
        shell("svc data disable")
        shell("svc wifi enable")
        await(30000) { physical().any { connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true } }
        repository // Start the real network observer before connecting.
        delay(1500)
    }

    @After fun cleanup(): Unit = runBlocking {
        if (prepared) {
            try {
                repository.disconnect()
                await(8000) { !hasVpn() }
            } finally {
                shell("svc wifi enable")
                shell("svc data enable")
            }
        }
    }

    @Test fun underlyingNetworkControl() {
        if (args.getString("fixtureBootstrap") == "true") {
            assertLookup(42)
        } else {
            assertTrue("Normal underlay must not resolve the fixture name", lookup().contains("unknown host"))
        }
    }

    @Test fun standardSystemLookupUsesSelectedResolver() = runBlocking {
        val config = standard()
        connect(config)
        healthy(config.serverId)
        assertLookup(42)
    }

    @Test fun standardHealthIsReadyForImmediateSystemLookupAcrossReplacements() = runBlocking {
        repeat(6) {
            val config = standard()
            connect(config)
            healthy(config.serverId)
            assertLookup(42)
        }
    }

    @Test fun dohSystemLookupTracksReplacementAndFailsWithoutFallback() = runBlocking {
        connect(doh("42")); healthy("controlled-42"); assertLookup(42)
        connect(doh("43")); healthy("controlled-43"); assertLookup(43)
        val failing = doh("fail")
        connect(failing)
        withTimeout(12000) { repository.connectionState.first { it is ConnectionState.Connected && it.server.id == failing.serverId && it.dnsHealth is DnsHealth.Unhealthy } }
        val result = lookup()
        assertTrue("Failed resolver must fail the OS lookup: $result", result.contains("unknown host"))
        assertTrue(hasVpn())
        assertEquals(failing.serverId, (repository.connectionState.value as ConnectionState.Connected).server.id)
    }

    @Test fun certificateOptInDoesNotCarryIntoTheNextProfile() = runBlocking {
        connect(doh("42")); healthy("controlled-42"); assertLookup(42)
        val strict = doh("43").copy(allowUntrustedCertificates = false)
        connect(strict)
        withTimeout(12000) { repository.connectionState.first { it is ConnectionState.Connected && it.server.id == strict.serverId && it.dnsHealth is DnsHealth.Unhealthy } }
        assertTrue(lookup().contains("unknown host"))
        assertEquals(false, (repository.connectionState.value as ConnectionState.Connected).activeConfig?.allowUntrustedCertificates)
    }

    @Test fun dohWifiLossAndRecoveryPreserveResolverAndExplicitStop() = runBlocking {
        lossAndRecovery(doh("42"))
    }

    @Test fun standardWifiLossAndRecoveryPreserveResolverAndExplicitStop() = runBlocking {
        lossAndRecovery(standard())
    }

    @Test fun latestResolverWinsDuringInitialConnection(): Unit = runBlocking {
        val networkRead = CompletableDeferred<Unit>()
        val resumeNetworkRead = CompletableDeferred<Unit>()
        val capabilities = object : NetworkCapabilitiesRepository {
            override suspend fun getActiveNetworkIpStack(): NetworkIpStack {
                networkRead.complete(Unit)
                resumeNetworkRead.await()
                return NetworkIpStack.IPv4_ONLY
            }
        }
        val preferences = PreferencesDataStore(context)
        val settings = SettingsRepositoryImpl(preferences, DnsRepositoryImpl(preferences))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controlledRepository = VpnRepositoryImpl(context, NetworkMonitor(context), capabilities, settings, scope)
        val replacement = resolver("43")
        val connecting = launch { controlledRepository.connect(resolver("42")) }
        try {
            withTimeout(8000) { networkRead.await() }
            assertEquals(ConnectionState.Connecting, controlledRepository.connectionState.value)
            withContext(Dispatchers.Main.immediate) {
                controlledRepository.selectResolver(replacement, DnsProtocol.DOH)
            }
            resumeNetworkRead.complete(Unit)
            connecting.join()
            withTimeout(12000) {
                controlledRepository.connectionState.first {
                    it is ConnectionState.Connected && it.activeConfig?.serverId == replacement.id &&
                        it.activeConfig?.protocol == DnsProtocol.DOH && it.dnsHealth is DnsHealth.Healthy
                }
            }
            assertEquals(replacement.id, preferences.getSelectedDnsId())
            assertLookup(43)
        } finally {
            connecting.cancelAndJoin()
            scope.cancel()
        }
    }

    @Test fun latestResolverWinsDuringAutomaticReconnect(): Unit = runBlocking {
        val original = doh("42")
        val replacement = resolver("43")
        connect(original)
        healthy(original.serverId)
        assertLookup(42)

        val selection = launch(Dispatchers.Main.immediate) {
            withTimeout(45000) { repository.connectionState.first { it is ConnectionState.Disconnected } }
            repository.selectResolver(replacement, DnsProtocol.DOH)
        }
        try {
            shell("svc wifi disable")
            await(15000) { physical().isEmpty() }
            shell("svc wifi enable")
            val connected = healthy(replacement.id, 45000)
            assertEquals(DnsProtocol.DOH, connected.activeConfig?.protocol)
            assertEquals(replacement.dohUrl, connected.activeConfig?.dohUrl)
            assertEquals(replacement.id, PreferencesDataStore(context).getSelectedDnsId())
            assertLookup(43)
        } finally {
            selection.cancelAndJoin()
        }
    }

    @Test fun observerCreatedAfterTheVpnKeepsItsInterface(): Unit = runBlocking {
        val config = standard()
        connect(config); healthy(config.serverId); assertLookup(42)
        val replacements = linkedSetOf<String>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            DnsVpnServiceEvents.events.collect { event ->
                if (event is DnsVpnServiceEvent.Established && event.config.connectionRequestId != config.connectionRequestId) {
                    replacements += event.config.connectionRequestId
                }
            }
        }
        // As after a service-only restore, the VPN predates this observer's registration.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val preferences = PreferencesDataStore(context)
            val capabilities = object : NetworkCapabilitiesRepository {
                override suspend fun getActiveNetworkIpStack() = NetworkIpStack.IPv4_ONLY
            }
            val late = withContext(Dispatchers.Main.immediate) {
                VpnRepositoryImpl(context, NetworkMonitor(context), capabilities,
                    SettingsRepositoryImpl(preferences, DnsRepositoryImpl(preferences)), scope)
            }
            withTimeout(8000) { late.connectionState.first { it is ConnectionState.Connected && it.activeConfig == config } }
            delay(4000)
            assertEquals("Observer registration must not restart the VPN", emptySet<String>(), replacements)
            assertTrue(hasVpn())
            assertLookup(42)
        } finally {
            scope.cancel()
            observer.cancel()
        }
    }

    private fun resolver(path: String): DnsServer {
        val config = doh(path)
        return DnsServer(
            id = config.serverId,
            name = config.displayName,
            primary = "",
            dohUrl = config.dohUrl,
            allowUntrustedCertificates = config.allowUntrustedCertificates,
            isCustom = true,
            supportedProtocols = listOf(DnsProtocol.DOH)
        )
    }

    private suspend fun lossAndRecovery(config: DnsConnectionConfig) = coroutineScope {
        connect(config); healthy(config.serverId); assertLookup(42)
        val replacements = linkedSetOf<String>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            DnsVpnServiceEvents.events.collect { event ->
                if (event is DnsVpnServiceEvent.Established && event.config.serverId == config.serverId &&
                    event.config.connectionRequestId != config.connectionRequestId) {
                    replacements += event.config.connectionRequestId
                }
            }
        }
        try {
            val before = physical().toSet()
            val endpointBefore = resolveEndpoint()
            assertTrue(endpointBefore.network in before)
            shell("svc wifi disable")
            await(15000) { physical().isEmpty() }
            withTimeout(42000) { repository.connectionState.first { it is ConnectionState.Connected && it.dnsHealth is DnsHealth.Unhealthy } }
            assertTrue(hasVpn())
            shell("svc wifi enable")
            await(30000) { physical().any { it !in before && connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true } }
            val recovered = healthy(config.serverId, 45000)
            assertEquals(config.copy(connectionRequestId = ""), recovered.activeConfig!!.copy(connectionRequestId = ""))
            val endpointAfter = resolveEndpoint()
            assertNotEquals(endpointBefore.network, endpointAfter.network)
            assertTrue(endpointAfter.network in physical())
            assertEquals(endpointBefore.addresses, endpointAfter.addresses)
            // A fresh unbound lookup must work immediately after recovered health, and
            // capability callbacks must not replace that recovered interface again.
            assertLookup(42)
            delay(4000)
            assertEquals("One network return must establish exactly one replacement", 1, replacements.size)
            assertEquals(recovered.activeConfig!!.connectionRequestId,
                (repository.connectionState.value as ConnectionState.Connected).activeConfig!!.connectionRequestId)
            assertLookup(42)
            repository.disconnect(); await(8000) { !hasVpn() }
            shell("svc wifi disable"); await(15000) { physical().isEmpty() }
            shell("svc wifi enable"); await(30000) { physical().isNotEmpty() }
            delay(4000)
            assertFalse("Network return must not undo explicit disconnect", hasVpn())
            assertTrue(repository.connectionState.value is ConnectionState.Disconnected)
        } finally { observer.cancel() }
    }

    private fun standard() = DnsConnectionConfig("controlled-standard", "Controlled Standard", DnsProtocol.STANDARD,
        listOf("10.0.2.2"), connectionRequestId = "standard-${System.nanoTime()}")

    private val endpointHost get() = if (args.getString("fixtureBootstrap") == "true") "bootstrap.aerodns.test" else "10.0.2.2"
    private fun resolveEndpoint() = DohEndpointResolver(context).resolve(endpointHost, emptyList())

    private fun doh(path: String): DnsConnectionConfig {
        return DnsConnectionConfig("controlled-$path", "Controlled $path", DnsProtocol.DOH,
            emptyList(), "https://$endpointHost:18445/$path", null, true,
            connectionRequestId = "network-${System.nanoTime()}", enableExperimentalPacketLoop = true)
    }

    private suspend fun connect(config: DnsConnectionConfig) {
        context.startForegroundService(Intent(context, DnsVpnService::class.java).apply {
            action = DnsVpnService.ACTION_CONNECT
            putExtra(DnsVpnService.EXTRA_DNS_CONFIG, config)
        })
        withTimeout(8000) { DnsVpnServiceEvents.events.first { it is DnsVpnServiceEvent.Established && it.config == config } }
        withTimeout(8000) { repository.connectionState.first { it is ConnectionState.Connected && it.activeConfig == config } }
    }
    private suspend fun healthy(id: String, timeout: Long = 12000): ConnectionState.Connected =
        withTimeout(timeout) { repository.connectionState.first { it is ConnectionState.Connected && it.server.id == id && it.dnsHealth is DnsHealth.Healthy } } as ConnectionState.Connected
    private fun physical() = connectivity.allNetworks.filter {
        val caps = connectivity.getNetworkCapabilities(it)
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    private fun hasVpn() = connectivity.allNetworks.any { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    // A separate shell UID performs a fresh OS resolver lookup, without naming a DNS
    // server or binding to the VPN. ICMP success is irrelevant; inspect its resolved IP.
    private fun lookup(): String {
        val name = "probe-${System.nanoTime()}.aerodns.test"
        val active = connectivity.activeNetwork
        Log.i("ResolverAttributionTest", "Before $name: active=$active vpn=${connectivity.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)} dns=${connectivity.getLinkProperties(active)?.dnsServers}")
        val pipes = instrumentation.uiAutomation.executeShellCommandRwe("ping -c 1 -W 1 $name")
        // UiAutomation executes argv directly, without shell quoting/redirection.
        pipes[1].close()
        val result = ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { it.readText() } +
            ParcelFileDescriptor.AutoCloseInputStream(pipes[2]).bufferedReader().use { it.readText() }
        Log.i("ResolverAttributionTest", "$name: ${result.trim()}")
        return result
    }
    private fun assertLookup(last: Int) { val result = lookup(); assertTrue("Unexpected system DNS attribution: $result", result.contains("192.0.2.$last)")) }
    private suspend fun await(timeout: Long, predicate: () -> Boolean) = withTimeout(timeout) { while (!predicate()) delay(100) }
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
}

/**
 * A persisted restore with no Dashboard, Tile or test-held repository. Nothing here touches the
 * production repository, so in a fresh instrumentation process the only network observer is the
 * one the restored service creates for itself. Runs alone, e.g. with
 * `-e class com.vmcsoft.aerodns.RestoredServiceNetworkTransitionDeviceTest`.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class RestoredServiceNetworkTransitionDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val connectivity get() = context.getSystemService(ConnectivityManager::class.java)
    private val args get() = InstrumentationRegistry.getArguments()
    private var prepared = false

    @Before fun prepare(): Unit = runBlocking {
        assumeTrue("Only run on an explicitly opted-in disposable emulator", args.getString("ownedNetworkEmulator") == "true")
        check(shell("getprop ro.kernel.qemu").trim() == "1")
        assertNull(VpnService.prepare(context))
        assertFalse(hasVpn())
        prepared = true
        shell("svc data disable")
        shell("svc wifi enable")
        waitFor(30000) { physical().any { validated(it) } }
    }

    @After fun cleanup(): Unit = runBlocking {
        if (prepared) {
            try {
                // An unqualified stop, as from the notification, also retires the seeded record.
                // Every service entry promotes itself, so a foreground start is always valid here.
                context.startForegroundService(Intent(context, DnsVpnService::class.java).setAction(DnsVpnService.ACTION_DISCONNECT))
                waitFor(8000) { !hasVpn() }
            } finally {
                shell("svc wifi enable")
                shell("svc data enable")
            }
        }
    }

    @Test fun persistedRestoreRecoversTheSameResolverAfterValidatedHandover(): Unit = runBlocking {
        val record = DnsConnectionConfig("controlled-restored", "Controlled Restored", DnsProtocol.STANDARD,
            listOf("10.0.2.2"), connectionRequestId = "seeded-${System.nanoTime()}")
        assertTrue(VpnRecoveryStore(context).save(record))

        // Android's always-on/restart path: SERVICE_INTERFACE with only the persisted record.
        context.startForegroundService(Intent(context, DnsVpnService::class.java).setAction(VpnService.SERVICE_INTERFACE))
        val restored = withTimeout(8000) {
            DnsVpnServiceEvents.events.first { it is DnsVpnServiceEvent.Established && it.config.serverId == record.serverId }
        }.let { (it as DnsVpnServiceEvent.Established).config }
        assertTrue(restored.connectionRequestId.startsWith("restored-"))
        assertEquals(record.copy(connectionRequestId = ""), restored.copy(connectionRequestId = ""))
        withTimeout(12000) {
            DnsVpnServiceEvents.events.first { it is DnsVpnServiceEvent.Established && it.config == restored && it.health is DnsHealth.Healthy }
        }
        assertLookup(42)

        val replacements = linkedSetOf<String>()
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            DnsVpnServiceEvents.events.collect { event ->
                if (event is DnsVpnServiceEvent.Established && event.config.serverId == record.serverId &&
                    event.config.connectionRequestId != restored.connectionRequestId) {
                    replacements += event.config.connectionRequestId
                }
            }
        }
        val recovered = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(90000) {
                DnsVpnServiceEvents.events.first {
                    it is DnsVpnServiceEvent.Established && it.config.serverId == record.serverId &&
                        it.config.connectionRequestId != restored.connectionRequestId && it.health is DnsHealth.Healthy
                }
            }.let { (it as DnsVpnServiceEvent.Established).config }
        }
        try {
            val before = physical().toSet()
            shell("svc wifi disable")
            waitFor(15000) { physical().isEmpty() }
            assertTrue("Loss alone must keep the restored VPN", hasVpn())
            shell("svc wifi enable")
            waitFor(30000) { physical().any { it !in before && validated(it) } }

            val replacement = recovered.await()
            assertEquals(record.copy(connectionRequestId = ""), replacement.copy(connectionRequestId = ""))
            assertTrue(hasVpn())
            assertLookup(42)
            assertEquals(replacement.connectionRequestId, VpnRecoveryStore(context).load()?.connectionRequestId)
            delay(4000)
            assertEquals("One validated network return must establish exactly one replacement", 1, replacements.size)
            assertLookup(42)
        } finally {
            recovered.cancel()
            observer.cancel()
        }
    }

    private fun validated(network: android.net.Network) =
        connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    private fun physical() = connectivity.allNetworks.filter {
        val caps = connectivity.getNetworkCapabilities(it)
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    private fun hasVpn() = connectivity.allNetworks.any { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    // Same fresh, unbound OS lookup from a separate shell UID as NetworkTransitionDeviceTest.
    private fun assertLookup(last: Int) {
        val pipes = instrumentation.uiAutomation.executeShellCommandRwe("ping -c 1 -W 1 probe-${System.nanoTime()}.aerodns.test")
        pipes[1].close()
        val result = ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { it.readText() } +
            ParcelFileDescriptor.AutoCloseInputStream(pipes[2]).bufferedReader().use { it.readText() }
        assertTrue("Unexpected system DNS attribution: $result", result.contains("192.0.2.$last)"))
    }
    private suspend fun waitFor(timeout: Long, predicate: () -> Boolean) = withTimeout(timeout) { while (!predicate()) delay(100) }
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }
}
