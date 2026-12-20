package com.vmcsoft.aerodns.data.dns

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer

class UdpDnsTransportTest {

    @Test
    fun `receives complete small and padded EDNS replies with TC clear`() = runBlocking {
        val loopback = InetAddress.getByName("127.0.0.1")
        val question = DnsWireMessage.buildAQuery(42, "udp.test").apply { this[11] = 1 } // ARCOUNT
        val opt = byteArrayOf(0, 0, 41, 0x10, 0, 0, 0, 0, 0) // OPT, UDP size 4096
        val query = question + opt + byteArrayOf(0, 0)
        val header = question.copyOf().apply {
            this[2] = 0x81.toByte() // response, TC clear
            this[3] = 0x80.toByte()
            this[7] = 1 // ANCOUNT
        }
        val answer = byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 192.toByte(), 0, 2, 42)
        val prefix = header + answer + opt
        DatagramSocket(0, loopback).use { server ->
            server.soTimeout = 3000
            val transport = UdpDnsTransport(server.localPort)
            for (size in listOf(prefix.size + 6, 512, 513, 1200, 4096)) {
                val padding = size - prefix.size - 6
                val reply = ByteBuffer.allocate(size).put(prefix)
                    .putShort((padding + 4).toShort()) // OPT data length
                    .putShort(12) // EDNS Padding
                    .putShort(padding.toShort()).array()
                launch(Dispatchers.IO) {
                    val request = DatagramPacket(ByteArray(512), 512)
                    server.receive(request)
                    assertArrayEquals(query, request.data.copyOf(request.length))
                    server.send(DatagramPacket(reply, reply.size, request.socketAddress))
                }
                val result = transport.query(query, loopback.hostAddress, 3000)
                assertTrue("$size bytes: $result", result is DnsTransportResult.Success)
                assertArrayEquals("$size bytes", reply, (result as DnsTransportResult.Success).payload)
            }
        }
    }

    @Test
    fun `query returns error when socket protection fails`() = runTest {
        val transport = UdpDnsTransport().apply {
            socketProtector = object : DnsSocketProtector {
                override fun protect(socket: java.net.DatagramSocket): Boolean = false
                override fun protect(socket: java.net.Socket): Boolean = true
            }
        }

        val result = transport.query(
            payload = byteArrayOf(1, 2, 3),
            upstreamAddress = "127.0.0.1",
            timeoutMs = 100
        )

        assertTrue(result is DnsTransportResult.Error)
    }
}
