package com.ks.utility.crypto

import com.ks.utility.file.crypto.DeviceMasterKey
import com.ks.utility.file.crypto.OsSecretStore
import com.ks.utility.file.crypto.SecretStoreException
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** An error is never "no key yet", and a stop between two steps loses nothing. */
class DeviceKeyFaultsTest {
    private val dir = testDir()
    private val ref = dir.resolve("keys/device.ref")
    private val store = FaultyStore()

    private fun leftovers(): List<Path> =
        if (Files.exists(ref.parent)) Files.list(ref.parent).use { it.toList() }.filter { it != ref } else emptyList()

    @Test
    fun openingNeverMakesAKey() {
        assertFailsWith<KeyMissingException> { DeviceMasterKey.openExisting(store, ref) }
        assertEquals(0, store.protects)
        assertFalse(Files.exists(ref))
    }

    @Test
    fun makingNeverReplacesAKey() {
        val key = DeviceMasterKey.createNew(store, ref)
        val before = Files.readAllBytes(ref)
        assertFailsWith<FileAlreadyExistsException> { DeviceMasterKey.createNew(store, ref) }
        assertContentEquals(before, Files.readAllBytes(ref))
        assertEquals(1, store.protects)
        assertContentEquals(key.encoded, DeviceMasterKey.openExisting(store, ref).encoded)
        assertEquals(emptyList(), leftovers())
    }

    @Test
    fun aStoreThatRefusesOrLostTheKeyNeverLeadsToANewOne() {
        val key = DeviceMasterKey.createNew(store, ref)
        val before = Files.readAllBytes(ref)
        store.refuse = true
        assertFailsWith<SecretStoreException> { DeviceMasterKey.loadOrCreate(store, ref) }
        assertFailsWith<SecretStoreException> { DeviceMasterKey.openExisting(store, ref) }
        store.refuse = false
        assertContentEquals(key.encoded, DeviceMasterKey.loadOrCreate(store, ref).encoded)
        store.items.clear()
        assertFailsWith<SecretStoreException> { DeviceMasterKey.loadOrCreate(store, ref) }
        assertEquals(1, store.protects)
        assertContentEquals(before, Files.readAllBytes(ref))
    }

    @Test
    fun anEmptyOrUnreadableReferenceIsAnError() {
        Files.createDirectories(ref.parent)
        for (empty in listOf("", " \n")) {
            Files.writeString(ref, empty)
            assertFailsWith<IOException> { DeviceMasterKey.loadOrCreate(store, ref) }
            assertFailsWith<IOException> { DeviceMasterKey.createNew(store, ref) }
        }
        Files.delete(ref)
        Files.createDirectory(ref) // there, but not a file that can be read
        assertFailsWith<IOException> { DeviceMasterKey.loadOrCreate(store, ref) }
        assertEquals(0, store.protects)
    }

    /** `Files.exists` answers "no" here, and the earlier code would have made a second key. */
    @Test
    fun aReferenceThatCannotBeLookedAtIsNotAMissingOne() {
        assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews() && System.getProperty("user.name") != "root")
        DeviceMasterKey.createNew(store, ref)
        val open = Files.getPosixFilePermissions(ref.parent)
        Files.setPosixFilePermissions(ref.parent, emptySet())
        try {
            assertFalse(Files.exists(ref))
            assertFailsWith<IOException> { isMissing(ref) }
            assertFailsWith<IOException> { DeviceMasterKey.loadOrCreate(store, ref) }
            assertFailsWith<IOException> { DeviceMasterKey.destroy(store, ref) }
        } finally {
            Files.setPosixFilePermissions(ref.parent, open)
        }
        assertEquals(1, store.protects)
        DeviceMasterKey.openExisting(store, ref)
    }

    @Test
    fun aLinkToNowhereIsNotAMissingReference() {
        assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews())
        Files.createDirectories(ref.parent)
        Files.createSymbolicLink(ref, dir.resolve("not-mounted/device.ref"))
        assertFailsWith<IOException> { DeviceMasterKey.loadOrCreate(store, ref) }
        assertEquals(0, store.protects)
        assertTrue(Files.exists(ref, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun theEntryIsTakenBackWhenTheReferenceCannotBeWritten() {
        // Windows notices this only when it writes, after the store was asked; the others before.
        Files.writeString(ref.parent, "a file where the folder should be")
        assertFailsWith<IOException> { DeviceMasterKey.createNew(store, ref) }
        assertTrue(store.items.isEmpty())

        // The reference appears while the key is being made (a second instance of the app): that one stays.
        Files.delete(ref.parent)
        val racing = object : OsSecretStore by store {
            override fun protect(value: ByteArray): String = store.protect(value).also {
                Files.createDirectories(ref.parent)
                Files.writeString(ref, "the other one")
            }
        }
        assertFailsWith<FileAlreadyExistsException> { DeviceMasterKey.createNew(racing, ref) }
        assertEquals("the other one", Files.readString(ref))
        assertTrue(store.items.isEmpty())
        assertEquals(emptyList(), leftovers())
    }

    @Test
    fun aStoreThatKeepsSomethingElseIsNoticed() {
        store.keepWrongly = true
        assertFailsWith<SecretStoreException> { DeviceMasterKey.createNew(store, ref) }
        assertTrue(isMissing(ref))
        assertTrue(store.items.isEmpty())
    }

    /** Ended after the store kept the key and before the reference is written: no data can exist yet, so starting again is right. */
    @Test
    fun aStopBeforeTheReferenceStartsAgain() {
        store.stopAfterProtect = Error("the app was ended")
        assertFailsWith<Error> { DeviceMasterKey.createNew(store, ref) }
        assertTrue(isMissing(ref))
        store.stopAfterProtect = null
        val key = DeviceMasterKey.loadOrCreate(store, ref)
        assertContentEquals(key.encoded, DeviceMasterKey.openExisting(store, ref).encoded)
        assertEquals(2, store.items.size) // the unused entry stays: harmless, and nothing guesses at deleting it
    }

    /** Ended while a file was being written: its half-written neighbour is ignored. */
    @Test
    fun aHalfWrittenFileIsNotTheReference() {
        Files.createDirectories(ref.parent)
        Files.writeString(ref.parent.resolve(".write-1.tmp"), "half")
        DeviceMasterKey.loadOrCreate(store, ref)
        DeviceMasterKey.openExisting(store, ref)
        assertEquals(1, store.protects)
    }

    @Test
    fun aFileIsReplacedOrCreatedAsAWhole() {
        val file = dir.resolve("a/file")
        createAtomically(file, "one".toByteArray())
        assertFailsWith<FileAlreadyExistsException> { createAtomically(file, "two".toByteArray()) }
        assertEquals("one", Files.readString(file))
        writeAtomically(file, "three".toByteArray())
        assertEquals("three", Files.readString(file))
        assertEquals(1, Files.list(file.parent).use { it.count() })
    }

    /** The real Keychain or DPAPI under a made-up name; opt in with KS_REAL_SECRET_STORE=1. Removes its entry. */
    @Test
    fun theRealStoreKeepsAndForgetsADeviceKey() {
        assumeTrue(System.getenv("KS_REAL_SECRET_STORE") == "1")
        val real = OsSecretStore.system("com.example.ks-utility-crypto-test")
        try {
            val key = DeviceMasterKey.createNew(real, ref)
            assertContentEquals(key.encoded, DeviceMasterKey.openExisting(real, ref).encoded)
        } finally {
            val reference = if (Files.exists(ref)) Files.readString(ref) else null
            DeviceMasterKey.destroy(real, ref)
            if (reference != null && System.getProperty("os.name").startsWith("Mac")) {
                assertFailsWith<SecretStoreException> { real.reveal(reference) }
            }
        }
    }
}
