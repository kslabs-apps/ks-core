package com.ks.utility.crypto

import com.ks.utility.file.crypto.OsSecretStore
import com.ks.utility.file.crypto.SecretStoreException
import com.ks.utility.file.crypto.SecretToolRunner
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Test folders are under java.io.tmpdir, which the build sets to the temp folder's `aiDevTest`. */
fun testDir(): Path = Files.createTempDirectory("crypto")

/** An in-memory Keychain that can fail in every way the real one can. Tests never touch the real one. */
class FaultyStore : OsSecretStore {
    val items = linkedMapOf<String, ByteArray>()
    var protects = 0
    var refuse = false
    var keepWrongly = false

    /** Thrown after the item is stored: the app is ended between two steps. */
    var stopAfterProtect: Throwable? = null

    override fun protect(value: ByteArray): String {
        protects++
        if (refuse) throw SecretStoreException("locked")
        val id = UUID.randomUUID().toString()
        items[id] = if (keepWrongly) ByteArray(value.size) else value.copyOf()
        stopAfterProtect?.let { throw it }
        return id
    }

    override fun reveal(reference: String): ByteArray {
        if (refuse) throw SecretStoreException("locked")
        return items[reference]?.copyOf() ?: throw SecretStoreException("gone")
    }

    override fun forget(reference: String) {
        if (refuse) throw SecretStoreException("locked")
        items.remove(reference)
    }
}

/** `/usr/bin/security` with one item in it, as a sample recorded it. */
class SampleKeychain(private val item: String) : SecretToolRunner {
    override fun run(command: List<String>, input: String?): String {
        check(command[1] == "find-generic-password") { "Opening a sample must not write to the store: $command" }
        return item
    }
}

fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
