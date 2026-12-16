package com.ks.utility.archive

import com.ks.utility.archive.zip.ZipEntries
import com.ks.utility.archive.zip.ZipSpec
import java.io.IOException
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import java.util.zip.CRC32
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Read-only, bounded access to the entries of one ZIP archive, entirely in memory (AST-046): the
 * small shared contract that document readers use and the later file and archive modules build on.
 *
 * - **Nothing is written to disk.** A selected entry streams into a [ZipEntryConsumer], or into a
 *   byte array with [readBytes]; no temporary file or directory is created.
 * - **One index per input.** [open] parses the central directory once (refusing more than its
 *   `maxEntries`); [entries] can be checked before anything is read, and every [read] reuses it.
 * - **The checks of extraction.** Each read counts the selected entries ([SecurityOptions.maxEntries]),
 *   bounds the bytes actually decompressed per entry and in total ([SecurityOptions.maxEntryBytes],
 *   [SecurityOptions.maxTotalBytes]), applies the compression-ratio check and its handler, judges
 *   each entry path (NUL, absolute, `..` traversal) and symlink or special entries by their
 *   policies, honours the [CancellationToken], and verifies integrity (CRC-32, WinZip AES
 *   authentication) at the end of every entry, also of bytes the consumer did not read.
 * - **No silent partial output.** A failed check ends the read with a typed [ArchiveError]; what a
 *   consumer saw of that read is provisional until [read] returns [ArchiveResult.Success].
 *
 * Not thread-safe. Close it when done (`use { }`); a file source stays open until then.
 */
class BoundedZipReader internal constructor(
    private val channel: SeekableByteChannel,
    private val parsed: ZipEntries.ParsedArchive,
) : AutoCloseable {
    private var closed = false

    /** Every entry of the central directory, in archive order. */
    val entries: List<ArchiveEntry> = parsed.entries.map { it.entry }

    /**
     * Streams each entry [select] accepts, in archive order, into [consumer]. Directories are
     * skipped, and so are entries the policies of [ZipReadOptions.security] skip; see the class
     * description for the checks.
     *
     * An exception thrown by [consumer] itself (not by the entry stream) ends the read and is
     * rethrown after the entry stream is closed.
     */
    fun read(
        options: ZipReadOptions = ZipReadOptions(),
        select: (ArchiveEntry) -> Boolean,
        consumer: ZipEntryConsumer,
    ): ArchiveResult<ZipReadReport> {
        check(!closed) { "BoundedZipReader is closed" }
        val security = options.security
        val quota = QuotaTracker(security, options.cancellationToken, EmptyCoroutineContext)
        val skipped = mutableListOf<ArchiveWarning.SkippedUnsafeEntry>()
        var entriesRead = 0
        for (item in parsed.entries) {
            quota.checkCancelled()?.let { return ArchiveResult.Failure(it) }
            val entry = item.entry
            if (!select(entry)) continue
            quota.checkNextEntry()?.let { return ArchiveResult.Failure(it) }

            if (entry.isSymlink || entry.isSpecialEntry) {
                val reason = if (entry.isSymlink) UnsafeEntryReason.SYMLINK else UnsafeEntryReason.SPECIAL_ENTRY
                when (security.symlinkPolicy) {
                    SymlinkPolicy.FAIL -> return ArchiveResult.Failure(ArchiveError.SecurityViolation(entry.path, reason))
                    SymlinkPolicy.SKIP_AND_REPORT -> {
                        skipped += ArchiveWarning.SkippedUnsafeEntry(entry.path, reason)
                        continue
                    }
                }
            }
            when (val check = SecurityGuards.checkEntryName(entry.path, security)) {
                SecurityGuards.EntryNameCheck.RootOnly -> continue
                is SecurityGuards.EntryNameCheck.Unsafe -> when (security.unsafePathPolicy) {
                    UnsafePathPolicy.FAIL -> return ArchiveResult.Failure(ArchiveError.SecurityViolation(entry.path, check.reason))
                    UnsafePathPolicy.SKIP_AND_REPORT -> {
                        skipped += ArchiveWarning.SkippedUnsafeEntry(entry.path, check.reason)
                        continue
                    }
                }
                SecurityGuards.EntryNameCheck.Safe -> Unit
            }
            if (entry.isDirectory) continue

            val opened = when (val o = ZipEntries.openEntryStream(channel, parsed.baseOffset, item, options.password)) {
                is ZipEntries.EntryStream.Failed -> return ArchiveResult.Failure(o.error)
                is ZipEntries.EntryStream.Open -> o
            }
            val bounded = CheckedEntryStream(opened.input, item, quota, opened.expectedCrc)
            try {
                bounded.use {
                    consumer.consume(entry, it)
                    it.drainAndVerify()
                }
            } catch (e: Exception) {
                bounded.failure?.let { return ArchiveResult.Failure(it) }
                throw e
            }
            bounded.failure?.let { return ArchiveResult.Failure(it) }
            entriesRead++
        }
        return ArchiveResult.Success(
            ZipReadReport(
                entriesRead = entriesRead,
                totalBytesRead = quota.totalBytesWritten,
                skippedUnsafeEntries = skipped.toList(),
                warnings = (quota.warnings + skipped).distinct(),
            ),
        )
    }

    /**
     * Reads each entry [select] accepts into memory, with the same checks as [read]. An entry is
     * also limited to the largest byte array ([MAX_ARRAY_BYTES]). Returns all entries or a failure,
     * never part of them.
     */
    fun readBytes(
        options: ZipReadOptions = ZipReadOptions(),
        select: (ArchiveEntry) -> Boolean,
    ): ArchiveResult<List<ZipEntryBytes>> {
        val capped = options.withEntryCap(MAX_ARRAY_BYTES)
        val out = ArrayList<ZipEntryBytes>()
        return when (val res = read(capped, select) { entry, input -> out += ZipEntryBytes(entry, input.readBytes()) }) {
            is ArchiveResult.Success -> ArchiveResult.Success(out)
            is ArchiveResult.Failure -> res
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            channel.close()
        }
    }

    companion object {
        /** The largest entry [readBytes] returns (the JVM's array limit). */
        const val MAX_ARRAY_BYTES: Long = Int.MAX_VALUE - 8L

        /**
         * Opens [source] as a ZIP archive and parses its central directory once, refusing more
         * than [maxEntries] entries before reading them all. Nothing is extracted.
         */
        fun open(
            source: ArchiveSource,
            maxEntries: Int = SecurityOptions.DEFAULT_MAX_ENTRIES,
            cancellationToken: CancellationToken? = null,
        ): ArchiveResult<BoundedZipReader> {
            require(maxEntries > 0) { "maxEntries must be positive" }
            if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
            val channel = try {
                ZipSpec.openChannel(source)
            } catch (e: IOException) {
                return ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Cannot open ZIP archive", (source as? ArchiveSource.File)?.path))
            }
            return try {
                ArchiveResult.Success(BoundedZipReader(channel, ZipEntries.parseCentralDirectory(channel, cancellationToken, maxEntries)))
            } catch (e: Exception) {
                runCatching { channel.close() }
                when (e) {
                    is ZipEntries.CancelledException -> ArchiveResult.Failure(ArchiveError.Cancelled)
                    is ZipEntries.EntryLimitException -> ArchiveResult.Failure(
                        ArchiveError.EntryLimitExceeded(e.count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), e.limit),
                    )
                    is ZipEntries.ZipFormatException -> ArchiveResult.Failure(ArchiveError.CorruptArchive(e.message ?: "Invalid ZIP archive"))
                    is IOException -> ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "I/O error reading ZIP archive"))
                    else -> throw e
                }
            }
        }
    }
}

/** Receives one entry's bytes from [BoundedZipReader.read]. */
fun interface ZipEntryConsumer {
    /**
     * Reads [input] (all of it or part of it) for [entry]. The stream is valid only during this
     * call; it throws an [IOException] when a check fails, and its bytes are provisional until
     * the read returns [ArchiveResult.Success].
     */
    fun consume(entry: ArchiveEntry, input: InputStream)
}

/** Options of one [BoundedZipReader] read. */
class ZipReadOptions(
    val security: SecurityOptions = SecurityOptions(),
    val password: CharArray? = null,
    val cancellationToken: CancellationToken? = null,
) {
    internal fun withEntryCap(cap: Long): ZipReadOptions =
        if (security.maxEntryBytes <= cap) this else ZipReadOptions(security.copy(maxEntryBytes = cap), password, cancellationToken)
}

/** What one [BoundedZipReader.read] did. */
data class ZipReadReport(
    val entriesRead: Int,
    val totalBytesRead: Long,
    val skippedUnsafeEntries: List<ArchiveWarning.SkippedUnsafeEntry>,
    val warnings: List<ArchiveWarning>,
)

/** One entry read into memory by [BoundedZipReader.readBytes]. */
class ZipEntryBytes(val entry: ArchiveEntry, val bytes: ByteArray) {
    override fun toString(): String = "ZipEntryBytes(path='${entry.path}', size=${bytes.size})"
}

/**
 * An entry stream that counts every byte against the quota, checks cancellation and the ratio,
 * and verifies the CRC at its end. A failed check is kept in [failure] (so a consumer that
 * swallows the exception cannot hide it) and thrown as an [IOException].
 */
private class CheckedEntryStream(
    private val delegate: InputStream,
    private val item: ZipEntries.ParsedZipEntry,
    private val quota: QuotaTracker,
    private val expectedCrc: Long?,
) : InputStream() {
    var failure: ArchiveError? = null
        private set
    private val crc = if (expectedCrc != null) CRC32() else null
    private var entryBytes = 0L
    private var ended = false
    private val single = ByteArray(1)

    override fun read(): Int {
        val n = read(single, 0, 1)
        return if (n < 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        failure?.let { throw CheckFailed(it) }
        if (ended) return -1
        if (len == 0) return 0
        quota.checkCancelled()?.let { fail(it) }
        val n = try {
            delegate.read(b, off, len)
        } catch (e: Exception) {
            fail(ZipEntries.mapConsumeException(e, item) ?: ArchiveError.CorruptArchive(e.message ?: "Corrupt ZIP entry stream", item.entry.path))
        }
        if (n < 0) {
            ended = true
            if (crc != null && expectedCrc != null && crc.value != expectedCrc) {
                fail(ZipEntries.remapConsumeError(ArchiveError.CorruptArchive("CRC-32 mismatch", item.entry.path), item)!!)
            }
            return -1
        }
        if (n == 0) return 0
        entryBytes += n
        quota.onBytesDecompressedBlocking(item.entry, n.toLong(), entryBytes, item.entry.compressedSize)?.let { fail(it) }
        crc?.update(b, off, n)
        return n
    }

    fun drainAndVerify() {
        val buffer = ByteArray(64 * 1024)
        while (read(buffer, 0, buffer.size) >= 0) Unit
    }

    override fun close() {
        delegate.close()
    }

    private fun fail(error: ArchiveError): Nothing {
        failure = error
        throw CheckFailed(error)
    }

    private class CheckFailed(error: ArchiveError) : IOException("ZIP read stopped: $error")
}
