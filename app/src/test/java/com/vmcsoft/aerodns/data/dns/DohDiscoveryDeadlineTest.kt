package com.vmcsoft.aerodns.data.dns

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.vmcsoft.aerodns.data.vpn.packet.TunDnsPacketHandler
import com.vmcsoft.aerodns.data.vpn.packet.TunDnsPacketLoop
import com.vmcsoft.aerodns.domain.model.DnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DohDiscoveryDeadlineTest {
    private val context = mockk<Context>()
    private val manager = mockk<ConnectivityManager>()
    private val wifi = mockk<Network>()
    private val mobile = mockk<Network>()
    private val httpStarts = ConcurrentLinkedQueue<DohEndpoint>()
    private val ip = InetAddress.getByName("192.0.2.53")
    private val url = "https://slow.example/dns-query"
    private val release = CountDownLatch(1)
    private val transport = newTransport()

    init {
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
        every { manager.activeNetwork } returns wifi
        every { manager.getNetworkCapabilities(any()) } returns caps
        every { caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns false
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private fun newTransport() = DohDnsTransport(DohEndpointResolver(context)).apply {
        callFactoryBuilder = { endpoint, _, _ ->
            httpStarts.add(endpoint)
            throw IOException("Reached HTTP boundary")
        }
    }

    private fun blockLookups(count: Int): CountDownLatch {
        val entered = CountDownLatch(count)
        every { wifi.getAllByName(any()) } answers {
            entered.countDown()
            check(release.await(16, TimeUnit.SECONDS))
            arrayOf(ip)
        }
        return entered
    }

    @Test fun `repeated packet deadlines share one lookup and a new network can still connect`() = runBlocking {
        exercisePacketLoop(cancel = false)
    }

    @Test fun `interface replacement does not wait for the old network`() = runBlocking {
        exercisePacketLoop(cancel = true)
    }

    private suspend fun exercisePacketLoop(cancel: Boolean) = coroutineScope {
        val entered = blockLookups(1)
        val workers = TunDnsPacketLoop.WORKER_COUNT
        val handler = mockk<TunDnsPacketHandler>()
        val config = DnsConnectionConfig("slow", "Slow", DnsProtocol.DOH, emptyList(), dohUrl = url)
        val output = ByteArrayOutputStream()
        try {
            repeat(if (cancel) 1 else 3) {
                val started = CountDownLatch(workers)
                coEvery { handler.handlePacket(any(), config, any()) } coAnswers {
                    started.countDown()
                    transport.query(firstArg(), url, emptyList(), 5000)
                    byteArrayOf(1)
                }
                val loop = launch(Dispatchers.IO) {
                    // One byte per read; isolate worker ownership from DNS packet parsing.
                    TunDnsPacketLoop(handler).run(ByteArrayInputStream(ByteArray(workers)), output,
                        config, mtu = 1, timeoutMs = if (cancel) 5000 else 1500)
                }
                assertTrue(started.await(4, TimeUnit.SECONDS))
                assertTrue(entered.await(4, TimeUnit.SECONDS))
                if (cancel) loop.cancel()
                withTimeout(3000) { loop.join() }
                assertEquals(0, output.size())
            }
            verify(exactly = 1) { wifi.getAllByName("slow.example") }
            assertTrue(httpStarts.isEmpty())
            every { manager.activeNetwork } returns mobile
            every { mobile.getAllByName("slow.example") } returns arrayOf(ip)
            withTimeout(2000) { newTransport().query(byteArrayOf(2), url, emptyList(), 1500) }
            assertSame(mobile, httpStarts.single().network)
        } finally {
            release.countDown()
        }
    }

    @Test fun `cancellation just before DNS returns prevents stale HTTP`() = runBlocking {
        val cancelled = Job()
        every { wifi.getAllByName(any()) } answers {
            cancelled.cancel()
            arrayOf(ip)
        }
        val query = launch(cancelled) { transport.query(byteArrayOf(1), url, emptyList(), 5000) }
        withTimeout(3000) { query.join() }
        assertTrue(query.isCancelled)
        assertTrue(httpStarts.isEmpty())
    }

    @Test fun `distinct abandoned lookups stay bounded across transports and bootstrap still works`() = runBlocking {
        val entered = blockLookups(8)
        val queries = List(8) { index ->
            async(Dispatchers.IO) { transport.query(byteArrayOf(1), "https://h$index.example/", emptyList(), 2000) }
        }
        try {
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            val results = withTimeout(3500) { queries.awaitAll() }
            assertTrue(results.all { it == DnsTransportResult.Timeout })
            val replacement = newTransport()
            withTimeout(2000) {
                List(32) { async { replacement.query(byteArrayOf(2), url, emptyList(), 5000) } }
                    .awaitAll().forEach { assertEquals(DnsTransportResult.Error("DoH endpoint discovery busy"), it) }
                replacement.query(byteArrayOf(3), url, emptyList(), 5000, customBootstrapIp = "192.0.2.53")
            }
            verify(exactly = 8) { wifi.getAllByName(any()) }
            assertNull(httpStarts.single().network)
        } finally {
            release.countDown()
        }
        // Wait for actual admission after release, not a sleep or a mock's return latch.
        withTimeout(3000) {
            while (transport.query(byteArrayOf(4), url, emptyList(), 1500) ==
                DnsTransportResult.Error("DoH endpoint discovery busy")) yield()
        }
        assertSame(wifi, httpStarts.last().network)
    }

    @Test fun `failed lookup is not cached and does not cancel future discovery`() = runBlocking {
        every { wifi.getAllByName(any()) } throws UnknownHostException("offline") andThen arrayOf(ip)
        assertTrue(transport.query(byteArrayOf(1), url, emptyList(), 2000) is DnsTransportResult.Error)
        assertTrue(httpStarts.isEmpty())
        transport.query(byteArrayOf(2), url, emptyList(), 2000)
        assertSame(wifi, httpStarts.single().network)
    }
}
