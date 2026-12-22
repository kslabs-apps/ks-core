package com.ks.utility.sync

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64

/**
 * The parts of ks-sync pairing that need no network and no new cryptography (specs/sync.md): the PIN, the
 * rules for its tries, and the text of the QR code. The J-PAKE run and the pinned TLS link come with the
 * dependencies the owner approves; they take the PIN and spend tries through [PairingGuard].
 */
object SyncPin {
    const val DIGITS = 6
    private const val RANGE = 1_000_000

    /** Six digits, every one of the million equally likely (no modulo bias), with leading zeros. */
    fun generate(random: SecureRandom = SecureRandom()): String {
        // The largest multiple of a million below 2^31; numbers above it are drawn again.
        val limit = Int.MAX_VALUE - Int.MAX_VALUE % RANGE
        while (true) {
            val n = random.nextInt() and Int.MAX_VALUE
            if (n < limit) return (n % RANGE).toString().padStart(DIGITS, '0')
        }
    }

    fun isValid(pin: String): Boolean = pin.length == DIGITS && pin.all { it in '0'..'9' }
}

/**
 * How many guesses of the PIN anybody gets (as Karya Code's Connected Computers, reviewed on 2026-12-20):
 * - the side that shows the PIN: [SHOWN_MS] (2 minutes), [TRIES] (3) runs, then the PIN is gone;
 * - every run is one guess, counted with [spend] BEFORE this side sends its second J-PAKE round, because
 *   from then on the other side can test one guess without answering; a run that ends later is still counted;
 * - one run at a time ([busy]);
 * - the side that types a PIN: at most [JOINS_PER_HOUR] (10) runs an hour, for all addresses together.
 * Kept in memory: a restart begins again, and only the person at the device can show a PIN.
 */
class PairingGuard(private val now: () -> Long = System::currentTimeMillis) {
    private var shownUntil = 0L
    private var triesLeft = 0
    private var running = false
    private val joins = ArrayDeque<Long>()

    /** Starts showing a new PIN: [TRIES] tries for [SHOWN_MS]. */
    fun show() {
        shownUntil = now() + SHOWN_MS
        triesLeft = TRIES
        running = false
    }

    /** The PIN is gone (closed, paired, or its time or tries are over). */
    fun hide() {
        shownUntil = 0
        triesLeft = 0
        running = false
    }

    val isShown: Boolean get() = triesLeft > 0 && now() < shownUntil

    /** Whether a run is going on now. */
    val busy: Boolean get() = running

    /** A connection wants to pair against the shown PIN: true when it may start a run (none running, time and tries left). */
    fun begin(): Boolean {
        if (!isShown || running) return false
        running = true
        return true
    }

    /** Counts this run's guess. Call before sending round 2; false means stop without sending it. */
    fun spend(): Boolean {
        if (!running || !isShown) return false
        triesLeft--
        return true
    }

    /** The run ended. [paired]: the PIN is used up. After the last try it is gone too. */
    fun end(paired: Boolean) {
        running = false
        if (paired || triesLeft <= 0) hide()
    }

    /** The joining side wants to type a PIN: true when it is still under [JOINS_PER_HOUR] in the last hour, and counts it. */
    fun mayJoin(): Boolean {
        val t = now()
        while (joins.isNotEmpty() && joins.first() <= t - HOUR_MS) joins.removeFirst()
        if (joins.size >= JOINS_PER_HOUR) return false
        joins.addLast(t)
        return true
    }

    companion object {
        const val SHOWN_MS = 2L * 60 * 1000
        const val TRIES = 3
        const val JOINS_PER_HOUR = 10
        private const val HOUR_MS = 60L * 60 * 1000
    }
}

/**
 * The text in a pairing QR code: `kssync:1?h=<host>&p=<port>&pin=<6 digits>&k=<key>&n=<name>`.
 * [key] is the SHA-256 of the showing device's Ed25519 public key, base64url without padding, so the
 * scanning side pins that key at once; J-PAKE with the PIN still runs over the link, and its result must
 * match. The code is valid only while the PIN is shown.
 */
data class PairingQr(val host: String, val port: Int, val pin: String, val key: String, val name: String) {
    init {
        require(host.isNotEmpty() && host.length <= 253 && HOST.matches(host)) { "not a host" }
        require(port in 1..65535) { "not a port" }
        require(SyncPin.isValid(pin)) { "not a PIN" }
        require(KEY.matches(key) && Base64.getUrlDecoder().decode(key).size == 32) { "not a key fingerprint" }
        require(name.length in 1..64 && name.none { it.isISOControl() }) { "not a name" }
    }

    fun text(): String = "$SCHEME?h=${enc(host)}&p=$port&pin=$pin&k=$key&n=${enc(name)}"

    /** Never shows the PIN. */
    override fun toString(): String = "PairingQr($host:$port, $name)"

    companion object {
        const val SCHEME = "kssync:1"
        private val HOST = Regex("^[A-Za-z0-9.:\\-\\[\\]]+$")
        private val KEY = Regex("^[A-Za-z0-9_-]{43}$")
        private const val MAX_TEXT = 512

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        /** Reads a scanned text; null for anything that is not exactly one such code. */
        fun parse(text: String): PairingQr? {
            if (text.length > MAX_TEXT || !text.startsWith("$SCHEME?")) return null
            val fields = HashMap<String, String>()
            for (part in text.substring(SCHEME.length + 1).split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0) return null
                val name = part.substring(0, eq)
                val value = runCatching { URLDecoder.decode(part.substring(eq + 1), "UTF-8") }.getOrNull() ?: return null
                if (name !in FIELDS || fields.put(name, value) != null) return null
            }
            if (fields.keys != FIELDS) return null
            val port = fields.getValue("p").takeIf { it.length <= 5 && it.all(Char::isDigit) }?.toInt() ?: return null
            return runCatching { PairingQr(fields.getValue("h"), port, fields.getValue("pin"), fields.getValue("k"), fields.getValue("n")) }
                .getOrNull()?.takeIf { runCatching { URI("tcp://${it.host.trim('[', ']').let { h -> if (':' in h) "[$h]" else h }}:$port") }.isSuccess }
        }

        private val FIELDS = setOf("h", "p", "pin", "k", "n")
    }
}
