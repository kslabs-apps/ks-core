package com.ks.utility.appupdate

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EveryAddressTest {
    private val silent = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
    private val home = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    // issue: KU-086
    @Test
    fun `a silent first address does not stop the update`() {
        ServerSocket(0, 1, home).use { server ->
            val tried = mutableListOf<InetAddress>()
            val socket = FirstAnswering({ listOf(silent, home) }) { to, wait ->
                tried += to.address
                if (to.address == silent) throw SocketTimeoutException("Connect timed out")
                Socket().apply { connect(to, wait) }
            }
            socket.use {
                it.connect(InetSocketAddress.createUnresolved("downloads.example", server.localPort), 15_000)
                assertEquals(home, it.inetAddress)
            }
            assertEquals(listOf(silent, home), tried)
        }
    }

    @Test
    fun `a healthy host gets a single TCP connection with no probe`() {
        val accepts = AtomicInteger()
        ServerSocket(0, 8, home).use { server ->
            val acceptor = Thread {
                while (!server.isClosed) {
                    runCatching { server.accept().use { accepts.incrementAndGet() } }
                }
            }.apply { isDaemon = true; start() }
            val other = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 2))
            val socket = FirstAnswering({ listOf(home, other) })
            socket.use {
                it.connect(InetSocketAddress.createUnresolved("downloads.example", server.localPort), 15_000)
                assertEquals(home, it.inetAddress)
                assertSame(socket.connectedSocket(), it.connectedSocket())
            }
            server.close()
            acceptor.join(2_000)
            assertEquals(1, accepts.get(), "healthy host must not be connected twice")
        }
    }

    @Test
    fun `when no address answers the last error is said`() {
        val waits = mutableListOf<Int>()
        val socket = FirstAnswering({ listOf(silent, home) }) { _, wait ->
            waits += wait
            throw SocketTimeoutException("Connect timed out")
        }
        assertFailsWith<SocketTimeoutException> { socket.use { it.connect(InetSocketAddress.createUnresolved("downloads.example", 443), 15_000) } }
        assertEquals(2, waits.size)
        assertTrue(waits.all { it in 1..5_000 }, "one address may not use up the whole wait: $waits")
    }

    @Test
    fun `every update request goes this way, with Java's own TLS`() {
        val previous = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
        })
        try {
            val c = openUpdateConnection(URI("https://example.com/a.dmg")) as HttpsURLConnection
            assertSame(EveryAddress, c.sslSocketFactory)
            assertSame(HttpsURLConnection.getDefaultHostnameVerifier(), c.hostnameVerifier)
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun `openUpdateConnection honors ProxySelector default`() {
        val previous = ProxySelector.getDefault()
        val seen = mutableListOf<URI>()
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 18080))
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> {
                seen += uri
                return listOf(proxy)
            }
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
        })
        try {
            val uri = URI("https://example.com/a.dmg")
            val c = openUpdateConnection(uri) as HttpsURLConnection
            assertEquals(listOf(uri), seen)
            assertTrue(c.usingProxy(), "connection must honor the configured proxy")
            assertEquals("true", System.getProperty("java.net.useSystemProxies"))
        } finally {
            ProxySelector.setDefault(previous)
        }
    }
}
