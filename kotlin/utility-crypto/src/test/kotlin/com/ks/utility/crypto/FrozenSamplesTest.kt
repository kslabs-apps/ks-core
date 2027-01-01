package com.ks.utility.crypto

import com.ks.utility.applock.Kdf
import com.ks.utility.applock.SecretVerifier
import com.ks.utility.file.crypto.DeviceMasterKey
import com.ks.utility.file.crypto.DpapiSecretStore
import com.ks.utility.file.crypto.KeychainSecretStore
import com.ks.utility.file.crypto.MasterKeyWrapper
import com.ks.utility.file.crypto.SecretToolRunner
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Opens files written by the code as it was before it moved here (ks-core 7721cee and Kavach Vault 2224fb0),
 * with made-up keys. When one of these fails, data on somebody's computer no longer opens: never change a
 * sample, and never make them again. A new format gets a new sample beside the old ones.
 */
class FrozenSamplesTest {
    private val samples = Path.of(checkNotNull(javaClass.getResource("/samples/SHA256SUMS")).toURI()).parent
    private val service = "com.example.sample"
    private val master = ByteArray(32) { (it * 3 + 1).toByte() }
    private val fileKey = ByteArray(32) { (200 - it).toByte() }
    private val hindi = "made-up pass \u0939\u093f\u0928\u094d\u0926\u0940"

    private fun bytes(name: String): ByteArray = Files.readAllBytes(samples.resolve(name))
    private fun text(name: String): String = bytes(name).decodeToString()

    @Test
    fun theSamplesAreTheFilesOfThatDay() {
        val listed = text("SHA256SUMS").trim().lines().associate { it.substring(66) to it.substring(0, 64) }
        val there = Files.walk(samples).use { all -> all.filter { Files.isRegularFile(it) }.toList() }
            .map { samples.relativize(it).joinToString("/") } - "SHA256SUMS"
        assertEquals(listed.keys.sorted(), there.sorted())
        for ((name, sum) in listed) assertEquals(sum, hex(MessageDigest.getInstance("SHA-256").digest(bytes(name))), name)
    }

    @Test
    fun wrappedKeysOpen() {
        val key = SecretKeySpec(master, "AES")
        assertContentEquals(fileKey, MasterKeyWrapper(key).unwrap(bytes("wrapped-key/no-context.bin")))
        val bound = MasterKeyWrapper(key, "$service:profile-1".toByteArray())
        assertContentEquals(fileKey, bound.unwrap(bytes("wrapped-key/with-context.bin")))
        assertFailsWith<GeneralSecurityException> { bound.unwrap(bytes("wrapped-key/no-context.bin")) }
    }

    @Test
    fun sealedBytesOpen() {
        assertEquals("made-up sealed text", Seal.open(master, "sample-purpose", bytes("seal/sealed.bin")).decodeToString())
        assertEquals("made-up record", AesGcmRecordCipher(master).open("sample-id", bytes("seal/record.bin")).decodeToString())
        assertFailsWith<GeneralSecurityException> { Seal.open(master, "another", bytes("seal/sealed.bin")) }
        assertFailsWith<GeneralSecurityException> { Seal.open(master, "sample-purpose", ByteArray(5)) }
    }

    @Test
    fun aStoredVerifierStillChecks() = runBlocking {
        assertTrue(SecretVerifier.verify("2580".toCharArray(), bytes("verifier/pin.bin")))
        assertFalse(SecretVerifier.verify("2581".toCharArray(), bytes("verifier/pin.bin")))
    }

    @Test
    fun aSecretStillGivesTheSameKey() = runBlocking {
        val salt = ByteArray(16) { (it + 40).toByte() }
        val (least, normal) = text("kdf/derived.txt").trim().lines().map { it.substringAfter(' ') }
        assertEquals(least, hex(Kdf.derive("2580".toCharArray(), salt, 210_000)))
        assertEquals(normal, hex(Kdf.derive(hindi.toCharArray(), salt, 600_000)))
    }

    @Test
    fun theDeviceMasterKeyOpens() {
        val dir = copyOf("device-master-key")
        val store = KeychainSecretStore(service, SampleKeychain(text("device-master-key/keychain-item.txt")))
        val expected = text("device-master-key/key.txt").trim()
        assertEquals(expected, hex(DeviceMasterKey.openExisting(store, dir.resolve("master.ref")).encoded))
        assertEquals(expected, hex(DeviceMasterKey.loadOrCreate(store, dir.resolve("master.ref")).encoded))
        assertUnchanged("device-master-key", dir, "master.ref")
    }

    @Test
    fun aDesktopLockWithAPinOpens() = lockOpens("desktop-pin", SecretKind.PIN, "2468")

    @Test
    fun aDesktopLockWithAPasswordOpens() = lockOpens("desktop-password", SecretKind.PASSWORD, hindi)

    /** This one was saved after five wrong tries. */
    @Test
    fun aDesktopLockWithAPatternOpensAfterItsWait() {
        val dir = copyOf("desktop-pattern")
        runBlocking {
            assertEquals(Unlock.Wait(30_000), lock("desktop-pattern", dir) { 1_000_000L }.unlock("1235789".toCharArray()))
        }
        lockOpens("desktop-pattern", SecretKind.PATTERN, "1235789", failures = 5)
    }

    private fun lockOpens(sample: String, kind: SecretKind, secret: String, failures: Int = 0) = runBlocking<Unit> {
        val dir = copyOf(sample)
        val lock = lock(sample, dir) { 2_000_000L }
        assertTrue(lock.isSetUp)
        assertEquals(kind, lock.kind)
        val wrong = assertIs<Unlock.Wrong>(lock(sample, copyOf(sample)) { 2_000_000L }.unlock("9999999".toCharArray()))
        assertEquals(DesktopLock.delayAfter(failures + 1), wrong.waitMillis)

        val open = assertIs<Unlock.Open>(lock.unlock(secret.toCharArray()))
        assertEquals(text("$sample/data-key.txt").trim(), hex(open.dataKey))
        assertUnchanged(sample, dir, "device.ref")
        // Unlocking writes the lock file again, with the same content but for the count of wrong tries.
        assertEquals(properties(samples.resolve("$sample/lock.properties")) - "failures" - "failedAt", properties(dir.resolve("lock.properties")))

        RecordDatabase(dir.resolve("data.db"), AesGcmRecordCipher(open.dataKey)).use { db ->
            assertEquals(
                mapOf("record-1" to "made-up first, changed", "record-2" to "made-up \u0939\u093f\u0928\u094d\u0926\u0940"),
                db.all().mapValues { it.value.decodeToString() },
            )
            // The changes of that day are still known, and a new one goes in beside them.
            assertFalse(db.put("record-1", "op-1", "again".toByteArray()))
            assertTrue(db.put("record-4", "op-6", "new".toByteArray()))
        }
    }

    /** The item's service, account, label and Base64 value on a Mac, and the script on Windows. */
    @Test
    fun theStoresAreAskedInTheSameWords() {
        val calls = mutableListOf<String>()
        val value = Base64.getEncoder().encodeToString(master)
        val keychain = KeychainSecretStore(service, SecretToolRunner { command, input ->
            calls += "command: " + command.joinToString(" | ") + "\ninput: " + (input?.trimEnd('\n') ?: "none")
            if (command[1] == "-i") "" else "$value\n"
        })
        val account = keychain.protect(master)
        assertContentEquals(master, keychain.reveal(account))
        keychain.forget(account)
        assertEquals(text("tool-calls/keychain.txt"), calls.joinToString("\n").replace(account, "ACCOUNT") + "\n")

        calls.clear()
        // Without the program's path, which has the Windows folder of the computer in it.
        val dpapi = DpapiSecretStore(SecretToolRunner { command, input ->
            calls += "command: " + command.drop(1).joinToString(" | ") + "\ninput: $input"
            input!!
        })
        assertContentEquals(master, dpapi.reveal(dpapi.protect(master)))
        assertEquals(text("tool-calls/dpapi.txt"), calls.joinToString("\n") + "\n")
    }

    private fun lock(sample: String, dir: Path, now: () -> Long) = DesktopLock(
        dir.resolve("lock.properties"),
        KeychainSecretStore(service, SampleKeychain(text("$sample/keychain-item.txt"))),
        dir.resolve("device.ref"),
        dataExists = { !isMissing(dir.resolve("data.db")) },
        now = now,
    )

    private fun copyOf(sample: String): Path = testDir().also { to ->
        Files.list(samples.resolve(sample)).use { files -> files.forEach { Files.copy(it, to.resolve(it.fileName.toString())) } }
    }

    private fun assertUnchanged(sample: String, dir: Path, name: String) =
        assertContentEquals(bytes("$sample/$name"), Files.readAllBytes(dir.resolve(name)))

    private fun properties(file: Path): Map<String, String> =
        Properties().apply { Files.newBufferedReader(file).use { load(it) } }.entries.associate { "${it.key}" to "${it.value}" }
}
