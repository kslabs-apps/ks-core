package com.ks.utility.file.crypto

import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The operating system's secure store for the signed-in OS user (desktop): the macOS login
 * Keychain or Windows DPAPI. It keeps a small secret (a device master key) and gives back a
 * reference to keep on disk; the reference is never the secret itself.
 *
 * Android has no such store reachable from plain JVM code: use `AndroidKeystoreKeyWrapper`
 * (`com.ks:file-engine-android`), whose key never leaves the Keystore.
 */
interface OsSecretStore {
    /** Puts [value] away and returns the reference to keep on disk (never the value itself). */
    fun protect(value: ByteArray): String

    /** The value behind [reference]. */
    fun reveal(reference: String): ByteArray

    /** Removes what [reference] points to, if the store keeps anything (DPAPI keeps nothing). */
    fun forget(reference: String)

    companion object {
        /**
         * This computer's store. [service] names the app's Keychain entries (letters, digits, `.`,
         * `_`, `-`; for example the app's bundle ID). On other systems every call fails.
         */
        fun system(service: String, os: String = System.getProperty("os.name") ?: ""): OsSecretStore = when {
            os.startsWith("Mac") -> KeychainSecretStore(service)
            os.startsWith("Windows") -> DpapiSecretStore()
            else -> NoSecretStore
        }
    }
}

/** The store refused, is locked or is not there. The message never holds a secret. */
class SecretStoreException(message: String) : IOException(message)

/** A system without a store this library knows. */
object NoSecretStore : OsSecretStore {
    override fun protect(value: ByteArray): String = throw SecretStoreException("This system has no secure store")
    override fun reveal(reference: String): ByteArray = throw SecretStoreException("This system has no secure store")
    override fun forget(reference: String) = Unit
}

/** Runs a system tool with [input] on its standard input and returns its output; a secret is only ever in these two. */
fun interface SecretToolRunner {
    fun run(command: List<String>, input: String?): String

    companion object {
        /** A locked store may wait for the person at a dialog: not for ever. */
        private const val TIMEOUT_SECONDS = 20L

        val system: SecretToolRunner = SecretToolRunner { command, input ->
            val process = try {
                ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            } catch (_: IOException) {
                throw SecretStoreException("The system's tool could not be started")
            }
            // Read beside the wait, so a tool that fills the pipe cannot stall it.
            val output = CompletableFuture<String>()
            Thread { output.complete(runCatching { process.inputStream.readBytes().decodeToString() }.getOrDefault("")) }
                .apply { isDaemon = true }.start()
            try {
                runCatching { process.outputStream.use { stream -> input?.let { stream.write(it.toByteArray()) } } }
                if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) throw SecretStoreException("The secure store did not answer")
                if (process.exitValue() != 0) throw SecretStoreException("The secure store refused (${process.exitValue()})")
                output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
}

/**
 * The login Keychain through `/usr/bin/security`, one generic password per secret under
 * [service]. A new item's value goes to `security -i` on its standard input, never into a
 * process's arguments. The reference is the item's account name (a random UUID).
 */
class KeychainSecretStore(
    private val service: String,
    private val runner: SecretToolRunner = SecretToolRunner.system,
) : OsSecretStore {
    init {
        require(service.matches(Regex("[A-Za-z0-9._-]+"))) { "Not a service name: $service" }
    }

    override fun protect(value: ByteArray): String {
        val account = UUID.randomUUID().toString()
        val encoded = Base64.getEncoder().encodeToString(value)
        // security reads a command line of at most 4 KiB.
        if (encoded.length > MAX_VALUE) throw SecretStoreException("Too long for the Keychain tool")
        runner.run(listOf(TOOL, "-i"), "add-generic-password -a $account -s $service -l $service -w \"$encoded\"\n")
        return account
    }

    override fun reveal(reference: String): ByteArray {
        val encoded = runner.run(listOf(TOOL, "find-generic-password", "-a", account(reference), "-s", service, "-w"), null).trim()
        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: throw SecretStoreException("The Keychain gave no value")
    }

    override fun forget(reference: String) {
        runner.run(listOf(TOOL, "delete-generic-password", "-a", account(reference), "-s", service), null)
    }

    private fun account(reference: String): String =
        runCatching { UUID.fromString(reference).toString() }.getOrElse { throw SecretStoreException("Not a Keychain reference") }

    private companion object {
        const val TOOL = "/usr/bin/security"
        const val MAX_VALUE = 3000
    }
}

/**
 * Windows data protection (DPAPI, the current user) through Windows PowerShell, which every
 * supported Windows has. The value goes in and comes out on the process's pipes; its arguments
 * hold only the fixed script. The reference is the protected blob itself (Base64), which only
 * this Windows user can open.
 */
class DpapiSecretStore(private val runner: SecretToolRunner = SecretToolRunner.system) : OsSecretStore {
    override fun protect(value: ByteArray): String =
        call("Protect", Base64.getEncoder().encodeToString(value))

    override fun reveal(reference: String): ByteArray =
        runCatching { Base64.getDecoder().decode(call("Unprotect", reference)) }.getOrElse {
            throw it as? SecretStoreException ?: SecretStoreException("Windows gave no value")
        }

    override fun forget(reference: String) = Unit

    private fun call(operation: String, input: String): String {
        // No double quotes: the script is passed as one argument.
        val script = "\$ErrorActionPreference='Stop';" +
            // No module's command: PowerShell 7's module path, if inherited, cannot break it.
            "[void][Reflection.Assembly]::LoadWithPartialName('System.Security');" +
            "\$given=[Convert]::FromBase64String([Console]::In.ReadToEnd().Trim());" +
            "\$made=[Security.Cryptography.ProtectedData]::$operation(\$given,\$null,'CurrentUser');" +
            "[Console]::Out.Write([Convert]::ToBase64String(\$made))"
        val root = System.getenv("SystemRoot") ?: "C:\\Windows"
        val tool = "$root\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"
        return runner.run(listOf(tool, "-NoProfile", "-NonInteractive", "-Command", script), input).trim()
            .ifEmpty { throw SecretStoreException("Windows gave no value") }
    }
}
