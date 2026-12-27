package com.ks.utility.appupdate

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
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
            val socket = FirstAnswering({ listOf(silent, home) }) { to, _ ->
                tried += to.address
                if (to.address == silent) throw SocketTimeoutException("Connect timed out")
            }
            socket.use {
                it.connect(InetSocketAddress.createUnresolved("downloads.example", server.localPort), 15_000)
                assertEquals(home, it.inetAddress)
            }
            assertEquals(listOf(silent, home), tried)
        }
    }

    @Test
    fun `when no address answers the last error is said`() {
        val waits = mutableListOf<Int>()
        val socket = FirstAnswering({ listOf(silent, home) }) { _, wait -> waits += wait; throw SocketTimeoutException("Connect timed out") }
        assertFailsWith<SocketTimeoutException> { socket.use { it.connect(InetSocketAddress.createUnresolved("downloads.example", 443), 15_000) } }
        assertEquals(2, waits.size)
        assertTrue(waits.all { it in 1..5_000 }, "one address may not use up the whole wait: $waits")
    }

    @Test
    fun `every update request goes this way, with Java's own TLS`() {
        val c = openUpdateConnection(URI("https://example.com/a.dmg")) as HttpsURLConnection
        assertSame(EveryAddress, c.sslSocketFactory)
        assertSame(HttpsURLConnection.getDefaultHostnameVerifier(), c.hostnameVerifier)
    }
}
