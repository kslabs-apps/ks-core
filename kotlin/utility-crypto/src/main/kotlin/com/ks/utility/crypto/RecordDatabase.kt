package com.ks.utility.crypto

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

/** Seals one record. [id] is authenticated, so a sealed record cannot be moved to another row. */
interface RecordCipher {
    fun seal(id: String, plain: ByteArray): ByteArray

    /** Throws `GeneralSecurityException` for a wrong key or a changed record. */
    fun open(id: String, sealed: ByteArray): ByteArray
}

/** AES-256-GCM under the data key [DesktopLock] gives out. It keeps [dataKey] itself: the caller wipes that array once the database is closed. */
class AesGcmRecordCipher(private val dataKey: ByteArray) : RecordCipher {
    override fun seal(id: String, plain: ByteArray) = Seal.seal(dataKey, "record:$id", plain)
    override fun open(id: String, sealed: ByteArray) = Seal.open(dataKey, "record:$id", sealed)
}

/**
 * A desktop app's database: SQLite holding only sealed records, so neither the file nor
 * its journal ever holds a record's text. In the clear are random ids, the kind of each change and its
 * time. A change is applied once: its `op_id` is unique and a second arrival is ignored.
 *
 * The app brings the SQLite driver (`org.xerial:sqlite-jdbc`); this module has none, and without one the
 * constructor throws `SQLException`.
 */
class RecordDatabase(file: Path, private val cipher: RecordCipher) : AutoCloseable {
    private val connection: Connection

    init {
        Files.createDirectories(file.toAbsolutePath().parent)
        connection = DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}")
        connection.createStatement().use { s ->
            s.executeQuery("PRAGMA busy_timeout = 5000").use { it.next() }
            s.executeQuery("PRAGMA journal_mode = WAL").use { it.next() }
            s.execute("PRAGMA synchronous = NORMAL")
            s.execute("PRAGMA cache_size = -16000")
            s.execute("PRAGMA temp_store = MEMORY")
            s.execute("PRAGMA secure_delete = ON")
            s.execute("CREATE TABLE IF NOT EXISTS records (sync_id TEXT NOT NULL PRIMARY KEY, sealed BLOB NOT NULL)")
            s.execute(
                "CREATE TABLE IF NOT EXISTS sync_ops (op_id TEXT NOT NULL PRIMARY KEY, sync_id TEXT NOT NULL, " +
                    "type TEXT NOT NULL, at INTEGER NOT NULL)",
            )
        }
    }

    /** Writes the record, new or changed. False, and nothing written, when [opId] was already applied. */
    fun put(syncId: String, opId: String, plain: ByteArray, at: Long = System.currentTimeMillis()): Boolean =
        apply(syncId, opId, "put", at) {
            update("INSERT OR REPLACE INTO records (sync_id, sealed) VALUES (?, ?)", syncId, cipher.seal(syncId, plain))
        }

    fun delete(syncId: String, opId: String, at: Long = System.currentTimeMillis()): Boolean =
        apply(syncId, opId, "delete", at) { update("DELETE FROM records WHERE sync_id = ?", syncId) }

    /** Every record by its sync id. */
    @Synchronized
    fun all(): Map<String, ByteArray> = connection.createStatement().use { s ->
        s.executeQuery("SELECT sync_id, sealed FROM records ORDER BY rowid").use { rows ->
            buildMap {
                while (rows.next()) rows.getString(1).let { id -> put(id, cipher.open(id, rows.getBytes(2))) }
            }
        }
    }

    @Synchronized
    private fun apply(syncId: String, opId: String, type: String, at: Long, change: () -> Unit): Boolean {
        connection.autoCommit = false
        try {
            val new = update(
                "INSERT OR IGNORE INTO sync_ops (op_id, sync_id, type, at) VALUES (?, ?, ?, ?)", opId, syncId, type, at,
            ) == 1
            if (new) change()
            connection.commit()
            return new
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    private fun update(sql: String, vararg values: Any): Int = connection.prepareStatement(sql).use { s ->
        values.forEachIndexed { i, value -> s.setObject(i + 1, value) }
        s.executeUpdate()
    }

    @Synchronized
    internal fun pragma(name: String): String {
        require(name.matches(Regex("[a-z_]+")))
        return connection.createStatement().use { s ->
            s.executeQuery("PRAGMA $name").use { rows ->
                check(rows.next()) { "PRAGMA $name returned no row" }
                rows.getString(1)
            }
        }
    }

    override fun close() = connection.close()
}
