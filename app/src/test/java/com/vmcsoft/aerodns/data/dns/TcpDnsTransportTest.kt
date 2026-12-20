package com.vmcsoft.aerodns.data.dns

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TcpDnsTransportTest {

    @Test
    fun `query protects a bound unconnected socket and stops on protection failure`() = runTest {
        val transport = TcpDnsTransport().apply {
            socketProtector = object : DnsSocketProtector {
                override fun protect(socket: java.net.DatagramSocket): Boolean = true
                override fun protect(socket: java.net.Socket): Boolean {
                    assertTrue(socket.isBound)
                    assertFalse(socket.isConnected)
                    return false
                }
            }
        }

        val result = transport.query(
            payload = byteArrayOf(1, 2, 3),
            upstreamAddress = "127.0.0.1",
            timeoutMs = 100
        )

        assertEquals(DnsTransportResult.Error("Failed to protect DNS TCP socket from VPN"), result)
    }
}
