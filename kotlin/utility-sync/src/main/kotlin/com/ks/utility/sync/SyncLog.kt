package com.ks.utility.sync

import java.util.UUID

/**
 * Ids of ks-sync (specs/sync.md, D73, zero-duplicate layer 1). A record gets its `sync_id` once, when it
 * is made, and keeps it on every device for ever; every change gets a new `op_id`. Both are random
 * UUIDs (version 4), written in lower case.
 */
object SyncIds {
    private val FORM = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

    fun newSyncId(): String = UUID.randomUUID().toString()

    fun newOpId(): String = UUID.randomUUID().toString()

    /** A random UUID in lower case: anything else from another device is refused. */
    fun isValid(id: String): Boolean = FORM.matches(id)
}

/**
 * One change of one record. [clock] is a Lamport clock; [device] is the id of the device that made the
 * change (its pairing key's fingerprint, or another stable id the app gives). [payload] is the app's own
 * text for the record (its JSON, for example), already checked by the app; empty when [deleted].
 */
data class SyncOp(
    val opId: String,
    val collection: String,
    val syncId: String,
    val device: String,
    val clock: Long,
    val deleted: Boolean,
    val payload: String,
) {
    /** Whether this change wins over [other], a change of the same record: the higher clock, then the higher device id. */
    fun winsOver(other: SyncOp): Boolean =
        clock > other.clock || clock == other.clock && device > other.device

    override fun toString(): String = "SyncOp($opId, $collection/$syncId, $device@$clock${if (deleted) ", deleted" else ""})"
}

/**
 * The app's database, through its own driver (SQLCipher on Android, its desktop driver elsewhere), with
 * the tables of [SyncSchema]. ks-utility keeps no storage of its own. Each call is one statement; the
 * app runs [SyncLog.receive] in one transaction.
 */
interface SyncStore {
    /** [SyncSchema.INSERT_OP]: true when the op was new, false when its `op_id` was there already. */
    fun insertOpIfAbsent(op: SyncOp): Boolean

    /** The change that holds the record now ([SyncSchema.SELECT_HEAD]), or null for a record never seen. */
    fun head(collection: String, syncId: String): SyncOp?

    /** [SyncSchema.UPSERT_HEAD]. */
    fun setHead(op: SyncOp)

    /** The highest clock of any op kept ([SyncSchema.SELECT_MAX_CLOCK]); 0 when there is none. */
    fun maxClock(): Long
}

/** Two devices changed the same record; [kept] won. Kavach Vault keeps the [replaced] secret in the card's password history. */
data class SyncConflict(val kept: SyncOp, val replaced: SyncOp)

/** What [SyncLog.receive] did. [duplicates] were there already and changed nothing. */
data class SyncResult(
    val applied: List<SyncOp>,
    val duplicates: Int,
    val outdated: Int,
    val refused: Int,
    val conflicts: List<SyncConflict>,
)

/**
 * The op log: every change is an op with a permanent id, so the same change that comes twice, or from two
 * devices, is stored once (`INSERT OR IGNORE` on a `UNIQUE` `op_id`), and a record is the same record on
 * every device because its `sync_id` never changes. Per record the newest change wins ([SyncOp.winsOver]).
 */
class SyncLog(private val store: SyncStore, private val device: String) {
    init {
        require(device.isNotBlank() && device.length <= MAX_ID) { "a device id is 1 to $MAX_ID signs" }
    }

    /** A change made here: a new op, stored and applied. [syncId] is the record's, from [SyncIds.newSyncId] when it was made. */
    fun local(collection: String, syncId: String, payload: String, deleted: Boolean = false): SyncOp {
        require(SyncIds.isValid(syncId)) { "not a sync id" }
        val op = SyncOp(SyncIds.newOpId(), collection, syncId, device, store.maxClock() + 1, deleted, if (deleted) "" else payload)
        require(isWellFormed(op)) { "not a change that can be synced" }
        check(store.insertOpIfAbsent(op)) { "a new op id was there already" }
        store.setHead(op)
        return op
    }

    /**
     * Changes from another device, in any order and any number of times. Each is stored once; a record
     * takes the newest. A malformed op is refused and counted, never stored.
     */
    fun receive(ops: Iterable<SyncOp>): SyncResult {
        val applied = mutableListOf<SyncOp>()
        val conflicts = mutableListOf<SyncConflict>()
        var duplicates = 0
        var outdated = 0
        var refused = 0
        for (op in ops) {
            if (!isWellFormed(op) || op.device == device) { refused++; continue }
            if (!store.insertOpIfAbsent(op)) { duplicates++; continue }
            val head = store.head(op.collection, op.syncId)
            when {
                head == null -> { store.setHead(op); applied += op }
                op.winsOver(head) -> {
                    store.setHead(op)
                    applied += op
                    if (!op.deleted && !head.deleted && op.payload != head.payload) conflicts += SyncConflict(op, head)
                }
                else -> {
                    outdated++
                    if (!op.deleted && !head.deleted && op.payload != head.payload) conflicts += SyncConflict(head, op)
                }
            }
        }
        return SyncResult(applied, duplicates, outdated, refused, conflicts)
    }

    companion object {
        /** The longest device id and collection name. */
        const val MAX_ID = 128

        /** The largest payload of one op, in UTF-16 units: 1 MiB. */
        const val MAX_PAYLOAD = 1 shl 20

        /** Clocks stay far below `Long.MAX_VALUE`, so a peer cannot stop this device's changes from winning. */
        const val MAX_CLOCK = 1L shl 48

        private val NAME = Regex("^[a-z][a-z0-9_]{0,63}$")

        fun isWellFormed(op: SyncOp): Boolean =
            SyncIds.isValid(op.opId) && SyncIds.isValid(op.syncId) && NAME.matches(op.collection) &&
                op.device.isNotBlank() && op.device.length <= MAX_ID && op.device.none { it.isISOControl() } &&
                op.clock in 1..MAX_CLOCK && op.payload.length <= MAX_PAYLOAD && (!op.deleted || op.payload.isEmpty())
    }
}

/**
 * The SQLite tables of ks-sync. The app runs [CREATE] once in its own database and its own migrations, and
 * binds the parameters in the order of the column lists.
 */
object SyncSchema {
    val CREATE: List<String> = listOf(
        """CREATE TABLE IF NOT EXISTS ks_sync_ops (
            op_id TEXT NOT NULL UNIQUE,
            collection TEXT NOT NULL,
            sync_id TEXT NOT NULL,
            device TEXT NOT NULL,
            clock INTEGER NOT NULL,
            deleted INTEGER NOT NULL,
            payload TEXT NOT NULL
        )""".trimIndent(),
        "CREATE INDEX IF NOT EXISTS ks_sync_ops_clock ON ks_sync_ops (clock)",
        """CREATE TABLE IF NOT EXISTS ks_sync_heads (
            collection TEXT NOT NULL,
            sync_id TEXT NOT NULL,
            op_id TEXT NOT NULL,
            PRIMARY KEY (collection, sync_id)
        )""".trimIndent(),
    )

    /** Parameters: op_id, collection, sync_id, device, clock, deleted (0 or 1), payload. One changed row means new. */
    const val INSERT_OP =
        "INSERT OR IGNORE INTO ks_sync_ops (op_id, collection, sync_id, device, clock, deleted, payload) VALUES (?, ?, ?, ?, ?, ?, ?)"

    /** Parameters: collection, sync_id. */
    const val SELECT_HEAD =
        "SELECT o.op_id, o.collection, o.sync_id, o.device, o.clock, o.deleted, o.payload FROM ks_sync_heads h " +
            "JOIN ks_sync_ops o ON o.op_id = h.op_id WHERE h.collection = ? AND h.sync_id = ?"

    /** Parameters: collection, sync_id, op_id. */
    const val UPSERT_HEAD =
        "INSERT INTO ks_sync_heads (collection, sync_id, op_id) VALUES (?, ?, ?) " +
            "ON CONFLICT (collection, sync_id) DO UPDATE SET op_id = excluded.op_id"

    const val SELECT_MAX_CLOCK = "SELECT COALESCE(MAX(clock), 0) FROM ks_sync_ops"
}

/** A [SyncStore] in memory, for tests and for an app's own tests. */
class MemorySyncStore : SyncStore {
    private val ops = LinkedHashMap<String, SyncOp>()
    private val heads = HashMap<Pair<String, String>, String>()

    val size: Int get() = ops.size

    override fun insertOpIfAbsent(op: SyncOp): Boolean = ops.putIfAbsent(op.opId, op) == null

    override fun head(collection: String, syncId: String): SyncOp? = heads[collection to syncId]?.let(ops::get)

    override fun setHead(op: SyncOp) { heads[op.collection to op.syncId] = op.opId }

    override fun maxClock(): Long = ops.values.maxOfOrNull { it.clock } ?: 0

    /** Every record as it stands, deleted ones left out. */
    fun records(collection: String): Map<String, String> =
        heads.filterKeys { it.first == collection }.mapNotNull { (k, id) -> ops.getValue(id).takeUnless { it.deleted }?.let { k.second to it.payload } }.toMap()
}
