package com.ks.utility.sync

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end JNI tests against the compiled `rust/ks-sync` shared library.
 * Runs whenever `libks_sync` is supplied via `-Dks.sync.native.path=<path>` or built at
 * `rust/ks-sync/target/(release|debug)/libks_sync.(dylib|so|dll)`.
 */
class KsSyncNativeTest {
    private fun ensureLoaded(): Boolean {
        val explicit = System.getProperty("ks.sync.native.path")
        if (!explicit.isNullOrBlank() && File(explicit).exists()) {
            KsSyncNative.load(explicit)
            return true
        }
        val candidates = listOf(
            "../../rust/ks-sync/target/debug/libks_sync.dylib",
            "../../rust/ks-sync/target/release/libks_sync.dylib",
            "../../rust/ks-sync/target/debug/libks_sync.so",
            "../../rust/ks-sync/target/release/libks_sync.so",
            "../../rust/ks-sync/target/debug/ks_sync.dll",
            "../../rust/ks-sync/target/release/ks_sync.dll",
        )
        val found = candidates.map(::File).firstOrNull(File::exists) ?: return false
        KsSyncNative.load(found.absolutePath)
        return true
    }

    @Test fun keysPinAndPrivateIpRoundTripThroughJni() {
        if (!ensureLoaded()) return
        val key = KsSyncNative.generateKey()
        try {
            val pub1 = KsSyncNative.publicKey(key)
            val pub2 = KsSyncNative.publicKey(key)
            assertEquals(32, pub1.size)
            assertContentEquals(pub1, pub2)
            assertEquals(32, KsSyncNative.keyFingerprint(pub1).size)
            val pin = KsSyncNative.newPin().toString(StandardCharsets.US_ASCII)
            assertTrue(SyncPin.isValid(pin), "invalid pin: $pin")
            assertTrue(KsSyncNative.isPrivateIp("127.0.0.1"))
            assertTrue(KsSyncNative.isPrivateIp("192.168.1.4"))
            assertFalse(KsSyncNative.isPrivateIp("8.8.8.8"))
        } finally {
            key.fill(0)
        }
    }

    @Test fun fullPairingAndFramedTls13LinkWorkOverJni() {
        if (!ensureLoaded()) return
        val serverKey = KsSyncNative.generateKey()
        val clientKey = KsSyncNative.generateKey()
        val rogueKey = KsSyncNative.generateKey()
        val pin = KsSyncNative.newPin()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val serverPub = KsSyncNative.publicKey(serverKey)
            val clientPub = KsSyncNative.publicKey(clientKey)
            val serverFp = KsSyncNative.keyFingerprint(serverPub)

            // 1. Pair with QR key fingerprint pinning (exact Hindi name verifies UTF-8 ByteArray marshaling).
            KsSyncNative.bindListener("127.0.0.1", 0).use { listener ->
                val port = listener.port
                val listenFuture = pool.submit<SyncListenResult> {
                    KsSyncNative.pairListen(listener, serverKey, "मैक", pin, 5_000)
                }
                val joined = KsSyncNative.pairJoin("127.0.0.1", port, clientKey, "Pixel", pin, serverFp, 5_000)
                try {
                    val listened = listenFuture.get()
                    assertContentEquals(clientPub, listened.peerKey)
                    assertEquals("Pixel", listened.peerName)
                    assertContentEquals(serverPub, joined.peerKey)
                    assertEquals("मैक", joined.peerName)
                    assertEquals(listened.signs, joined.signs)
                    assertContentEquals(listened.tokenHash, KsSyncNative.tokenHash(joined.token))
                } finally {
                    joined.wipeToken()
                }
            }

            // 2. Establish pinned TLS 1.3 link and exchange framed messages (including > 1 MiB multi-frame).
            KsSyncNative.bindListener("127.0.0.1", 0).use { listener ->
                val port = listener.port
                val acceptFuture = pool.submit<SyncSession> {
                    KsSyncNative.linkAccept(listener, serverKey, listOf(clientPub), 5_000)
                }
                KsSyncNative.linkConnect("127.0.0.1", port, clientKey, listOf(serverPub), 5_000).use { client ->
                    acceptFuture.get().use { server ->
                        assertContentEquals(serverPub, client.peerKey)
                        assertContentEquals(clientPub, server.peerKey)
                        assertContentEquals(server.binding, client.binding)

                        val small = "नमस्ते".toByteArray(StandardCharsets.UTF_8)
                        client.send(small)
                        assertContentEquals(small, server.receive())

                        val large = ByteArray((1 shl 20) + 1234) { (it * 31).toByte() }
                        val sendLarge = pool.submit { server.send(large) }
                        assertContentEquals(large, client.receive())
                        sendLarge.get()
                    }
                }
            }

            // 3. Unpinned rogue key is refused by the server (in TLS 1.3 the client hears AccessDenied on first read).
            KsSyncNative.bindListener("127.0.0.1", 0).use { listener ->
                val port = listener.port
                val acceptFuture = pool.submit<Result<SyncSession>> {
                    runCatching { KsSyncNative.linkAccept(listener, serverKey, listOf(clientPub), 3_000) }
                }
                KsSyncNative.linkConnect("127.0.0.1", port, rogueKey, listOf(serverPub), 3_000).use { rogue ->
                    runCatching { rogue.send(byteArrayOf(1)) }
                    assertFailsWith<IllegalStateException> { rogue.receive() }
                }
                assertTrue(acceptFuture.get().isFailure)
            }
        } finally {
            pool.shutdownNow()
            serverKey.fill(0)
            clientKey.fill(0)
            rogueKey.fill(0)
            pin.fill(0)
        }
    }
}
