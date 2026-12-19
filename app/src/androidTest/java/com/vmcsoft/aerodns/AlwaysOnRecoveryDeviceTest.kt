package com.vmcsoft.aerodns

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.vmcsoft.aerodns.data.local.PreferencesDataStore
import com.vmcsoft.aerodns.data.vpn.DnsVpnService
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvent
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvents
import com.vmcsoft.aerodns.data.vpn.VpnRecoveryStore
import com.vmcsoft.aerodns.domain.model.DnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.DnsHealth
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import com.vmcsoft.aerodns.validation.ValidationComponentFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Opt-in: replaces profiles only in an isolated validation installation on a disposable emulator. */
@SdkSuppress(minSdkVersion = 29)
class AlwaysOnRecoveryDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferences = PreferencesDataStore(context)
    private val recovery = VpnRecoveryStore(context)
    private val events = DnsVpnServiceEvents.events
    private var owned = false

    @Before fun prepare() {
        assumeTrue(context.packageName.endsWith(".validation") &&
            InstrumentationRegistry.getArguments().getString("ownedAlwaysOn") == "true")
        assertNull(VpnService.prepare(context))
        owned = true
        revoke()
        assertTrue(recovery.clear())
    }

    @After fun cleanup() { if (owned) revoke() }

    private fun revoke() = instrumentation.runOnMainSync { ValidationComponentFactory.vpn.get()?.onRevoke() }

    private suspend fun systemStart(): DnsVpnServiceEvent {
        val previous = events.replayCache.lastOrNull()
        context.startForegroundService(Intent(context, DnsVpnService::class.java)
            .setAction(VpnService.SERVICE_INTERFACE).setPackage(context.packageName))
        return withTimeout(8000) { events.first { it !== previous } }
    }

    @Test fun missingProfileFailsWithoutRetry() = runBlocking {
        preferences.setSelectedResolver("no-such-resolver", DnsProtocol.DOH)
        val failed = systemStart() as DnsVpnServiceEvent.Failed
        assertTrue(failed.message.contains("valid saved DNS profile"))
        delay(1600)
        assertSame(failed, events.replayCache.last())
        assertNull(recovery.load())
    }

    @Test fun forwardingFailureRetriesExactConfigOnlyOnce() = runBlocking {
        val initial = startFixture()
        preferences.setSelectedResolver("google", DnsProtocol.STANDARD)
        failLoop(initial)
        val restored = healthy()
        assertEquals(initial, restored)
        assertEquals(restored, recovery.load())
        failLoop(restored)
        delay(1800)
        assertTrue(events.replayCache.last() is DnsVpnServiceEvent.Failed)
        assertNull(recovery.load())
        val next = systemStart() as DnsVpnServiceEvent.Established
        assertEquals("google", next.config.serverId)
        assertEquals(DnsProtocol.STANDARD, next.config.protocol)
    }

    @Test fun staleCommandsDoNotCancelRetry() = runBlocking {
        val initial = startFixture()
        val stale = DnsVpnService.connectionIntent(context, initial.copy(connectionRequestId = "stale"))
        // Advance only the generation, preserving the live config for the fault below.
        assertTrue(recovery.clear(invalidateQueuedStarts = true))
        assertTrue(recovery.save(initial))
        failLoop(initial)
        context.startForegroundService(stale)
        context.startForegroundService(Intent(context, DnsVpnService::class.java)
            .setAction(DnsVpnService.ACTION_DISCONNECT)
            .putExtra(DnsVpnService.EXTRA_DISCONNECT_REQUEST_ID, "stale"))
        assertEquals(initial, healthy())
    }

    @Test fun newerConnectCancelsRetry() = runBlocking {
        val initial = startFixture()
        failLoop(initial)
        val replacement = initial.copy(serverId = "replacement", connectionRequestId = "replacement-request")
        context.startForegroundService(DnsVpnService.connectionIntent(context, replacement))
        assertEquals(replacement, healthy())
        delay(1600)
        assertEquals(replacement, recovery.load())
        assertEquals(replacement, (events.replayCache.last() as DnsVpnServiceEvent.Established).config)
    }

    @Test fun explicitStopDuringRetryRetiresSavedConfig() = runBlocking {
        failLoop(startFixture())
        context.startForegroundService(Intent(context, DnsVpnService::class.java)
            .setAction(DnsVpnService.ACTION_DISCONNECT))
        withTimeout(3000) { events.first { it is DnsVpnServiceEvent.Stopped } }
        delay(1600)
        assertNull(recovery.load())
        assertTrue(events.replayCache.last() is DnsVpnServiceEvent.Stopped)
    }

    @Test fun revokeDuringRetryRetiresSavedConfig() = runBlocking {
        failLoop(startFixture())
        revoke()
        delay(1600)
        assertNull(recovery.load())
        assertTrue((events.replayCache.last() as DnsVpnServiceEvent.Stopped).externalStop)
    }

    private suspend fun startFixture(): DnsConnectionConfig {
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("responseTestPort")).toInt()
        val url = "https://localhost:$port/health-ok/always-on"
        preferences.setCustomDnsJson("""[{"id":"test","name":"Test","dohUrl":"$url",
            "customBootstrapIp":"127.0.0.1","allowUntrustedCertificates":true}]""")
        preferences.setSelectedResolver("test", DnsProtocol.DOH)
        assertTrue(systemStart() is DnsVpnServiceEvent.Established)
        return healthy().also {
            assertEquals("test", it.serverId)
            assertEquals(url, it.dohUrl)
            assertEquals("127.0.0.1", it.customBootstrapIp)
            assertTrue(it.allowUntrustedCertificates)
        }
    }

    private suspend fun healthy(): DnsConnectionConfig = withTimeout(8000) {
        (events.first { it is DnsVpnServiceEvent.Established && it.controlPolicy.alwaysOn &&
            it.health is DnsHealth.Healthy } as DnsVpnServiceEvent.Established).config
    }

    private suspend fun failLoop(config: DnsConnectionConfig) {
        val service = requireNotNull(ValidationComponentFactory.vpn.get())
        val field = DnsVpnService::class.java.getDeclaredField("vpnInterface").apply { isAccessible = true }
        val callback = DnsVpnService::class.java.getDeclaredMethod("handlePacketLoopFailure",
            ParcelFileDescriptor::class.java, DnsConnectionConfig::class.java, String::class.java)
        callback.isAccessible = true
        instrumentation.runOnMainSync { callback.invoke(service, field.get(service), config, "Simulated failure") }
        withTimeout(3000) { events.first { it is DnsVpnServiceEvent.Failed && it.config == config } }
    }
}
