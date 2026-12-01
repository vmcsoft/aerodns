package com.vmcsoft.aerodns.data.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkMonitorTest {
    private val manager = mockk<ConnectivityManager>(relaxed = true)
    private val context = mockk<Context> {
        every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
    }
    private val callback = slot<ConnectivityManager.NetworkCallback>()
    private val wifi = mockk<Network>()
    private val mobile = mockk<Network>()

    @Before fun setup() {
        mockkStatic(Log::class)
        every { Log.d(any(), any()) } returns 0
        mockkConstructor(NetworkRequest.Builder::class)
        every { anyConstructed<NetworkRequest.Builder>().addCapability(any()) } answers { self as NetworkRequest.Builder }
        every { anyConstructed<NetworkRequest.Builder>().build() } returns mockk()
        every { manager.registerNetworkCallback(any<NetworkRequest>(), capture(callback)) } just Runs
        every { manager.allNetworks } returns emptyArray()
    }
    @After fun cleanup() {
        unmockkConstructor(NetworkRequest.Builder::class)
        unmockkStatic(Log::class)
    }

    private fun TestScope.observe(): MutableList<NetworkState> {
        val states = mutableListOf<NetworkState>()
        backgroundScope.launch { NetworkMonitor(context).networkState.collect { states += it } }
        runCurrent()
        return states
    }

    @Test fun `arrival and repeated capabilities produce one available state`() = runTest {
        val states = observe()
        callback.captured.onAvailable(wifi)
        repeat(8) { callback.captured.onCapabilitiesChanged(wifi, mockk()) }
        callback.captured.onAvailable(wifi)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(wifi))), states)
    }

    @Test fun `interleaved callbacks for two networks cannot replay either arrival`() = runTest {
        val states = observe()
        callback.captured.onAvailable(wifi)
        callback.captured.onAvailable(mobile)
        repeat(4) {
            callback.captured.onCapabilitiesChanged(wifi, mockk())
            callback.captured.onCapabilitiesChanged(mobile, mockk())
            callback.captured.onAvailable(wifi)
        }
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(wifi)),
            NetworkState.Available(setOf(wifi, mobile))), states)
    }

    @Test fun `losing one network reports the survivor and losing the last reports loss`() = runTest {
        val states = observe()
        callback.captured.onAvailable(wifi)
        callback.captured.onAvailable(mobile)
        callback.captured.onLost(wifi)
        callback.captured.onCapabilitiesChanged(wifi, mockk())
        callback.captured.onLost(wifi)
        callback.captured.onLost(mobile)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(wifi)),
            NetworkState.Available(setOf(wifi, mobile)), NetworkState.Available(setOf(mobile)), NetworkState.Lost), states)
    }

    @Test fun `same network regaining validation remains a new arrival`() = runTest {
        val states = observe()
        callback.captured.onAvailable(wifi)
        callback.captured.onLost(wifi)
        callback.captured.onAvailable(wifi)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(wifi)),
            NetworkState.Lost, NetworkState.Available(setOf(wifi))), states)
    }

    @Test fun `registration of several existing networks is a baseline and later changes are real`() = runTest {
        val validated = mockk<NetworkCapabilities> { every { hasCapability(any()) } returns true }
        every { manager.allNetworks } returns arrayOf(mobile, wifi)
        every { manager.getNetworkCapabilities(any()) } returns validated
        val states = observe()
        callback.captured.onAvailable(mobile)
        callback.captured.onAvailable(wifi)
        callback.captured.onLost(mobile)
        callback.captured.onAvailable(mobile)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile), initial = true),
            NetworkState.Available(setOf(mobile, wifi), initial = true), NetworkState.Available(setOf(wifi)),
            NetworkState.Available(setOf(wifi, mobile))), states)
    }

    private fun validated() = mockk<NetworkCapabilities> { every { hasCapability(any()) } returns true }

    @Test fun `a network lost before registration is a real arrival when it returns`() = runTest {
        every { manager.getNetworkCapabilities(any()) } returns validated()
        // Wi-Fi left between the snapshots, so its loss is never delivered.
        every { manager.allNetworks } returnsMany listOf(arrayOf(mobile, wifi), arrayOf(mobile), arrayOf(mobile, wifi))
        every { manager.registerNetworkCallback(any<NetworkRequest>(), capture(callback)) } answers {
            secondArg<ConnectivityManager.NetworkCallback>().onAvailable(mobile)
        }
        val states = observe()
        callback.captured.onAvailable(wifi)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile), initial = true),
            NetworkState.Available(setOf(mobile)), NetworkState.Available(setOf(mobile, wifi))), states)
    }

    @Test fun `a baseline network vanishing during registration reports its survivor once`() = runTest {
        every { manager.getNetworkCapabilities(any()) } returns validated()
        // Two baseline networks; only mobile is still reported after registration.
        every { manager.allNetworks } returnsMany listOf(arrayOf(mobile, wifi), arrayOf(mobile))
        every { manager.registerNetworkCallback(any<NetworkRequest>(), capture(callback)) } answers {
            secondArg<ConnectivityManager.NetworkCallback>().onAvailable(mobile)
        }
        val states = observe()
        // A repeated survivor replay and capability noise are not further changes.
        callback.captured.onAvailable(mobile)
        callback.captured.onCapabilitiesChanged(mobile, mockk())
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile), initial = true),
            NetworkState.Available(setOf(mobile))), states)
    }

    @Test fun `survivor replays after a vanished baseline produce one handover`() = runTest {
        val ethernet = mockk<Network>()
        every { manager.getNetworkCapabilities(any()) } returns validated()
        every { manager.allNetworks } returnsMany listOf(arrayOf(mobile, wifi, ethernet), arrayOf(mobile, ethernet))
        val states = observe()
        // Replays delivered after reconciliation: the first is the handover, the rest baseline.
        callback.captured.onAvailable(mobile)
        callback.captured.onAvailable(ethernet)
        callback.captured.onLost(mobile)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile)),
            NetworkState.Available(setOf(mobile, ethernet), initial = true),
            NetworkState.Available(setOf(ethernet))), states)
    }

    @Test fun `a sole baseline network vanishing leaves loss followed by a real arrival`() = runTest {
        every { manager.getNetworkCapabilities(any()) } returns validated()
        every { manager.allNetworks } returnsMany listOf(arrayOf(wifi), emptyArray<Network>())
        val states = observe()
        callback.captured.onAvailable(mobile)
        callback.captured.onAvailable(mobile)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile))), states)
    }

    @Test fun `a network first seen after registration began is a real arrival`() = runTest {
        every { manager.getNetworkCapabilities(any()) } returns validated()
        every { manager.allNetworks } returnsMany listOf(arrayOf(mobile), arrayOf(mobile, wifi))
        val states = observe()
        callback.captured.onAvailable(mobile)
        callback.captured.onAvailable(wifi)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile), initial = true),
            NetworkState.Available(setOf(mobile, wifi))), states)
    }

    @Test fun `a stale vanished pair causes no extra events and a later return still reconnects`() = runTest {
        every { manager.getNetworkCapabilities(any()) } returns validated()
        var reads = 0
        var current = arrayOf(mobile, wifi)
        every { manager.allNetworks } answers {
            reads++
            current.also { if (reads == 1) current = arrayOf(mobile) }
        }
        val states = observe()
        callback.captured.onAvailable(mobile)
        callback.captured.onAvailable(wifi)
        callback.captured.onLost(wifi)
        current = arrayOf(mobile, wifi)
        callback.captured.onAvailable(wifi)
        callback.captured.onLost(wifi)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile)),
            NetworkState.Available(setOf(mobile, wifi)), NetworkState.Available(setOf(mobile))), states)
        assertEquals(3, reads)
    }

    @Test fun `a stale vanished pair before survivor replays preserves one handover`() = runTest {
        val ethernet = mockk<Network>()
        every { manager.getNetworkCapabilities(any()) } returns validated()
        every { manager.allNetworks } returnsMany listOf(
            arrayOf(mobile, wifi, ethernet),
            arrayOf(mobile, ethernet),
            arrayOf(mobile, ethernet),
        )
        val states = observe()
        callback.captured.onAvailable(wifi)
        callback.captured.onLost(wifi)
        callback.captured.onAvailable(mobile)
        callback.captured.onAvailable(ethernet)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile)),
            NetworkState.Available(setOf(mobile, ethernet), initial = true)), states)
    }

    @Test fun `a fast return before a stale vanished pair reconciles without flapping`() = runTest {
        every { manager.getNetworkCapabilities(any()) } returns validated()
        var reads = 0
        var current = arrayOf(mobile, wifi)
        every { manager.allNetworks } answers {
            reads++
            current.also { if (reads == 1) current = arrayOf(mobile) }
        }
        val states = observe()
        callback.captured.onAvailable(mobile)
        current = arrayOf(mobile, wifi)
        callback.captured.onAvailable(wifi)
        callback.captured.onLost(wifi)
        callback.captured.onAvailable(wifi)
        current = arrayOf(mobile)
        callback.captured.onLost(wifi)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile)),
            NetworkState.Available(setOf(mobile, wifi)), NetworkState.Available(setOf(mobile))), states)
        assertEquals(4, reads)
    }

    @Test fun `a genuine return with no stale pair later reports loss with bounded reads`() = runTest {
        every { manager.getNetworkCapabilities(any()) } returns validated()
        var reads = 0
        var current = arrayOf(mobile, wifi)
        every { manager.allNetworks } answers {
            reads++
            current.also { if (reads == 1) current = arrayOf(mobile) }
        }
        every { manager.registerNetworkCallback(any<NetworkRequest>(), capture(callback)) } answers {
            secondArg<ConnectivityManager.NetworkCallback>().onAvailable(mobile)
        }
        val states = observe()
        current = arrayOf(mobile, wifi)
        callback.captured.onAvailable(wifi)
        current = arrayOf(mobile)
        callback.captured.onLost(wifi)
        current = arrayOf(mobile, wifi)
        callback.captured.onAvailable(wifi)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile), initial = true),
            NetworkState.Available(setOf(mobile)), NetworkState.Available(setOf(mobile, wifi)),
            NetworkState.Available(setOf(mobile)), NetworkState.Available(setOf(mobile, wifi))), states)
        assertEquals(4, reads)
    }

    @Test fun `an unvalidated vanished handle in allNetworks is still treated as stale`() = runTest {
        val unvalidated = mockk<NetworkCapabilities> {
            every { hasCapability(any()) } answers { firstArg<Int>() != NetworkCapabilities.NET_CAPABILITY_VALIDATED }
        }
        var wifiCaps = validated()
        every { manager.getNetworkCapabilities(mobile) } returns validated()
        every { manager.getNetworkCapabilities(wifi) } answers { wifiCaps }
        every { manager.allNetworks } answers { arrayOf(mobile, wifi) }
        every { manager.registerNetworkCallback(any<NetworkRequest>(), capture(callback)) } answers {
            secondArg<ConnectivityManager.NetworkCallback>().onAvailable(mobile)
            wifiCaps = unvalidated
        }
        val states = observe()
        callback.captured.onAvailable(wifi)
        callback.captured.onLost(wifi)
        wifiCaps = validated()
        callback.captured.onAvailable(wifi)
        runCurrent()
        assertEquals(listOf(NetworkState.Lost, NetworkState.Available(setOf(mobile), initial = true),
            NetworkState.Available(setOf(mobile)), NetworkState.Available(setOf(mobile, wifi))), states)
    }

    @Test fun `a failed snapshot after registration unregisters its callback`() = runTest {
        var snapshots = 0
        every { manager.allNetworks } answers {
            if (snapshots++ == 0) emptyArray<Network>() else throw SecurityException("snapshot refused")
        }
        val failure = async { runCatching { NetworkMonitor(context).networkState.collect() }.exceptionOrNull() }
        runCurrent()
        assertTrue(failure.await() is SecurityException)
        verify(exactly = 1) { manager.unregisterNetworkCallback(callback.captured) }
    }

    @Test fun `initial VPN default is not synthetic physical availability`() = runTest {
        every { manager.activeNetwork } returns mockk()
        val states = observe()
        assertEquals(listOf(NetworkState.Lost), states)
        verify(exactly = 0) { manager.activeNetwork }
        verify { anyConstructed<NetworkRequest.Builder>().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) }
    }

    @Test fun `cancelling collection unregisters its callback`() = runTest {
        val job = backgroundScope.launch { NetworkMonitor(context).networkState.collect() }
        runCurrent()
        job.cancel(); runCurrent()
        verify(exactly = 1) { manager.unregisterNetworkCallback(callback.captured) }
    }

    private fun capabilities(vpn: Boolean, internet: Boolean = true, validated: Boolean = true) = mockk<NetworkCapabilities> {
        every { hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns vpn
        every { hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns internet
        every { hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns validated
    }

    @Test fun `a validated VPN alone cannot make physical networking available`() {
        every { manager.activeNetwork } returns wifi
        every { manager.allNetworks } returns arrayOf(wifi)
        every { manager.getNetworkCapabilities(wifi) } returns capabilities(vpn = true)
        assertFalse(NetworkMonitor(context).isNetworkAvailable())
    }

    @Test fun `unvalidated non-internet and vanished networks do not allow reconnect`() {
        every { manager.allNetworks } returns arrayOf(wifi)
        for (caps in listOf(capabilities(false, validated = false), capabilities(false, internet = false), null)) {
            every { manager.getNetworkCapabilities(wifi) } returns caps
            assertFalse(NetworkMonitor(context).isNetworkAvailable())
        }
    }

    @Test fun `validated physical survivor allows reconnect even with a VPN default`() {
        every { manager.activeNetwork } returns wifi
        every { manager.allNetworks } returns arrayOf(wifi, mobile)
        every { manager.getNetworkCapabilities(wifi) } returns capabilities(vpn = true)
        every { manager.getNetworkCapabilities(mobile) } returns capabilities(vpn = false)
        assertTrue(NetworkMonitor(context).isNetworkAvailable())
    }
}
