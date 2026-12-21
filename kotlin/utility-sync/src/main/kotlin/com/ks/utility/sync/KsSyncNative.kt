package com.ks.utility.sync

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Coarse-grained JNI wrapper over `rust/ks-sync` (`libks_sync.dylib` / `.so` / `.dll`),
 * reusing Karya Code's reviewed J-PAKE (ristretto255) and raw Ed25519 TLS 1.3 (RFC 7250) core.
 *
 * Call [load] once with an explicit library path (or rely on `java.library.path` lookup for `"ks_sync"`).
 * Secrets ([ByteArray] private keys, PINs, pairing tokens) are passed as wipeable byte arrays instead
 * of immutable JVM [String]s; callers should zeroize them (`fill(0)`) after use.
 */
object KsSyncNative {
    @Volatile
    private var loaded = false

    /** Loads the native library from an explicit file path (e.g. extracted `.dylib`/`.so`/`.dll`). */
    fun load(path: String) {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.load(path)
                loaded = true
            }
        }
    }

    /** Loads `ks_sync` from the platform library path (`java.library.path` / Android `jniLibs`). */
    fun loadDefault() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("ks_sync")
                loaded = true
            }
        }
    }

    fun generateKey(): ByteArray = nativeGenerateKey()

    fun publicKey(pkcs8: ByteArray): ByteArray = nativePublicKey(pkcs8)

    fun keyFingerprint(pubKey32: ByteArray): ByteArray = nativeKeyFingerprint(pubKey32)

    fun newPin(): ByteArray = nativeNewPin()

    fun tokenHash(tokenUtf8: ByteArray): ByteArray = nativeTokenHash(tokenUtf8)

    fun isPrivateIp(ip: String): Boolean = nativeIsPrivateIp(ip.toByteArray(StandardCharsets.UTF_8))

    fun bindListener(host: String = "0.0.0.0", port: Int = 0): SyncListener {
        val handle = nativeListenerBind(host.toByteArray(StandardCharsets.UTF_8), port)
        return SyncListener(handle)
    }

    /** Runs the listener side of pairing for one incoming TLS 1.3 + J-PAKE session. */
    fun pairListen(
        listener: SyncListener,
        ownPkcs8: ByteArray,
        ownName: String,
        pinUtf8: ByteArray,
        timeoutMs: Int = 15_000,
    ): SyncListenResult {
        val packed = nativePairListen(
            listener.handle,
            ownPkcs8,
            ownName.toByteArray(StandardCharsets.UTF_8),
            pinUtf8,
            timeoutMs,
        )
        val buf = ByteBuffer.wrap(packed).order(ByteOrder.BIG_ENDIAN)
        val peerKey = ByteArray(32).also { buf.get(it) }
        val tokenHash = ByteArray(32).also { buf.get(it) }
        val signsLen = buf.short.toInt() and 0xffff
        val signs = ByteArray(signsLen).also { buf.get(it) }.toString(StandardCharsets.UTF_8)
        val nameLen = buf.short.toInt() and 0xffff
        val name = ByteArray(nameLen).also { buf.get(it) }.toString(StandardCharsets.UTF_8)
        packed.fill(0)
        return SyncListenResult(peerKey, name, tokenHash, signs)
    }

    /** Runs the joining side of pairing against [host]:[port], optionally pinning [pinnedFingerprint32] from a QR code. */
    fun pairJoin(
        host: String,
        port: Int,
        ownPkcs8: ByteArray,
        ownName: String,
        pinUtf8: ByteArray,
        pinnedFingerprint32: ByteArray? = null,
        timeoutMs: Int = 15_000,
    ): SyncJoinResult {
        val packed = nativePairJoin(
            host.toByteArray(StandardCharsets.UTF_8),
            port,
            ownPkcs8,
            ownName.toByteArray(StandardCharsets.UTF_8),
            pinUtf8,
            pinnedFingerprint32,
            timeoutMs,
        )
        val buf = ByteBuffer.wrap(packed).order(ByteOrder.BIG_ENDIAN)
        val peerKey = ByteArray(32).also { buf.get(it) }
        val token = ByteArray(64).also { buf.get(it) }
        val signsLen = buf.short.toInt() and 0xffff
        val signs = ByteArray(signsLen).also { buf.get(it) }.toString(StandardCharsets.UTF_8)
        val nameLen = buf.short.toInt() and 0xffff
        val name = ByteArray(nameLen).also { buf.get(it) }.toString(StandardCharsets.UTF_8)
        packed.fill(0)
        return SyncJoinResult(peerKey, name, token, signs)
    }

    /** Accepts one pinned RFC 7250 TLS 1.3 link connection allowing only [allowedPeerKeys]. */
    fun linkAccept(
        listener: SyncListener,
        ownPkcs8: ByteArray,
        allowedPeerKeys: List<ByteArray>,
        timeoutMs: Int = 10_000,
    ): SyncSession {
        val handle = nativeLinkAccept(listener.handle, ownPkcs8, flattenKeys(allowedPeerKeys), timeoutMs)
        return SyncSession(handle)
    }

    /** Connects to [host]:[port] with a pinned RFC 7250 TLS 1.3 link handshake. */
    fun linkConnect(
        host: String,
        port: Int,
        ownPkcs8: ByteArray,
        allowedPeerKeys: List<ByteArray>,
        timeoutMs: Int = 10_000,
    ): SyncSession {
        val handle = nativeLinkConnect(
            host.toByteArray(StandardCharsets.UTF_8),
            port,
            ownPkcs8,
            flattenKeys(allowedPeerKeys),
            timeoutMs,
        )
        return SyncSession(handle)
    }

    private fun flattenKeys(keys: List<ByteArray>): ByteArray {
        require(keys.isNotEmpty() && keys.all { it.size == 32 }) { "expected non-empty list of 32-byte Ed25519 keys" }
        val flat = ByteArray(keys.size * 32)
        keys.forEachIndexed { idx, key -> key.copyInto(flat, idx * 32) }
        return flat
    }

    internal fun listenerPort(handle: Long): Int = nativeListenerPort(handle)
    internal fun listenerClose(handle: Long) = nativeListenerClose(handle)
    internal fun linkPeerKey(handle: Long): ByteArray = nativeLinkPeerKey(handle)
    internal fun linkBinding(handle: Long): ByteArray = nativeLinkBinding(handle)
    internal fun linkSend(handle: Long, data: ByteArray) = nativeLinkSend(handle, data)
    internal fun linkReceive(handle: Long, maxBytes: Int): ByteArray = nativeLinkReceive(handle, maxBytes)
    internal fun linkClose(handle: Long) = nativeLinkClose(handle)

    @JvmStatic private external fun nativeGenerateKey(): ByteArray
    @JvmStatic private external fun nativePublicKey(pkcs8: ByteArray): ByteArray
    @JvmStatic private external fun nativeKeyFingerprint(pubKey: ByteArray): ByteArray
    @JvmStatic private external fun nativeNewPin(): ByteArray
    @JvmStatic private external fun nativeTokenHash(tokenUtf8: ByteArray): ByteArray
    @JvmStatic private external fun nativeIsPrivateIp(ipUtf8: ByteArray): Boolean
    @JvmStatic private external fun nativeListenerBind(hostUtf8: ByteArray, port: Int): Long
    @JvmStatic private external fun nativeListenerPort(handle: Long): Int
    @JvmStatic private external fun nativeListenerClose(handle: Long)
    @JvmStatic private external fun nativePairListen(
        listenerHandle: Long,
        ownPkcs8: ByteArray,
        ownNameUtf8: ByteArray,
        pinUtf8: ByteArray,
        timeoutMs: Int,
    ): ByteArray
    @JvmStatic private external fun nativePairJoin(
        hostUtf8: ByteArray,
        port: Int,
        ownPkcs8: ByteArray,
        ownNameUtf8: ByteArray,
        pinUtf8: ByteArray,
        pinnedFingerprint: ByteArray?,
        timeoutMs: Int,
    ): ByteArray
    @JvmStatic private external fun nativeLinkAccept(
        listenerHandle: Long,
        ownPkcs8: ByteArray,
        allowedKeysFlat: ByteArray,
        timeoutMs: Int,
    ): Long
    @JvmStatic private external fun nativeLinkConnect(
        hostUtf8: ByteArray,
        port: Int,
        ownPkcs8: ByteArray,
        allowedKeysFlat: ByteArray,
        timeoutMs: Int,
    ): Long
    @JvmStatic private external fun nativeLinkPeerKey(sessionHandle: Long): ByteArray
    @JvmStatic private external fun nativeLinkBinding(sessionHandle: Long): ByteArray
    @JvmStatic private external fun nativeLinkSend(sessionHandle: Long, data: ByteArray)
    @JvmStatic private external fun nativeLinkReceive(sessionHandle: Long, maxBytes: Int): ByteArray
    @JvmStatic private external fun nativeLinkClose(sessionHandle: Long)
}

/** Opaque native TCP listener handle. */
class SyncListener internal constructor(internal var handle: Long) : Closeable {
    val port: Int get() = KsSyncNative.listenerPort(handle)

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            KsSyncNative.listenerClose(h)
        }
    }
}

/** Opaque native TLS 1.3 link session handle. */
class SyncSession internal constructor(internal var handle: Long) : Closeable {
    val peerKey: ByteArray get() = KsSyncNative.linkPeerKey(handle)
    val binding: ByteArray get() = KsSyncNative.linkBinding(handle)

    fun send(payload: ByteArray) = KsSyncNative.linkSend(handle, payload)

    fun receive(maxBytes: Int = 8 shl 20): ByteArray = KsSyncNative.linkReceive(handle, maxBytes)

    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            KsSyncNative.linkClose(h)
        }
    }
}

/** Outcome on the listener side of pairing. */
class SyncListenResult(
    val peerKey: ByteArray,
    val peerName: String,
    val tokenHash: ByteArray,
    val signs: String,
)

/** Outcome on the joining side of pairing. Call [wipeToken] once persisted. */
class SyncJoinResult(
    val peerKey: ByteArray,
    val peerName: String,
    val token: ByteArray,
    val signs: String,
) {
    fun wipeToken() = token.fill(0)
}
