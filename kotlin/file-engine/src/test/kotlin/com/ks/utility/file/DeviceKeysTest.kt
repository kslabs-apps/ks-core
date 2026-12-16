package com.ks.utility.file

import com.ks.utility.file.crypto.ChunkedAesGcm
import com.ks.utility.file.crypto.DeviceMasterKey
import com.ks.utility.file.crypto.DpapiSecretStore
import com.ks.utility.file.crypto.KeychainSecretStore
import com.ks.utility.file.crypto.MasterKeyWrapper
import com.ks.utility.file.crypto.NoSecretStore
import com.ks.utility.file.crypto.OsSecretStore
import com.ks.utility.file.crypto.SecretStoreException
import com.ks.utility.file.crypto.SecretToolRunner
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DeviceKeysTest {
    @TempDir
    lateinit var dir: Path

    /** An in-memory stand-in for the Keychain: the reference is a random ID, the value stays here. */
    private class MemoryStore : OsSecretStore {
        val items = mutableMapOf<String, ByteArray>()
        override fun protect(value: ByteArray): String = UUID.randomUUID().toString().also { items[it] = value.copyOf() }
        override fun reveal(reference: String): ByteArray = items[reference]?.copyOf() ?: throw SecretStoreException("gone")
        override fun forget(reference: String) {
            items.remove(reference)
        }
    }

    @Test
    fun aFileKeyWrappedByTheMasterKeyUnwrapsOnlyWithItAndItsContext() {
        val master = ChunkedAesGcm.generateKey()
        val wrapper = MasterKeyWrapper(master, "app:profile-1".toByteArray())
        val fileKey = ChunkedAesGcm.generateKey()
        val wrapped = assertIs<FileResult.Success<ByteArray>>(ChunkedAesGcm.wrapKey(fileKey, wrapper)).value
        assertEquals(61, wrapped.size)
        assertFalse(wrapped.toList().windowed(32).any { it.toByteArray().contentEquals(fileKey.encoded) })
        // Two wraps of one key differ (fresh nonce each time).
        assertFalse(wrapped.contentEquals(wrapper.wrap(fileKey.encoded)))

        val back = assertIs<FileResult.Success<javax.crypto.SecretKey>>(ChunkedAesGcm.unwrapKey(wrapped, wrapper)).value
        assertContentEquals(fileKey.encoded, back.encoded)

        fun fails(w: MasterKeyWrapper, bytes: ByteArray) =
            assertEquals(CryptoErrorReason.KEY_WRAP_FAILED, assertIs<FileEngineError.CryptoError>(assertIs<FileResult.Failure>(ChunkedAesGcm.unwrapKey(bytes, w)).error).reason)
        fails(MasterKeyWrapper(ChunkedAesGcm.generateKey(), "app:profile-1".toByteArray()), wrapped)
        fails(MasterKeyWrapper(master, "app:profile-2".toByteArray()), wrapped)
        fails(wrapper, wrapped.copyOf().also { it[20] = (it[20] + 1).toByte() })
        fails(wrapper, wrapped.copyOf(10))
    }

    @Test
    fun theDeviceMasterKeyIsMadeOnceKeptInTheStoreAndNeverInTheFile() {
        val store = MemoryStore()
        val ref = dir.resolve("keys/master.ref")
        val first = DeviceMasterKey.loadOrCreate(store, ref)
        val again = DeviceMasterKey.loadOrCreate(store, ref)
        assertContentEquals(first.encoded, again.encoded)
        assertEquals(1, store.items.size)
        val onDisk = Files.readAllBytes(ref)
        assertFalse(String(onDisk).contains(Base64.getEncoder().encodeToString(first.encoded)))
        assertFalse(onDisk.toList().windowed(32).any { it.toByteArray().contentEquals(first.encoded) })

        // Files written under it open again after a restart (a new wrapper from the reloaded key).
        val fileKey = ChunkedAesGcm.generateKey()
        val wrapped = MasterKeyWrapper(first).wrap(fileKey.encoded)
        assertContentEquals(fileKey.encoded, MasterKeyWrapper(again).unwrap(wrapped))

        // Destroying it forgets the store's item: the wrapped keys are useless from then on.
        DeviceMasterKey.destroy(store, ref)
        assertTrue(store.items.isEmpty())
        assertFalse(Files.exists(ref))
        val fresh = DeviceMasterKey.loadOrCreate(store, ref)
        assertNotEquals(first.encoded.toList(), fresh.encoded.toList())
        assertFailsWith<javax.crypto.AEADBadTagException> { MasterKeyWrapper(fresh).unwrap(wrapped) }
    }

    @Test
    fun anUnreadableStoreNeverMakesASecondKey() {
        val store = MemoryStore()
        val ref = dir.resolve("master.ref")
        DeviceMasterKey.loadOrCreate(store, ref)
        store.items.clear() // the Keychain item was removed or the store is locked
        assertFailsWith<SecretStoreException> { DeviceMasterKey.loadOrCreate(store, ref) }
        assertTrue(store.items.isEmpty())
        assertFailsWith<SecretStoreException> { DeviceMasterKey.loadOrCreate(NoSecretStore, dir.resolve("other.ref")) }
        assertFalse(Files.exists(dir.resolve("other.ref")))
    }

    @Test
    fun theSecretGoesOnlyThroughTheToolsPipesNeverItsArguments() {
        val calls = mutableListOf<Pair<List<String>, String?>>()
        val secret = ByteArray(32) { it.toByte() }
        val encoded = Base64.getEncoder().encodeToString(secret)
        val keychain = KeychainSecretStore("com.example.app", SecretToolRunner { cmd, input ->
            calls += cmd to input
            if (cmd.contains("find-generic-password")) encoded + "\n" else ""
        })
        val ref = keychain.protect(secret)
        assertContentEquals(secret, keychain.reveal(ref))
        keychain.forget(ref)
        assertTrue(calls.all { (cmd, _) -> cmd.none { it.contains(encoded) } })
        assertTrue(calls[0].second!!.contains(encoded))
        assertFailsWith<SecretStoreException> { keychain.reveal("not-a-uuid; rm -rf") }
        assertFailsWith<IllegalArgumentException> { KeychainSecretStore("bad name") }

        val dpapiCalls = mutableListOf<Pair<List<String>, String?>>()
        val dpapi = DpapiSecretStore(SecretToolRunner { cmd, input -> dpapiCalls += cmd to input; input!! })
        val blob = dpapi.protect(secret)
        assertContentEquals(secret, dpapi.reveal(blob))
        assertTrue(dpapiCalls.all { (cmd, _) -> cmd.none { it.contains(encoded) } && cmd.none { it.contains('"') } })
    }

    @Test
    fun theSystemStoreFollowsTheOs() {
        assertIs<KeychainSecretStore>(OsSecretStore.system("com.example.app", "Mac OS X"))
        assertIs<DpapiSecretStore>(OsSecretStore.system("com.example.app", "Windows 11"))
        assertSame(NoSecretStore, OsSecretStore.system("com.example.app", "Linux"))
    }

    /** The real Keychain or DPAPI, on the machine running the tests; opt in with KS_REAL_SECRET_STORE=1. */
    @Test
    fun theRealStoreKeepsAndForgetsAMasterKey() {
        assumeTrue(System.getenv("KS_REAL_SECRET_STORE") == "1")
        val store = OsSecretStore.system("com.ks.utility.file-engine-test")
        val ref = dir.resolve("master.ref")
        val key = DeviceMasterKey.loadOrCreate(store, ref)
        assertContentEquals(key.encoded, DeviceMasterKey.loadOrCreate(store, ref).encoded)
        val reference = Files.readString(ref).trim()
        DeviceMasterKey.destroy(store, ref)
        if (store is KeychainSecretStore) assertFailsWith<SecretStoreException> { store.reveal(reference) }
    }
}
