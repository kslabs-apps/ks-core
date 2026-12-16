package com.ks.utility.playbackengine.net

import com.ks.utility.playbackengine.player.PlayerError
import com.ks.utility.playbackengine.player.ServerPin
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509TrustManager

/** The server's key or certificate is not accepted. */
class UntrustedServerException(message: String) : IOException(message)

/** The pin of [certificate]'s public key. */
fun serverPinOf(certificate: Certificate): ServerPin =
    ServerPin(MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded).joinToString("") { "%02x".format(it) })

/**
 * HTTPS to servers holding one of [pins] and to nothing else (specs/playback-contract.md). The key
 * is checked during the TLS handshake, before a request is sent, on every connection and every
 * redirect; the pin stands in for the certificate authority, host name and expiry checks. Each
 * instance has its own TLS context, so no connection or session is shared with other pins.
 */
class PinnedHttp(private val pins: Set<ServerPin>) {
    init {
        require(pins.isNotEmpty()) { "No pins" }
    }

    private val trust = object : X509TrustManager {
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            // Only the server's own (first) certificate counts: the handshake proves it holds that key.
            val leaf = chain?.firstOrNull() ?: throw CertificateException("No server certificate")
            if (serverPinOf(leaf) !in pins) throw CertificateException("The server's key is not pinned")
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?): Unit =
            throw CertificateException("Not a server")

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val socketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory

    /** Asked when the certificate does not name the host (a bare address): the pin decides. */
    private val hostnames = HostnameVerifier { _, session ->
        runCatching { serverPinOf(session.peerCertificates.first()) in pins }.getOrDefault(false)
    }

    /**
     * A GET of [url] with [headers], redirects followed. Returns the connection with its response
     * code read; the caller reads and closes it. Throws [UntrustedServerException] for plain
     * http or an unpinned key.
     */
    fun get(url: String, headers: Map<String, String> = emptyMap(), connectMs: Int = 8_000, readMs: Int = 8_000): HttpsURLConnection {
        var next = URL(url)
        repeat(MAX_REDIRECTS + 1) {
            if (!next.protocol.equals("https", ignoreCase = true)) throw UntrustedServerException("Pinned media must use https")
            val connection = next.openConnection() as HttpsURLConnection
            connection.sslSocketFactory = socketFactory
            connection.hostnameVerifier = hostnames
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectMs
            connection.readTimeout = readMs
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            val code = try {
                connection.responseCode
            } catch (e: IOException) {
                connection.disconnect()
                throw if (isUntrusted(e)) UntrustedServerException("The server's key is not pinned").also { it.initCause(e) } else e
            }
            if (code !in REDIRECTS) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            next = URL(next, location ?: throw IOException("Redirect without a location"))
        }
        throw IOException("Too many redirects")
    }

    private companion object {
        const val MAX_REDIRECTS = 5
        val REDIRECTS = setOf(HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP, HttpURLConnection.HTTP_SEE_OTHER, 307, 308)
    }
}

/** Whether [error] came from a server key or certificate that was not accepted. */
fun isUntrusted(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(10).any {
    it is UntrustedServerException || it is CertificateException || it is SSLPeerUnverifiedException ||
        // A handshake the other side broke off is a network failure; one we rejected carries the certificate error.
        (it is SSLHandshakeException && it.message.orEmpty().contains("cert", ignoreCase = true))
}

/**
 * Why a stream failed, asked of its server with a request for the first byte, for an engine that
 * does not say (libVLC). [played]: playback had begun.
 */
fun classifyStreamFailure(url: String, played: Boolean, timeoutMs: Int = 5_000): PlayerError {
    var connection: HttpURLConnection? = null
    return try {
        connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.setRequestProperty("Range", "bytes=0-0")
        when (connection.responseCode) {
            401, 403 -> PlayerError.Unauthorized
            in 200..299 -> if (played) PlayerError.Playback else PlayerError.Unsupported
            else -> if (played) PlayerError.Playback else PlayerError.CannotOpen
        }
    } catch (e: IOException) {
        if (isUntrusted(e) || (e is SSLException && e.cause is CertificateException)) PlayerError.Untrusted else PlayerError.Network
    } catch (e: RuntimeException) {
        // Not an address at all.
        PlayerError.CannotOpen
    } finally {
        connection?.disconnect()
    }
}
