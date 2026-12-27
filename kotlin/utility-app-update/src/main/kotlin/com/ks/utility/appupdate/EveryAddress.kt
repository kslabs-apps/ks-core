package com.ks.utility.appupdate

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * A request for an update that honors the JVM's [ProxySelector.getDefault] (enabling
 * `java.net.useSystemProxies=true` on desktop JVMs when unset, so OS proxies apply if set before
 * `DefaultProxySelector` initializes) and, for direct HTTPS connections on desktop JVMs, tries
 * every address of the server (KU-086). GitHub's download servers have four addresses; Java's own
 * client only ever takes the first, so one silent address stopped every update ("Connect timed
 * out") while a browser went on with the next. Android's client already tries them all and stays
 * as it is.
 *
 * Only the address changes: the TLS connection, the certificate and the host name are checked as before.
 */
public fun openUpdateConnection(address: URI): HttpURLConnection {
    systemProxiesEnabled
    val proxy = runCatching { ProxySelector.getDefault()?.select(address)?.firstOrNull() }.getOrNull() ?: Proxy.NO_PROXY
    val connection = address.toURL().openConnection(proxy) as HttpURLConnection
    if (!android && connection is HttpsURLConnection && proxy.type() == Proxy.Type.DIRECT) {
        connection.sslSocketFactory = EveryAddress
    }
    return connection
}

private val android = System.getProperty("java.vendor").orEmpty().contains("Android", ignoreCase = true)

private val systemProxiesEnabled: Unit by lazy {
    if (!android && System.getProperty("java.net.useSystemProxies") == null) {
        runCatching { System.setProperty("java.net.useSystemProxies", "true") }
    }
}

/** Java's own TLS, over a connection to the first address that answers. */
internal object EveryAddress : SSLSocketFactory() {
    private val tls: SSLSocketFactory by lazy { HttpsURLConnection.getDefaultSSLSocketFactory() }

    /** Java connects this one, then puts TLS on it with the next function. */
    override fun createSocket(): Socket = FirstAnswering()

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        val target = (s as? FirstAnswering)?.connectedSocket() ?: s
        return tls.createSocket(target, host, port, autoClose)
    }

    override fun createSocket(host: String, port: Int): Socket = tls.createSocket(host, port)
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = tls.createSocket(host, port, localHost, localPort)
    override fun createSocket(host: InetAddress, port: Int): Socket = tls.createSocket(host, port)
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = tls.createSocket(address, port, localAddress, localPort)
    override fun getDefaultCipherSuites(): Array<String> = tls.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = tls.supportedCipherSuites
}

/**
 * Connects to the first address of the host that answers, keeping that socket directly instead of
 * probing and opening a second TCP connection.
 */
internal class FirstAnswering(
    private val addresses: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val dial: (InetSocketAddress, Int) -> Socket = ::dialSocket,
) : Socket() {
    @Volatile private var chosen: Socket? = null
    @Volatile private var closed = false

    private var pendingSoTimeout: Int? = null
    private var pendingTcpNoDelay: Boolean? = null
    private var pendingKeepAlive: Boolean? = null
    private var pendingReceiveBufferSize: Int? = null
    private var pendingSendBufferSize: Int? = null
    private var pendingReuseAddress: Boolean? = null
    private var pendingOobInline: Boolean? = null
    private var pendingTrafficClass: Int? = null
    private var pendingSoLinger: Pair<Boolean, Int>? = null

    fun connectedSocket(): Socket? = chosen

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val to = endpoint as? InetSocketAddress ?: return super.connect(endpoint, timeout)
        val all = addresses(to.hostString)
        if (all.size < 2) {
            return super.connect(if (all.size == 1) InetSocketAddress(all[0], to.port) else to, timeout)
        }
        val wait = if (timeout in 1..EACH_MS) timeout else EACH_MS
        var last: IOException? = null
        for (address in all) {
            if (closed) throw SocketException("Socket closed")
            val one = InetSocketAddress(address, to.port)
            try {
                val socket = dial(one, wait)
                applyPendingOptions(socket)
                if (closed) {
                    runCatching { socket.close() }
                    throw SocketException("Socket closed")
                }
                chosen = socket
                return
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: SocketTimeoutException("Connect timed out")
    }

    private fun applyPendingOptions(socket: Socket) {
        pendingSoTimeout?.let { socket.soTimeout = it }
        pendingTcpNoDelay?.let { socket.tcpNoDelay = it }
        pendingKeepAlive?.let { socket.keepAlive = it }
        pendingReceiveBufferSize?.let { socket.receiveBufferSize = it }
        pendingSendBufferSize?.let { socket.sendBufferSize = it }
        pendingReuseAddress?.let { socket.reuseAddress = it }
        pendingOobInline?.let { socket.oobInline = it }
        pendingTrafficClass?.let { socket.trafficClass = it }
        pendingSoLinger?.let { (on, linger) -> socket.setSoLinger(on, linger) }
    }

    override fun getInputStream(): InputStream = chosen?.getInputStream() ?: super.getInputStream()
    override fun getOutputStream(): OutputStream = chosen?.getOutputStream() ?: super.getOutputStream()
    override fun getInetAddress(): InetAddress? = chosen?.inetAddress ?: super.getInetAddress()
    override fun getLocalAddress(): InetAddress = chosen?.localAddress ?: super.getLocalAddress()
    override fun getPort(): Int = chosen?.port ?: super.getPort()
    override fun getLocalPort(): Int = chosen?.localPort ?: super.getLocalPort()
    override fun getRemoteSocketAddress(): SocketAddress? = chosen?.remoteSocketAddress ?: super.getRemoteSocketAddress()
    override fun getLocalSocketAddress(): SocketAddress? = chosen?.localSocketAddress ?: super.getLocalSocketAddress()
    override fun isConnected(): Boolean = chosen?.isConnected ?: super.isConnected()
    override fun isBound(): Boolean = chosen?.isBound ?: super.isBound()
    override fun isClosed(): Boolean = closed || (chosen?.isClosed ?: super.isClosed())
    override fun isInputShutdown(): Boolean = chosen?.isInputShutdown ?: super.isInputShutdown()
    override fun isOutputShutdown(): Boolean = chosen?.isOutputShutdown ?: super.isOutputShutdown()
    override fun shutdownInput() { chosen?.shutdownInput() ?: super.shutdownInput() }
    override fun shutdownOutput() { chosen?.shutdownOutput() ?: super.shutdownOutput() }

    override fun setSoTimeout(timeout: Int) {
        pendingSoTimeout = timeout
        chosen?.soTimeout = timeout
        super.setSoTimeout(timeout)
    }

    override fun getSoTimeout(): Int = chosen?.soTimeout ?: pendingSoTimeout ?: super.getSoTimeout()

    override fun setTcpNoDelay(on: Boolean) {
        pendingTcpNoDelay = on
        chosen?.tcpNoDelay = on
        super.setTcpNoDelay(on)
    }

    override fun getTcpNoDelay(): Boolean = chosen?.tcpNoDelay ?: pendingTcpNoDelay ?: super.getTcpNoDelay()

    override fun setKeepAlive(on: Boolean) {
        pendingKeepAlive = on
        chosen?.keepAlive = on
        super.setKeepAlive(on)
    }

    override fun getKeepAlive(): Boolean = chosen?.keepAlive ?: pendingKeepAlive ?: super.getKeepAlive()

    override fun setReceiveBufferSize(size: Int) {
        pendingReceiveBufferSize = size
        chosen?.receiveBufferSize = size
        super.setReceiveBufferSize(size)
    }

    override fun getReceiveBufferSize(): Int = chosen?.receiveBufferSize ?: pendingReceiveBufferSize ?: super.getReceiveBufferSize()

    override fun setSendBufferSize(size: Int) {
        pendingSendBufferSize = size
        chosen?.sendBufferSize = size
        super.setSendBufferSize(size)
    }

    override fun getSendBufferSize(): Int = chosen?.sendBufferSize ?: pendingSendBufferSize ?: super.getSendBufferSize()

    override fun setReuseAddress(on: Boolean) {
        pendingReuseAddress = on
        chosen?.reuseAddress = on
        super.setReuseAddress(on)
    }

    override fun getReuseAddress(): Boolean = chosen?.reuseAddress ?: pendingReuseAddress ?: super.getReuseAddress()

    override fun setOOBInline(on: Boolean) {
        pendingOobInline = on
        chosen?.oobInline = on
        super.setOOBInline(on)
    }

    override fun getOOBInline(): Boolean = chosen?.oobInline ?: pendingOobInline ?: super.getOOBInline()

    override fun setTrafficClass(tc: Int) {
        pendingTrafficClass = tc
        chosen?.trafficClass = tc
        super.setTrafficClass(tc)
    }

    override fun getTrafficClass(): Int = chosen?.trafficClass ?: pendingTrafficClass ?: super.getTrafficClass()

    override fun setSoLinger(on: Boolean, linger: Int) {
        pendingSoLinger = on to linger
        chosen?.setSoLinger(on, linger)
        super.setSoLinger(on, linger)
    }

    override fun getSoLinger(): Int = chosen?.soLinger ?: pendingSoLinger?.let { (on, l) -> if (on) l else -1 } ?: super.getSoLinger()

    override fun close() {
        closed = true
        var first: IOException? = null
        try {
            chosen?.close()
        } catch (e: IOException) {
            first = e
        }
        try {
            super.close()
        } catch (e: IOException) {
            if (first == null) first = e
        }
        if (first != null) throw first
    }

    private companion object {
        const val EACH_MS = 4_000

        fun dialSocket(to: InetSocketAddress, wait: Int): Socket {
            val socket = Socket()
            try {
                socket.connect(to, wait)
                return socket
            } catch (e: IOException) {
                runCatching { socket.close() }
                throw e
            }
        }
    }
}
