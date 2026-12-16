package com.ks.utility.playbackengine.player

/**
 * A server key a host accepts for a stream (specs/playback-contract.md): the SHA-256 of the
 * certificate's public key (SubjectPublicKeyInfo), as hex. Colons, spaces and capitals are allowed.
 */
class ServerPin(sha256: String) {
    /** 64 lower-case hex digits. */
    val sha256: String = sha256.filterNot { it == ':' || it == ' ' }.lowercase()

    init {
        require(this.sha256.length == 64 && this.sha256.all { it in '0'..'9' || it in 'a'..'f' }) {
            "A server pin is a SHA-256: 64 hex digits"
        }
    }

    override fun equals(other: Any?) = other is ServerPin && other.sha256 == sha256
    override fun hashCode() = sha256.hashCode()
    override fun toString() = "ServerPin($sha256)"
}
