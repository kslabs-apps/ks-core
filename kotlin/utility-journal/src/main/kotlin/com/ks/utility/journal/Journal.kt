package com.ks.utility.journal

import com.ks.utility.json.Json
import com.ks.utility.json.KsUtilityInternal
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Shared constants for the Spec 96 §2 / D113 / D114 local zero-network ledger.
 */
object LedgerConstants {
    const val LEDGER_DIR_NAME: String = "ledger"
    const val FAULT_JOURNAL_FILE: String = "fault-journal.jsonl"
    const val USER_NOTES_FILE: String = "user-notes.jsonl"
    const val MAX_AGE_DAYS: Long = 15L
    const val MAX_AGE_SECS: Long = MAX_AGE_DAYS * 24L * 60L * 60L
    const val MAX_BYTES: Int = 5 * 1024 * 1024
    const val MAX_NOTE_TEXT_LEN: Int = 1024
}

/**
 * Fixed allow-list of fault/telemetry event codes (zero paths, zero filenames, zero amounts, zero PII).
 * Matches `ks_utility::journal::EventCode` (Rust) and Kosh Explorer D113/D114.
 */
enum class EventCode(val wireName: String) {
    OpDiskFull("OP_DISK_FULL"),
    OpDriveRemoved("OP_DRIVE_REMOVED"),
    OpVerifyMismatch("OP_VERIFY_MISMATCH"),
    OpSourceChanged("OP_SOURCE_CHANGED"),
    OpPermissionDenied("OP_PERMISSION_DENIED"),
    OpInUse("OP_IN_USE"),
    OpLinkNotPermitted("OP_LINK_NOT_PERMITTED"),
    OpAppExecLinkSkipped("OP_APP_EXEC_LINK_SKIPPED"),
    OpCloudHydrateDeclined("OP_CLOUD_HYDRATE_DECLINED"),
    OpReadOnlyDeclined("OP_READ_ONLY_DECLINED"),
    OpRecycleUnavailable("OP_RECYCLE_UNAVAILABLE"),
    OpInvalidName("OP_INVALID_NAME"),
    ShellHelperTimeout("SHELL_HELPER_TIMEOUT"),
    ShellHelperCrashed("SHELL_HELPER_CRASHED"),
    ShellHelperInvalidResponse("SHELL_HELPER_INVALID_RESPONSE"),
    WatchQueryRemoveReleased("WATCH_QUERY_REMOVE_RELEASED"),
    WatchOverflowRescan("WATCH_OVERFLOW_RESCAN"),
    SettingsRecovered("SETTINGS_RECOVERED"),
    IndexRecovered("INDEX_RECOVERED"),
    SlowOpenMs("SLOW_OPEN_MS"),
    DbLockRetry("DB_LOCK_RETRY"),
    DecodeFallback("DECODE_FALLBACK");

    companion object {
        private val byWireName = entries.associateBy { it.wireName }

        fun parse(raw: String): EventCode? = byWireName[raw]
    }
}

/**
 * Anonymized duration buckets so exact timings never leak content or hardware fingerprints.
 */
enum class DurationBucket(val wireName: String) {
    Lt100Ms("LT_100_MS"),
    Ms100To500("MS_100_500"),
    Ms500To2000("MS_500_2000"),
    Ms2000To10000("MS_2000_10000"),
    Gte10000Ms("GTE_10000_MS");

    companion object {
        private val byWireName = entries.associateBy { it.wireName }

        fun parse(raw: String): DurationBucket? = byWireName[raw]

        fun fromMillis(durationMs: Long): DurationBucket = when {
            durationMs < 100L -> Lt100Ms
            durationMs < 500L -> Ms100To500
            durationMs < 2_000L -> Ms500To2000
            durationMs < 10_000L -> Ms2000To10000
            else -> Gte10000Ms
        }
    }
}

/**
 * Single privacy-safe line in `fault-journal.jsonl`.
 */
data class FaultEntry(
    val timestampSecs: Long,
    val code: EventCode,
    val count: Int = 1,
    val bucket: DurationBucket? = null,
) {
    init {
        require(count >= 1) { "count must be >= 1" }
    }

    internal fun encodeJsonLine(): String = buildString {
        append("{\"ts\":").append(timestampSecs)
        append(",\"code\":\"").append(code.wireName).append('"')
        append(",\"count\":").append(count)
        if (bucket != null) {
            append(",\"bucket\":\"").append(bucket.wireName).append('"')
        }
        append("}\n")
    }
}

/**
 * Privacy-first rolling fault journal (`fault-journal.jsonl`, D113/D114, Spec 96 §2).
 *
 * Enforces four strict rules:
 * 1. Rolling 15-day prune (`LedgerConstants.MAX_AGE_SECS`).
 * 2. Hard 5 MiB encoded byte cap (`LedgerConstants.MAX_BYTES`), dropping oldest first.
 * 3. Typed [EventCode] and [DurationBucket] only; extra keys/unknown codes/malformed lines are dropped.
 * 4. Off switch: when [journalEnabled] is `false`, [record] and [recordDuration] do nothing.
 */
class FaultJournal(
    var journalEnabled: Boolean = true,
    entries: List<FaultEntry> = emptyList(),
) {
    private val mutableEntries: MutableList<FaultEntry> = entries.toMutableList()

    val entries: List<FaultEntry>
        get() = mutableEntries.toList()

    fun record(
        nowSecs: Long,
        code: EventCode,
        count: Int = 1,
        bucket: DurationBucket? = null,
    ) {
        if (!journalEnabled) return
        require(count >= 1) { "count must be >= 1" }
        mutableEntries.add(FaultEntry(nowSecs, code, count, bucket))
        prune(nowSecs)
    }

    fun recordDuration(
        nowSecs: Long,
        code: EventCode,
        durationMs: Long,
        count: Int = 1,
    ) {
        record(
            nowSecs = nowSecs,
            code = code,
            count = count,
            bucket = DurationBucket.fromMillis(durationMs.coerceAtLeast(0L)),
        )
    }

    fun prune(nowSecs: Long) {
        val cutoff = safeSub(nowSecs, LedgerConstants.MAX_AGE_SECS)
        mutableEntries.removeAll { it.timestampSecs < cutoff }

        var totalBytes = 0L
        val sizes = IntArray(mutableEntries.size)
        for (i in mutableEntries.indices) {
            val len = mutableEntries[i].encodeJsonLine().toByteArray(Charsets.UTF_8).size
            sizes[i] = len
            totalBytes += len
        }
        var dropCount = 0
        while (totalBytes > LedgerConstants.MAX_BYTES && dropCount < mutableEntries.size) {
            totalBytes -= sizes[dropCount]
            dropCount++
        }
        if (dropCount > 0) {
            mutableEntries.subList(0, dropCount).clear()
        }
    }

    fun encode(): String = buildString {
        for (entry in mutableEntries) {
            append(entry.encodeJsonLine())
        }
    }

    fun encodedByteSize(): Int = encode().toByteArray(Charsets.UTF_8).size

    companion object {
        private val allowedKeys = setOf("ts", "code", "count", "bucket")

        /**
         * Decodes `fault-journal.jsonl`, dropping any malformed line, unknown code/bucket,
         * or object containing any unexpected key (prevents PII/paths/amounts/free text).
         */
        @OptIn(KsUtilityInternal::class)
        fun decode(
            raw: String,
            nowSecs: Long,
            journalEnabled: Boolean = true,
        ): FaultJournal = decodeWithRejected(raw, nowSecs, journalEnabled).first

        @OptIn(KsUtilityInternal::class)
        internal fun decodeWithRejected(
            raw: String,
            nowSecs: Long,
            journalEnabled: Boolean = true,
        ): Pair<FaultJournal, List<String>> {
            val parsed = ArrayList<FaultEntry>()
            val rejected = ArrayList<String>()
            for (line in raw.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val obj = Json.parse(trimmed) as? Map<*, *>
                if (obj == null || !obj.keys.all { it is String && it in allowedKeys }) {
                    rejected.add(trimmed)
                    continue
                }

                val ts = (obj["ts"] as? Json.JsonNumber)?.text?.toLongOrNull()
                val code = (obj["code"] as? String)?.let(EventCode::parse)
                val count = (obj["count"] as? Json.JsonNumber)?.text?.toIntOrNull()?.takeIf { it >= 1 }
                val bucketRaw = obj["bucket"]
                val bucketValid = when (bucketRaw) {
                    null, Unit -> true
                    is String -> DurationBucket.parse(bucketRaw) != null
                    else -> false
                }
                if (ts == null || code == null || count == null || !bucketValid) {
                    rejected.add(trimmed)
                    continue
                }
                val bucket = if (bucketRaw is String) DurationBucket.parse(bucketRaw) else null

                parsed.add(FaultEntry(ts, code, count, bucket))
            }
            val journal = FaultJournal(journalEnabled = journalEnabled, entries = parsed).also {
                it.prune(nowSecs)
            }
            return journal to rejected
        }
    }
}

/**
 * Category for an offline user note in `user-notes.jsonl`.
 */
enum class NoteKind(val wireName: String) {
    Bug("bug"),
    UxPolish("ux_polish"),
    Idea("idea");

    companion object {
        private val byWireName = entries.associateBy { it.wireName }

        fun parse(raw: String): NoteKind? = byWireName[raw]
    }
}

/**
 * Harvest lifecycle state for an offline user note.
 */
enum class NoteStatus(val wireName: String) {
    Open("open"),
    Harvested("harvested");

    companion object {
        private val byWireName = entries.associateBy { it.wireName }

        fun parse(raw: String): NoteStatus? = byWireName[raw]
    }
}

/**
 * Single offline user feedback entry in `user-notes.jsonl`.
 * Auto-tagged with [app], [version], [platform], and [screenId].
 */
data class UserNote(
    val id: String,
    val timestampSecs: Long,
    val kind: NoteKind,
    val status: NoteStatus,
    val app: String,
    val version: String,
    val platform: String,
    val screenId: String,
    val text: String,
    val harvestedAtSecs: Long? = null,
) {
    internal fun encodeJsonLine(): String = buildString {
        append("{\"id\":").append(jsonQuote(id))
        append(",\"ts\":").append(timestampSecs)
        append(",\"kind\":").append(jsonQuote(kind.wireName))
        append(",\"status\":").append(jsonQuote(status.wireName))
        append(",\"app\":").append(jsonQuote(app))
        append(",\"version\":").append(jsonQuote(version))
        append(",\"platform\":").append(jsonQuote(platform))
        append(",\"screen_id\":").append(jsonQuote(screenId))
        append(",\"text\":").append(jsonQuote(text))
        if (harvestedAtSecs != null) {
            append(",\"harvested_at\":").append(harvestedAtSecs)
        }
        append("}\n")
    }
}

/**
 * Offline user-notes ledger (`user-notes.jsonl`, Spec 96 §2).
 *
 * Unlike [FaultJournal], [NoteStatus.Open] entries are **never** auto-pruned at 15 days.
 * They remain open until explicitly acknowledged via [ackHarvested] after harvest.
 */
class UserNotesLedger(
    notes: List<UserNote> = emptyList(),
) {
    private val mutableNotes: MutableList<UserNote> = notes.toMutableList()
    private var nextSeq: Long = 1L

    val notes: List<UserNote>
        get() = mutableNotes.toList()

    fun openNotes(): List<UserNote> = mutableNotes.filter { it.status == NoteStatus.Open }

    fun harvestedNotes(): List<UserNote> = mutableNotes.filter { it.status == NoteStatus.Harvested }

    fun add(
        nowSecs: Long,
        kind: NoteKind,
        text: String,
        app: String,
        version: String,
        platform: String,
        screenId: String,
        id: String? = null,
    ): UserNote? {
        val cleanedText = sanitizeNoteText(text)
        if (cleanedText.isEmpty()) return null
        val noteId = id?.trim()?.takeIf { it.isNotEmpty() } ?: generateUniqueId(nowSecs)
        val note = UserNote(
            id = noteId,
            timestampSecs = nowSecs,
            kind = kind,
            status = NoteStatus.Open,
            app = app.trim(),
            version = version.trim(),
            platform = platform.trim(),
            screenId = screenId.trim(),
            text = cleanedText,
            harvestedAtSecs = null,
        )
        mutableNotes.add(note)
        return note
    }

    /**
     * Marks matching [NoteStatus.Open] notes as [NoteStatus.Harvested].
     * Returns the number of notes transitioned.
     */
    fun ackHarvested(ids: Collection<String>, harvestedAtSecs: Long): Int {
        if (ids.isEmpty()) return 0
        val idSet = ids.toSet()
        var updated = 0
        for (i in mutableNotes.indices) {
            val note = mutableNotes[i]
            if (note.status == NoteStatus.Open && note.id in idSet) {
                mutableNotes[i] = note.copy(
                    status = NoteStatus.Harvested,
                    harvestedAtSecs = harvestedAtSecs,
                )
                updated++
            }
        }
        return updated
    }

    /**
     * Removes only notes already marked [NoteStatus.Harvested].
     * [NoteStatus.Open] notes are never removed by this call.
     */
    fun pruneHarvested(): Int {
        val before = mutableNotes.size
        mutableNotes.removeAll { it.status == NoteStatus.Harvested }
        return before - mutableNotes.size
    }

    fun encode(): String = buildString {
        for (note in mutableNotes) {
            append(note.encodeJsonLine())
        }
    }

    private fun generateUniqueId(nowSecs: Long): String {
        val existing = mutableNotes.mapTo(HashSet()) { it.id }
        while (true) {
            val candidate = "n-$nowSecs-${nextSeq++}"
            if (candidate !in existing) return candidate
        }
    }

    companion object {
        @OptIn(KsUtilityInternal::class)
        fun decode(raw: String): UserNotesLedger = decodeWithRejected(raw).first

        @OptIn(KsUtilityInternal::class)
        internal fun decodeWithRejected(raw: String): Pair<UserNotesLedger, List<String>> {
            val parsed = ArrayList<UserNote>()
            val rejected = ArrayList<String>()
            for (line in raw.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val obj = Json.parse(trimmed) as? Map<*, *>
                if (obj == null) {
                    rejected.add(trimmed)
                    continue
                }

                val id = (obj["id"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                val ts = (obj["ts"] as? Json.JsonNumber)?.text?.toLongOrNull()
                val kind = (obj["kind"] as? String)?.let(NoteKind::parse)
                val status = (obj["status"] as? String)?.let(NoteStatus::parse)
                val app = obj["app"] as? String
                val version = obj["version"] as? String
                val platform = obj["platform"] as? String
                val screenId = obj["screen_id"] as? String
                val text = (obj["text"] as? String)?.let(::sanitizeNoteText)?.takeIf { it.isNotEmpty() }
                val harvestedRaw = obj["harvested_at"]
                val harvestedValid = when (harvestedRaw) {
                    null, Unit -> true
                    is Json.JsonNumber -> harvestedRaw.text.toLongOrNull() != null
                    else -> false
                }
                if (
                    id == null ||
                    ts == null ||
                    kind == null ||
                    status == null ||
                    app == null ||
                    version == null ||
                    platform == null ||
                    screenId == null ||
                    text == null ||
                    !harvestedValid
                ) {
                    rejected.add(trimmed)
                    continue
                }
                val harvestedAt = (harvestedRaw as? Json.JsonNumber)?.text?.toLongOrNull()

                parsed.add(
                    UserNote(
                        id = id,
                        timestampSecs = ts,
                        kind = kind,
                        status = status,
                        app = app,
                        version = version,
                        platform = platform,
                        screenId = screenId,
                        text = text,
                        harvestedAtSecs = harvestedAt,
                    )
                )
            }
            return UserNotesLedger(parsed) to rejected
        }
    }
}

/**
 * Pure-JDK atomic file helpers for `<appDataDir>/ledger/`.
 * Performs zero network I/O and rejects symlinks.
 */
object LedgerStore {
    fun loadFaultJournal(
        ledgerDir: Path,
        nowSecs: Long,
        journalEnabled: Boolean = true,
    ): FaultJournal {
        val file = ledgerDir.resolve(LedgerConstants.FAULT_JOURNAL_FILE)
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
            return FaultJournal(journalEnabled = journalEnabled)
        }
        val (journal, rejected) = FaultJournal.decodeWithRejected(
            Files.readString(file, Charsets.UTF_8),
            nowSecs,
            journalEnabled,
        )
        if (rejected.isNotEmpty()) {
            appendCorruptSidecar(ledgerDir, LedgerConstants.FAULT_JOURNAL_FILE, rejected)
        }
        return journal
    }

    fun saveFaultJournal(ledgerDir: Path, journal: FaultJournal) {
        writeAtomic(ledgerDir, LedgerConstants.FAULT_JOURNAL_FILE, journal.encode())
    }

    fun loadUserNotes(ledgerDir: Path): UserNotesLedger {
        val file = ledgerDir.resolve(LedgerConstants.USER_NOTES_FILE)
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
            return UserNotesLedger()
        }
        val (ledger, rejected) = UserNotesLedger.decodeWithRejected(
            Files.readString(file, Charsets.UTF_8),
        )
        if (rejected.isNotEmpty()) {
            appendCorruptSidecar(ledgerDir, LedgerConstants.USER_NOTES_FILE, rejected)
        }
        return ledger
    }

    fun saveUserNotes(ledgerDir: Path, ledger: UserNotesLedger) {
        writeAtomic(ledgerDir, LedgerConstants.USER_NOTES_FILE, ledger.encode())
    }

    private fun appendCorruptSidecar(ledgerDir: Path, fileName: String, lines: List<String>) {
        require(!Files.isSymbolicLink(ledgerDir)) { "ledgerDir must not be a symlink" }
        val sidecar = ledgerDir.resolve("$fileName.corrupt")
        require(!Files.isSymbolicLink(sidecar)) { "$fileName.corrupt must not be a symlink" }
        val bytes = lines.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        Files.write(sidecar, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    internal fun writeAtomic(
        ledgerDir: Path,
        fileName: String,
        content: String,
        writer: (Path, ByteArray) -> Unit = ::writeFullyAndForce,
    ) {
        require(!Files.isSymbolicLink(ledgerDir)) { "ledgerDir must not be a symlink" }
        Files.createDirectories(ledgerDir)
        val target = ledgerDir.resolve(fileName)
        require(!Files.isSymbolicLink(target)) { "$fileName must not be a symlink" }
        val tmp = Files.createTempFile(ledgerDir, "$fileName.", ".tmp")
        try {
            writer(tmp, content.toByteArray(Charsets.UTF_8))
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun writeFullyAndForce(tmp: Path, bytes: ByteArray) {
        FileChannel.open(tmp, StandardOpenOption.WRITE).use { channel ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) channel.write(buf)
            channel.force(true)
        }
    }
}

private fun safeSub(a: Long, b: Long): Long {
    val res = a - b
    return if (((a xor b) and (a xor res)) < 0L) Long.MIN_VALUE else res
}

private fun sanitizeNoteText(raw: String): String {
    val normalized = buildString(raw.length.coerceAtMost(LedgerConstants.MAX_NOTE_TEXT_LEN)) {
        for (ch in raw.trim()) {
            when {
                ch == '\n' || ch == '\r' || ch == '\t' -> append(' ')
                ch.code < 0x20 || ch.code == 0x7F -> Unit
                else -> append(ch)
            }
            if (length >= LedgerConstants.MAX_NOTE_TEXT_LEN) break
        }
    }
    return normalized.trim()
}

private fun jsonQuote(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
}
