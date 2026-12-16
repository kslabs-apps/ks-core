package com.ks.utility.file

/**
 * How much plaintext [FileEngine.readEncryptedDocument] may hold in memory for an encrypted
 * document it reads whole (DOCX, XLSX and unrecognised types). The decrypted container and the
 * decompressed parts read from it each stay within this limit, so the read peaks at about twice
 * the limit plus the parsed document. Plain text, Markdown and CSV are streamed and keep
 * `DocumentReadOptions.maxBytes`.
 *
 * Android phones and Google TV get the smaller limit because their app heaps are small; desktop
 * and server JVMs get the larger one (AST-046, KU-062).
 */
object EncryptedDocumentLimits {
    /** Desktop and server JVMs (Windows, macOS, Linux): 100 MiB. */
    const val DESKTOP_MAX_IN_MEMORY_BYTES: Long = 100L * 1024 * 1024

    /** Android phones and Google TV (the Android runtime): 32 MiB. */
    const val ANDROID_MAX_IN_MEMORY_BYTES: Long = 32L * 1024 * 1024

    /** The limit for the runtime this code runs on. */
    val defaultMaxInMemoryBytes: Long =
        forRuntime(System.getProperty("java.vm.name"), System.getProperty("java.vendor"))

    /** The Android runtime (ART) reports the VM name `Dalvik` and the vendor `The Android Project`. */
    internal fun forRuntime(vmName: String?, vendor: String?): Long {
        val android = vmName.equals("Dalvik", ignoreCase = true) ||
            vendor?.contains("Android", ignoreCase = true) == true
        return if (android) ANDROID_MAX_IN_MEMORY_BYTES else DESKTOP_MAX_IN_MEMORY_BYTES
    }
}
