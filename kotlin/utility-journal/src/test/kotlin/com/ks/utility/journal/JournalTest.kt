package com.ks.utility.journal

import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JournalTest {
    private val now = 1_800_000_000L

    @Test
    fun faultJournal_prunesOlderThan15Days() {
        val journal = FaultJournal(
            entries = listOf(
                FaultEntry(now - LedgerConstants.MAX_AGE_SECS - 1L, EventCode.OpDiskFull, 1),
                FaultEntry(now - LedgerConstants.MAX_AGE_SECS, EventCode.OpInUse, 1),
            ),
        )
        journal.recordDuration(now, EventCode.SlowOpenMs, 250L)

        assertEquals(2, journal.entries.size)
        assertEquals(EventCode.OpInUse, journal.entries[0].code)
        assertEquals(EventCode.SlowOpenMs, journal.entries[1].code)
        assertEquals(DurationBucket.Ms100To500, journal.entries[1].bucket)
    }

    @Test
    fun faultJournal_capsEncodedSizeAt5MiB() {
        val entries = ArrayList<FaultEntry>(90_000)
        for (i in 1..90_000) {
            entries.add(FaultEntry(now, EventCode.ShellHelperTimeout, i, DurationBucket.Gte10000Ms))
        }
        val journal = FaultJournal(entries = entries)
        assertTrue(journal.encodedByteSize() > LedgerConstants.MAX_BYTES)

        journal.prune(now)
        assertTrue(journal.encodedByteSize() <= LedgerConstants.MAX_BYTES)
        assertEquals(90_000, journal.entries.last().count)
    }

    @Test
    fun faultJournal_offSwitchRecordsNothing() {
        val journal = FaultJournal(journalEnabled = false)
        journal.record(now, EventCode.DbLockRetry)
        journal.recordDuration(now, EventCode.SlowOpenMs, 1_500L)
        assertTrue(journal.entries.isEmpty())
    }

    @Test
    fun faultJournal_dropsPiiPathsAmountsFreeTextAndUnknownCodes() {
        val raw = buildString {
            append("""{"ts":$now,"code":"OP_DISK_FULL","count":1,"path":"/Users/alice/secret.pdf"}""").append('\n')
            append("""{"ts":$now,"code":"SLOW_OPEN_MS","count":2,"amount":5000}""").append('\n')
            append("""{"ts":$now,"code":"UNKNOWN_EVENT","count":1}""").append('\n')
            append("""{"ts":$now,"code":"DECODE_FALLBACK","count":1,"bucket":"BOGUS_BUCKET"}""").append('\n')
            append("""$now /Users/alice/file.pdf 1""").append('\n')
            append("""{"ts":$now,"code":"DB_LOCK_RETRY","count":3}""").append('\n')
            append("""{"ts":$now,"code":"SLOW_OPEN_MS","count":1,"bucket":"MS_500_2000"}""").append('\n')
            append("""{"ts":$now,"code":"OP_IN_USE","count":1,"bucket":null}""").append('\n')
        }

        val decoded = FaultJournal.decode(raw, now)
        assertEquals(3, decoded.entries.size)
        assertEquals(FaultEntry(now, EventCode.DbLockRetry, 3, null), decoded.entries[0])
        assertEquals(FaultEntry(now, EventCode.SlowOpenMs, 1, DurationBucket.Ms500To2000), decoded.entries[1])
        assertEquals(FaultEntry(now, EventCode.OpInUse, 1, null), decoded.entries[2])
    }

    @Test
    fun faultJournal_roundTripsExactJsonlSchema() {
        val journal = FaultJournal()
        journal.record(now, EventCode.DbLockRetry, count = 2)
        journal.recordDuration(now, EventCode.SlowOpenMs, durationMs = 45L)
        journal.recordDuration(now, EventCode.SlowOpenMs, durationMs = 3_000L)

        val encoded = journal.encode()
        val lines = encoded.trimEnd('\n').lines()
        assertEquals(
            """{"ts":$now,"code":"DB_LOCK_RETRY","count":2}""",
            lines[0],
        )
        assertEquals(
            """{"ts":$now,"code":"SLOW_OPEN_MS","count":1,"bucket":"LT_100_MS"}""",
            lines[1],
        )
        assertEquals(
            """{"ts":$now,"code":"SLOW_OPEN_MS","count":1,"bucket":"MS_2000_10000"}""",
            lines[2],
        )

        val decoded = FaultJournal.decode(encoded, now)
        assertEquals(journal.entries, decoded.entries)
    }

    @Test
    fun userNotes_neverAutoPrunedBeforeHarvestAck() {
        val oldTs = now - (LedgerConstants.MAX_AGE_SECS * 4L)
        val ledger = UserNotesLedger()
        val n1 = assertNotNull(
            ledger.add(
                nowSecs = oldTs,
                kind = NoteKind.Bug,
                text = "Export \"CSV\" felt slow\non Pixel",
                app = "dhan-khata",
                version = "2.5.0",
                platform = "android",
                screenId = "settings_backup",
            ),
        )
        val n2 = assertNotNull(
            ledger.add(
                nowSecs = now,
                kind = NoteKind.UxPolish,
                text = "Add clearer empty state",
                app = "dhan-khata",
                version = "2.5.0",
                platform = "android",
                screenId = "dashboard",
            ),
        )
        assertNull(
            ledger.add(now, NoteKind.Idea, "   \n\t  ", "dhan-khata", "2.5.0", "android", "home"),
        )

        val encoded = ledger.encode()
        val reloaded = UserNotesLedger.decode(encoded)
        assertEquals(2, reloaded.openNotes().size)
        assertEquals(0, reloaded.harvestedNotes().size)
        assertEquals("Export \"CSV\" felt slow on Pixel", reloaded.notes[0].text)
        assertEquals(0, reloaded.pruneHarvested())

        val acked = reloaded.ackHarvested(listOf(n1.id), now + 10L)
        assertEquals(1, acked)
        assertEquals(1, reloaded.openNotes().size)
        assertEquals(n2.id, reloaded.openNotes()[0].id)
        assertEquals(1, reloaded.harvestedNotes().size)
        assertEquals(now + 10L, reloaded.harvestedNotes()[0].harvestedAtSecs)

        assertEquals(1, reloaded.pruneHarvested())
        assertEquals(listOf(n2.id), reloaded.notes.map { it.id })
    }

    @Test
    fun userNotes_roundTripsExactJsonlSchemaAndDropsMalformedLines() {
        val ledger = UserNotesLedger()
        ledger.add(
            nowSecs = now,
            kind = NoteKind.Idea,
            text = "Keyboard shortcut for search",
            app = "kosh-explorer",
            version = "0.1.0",
            platform = "macos",
            screenId = "browser",
            id = "n-fixed-1",
        )
        val encoded = ledger.encode()
        assertEquals(
            """{"id":"n-fixed-1","ts":$now,"kind":"idea","status":"open","app":"kosh-explorer","version":"0.1.0","platform":"macos","screen_id":"browser","text":"Keyboard shortcut for search"}""" + "\n",
            encoded,
        )

        val mixed = encoded + "not-json\n" + """{"id":"bad","ts":$now,"kind":"unknown","status":"open","app":"a","version":"1","platform":"p","screen_id":"s","text":"x"}""" + "\n"
        val decoded = UserNotesLedger.decode(mixed)
        assertEquals(1, decoded.notes.size)
        assertEquals("n-fixed-1", decoded.notes[0].id)
    }

    @Test
    fun ledgerStore_persistsAtomicallyWithoutNetwork() {
        val dir = Files.createTempDirectory("utility-journal-test-")
        try {
            val fault = FaultJournal()
            fault.recordDuration(now, EventCode.SlowOpenMs, 10_500L)
            LedgerStore.saveFaultJournal(dir, fault)

            val notes = UserNotesLedger()
            notes.add(now, NoteKind.Bug, "Minor flicker", "karya-code", "1.10.0", "macos", "editor", id = "n-1")
            LedgerStore.saveUserNotes(dir, notes)

            assertTrue(Files.isRegularFile(dir.resolve(LedgerConstants.FAULT_JOURNAL_FILE)))
            assertTrue(Files.isRegularFile(dir.resolve(LedgerConstants.USER_NOTES_FILE)))

            val loadedFault = LedgerStore.loadFaultJournal(dir, now)
            assertEquals(listOf(FaultEntry(now, EventCode.SlowOpenMs, 1, DurationBucket.Gte10000Ms)), loadedFault.entries)

            val loadedNotes = LedgerStore.loadUserNotes(dir)
            assertEquals(1, loadedNotes.openNotes().size)
            assertEquals("n-1", loadedNotes.openNotes()[0].id)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun ledgerStore_midWriteFailureLeavesExistingFileIntactAndThrows() {
        val dir = Files.createTempDirectory("utility-journal-atomic-fail-")
        try {
            val target = dir.resolve(LedgerConstants.USER_NOTES_FILE)
            val original = """{"id":"n-orig","ts":$now,"kind":"bug","status":"open","app":"karya-code","version":"1.0","platform":"macos","screen_id":"home","text":"Keep me"}""" + "\n"
            LedgerStore.writeAtomic(dir, LedgerConstants.USER_NOTES_FILE, original)

            assertFailsWith<IOException> {
                LedgerStore.writeAtomic(dir, LedgerConstants.USER_NOTES_FILE, "partial-new-content") { tmp, _ ->
                    Files.writeString(tmp, "partial")
                    throw IOException("simulated disk full mid-write")
                }
            }

            assertEquals(original, Files.readString(target, Charsets.UTF_8))
            val leftoverTmps = Files.list(dir).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".tmp") }.toList()
            }
            assertTrue(leftoverTmps.isEmpty(), "Expected temp files to be cleaned up, found: $leftoverTmps")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun ledgerStore_loadIsReadOnlyAndSavePreservesUserNoteCorruptLinesOnceWithCap() {
        val dir = Files.createTempDirectory("utility-journal-corrupt-")
        try {
            val validFaultLine = """{"ts":$now,"code":"DB_LOCK_RETRY","count":2}"""
            val corruptFaultLine = """{"ts":$now,"code":"UNKNOWN_EVENT","count":1}"""
            Files.writeString(
                dir.resolve(LedgerConstants.FAULT_JOURNAL_FILE),
                "$validFaultLine\n\n$corruptFaultLine\nnot-json-fault\n",
                Charsets.UTF_8,
            )

            // Fault journal is D113 telemetry: read-only loads and saves never create a .corrupt sidecar.
            val loadedFault = LedgerStore.loadFaultJournal(dir, now)
            assertEquals(listOf(FaultEntry(now, EventCode.DbLockRetry, 2, null)), loadedFault.entries)
            LedgerStore.saveFaultJournal(dir, loadedFault)
            val faultSidecar = dir.resolve("${LedgerConstants.FAULT_JOURNAL_FILE}.corrupt")
            assertTrue(!Files.exists(faultSidecar), "fault-journal must never create a .corrupt sidecar (D113)")
            assertEquals(
                listOf(validFaultLine),
                Files.readAllLines(dir.resolve(LedgerConstants.FAULT_JOURNAL_FILE), Charsets.UTF_8),
            )

            val validNoteLine = """{"id":"n-ok","ts":$now,"kind":"idea","status":"open","app":"dhan-khata","version":"2.5.0","platform":"android","screen_id":"home","text":"Valid note"}"""
            val corruptNoteLine = """{"id":"n-bad","ts":$now,"kind":"unknown","status":"open","app":"a","version":"1","platform":"p","screen_id":"s","text":"x"}"""
            Files.writeString(
                dir.resolve(LedgerConstants.USER_NOTES_FILE),
                "$validNoteLine\nnot-json-note\n$corruptNoteLine\n",
                Charsets.UTF_8,
            )

            // Calling loadUserNotes repeatedly must be 100% read-only (zero .corrupt sidecar).
            val noteSidecar = dir.resolve("${LedgerConstants.USER_NOTES_FILE}.corrupt")
            var loadedNotes = LedgerStore.loadUserNotes(dir)
            repeat(5) {
                loadedNotes = LedgerStore.loadUserNotes(dir)
                assertEquals(listOf("n-ok"), loadedNotes.notes.map { it.id })
                assertTrue(!Files.exists(noteSidecar), "loadUserNotes must never create .corrupt on read")
            }

            // First save flushes corrupt lines once; second save does not duplicate them.
            LedgerStore.saveUserNotes(dir, loadedNotes)
            assertTrue(Files.isRegularFile(noteSidecar))
            assertEquals(
                listOf("not-json-note", corruptNoteLine),
                Files.readAllLines(noteSidecar, Charsets.UTF_8),
            )
            assertEquals(
                listOf(validNoteLine),
                Files.readAllLines(dir.resolve(LedgerConstants.USER_NOTES_FILE), Charsets.UTF_8),
            )
            LedgerStore.saveUserNotes(dir, loadedNotes)
            assertEquals(
                listOf("not-json-note", corruptNoteLine),
                Files.readAllLines(noteSidecar, Charsets.UTF_8),
            )

            // Sidecar enforces MAX_BYTES (5 MiB) cap.
            val capDir = Files.createTempDirectory("utility-journal-corrupt-cap-")
            try {
                val capSidecar = capDir.resolve("${LedgerConstants.USER_NOTES_FILE}.corrupt")
                Files.write(capSidecar, ByteArray(LedgerConstants.MAX_BYTES - 10) { 'x'.code.toByte() })
                LedgerStore.appendCorruptSidecar(capDir, LedgerConstants.USER_NOTES_FILE, listOf("0123456789abcdef"))
                assertEquals(LedgerConstants.MAX_BYTES.toLong(), Files.size(capSidecar))
            } finally {
                capDir.toFile().deleteRecursively()
            }

            // Sidecar rejects symlinks.
            val symDir = Files.createTempDirectory("utility-journal-corrupt-sym-")
            try {
                val target = symDir.resolve("outside.txt")
                Files.writeString(target, "keep")
                Files.createSymbolicLink(symDir.resolve("${LedgerConstants.USER_NOTES_FILE}.corrupt"), target)
                assertFailsWith<IllegalArgumentException> {
                    LedgerStore.appendCorruptSidecar(symDir, LedgerConstants.USER_NOTES_FILE, listOf("bad"))
                }
            } finally {
                symDir.toFile().deleteRecursively()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
