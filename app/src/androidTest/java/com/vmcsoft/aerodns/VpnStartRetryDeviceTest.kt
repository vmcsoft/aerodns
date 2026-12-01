package com.vmcsoft.aerodns

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Parcel
import android.os.Process
import android.system.Os
import android.system.OsConstants.S_IWGRP
import android.system.OsConstants.S_IWOTH
import android.system.OsConstants.S_IWUSR
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.vmcsoft.aerodns.data.vpn.DnsVpnService
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvent
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvents
import com.vmcsoft.aerodns.data.vpn.VpnRecoveryStore
import com.vmcsoft.aerodns.domain.model.ConnectionState
import com.vmcsoft.aerodns.domain.model.DnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import com.vmcsoft.aerodns.presentation.MainActivity
import com.vmcsoft.aerodns.presentation.dashboard.DashboardViewModel
import com.vmcsoft.aerodns.validation.ValidationComponentFactory
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On an owned emulator with VPN consent granted, run each method in a separate
 * instrumentation invocation with `-e vpnStartRetry true`. Verify the app
 * process has exited between the seed method and its replay or restore check.
 */
@RunWith(AndroidJUnit4::class)
class VpnStartRetryDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val recovery get() = VpnRecoveryStore(context)
    private val requests get() = context.filesDir.resolve("vpn-start-retry-fixture.bin")
    private val dashboardStopPid get() = context.filesDir.resolve("dashboard-stop-fixture-pid")

    @Before
    fun requireOwnedValidationEmulator() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("vpnStartRetry") == "true")
        assertTrue(Build.FINGERPRINT.contains("generic") || Build.HARDWARE == "ranchu")
        assertTrue(context.packageName.endsWith(".validation"))
        assertNull("Prepare VPN consent first", VpnService.prepare(context))
    }

    @Test
    fun seedRequests() = runBlocking {
        assertNull("Start from a stopped VPN", recovery.load())
        val beforeStop = DnsVpnService.connectionIntent(context, config("before-stop"))
        stop()
        val afterStop = DnsVpnService.connectionIntent(context, config("after-stop"))
        assertNull(recovery.load())
        writeRequests(beforeStop, afterStop)
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun seedRequestsWithFailedStopWrite() = runBlocking {
        startWithSavedRecovery(config("active-at-stop"))
        val beforeStop = DnsVpnService.connectionIntent(context, config("before-stop"))
        val fault = failRecoveryCommits(1)
        stop()
        assertEquals("Stop must encounter the injected write failure", 1, fault.failed.get())
        val afterStop = DnsVpnService.connectionIntent(context, config("after-stop"))
        writeRequests(beforeStop, afterStop)
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun seedDashboardStopAfterOneFailedWrite() = seedDashboardStop(failedWrites = 1)

    @Test
    fun dashboardStopStaysOffAfterRestart() = runBlocking {
        assertDashboardProcessChanged()
        try {
            val restored = requestSystemRestore()
            assertEquals("Dashboard Stop must prevent restoration", DnsVpnServiceEvent.Stopped(null), restored)
            assertNull(recovery.load())
        } finally {
            stop()
            dashboardStopPid.delete()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun seedDashboardStopAfterTwoFailedWrites() = seedDashboardStop(failedWrites = 2)

    @Test
    fun oldRecoveryCanRestoreAfterBothDashboardStopWritesFail() = runBlocking {
        assertDashboardProcessChanged()
        try {
            val oldConfig = config("dashboard-stop")
            assertEquals("Both failed writes leave the old record on disk", oldConfig, recovery.load())
            val restored = requestSystemRestore()
            assertTrue(restored.toString(), restored is DnsVpnServiceEvent.Established)
            val active = (restored as DnsVpnServiceEvent.Established).config
            assertTrue(active.connectionRequestId.startsWith("restored-"))
            assertEquals(oldConfig.copy(connectionRequestId = active.connectionRequestId), active)
            assertEquals(active, recovery.load())
        } finally {
            stop()
            dashboardStopPid.delete()
        }
    }

    private fun seedDashboardStop(failedWrites: Int) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var dashboard: DashboardViewModel
            scenario.onActivity { dashboard = ViewModelProvider(it)[DashboardViewModel::class.java] }
            runBlocking {
                val running = config("dashboard-stop")
                startWithSavedRecovery(running)
                withTimeout(5_000) { dashboard.connectionState.first { it is ConnectionState.Connected } }
                val previous = DnsVpnServiceEvents.events.replayCache.lastOrNull()
                val fault = failRecoveryCommits(failedWrites)
                scenario.onActivity { dashboard.onConnectToggle() }
                val stopped = withTimeout(5_000) {
                    DnsVpnServiceEvents.events.first { it !== previous && it is DnsVpnServiceEvent.Stopped }
                } as DnsVpnServiceEvent.Stopped
                assertEquals(running, stopped.config)
                assertEquals(false, stopped.externalStop)
                assertEquals("The injected commits must fail", failedWrites, fault.failed.get())
                if (failedWrites == 2) {
                    assertEquals("Stop retries once", 2, fault.attempted.get())
                    assertNotNull("The service must report a persistence error", stopped.persistenceError)
                }
                // Assert the dashboard observes the actual service acknowledgement.
                val expected = stopped.persistenceError?.let { ConnectionState.Error(it) } ?: ConnectionState.Disconnected
                withTimeout(5_000) { dashboard.connectionState.first { it == expected } }
                val connectivity = context.getSystemService(ConnectivityManager::class.java)
                withTimeout(5_000) {
                    while (connectivity.allNetworks.any {
                        connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                    }) delay(50)
                }
                dashboardStopPid.writeText(Process.myPid().toString())
            }
        }
    }

    private suspend fun startWithSavedRecovery(running: DnsConnectionConfig) {
        assertNull("Start from a stopped VPN", recovery.load())
        val previous = DnsVpnServiceEvents.events.replayCache.lastOrNull()
        start(DnsVpnService.connectionIntent(context, running))
        withTimeout(5_000) {
            DnsVpnServiceEvents.events.first { it !== previous && it is DnsVpnServiceEvent.Established }
        }
        assertEquals(running, recovery.load())
    }

    private fun assertDashboardProcessChanged() {
        assertNotEquals("Restart the app after dashboard Stop", dashboardStopPid.readText().toInt(), Process.myPid())
    }

    private suspend fun requestSystemRestore(): DnsVpnServiceEvent {
        val previous = DnsVpnServiceEvents.events.replayCache.lastOrNull()
        start(Intent(context, DnsVpnService::class.java).setAction(VpnService.SERVICE_INTERFACE))
        return withTimeout(5_000) { DnsVpnServiceEvents.events.first { it !== previous } }
    }

    private class RecoveryWriteFault {
        val attempted = AtomicInteger()
        val failed = AtomicInteger()
    }

    private fun failRecoveryCommits(count: Int): RecoveryWriteFault {
        val fault = RecoveryWriteFault()
        val preferences = context.getSharedPreferences("vpn_recovery", Context.MODE_PRIVATE)
        val directory = File(context.applicationInfo.dataDir, "shared_prefs")
        check(directory.resolve("vpn_recovery.xml").isFile && !directory.resolve("vpn_recovery.xml.bak").exists())
        val mode = Os.stat(directory.path).st_mode and 0xfff
        val failingPreferences = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun clear(): SharedPreferences.Editor = apply { editor.clear() }
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                        apply { editor.putString(key, value) }

                    override fun commit(): Boolean {
                        if (fault.attempted.incrementAndGet() > count) return editor.commit()
                        // Prevent Android from renaming the old XML. The actual commit
                        // still updates SharedPreferences in memory before the disk failure.
                        Os.chmod(directory.path, mode and (S_IWUSR or S_IWGRP or S_IWOTH).inv())
                        return try {
                            editor.commit().also { if (!it) fault.failed.incrementAndGet() }
                        } finally {
                            Os.chmod(directory.path, mode)
                        }
                    }
                }
            }
        }
        instrumentation.runOnMainSync {
            val service = requireNotNull(ValidationComponentFactory.vpn.get())
            // Install the failed-write fixture into this framework-created debug service.
            DnsVpnService::class.java.getDeclaredField("recoveryStore\$delegate").apply {
                isAccessible = true
                set(service, lazyOf(VpnRecoveryStore(failingPreferences)))
            }
        }
        return fault
    }

    private fun writeRequests(beforeStop: Intent, afterStop: Intent) {
        // Keep the actual command extras across process death. Neither start is delivered here.
        DataOutputStream(requests.outputStream()).use { output ->
            output.writeInt(Process.myPid())
            for (intent in listOf(beforeStop, afterStop)) {
                val parcel = Parcel.obtain()
                try {
                    intent.writeToParcel(parcel, 0)
                    val bytes = parcel.marshall()
                    output.writeInt(bytes.size)
                    output.write(bytes)
                } finally {
                    parcel.recycle()
                }
            }
        }
    }

    @Test
    fun replayRequests() = runBlocking {
        val (beforeStop, afterStop) = DataInputStream(requests.inputStream()).use { input ->
            assertNotEquals("Restart the validation app process before replay", input.readInt(), Process.myPid())
            readIntent(input) to readIntent(input)
        }
        try {
            val rejected = replay(beforeStop)
            assertEquals("The pre-Stop retry must not establish a VPN", DnsVpnServiceEvent.Stopped(null), rejected)
            assertNull(recovery.load())

            val accepted = replay(afterStop)
            assertTrue("The post-Stop retry must establish the VPN: $accepted", accepted is DnsVpnServiceEvent.Established)
            assertEquals(config("after-stop"), (accepted as DnsVpnServiceEvent.Established).config)
            assertEquals(config("after-stop"), recovery.load())
        } finally {
            stop()
            requests.delete()
        }
    }

    private suspend fun replay(intent: Intent): DnsVpnServiceEvent {
        val previous = DnsVpnServiceEvents.events.replayCache.lastOrNull()
        start(intent)
        // The system probe is delivered after the replay. It either sees the
        // established configuration or produces Stopped while the VPN is idle.
        start(Intent(context, DnsVpnService::class.java).setAction(VpnService.SERVICE_INTERFACE))
        return withTimeout(5_000) { DnsVpnServiceEvents.events.first { it !== previous } }
    }

    private suspend fun stop() {
        val previous = DnsVpnServiceEvents.events.replayCache.lastOrNull()
        start(Intent(context, DnsVpnService::class.java).setAction(DnsVpnService.ACTION_DISCONNECT))
        withTimeout(5_000) {
            DnsVpnServiceEvents.events.first { it !== previous && it is DnsVpnServiceEvent.Stopped && it.externalStop }
        }
    }

    private fun start(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
    }

    private fun config(id: String) = DnsConnectionConfig(
        id, id, DnsProtocol.STANDARD, listOf("192.0.2.53"), connectionRequestId = id
    )

    private fun readIntent(input: DataInputStream): Intent {
        val bytes = ByteArray(input.readInt()).also(input::readFully)
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel).apply {
                setExtrasClassLoader(DnsConnectionConfig::class.java.classLoader)
            }
        } finally {
            parcel.recycle()
        }
    }
}
