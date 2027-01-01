package com.ks.utility.file.crypto

/**
 * Host OS secure key wrapping abstraction (implemented by Android Keystore, macOS Keychain,
 * or Windows DPAPI in host applications to wrap/unwrap per-file AES-256 keys).
 */
interface KeyWrapper {
    fun wrap(dataKey: ByteArray): ByteArray
    fun unwrap(wrappedKey: ByteArray): ByteArray
}
