package com.vmcsoft.aerodns

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.VpnService
import android.os.Build
import android.os.Parcel
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.vmcsoft.aerodns.data.vpn.DnsVpnService
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvent
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvents
import com.vmcsoft.aerodns.data.vpn.VpnRecoveryStore
import com.vmcsoft.aerodns.domain.model.DnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import com.vmcsoft.aerodns.validation.ValidationComponentFactory
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On an owned emulator with VPN consent granted, run each method in a separate
 * instrumentation invocation with `-e vpnStartRetry true`. Run either seed method
 * and verify the validation app process has exited before running replayRequests.
 */
@RunWith(AndroidJUnit4::class)
class VpnStartRetryDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val recovery get() = VpnRecoveryStore(context)
    private val requests get() = context.filesDir.resolve("vpn-start-retry-fixture.bin")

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
        assertNull("Start from a stopped VPN", recovery.load())
        val running = config("active-at-stop")
        val previous = DnsVpnServiceEvents.events.replayCache.lastOrNull()
        start(DnsVpnService.connectionIntent(context, running))
        withTimeout(5_000) {
            DnsVpnServiceEvents.events.first { it !== previous && it is DnsVpnServiceEvent.Established }
        }
        assertEquals(running, recovery.load())
        val beforeStop = DnsVpnService.connectionIntent(context, config("before-stop"))
        val failed = failNextRecoveryCommit()
        stop()
        assertTrue("Stop must encounter the injected write failure", failed.get())
        val afterStop = DnsVpnService.connectionIntent(context, config("after-stop"))
        writeRequests(beforeStop, afterStop)
    }

    private fun failNextRecoveryCommit(): AtomicBoolean {
        val failed = AtomicBoolean()
        val preferences = context.getSharedPreferences("vpn_recovery", Context.MODE_PRIVATE)
        val failingPreferences = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun clear(): SharedPreferences.Editor = apply { editor.clear() }

                    override fun commit(): Boolean {
                        // The failed write leaves the previous record on disk. The next
                        // write uses normal SharedPreferences and survives a real restart.
                        if (failed.compareAndSet(false, true)) return false
                        return editor.commit()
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
        return failed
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
