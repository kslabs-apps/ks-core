package com.ks.utility.appupdate

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * A request for an update that tries every address of the server (KU-086). GitHub's download servers have four
 * addresses; Java's own client only ever takes the first, so one silent address stopped every update ("Connect
 * timed out") while a browser went on with the next. Android's client already tries them all and stays as it is.
 *
 * Only the address changes: the TLS connection, the certificate and the host name are checked as before.
 */
public fun openUpdateConnection(address: URI): HttpURLConnection {
    val connection = address.toURL().openConnection() as HttpURLConnection
    if (!android && connection is HttpsURLConnection) connection.sslSocketFactory = EveryAddress
    return connection
}

private val android = System.getProperty("java.vendor").orEmpty().contains("Android", ignoreCase = true)

/** Java's own TLS, over a connection to the first address that answers. */
internal object EveryAddress : SSLSocketFactory() {
    private val tls: SSLSocketFactory by lazy { HttpsURLConnection.getDefaultSSLSocketFactory() }

    /** Java connects this one, then puts TLS on it with the next function. */
    override fun createSocket(): Socket = FirstAnswering()

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket = tls.createSocket(s, host, port, autoClose)
    override fun createSocket(host: String, port: Int): Socket = tls.createSocket(host, port)
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = tls.createSocket(host, port, localHost, localPort)
    override fun createSocket(host: InetAddress, port: Int): Socket = tls.createSocket(host, port)
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = tls.createSocket(address, port, localAddress, localPort)
    override fun getDefaultCipherSuites(): Array<String> = tls.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = tls.supportedCipherSuites
}

/** Connects to the first address of the host that answers. */
internal class FirstAnswering(
    private val addresses: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val answers: (InetSocketAddress, Int) -> Unit = { to, wait -> Socket().use { it.connect(to, wait) } },
) : Socket() {
    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val to = endpoint as? InetSocketAddress ?: return super.connect(endpoint, timeout)
        val all = addresses(to.hostString)
        if (all.size < 2) return super.connect(to, timeout)
        // A socket that failed cannot connect again, so each address is tried with one of its own first.
        val wait = if (timeout in 1..EACH_MS) timeout else EACH_MS
        var last: IOException? = null
        for (address in all) {
            val one = InetSocketAddress(address, to.port)
            try {
                answers(one, wait)
                return super.connect(one, timeout)
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: SocketTimeoutException("Connect timed out")
    }

    private companion object {
        const val EACH_MS = 4_000
    }
}
