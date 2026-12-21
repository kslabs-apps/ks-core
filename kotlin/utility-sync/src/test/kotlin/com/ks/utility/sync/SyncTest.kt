package com.ks.utility.sync

import java.io.File
import java.security.SecureRandom
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncLogTest {
    private fun device(name: String, store: MemorySyncStore = MemorySyncStore()) = store to SyncLog(store, name)

    @Test fun idsAreRandomUuidsInLowerCase() {
        val ids = List(1000) { SyncIds.newSyncId() } + List(1000) { SyncIds.newOpId() }
        assertEquals(2000, ids.toSet().size)
        assertTrue(ids.all(SyncIds::isValid))
        for (bad in listOf("", "x", ids[0].uppercase(), "00000000-0000-1000-8000-000000000000", ids[0] + "0", " " + ids[0])) assertFalse(SyncIds.isValid(bad), bad)
    }

    @Test fun theSameChangeTwiceOrFromTwoDevicesIsStoredOnce() {
        val (_, a) = device("a")
        val (bStore, b) = device("b")
        val (cStore, c) = device("c")
        val id = SyncIds.newSyncId()
        val op = a.local("cards", id, """{"site":"x"}""")
        assertEquals(1, b.receive(listOf(op, op)).applied.size)
        // c hears it from a and from b (which passes it on), and again after a restart.
        val r = c.receive(listOf(op, op.copy(), op))
        assertEquals(1 to 2, r.applied.size to r.duplicates)
        assertEquals(1, cStore.size)
        assertEquals(mapOf(id to """{"site":"x"}"""), cStore.records("cards"))
        assertEquals(cStore.records("cards"), bStore.records("cards"))
    }

    @Test fun anyOrderEndsWithTheSameRecordsEverywhere() {
        val (_, a) = device("a")
        val (_, b) = device("b")
        val ids = List(5) { SyncIds.newSyncId() }
        val ops = mutableListOf<SyncOp>()
        repeat(40) { i ->
            val maker = if (i % 2 == 0) a else b
            val id = ids[i % ids.size]
            ops += maker.local("entries", id, "v$i", deleted = i % 7 == 6)
            if (i % 3 == 0) { a.receive(ops); b.receive(ops) }
        }
        val results = (1..8).map { seed ->
            val (store, log) = device("reader$seed")
            log.receive(ops.shuffled(Random(seed)) + ops.shuffled(Random(seed + 100)))
            assertEquals(ops.size, store.size, "each op once")
            store.records("entries")
        }
        assertTrue(results.all { it == results[0] })
    }

    @Test fun theNewestChangeWinsAndTiesGoToTheHigherDevice() {
        val id = SyncIds.newSyncId()
        fun op(device: String, clock: Long, payload: String) = SyncOp(SyncIds.newOpId(), "cards", id, device, clock, false, payload)
        val (store, log) = device("me")
        log.receive(listOf(op("b", 5, "b5")))
        val older = log.receive(listOf(op("c", 4, "c4")))
        assertEquals(1, older.outdated)
        assertEquals("b5", store.records("cards")[id])
        log.receive(listOf(op("a", 5, "a5")))
        assertEquals("b5", store.records("cards")[id], "a tie goes to the higher device id")
        val newer = log.receive(listOf(op("a", 6, "a6")))
        assertEquals("a6", store.records("cards")[id])
        assertEquals("b5", newer.conflicts.single().replaced.payload, "the replaced value is given to the app (Kavach: password history)")
    }

    @Test fun aDeleteIsAChangeLikeAnyOther() {
        val (_, a) = device("a")
        val (store, b) = device("b")
        val id = SyncIds.newSyncId()
        val made = a.local("entries", id, "x")
        val gone = a.local("entries", id, "", deleted = true)
        b.receive(listOf(gone, made))
        assertNull(store.records("entries")[id])
        assertTrue(store.head("entries", id)!!.deleted)
    }

    @Test fun aLocalChangeIsNewerThanAnythingSeen() {
        val (_, b) = device("b")
        val id = SyncIds.newSyncId()
        b.receive(listOf(SyncOp(SyncIds.newOpId(), "cards", id, "a", 1000, false, "far ahead")))
        assertEquals(1001, b.local("cards", id, "mine").clock)
    }

    @Test fun malformedOrOwnOpsAreRefusedAndNeverStored() {
        val (store, log) = device("me")
        val good = SyncOp(SyncIds.newOpId(), "cards", SyncIds.newSyncId(), "peer", 1, false, "x")
        val bad = listOf(
            good.copy(opId = "1"), good.copy(syncId = "not"), good.copy(collection = "Cards; DROP"), good.copy(device = ""),
            good.copy(device = "a\u0000b"), good.copy(clock = 0), good.copy(clock = SyncLog.MAX_CLOCK + 1), good.copy(clock = Long.MAX_VALUE),
            good.copy(deleted = true), good.copy(payload = "x".repeat(SyncLog.MAX_PAYLOAD + 1)), good.copy(device = "me"),
        )
        assertEquals(bad.size, log.receive(bad).refused)
        assertEquals(0, store.size)
        assertFailsWith<IllegalArgumentException> { log.local("cards", "not-a-uuid", "x") }
        assertFailsWith<IllegalArgumentException> { SyncLog(store, "") }
    }
}

/** The schema with the real SQLite (the `sqlite3` program, on macOS and most Linux); skipped where there is none. */
class SyncSchemaTest {
    private val sqlite = listOf("/usr/bin/sqlite3", "/opt/homebrew/bin/sqlite3", "/usr/local/bin/sqlite3").firstOrNull { File(it).canExecute() }

    private fun run(db: File, sql: String): String {
        val p = ProcessBuilder(sqlite!!, "-batch", "-bail", db.path).redirectErrorStream(true).start()
        p.outputStream.use { it.write(sql.toByteArray()) }
        val out = p.inputStream.readBytes().decodeToString()
        assertEquals(0, p.waitFor(), out)
        return out.trim()
    }

    private fun bind(sql: String, vararg values: Any): String {
        var i = 0
        return sql.replace(Regex("\\?")) { _ ->
            when (val v = values[i++]) {
                is String -> "'" + v.replace("'", "''") + "'"
                is Boolean -> if (v) "1" else "0"
                else -> v.toString()
            }
        }
    }

    @Test fun insertOrIgnoreKeepsOneRowPerOpId() {
        if (sqlite == null) return
        val db = File.createTempFile("ks-sync", ".db").apply { delete() }
        try {
            val op = SyncOp(SyncIds.newOpId(), "cards", SyncIds.newSyncId(), "a", 1, false, "it's")
            val insert = bind(SyncSchema.INSERT_OP, op.opId, op.collection, op.syncId, op.device, op.clock, op.deleted, op.payload)
            val head = bind(SyncSchema.UPSERT_HEAD, op.collection, op.syncId, op.opId)
            val sql = SyncSchema.CREATE.joinToString(";\n", postfix = ";\n") + "$insert;\nSELECT changes();\n$insert;\nSELECT changes();\n$head;\n$head;\n" +
                bind(SyncSchema.SELECT_HEAD, op.collection, op.syncId) + ";\n" + SyncSchema.SELECT_MAX_CLOCK + ";\nSELECT COUNT(*) FROM ks_sync_ops;\n"
            val lines = run(db, sql).lines()
            assertEquals(listOf("1", "0"), lines.take(2), "the second insert changes nothing")
            assertEquals("${op.opId}|cards|${op.syncId}|a|1|0|it's", lines[2])
            assertEquals(listOf("1", "1"), lines.drop(3))
            // The schema can be run again (IF NOT EXISTS), and a plain INSERT of the same id is refused by UNIQUE.
            run(db, SyncSchema.CREATE.joinToString(";\n", postfix = ";\n"))
            val dup = ProcessBuilder(sqlite, "-batch", db.path, insert.replace("INSERT OR IGNORE", "INSERT")).redirectErrorStream(true).start()
            assertTrue(dup.inputStream.readBytes().decodeToString().contains("UNIQUE"))
        } finally {
            db.delete()
        }
    }
}

class SyncPairingTest {
    @Test fun aPinHasSixDigitsAndAllOfThemAppear() {
        val random = SecureRandom()
        val pins = List(20_000) { SyncPin.generate(random) }
        assertTrue(pins.all(SyncPin::isValid))
        for (d in '0'..'9') assertTrue(pins.any { it.startsWith(d) }, "first digit $d")
        assertTrue(pins.any { it.startsWith("0") })
        for (bad in listOf("12345", "1234567", "12a456", "１２３４５６", " 23456")) assertFalse(SyncPin.isValid(bad), bad)
    }

    @Test fun threeTriesInTwoMinutesOneRunAtATime() {
        var t = 0L
        val g = PairingGuard { t }
        assertFalse(g.begin(), "nothing shown")
        g.show()
        assertTrue(g.begin())
        assertFalse(g.begin(), "one run at a time")
        assertTrue(g.spend()); g.end(paired = false)
        assertTrue(g.begin()); assertTrue(g.spend()); g.end(false)
        assertTrue(g.begin()); assertTrue(g.spend()); g.end(false)
        assertFalse(g.isShown, "three wrong runs end it")
        assertFalse(g.begin())
        g.show()
        t += PairingGuard.SHOWN_MS
        assertFalse(g.begin(), "two minutes are over")
    }

    @Test fun aRunIsCountedBeforeRoundTwoEvenIfItNeverEnds() {
        var t = 0L
        val g = PairingGuard { t }
        g.show()
        repeat(3) { assertTrue(g.begin()); assertTrue(g.spend()); g.end(false) }
        assertFalse(g.isShown)
        g.show()
        assertTrue(g.begin()); assertTrue(g.spend())
        t += PairingGuard.SHOWN_MS
        assertFalse(g.spend(), "time ran out in the run: no second round")
        g.show(); assertTrue(g.begin()); assertTrue(g.spend()); g.end(paired = true)
        assertFalse(g.isShown, "a PIN pairs once")
    }

    @Test fun theJoiningSideTypesAtMostTenAnHour() {
        var t = 0L
        val g = PairingGuard { t }
        repeat(10) { assertTrue(g.mayJoin()) }
        assertFalse(g.mayJoin())
        t += 60 * 60 * 1000L
        assertTrue(g.mayJoin())
    }

    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })

    @Test fun theQrTextReadsBackAndHidesThePin() {
        val qr = PairingQr("192.168.1.20", 8744, "012345", key, "Sumit's Mac & मैक")
        assertEquals(qr, PairingQr.parse(qr.text()))
        assertFalse("012345" in qr.toString())
        val v6 = PairingQr("[fd00::1]", 8744, "999999", key, "PC")
        assertEquals(v6, PairingQr.parse(v6.text()))
    }

    @Test fun anythingElseIsNotAQr() {
        val good = PairingQr("host.local", 8744, "123456", key, "Mac").text()
        for (bad in listOf(
            "", "https://evil.test", good.replace("kssync:1", "kssync:2"), good + "&x=1", good + "&pin=000000",
            good.replace("pin=123456", "pin=12345"), good.replace("p=8744", "p=70000"), good.replace("p=8744", "p=-1"),
            good.replace("k=$key", "k=short"), good.replace("h=host.local", "h=host%2Fpath"), good.replace("&n=Mac", "&n="),
            good + "&n=x".repeat(200),
        )) assertNull(PairingQr.parse(bad), bad)
        assertNotNull(PairingQr.parse(good))
        assertFailsWith<IllegalArgumentException> { PairingQr("h", 1, "123456", key, "a\nb") }
    }
}
