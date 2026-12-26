package com.ks.utility.crypto

import com.ks.utility.applock.Kdf
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue

class DesktopLockTest {
    private val dir = testDir()
    private val file = dir.resolve("lock.properties")
    private val ref = dir.resolve("device.ref")
    private val database = dir.resolve("data.db")
    private val store = FaultyStore()
    private var time = 1_000_000L

    private fun lock() = DesktopLock(file, store, ref, { !isMissing(database) }, Kdf.MIN_ITERATIONS, { time })
    private fun create(secret: String = "2468") = runBlocking { lock().create(SecretKind.PIN, secret.toCharArray()) }
    private fun unlock(secret: String = "2468") = runBlocking { lock().unlock(secret.toCharArray()) }
    private fun put(key: ByteArray) = RecordDatabase(database, AesGcmRecordCipher(key)).use { it.put("a", "op", "secret note".toByteArray()) }

    private fun change(edit: Properties.() -> Unit) {
        val record = Properties().apply { Files.newBufferedReader(file).use { load(it) } }
        record.edit()
        Files.newBufferedWriter(file).use { record.store(it, null) }
    }

    @Test
    fun theRightSecretGivesTheSameKeyAndTheDataComesBack() {
        val key = create()
        put(key)
        val open = assertIs<Unlock.Open>(unlock())
        assertContentEquals(key, open.dataKey)
        RecordDatabase(database, AesGcmRecordCipher(open.dataKey)).use {
            assertEquals("secret note", it.all().getValue("a").decodeToString())
        }
        assertEquals(SecretKind.PIN, lock().kind)
    }

    @Test
    fun aWrongSecretWaitsAfterFiveTries() {
        create()
        repeat(4) { assertEquals(Unlock.Wrong(0), unlock("1111")) }
        assertEquals(Unlock.Wrong(30_000), unlock("1111"))
        assertEquals(Unlock.Wait(30_000), unlock())
        time += 30_000
        assertIs<Unlock.Open>(unlock())
        assertEquals(Unlock.Wrong(0), unlock("1111")) // the count started again
    }

    @Test
    fun theFilesAloneDoNotOpenOnAnotherComputer() {
        create()
        store.items.replaceAll { _, key -> ByteArray(key.size) }
        assertIs<Unlock.Wrong>(unlock())
    }

    @Test
    fun shortSecretsAreRefused() {
        assertFalse(lock().accepts(SecretKind.PIN, "123".toCharArray()))
        assertFalse(lock().accepts(SecretKind.PATTERN, "123".toCharArray()))
        assertFalse(lock().accepts(SecretKind.PASSWORD, "12345".toCharArray()))
        assertNull(lock().kind)
        assertFalse(lock().isSetUp)
    }

    /** What the file has must stay what the version before this one can read. */
    @Test
    fun theLockFileHasTheSamePartsAsBefore() {
        create()
        val record = Properties().apply { Files.newBufferedReader(file).use { load(it) } }
        assertEquals(setOf("kind", "salt", "iterations", "key"), record.stringPropertyNames())
        assertEquals(16, Base64.getDecoder().decode(record.getProperty("salt")).size)
        assertEquals(60, Base64.getDecoder().decode(record.getProperty("key")).size)
        assertEquals(Kdf.MIN_ITERATIONS.toString(), record.getProperty("iterations"))
    }

    // ---- Faults ----

    @Test
    fun aLostKeyReferenceNeverLeadsToANewKey() {
        put(create())
        val kept = Files.readAllBytes(ref)
        val before = Files.readAllBytes(file)
        Files.delete(ref)
        assertEquals(Unlock.Unavailable, unlock())
        assertTrue(isMissing(ref))
        assertEquals(1, store.protects)
        // Not counted as a wrong try: the lock says what it said before.
        assertEquals(String(before).lines().drop(1).sorted(), Files.readString(file).lines().drop(1).sorted())
        Files.write(ref, kept)
        assertIs<Unlock.Open>(unlock())
    }

    @Test
    fun aStoreThatRefusesIsNotAWrongSecret() {
        create()
        repeat(4) { unlock("1111") }
        store.refuse = true
        repeat(3) { assertEquals(Unlock.Unavailable, unlock()) }
        store.refuse = false
        assertIs<Unlock.Open>(unlock())
        assertEquals(1, store.protects)
    }

    @Test
    fun aLostLockFileNeverLeadsToANewDataKeyWhileThereIsData() {
        put(create())
        Files.delete(file)
        assertFalse(lock().isSetUp)
        assertTrue(lock().isKeyLost)
        assertFailsWith<KeyMissingException> { create() }
        assertTrue(isMissing(file))
        assertEquals(1, store.protects)
        assertTrue(Files.size(database) > 0)
    }

    @Test
    fun aDamagedLockFileIsUnavailableAndStaysAsItIs() {
        create()
        assertFailsWith<IllegalStateException> { create() }
        for (damage in listOf<Properties.() -> Unit>(
            { setProperty("key", "AAAA") }, { remove("salt") }, { setProperty("iterations", "1") }, { setProperty("key", "not base64!") },
        )) {
            val good = Files.readAllBytes(file)
            change(damage)
            assertEquals(Unlock.Unavailable, unlock())
            assertFailsWith<IllegalStateException> { create() }
            Files.write(file, good)
        }
        Files.write(file, ByteArray(0))
        assertTrue(lock().isSetUp)
        assertEquals(Unlock.Unavailable, unlock())
        assertEquals(1, store.protects)
    }

    @Test
    fun aFolderThatCannotBeReadIsNotANewStart() {
        assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews() && System.getProperty("user.name") != "root")
        create()
        val open = Files.getPosixFilePermissions(dir)
        Files.setPosixFilePermissions(dir, emptySet())
        try {
            assertTrue(lock().isSetUp)
            assertEquals(Unlock.Unavailable, unlock())
            assertFailsWith<IOException> { create() }
        } finally {
            Files.setPosixFilePermissions(dir, open)
        }
        assertIs<Unlock.Open>(unlock())
        assertEquals(1, store.protects)
    }

    /** A try that cannot be written down is not made: otherwise a read-only file would give endless guesses. */
    @Test
    fun aTryThatCannotBeCountedIsNotMade() {
        assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews() && System.getProperty("user.name") != "root")
        create()
        val open = Files.getPosixFilePermissions(dir)
        Files.setPosixFilePermissions(dir, open.filterNot { it.name.endsWith("WRITE") }.toSet())
        try {
            assertEquals(Unlock.Unavailable, unlock())
        } finally {
            Files.setPosixFilePermissions(dir, open)
        }
        assertIs<Unlock.Open>(unlock())
    }

    /** Ended between the device key and the lock file: the next start uses the same device key. */
    @Test
    fun aStopBeforeTheLockFileGoesOnWithTheSameDeviceKey() {
        put(create())
        Files.delete(file)
        Files.delete(database)
        val reference = Files.readAllBytes(ref)
        val key = create("1357")
        assertContentEquals(reference, Files.readAllBytes(ref))
        assertEquals(1, store.protects)
        assertContentEquals(key, assertIs<Unlock.Open>(unlock("1357")).dataKey)
    }

    /** Ended during the check of a secret: the try stays counted, and the data still opens. */
    @Test
    fun aStopDuringAnUnlockLosesNothing() {
        val key = create()
        change { setProperty("failures", "1"); setProperty("failedAt", time.toString()) }
        Files.writeString(dir.resolve(".write-1.tmp"), "half")
        assertContentEquals(key, assertIs<Unlock.Open>(unlock()).dataKey)
    }

    @Test
    fun aFailedSetupLeavesNoLock() {
        store.refuse = true
        assertFailsWith<IOException> { create() }
        assertTrue(isMissing(file) && isMissing(ref))
        store.refuse = false
        create()
        assertIs<Unlock.Open>(unlock())
    }
}
