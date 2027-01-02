package com.ks.utility.archive.zip

import com.ks.utility.archive.ArchiveEntry
import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveListing
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.CancellationToken
import com.ks.utility.archive.DestinationHelper
import com.ks.utility.archive.ExtractOptions
import com.ks.utility.archive.ExtractProgress
import com.ks.utility.archive.ExtractReport
import com.ks.utility.archive.ExtractionSession
import com.ks.utility.archive.OriginMarkCollector
import com.ks.utility.archive.ProgressListener
import com.ks.utility.archive.SecurityOptions
import com.ks.utility.archive.SmartExtractPlan
import com.ks.utility.archive.SmartExtractPlanner
import com.ks.utility.archive.TestReport
import com.ks.utility.archive.UnsafeEntryReason
import kotlinx.coroutines.currentCoroutineContext
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32

internal object ZipReader {
    private const val PARALLEL_MIN_TOTAL_BYTES: Long = 256L * 1024

    private data class PreparedFileTask(
        val item: ZipEntries.ParsedZipEntry,
        val targetPath: Path,
    )

    fun list(source: ArchiveSource, cancellationToken: CancellationToken? = null): ArchiveResult<ArchiveListing> {
        if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
        return try {
            ZipSpec.openChannel(source).use { channel ->
                val parsed = ZipEntries.parseCentralDirectory(channel, cancellationToken)
                val entries = parsed.entries.map { it.entry }
                val totalUncompressed = entries.filter { !it.isDirectory }.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
                val totalCompressed = entries.filter { !it.isDirectory }.sumOf { it.compressedSize.coerceAtLeast(0L) }
                ArchiveResult.Success(
                    ArchiveListing(
                        format = ArchiveFormat.ZIP,
                        entries = entries,
                        totalUncompressedSize = totalUncompressed,
                        totalCompressedSize = totalCompressed,
                        isHeaderEncrypted = false,
                    ),
                )
            }
        } catch (_: ZipEntries.CancelledException) {
            ArchiveResult.Failure(ArchiveError.Cancelled)
        } catch (e: ZipEntries.ZipFormatException) {
            ArchiveResult.Failure(ArchiveError.CorruptArchive(e.message ?: "Invalid ZIP archive"))
        } catch (e: IOException) {
            ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "I/O error reading ZIP archive"))
        }
    }

    suspend fun extract(
        source: ArchiveSource,
        destination: Path,
        options: ExtractOptions,
        archiveNameHint: String,
        maxWorkers: Int = ZipWriter.DEFAULT_MAX_WORKERS,
        originCollector: OriginMarkCollector = OriginMarkCollector.NONE,
    ): ArchiveResult<ExtractReport> {
        return try {
            ZipSpec.openChannel(source).use { channel ->
                val parsed = ZipEntries.parseCentralDirectory(channel, options.cancellationToken)
                val allEntries = parsed.entries.map { it.entry }
                val baseDest = DestinationHelper.prepareRealDirectory(destination)
                val smartPlan: SmartExtractPlan? = if (options.smartExtract) {
                    SmartExtractPlanner.plan(archiveNameHint, allEntries, baseDest, options.security)
                } else {
                    null
                }
                val effectiveDest = if (smartPlan != null && smartPlan.usedSubfolder) {
                    DestinationHelper.prepareRealDirectory(smartPlan.targetDirectory, originCollector::recordDirectory)
                } else {
                    baseDest
                }

                val selected = parsed.entries.filter { options.entryFilter?.invoke(it.entry) ?: true }
                val totalExpected = selected.filter { !it.entry.isDirectory }.sumOf { it.entry.uncompressedSize.coerceAtLeast(0L) }
                val session = ExtractionSession(
                    format = ArchiveFormat.ZIP,
                    destinationReal = effectiveDest,
                    options = options,
                    smartPlan = smartPlan,
                    totalEntriesHint = selected.size,
                    totalExpectedBytesHint = totalExpected,
                    coroutineContext = currentCoroutineContext(),
                    checkDiskSpace = true,
                    originCollector = originCollector,
                )

                val workers = minOf(Runtime.getRuntime().availableProcessors().coerceAtLeast(1), maxWorkers.coerceAtLeast(1))
                val tasks = ArrayList<PreparedFileTask>(selected.size)

                // Entries are prepared ahead and written together. One that meets a file which is still to be
                // written waits until it is on the disk: only then does the conflict policy see it.
                suspend fun writePrepared(): ArchiveError? {
                    val useParallel = workers > 1 &&
                        channel is FileChannel &&
                        tasks.size >= 2 &&
                        tasks.sumOf { it.item.entry.uncompressedSize.coerceAtLeast(0L) } >= PARALLEL_MIN_TOTAL_BYTES
                    if (useParallel && channel is FileChannel) {
                        extractParallel(
                            channel = channel,
                            baseOffset = parsed.baseOffset,
                            tasks = tasks,
                            session = session,
                            options = options,
                            totalEntries = selected.size,
                            totalExpected = totalExpected,
                            workers = workers,
                        )?.let { return it }
                    } else {
                        for (task in tasks) {
                            extractSingleEntry(channel, parsed.baseOffset, task.item, options.password) { stream, expectedCrc ->
                                session.writeStreamToTarget(task.item.entry, task.targetPath, stream, expectedCrc)
                            }?.let { return it }
                        }
                    }
                    tasks.clear()
                    session.promisesKept()
                    return null
                }

                for (item in selected) {
                    if (session.waitsForPromised(item.entry)) {
                        writePrepared()?.let { return ArchiveResult.Failure(it) }
                    }
                    when (val outcome = session.prepareEntry(item.entry)) {
                        is ExtractionSession.PrepareOutcome.Abort -> return ArchiveResult.Failure(outcome.error)
                        ExtractionSession.PrepareOutcome.SkipEntry -> continue
                        is ExtractionSession.PrepareOutcome.ExtractToFile -> {
                            session.promise(outcome.targetPath)
                            tasks += PreparedFileTask(item, outcome.targetPath)
                        }
                    }
                }
                writePrepared()?.let { return ArchiveResult.Failure(it) }
                ArchiveResult.Success(session.buildReport())
            }
        } catch (_: ZipEntries.CancelledException) {
            ArchiveResult.Failure(ArchiveError.Cancelled)
        } catch (e: ZipEntries.ZipFormatException) {
            ArchiveResult.Failure(ArchiveError.CorruptArchive(e.message ?: "Invalid ZIP archive"))
        } catch (e: IOException) {
            ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "I/O error extracting ZIP archive"))
        }
    }

    private fun extractParallel(
        channel: FileChannel,
        baseOffset: Long,
        tasks: List<PreparedFileTask>,
        session: ExtractionSession,
        options: ExtractOptions,
        totalEntries: Int,
        totalExpected: Long,
        workers: Int,
    ): ArchiveError? {
        val abortFlag = AtomicBoolean(false)
        val firstError = AtomicReference<ArchiveError?>(null)
        val completedEntries = AtomicInteger(session.extractedFiles.size + session.createdDirectories.size)
        val quotaLock = Any()
        val progressLock = Any()

        fun fail(err: ArchiveError): ArchiveError {
            firstError.compareAndSet(null, err)
            abortFlag.set(true)
            return err
        }

        val executor = ZipWriter.newWorkerPool(workers, "ks-zip-inflate")
        val futures = ArrayList<Future<ArchiveError?>>(tasks.size)
        try {
            for (task in tasks) {
                futures += executor.submit(
                    Callable {
                        if (abortFlag.get()) return@Callable firstError.get() ?: ArchiveError.Cancelled
                        val item = task.item
                        val entry = item.entry
                        val targetPath = task.targetPath
                        val opened = when (val o = ZipEntries.openEntryStream(channel, baseOffset, item, options.password, positional = true)) {
                            is ZipEntries.EntryStream.Failed -> return@Callable fail(o.error)
                            is ZipEntries.EntryStream.Open -> o
                        }

                        val parent = targetPath.parent ?: session.destinationReal
                        val tempFile = Files.createTempFile(parent, ".ks-part-", ".tmp")
                        var promoted = false
                        try {
                            val err = try {
                                opened.input.use { stream ->
                                    val crc = if (opened.expectedCrc != null) CRC32() else null
                                    val buffer = ByteArray(64 * 1024)
                                    var entryBytes = 0L
                                    Files.newOutputStream(tempFile).use { out ->
                                        while (true) {
                                            if (abortFlag.get() || options.cancellationToken?.isCancelled == true) {
                                                return@use fail(firstError.get() ?: ArchiveError.Cancelled)
                                            }
                                            val read = stream.read(buffer)
                                            if (read < 0) break
                                            if (read == 0) continue
                                            entryBytes += read
                                            val quotaErr = synchronized(quotaLock) {
                                                session.quota.onBytesDecompressedBlocking(entry, read.toLong(), entryBytes, entry.compressedSize)
                                            }
                                            if (quotaErr != null) return@use fail(quotaErr)
                                            crc?.update(buffer, 0, read)
                                            out.write(buffer, 0, read)
                                        }
                                        if (crc != null && opened.expectedCrc != null && crc.value != opened.expectedCrc) {
                                            return@use ArchiveError.CorruptArchive("CRC-32 mismatch", entry.path)
                                        }
                                        null
                                    }
                                }
                            } catch (e: Exception) {
                                ZipEntries.mapConsumeException(e, item) ?: throw e
                            }
                            val remapped = ZipEntries.remapConsumeError(err, item)
                            if (remapped != null) return@Callable fail(remapped)
                            if (abortFlag.get() || options.cancellationToken?.isCancelled == true) {
                                return@Callable fail(firstError.get() ?: ArchiveError.Cancelled)
                            }
                            if (Files.isSymbolicLink(targetPath)) {
                                return@Callable fail(ArchiveError.SecurityViolation(entry.path, UnsafeEntryReason.SYMLINK_ESCAPE))
                            }
                            Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING)
                            promoted = true
                            session.recordOriginFile(targetPath)
                            if (options.preserveModificationTime) {
                                entry.lastModifiedEpochMs?.let { mtime ->
                                    runCatching { Files.setLastModifiedTime(targetPath, FileTime.fromMillis(mtime)) }
                                }
                            }
                            val doneCount = completedEntries.incrementAndGet()
                            options.progressListener?.let { listener ->
                                val processed = synchronized(quotaLock) { session.quota.totalBytesWritten }
                                synchronized(progressLock) {
                                    listener.onProgress(
                                        ExtractProgress(doneCount, totalEntries, processed, totalExpected, entry.path),
                                    )
                                }
                            }
                            null
                        } finally {
                            if (!promoted) runCatching { Files.deleteIfExists(tempFile) }
                        }
                    },
                )
            }

            var orderedError: ArchiveError? = null
            for (fut in futures) {
                val res = try {
                    fut.get()
                } catch (e: ExecutionException) {
                    val cause = e.cause
                    if (cause is IOException) fail(ArchiveError.IoError(cause.message ?: "I/O error extracting ZIP entry"))
                    else throw (cause ?: e)
                }
                if (res != null && orderedError == null) {
                    orderedError = res
                }
            }
            orderedError?.let { return it }
            firstError.get()?.let { return it }

            for (task in tasks) {
                session.extractedFiles.add(task.targetPath)
            }
            return null
        } finally {
            abortFlag.set(true)
            for (fut in futures) fut.cancel(false)
            executor.shutdownNow()
            executor.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    suspend fun test(
        source: ArchiveSource,
        password: CharArray?,
        security: SecurityOptions,
        cancellationToken: CancellationToken?,
        progressListener: ProgressListener?,
        maxWorkers: Int = ZipWriter.DEFAULT_MAX_WORKERS,
    ): ArchiveResult<TestReport> {
        return try {
            ZipSpec.openChannel(source).use { channel ->
                val parsed = ZipEntries.parseCentralDirectory(channel, cancellationToken)
                val totalExpected = parsed.entries.filter { !it.entry.isDirectory }.sumOf { it.entry.uncompressedSize.coerceAtLeast(0L) }
                val dummyDest = Path.of(".").toAbsolutePath().normalize()
                val session = ExtractionSession(
                    format = ArchiveFormat.ZIP,
                    destinationReal = dummyDest,
                    options = ExtractOptions(
                        password = password,
                        security = security,
                        cancellationToken = cancellationToken,
                        progressListener = progressListener,
                    ),
                    smartPlan = null,
                    totalEntriesHint = parsed.entries.size,
                    totalExpectedBytesHint = totalExpected,
                    coroutineContext = currentCoroutineContext(),
                )
                val fileItems = ArrayList<ZipEntries.ParsedZipEntry>(parsed.entries.size)
                var verifiedCount = 0
                for (item in parsed.entries) {
                    session.quota.checkNextEntry()?.let { return ArchiveResult.Failure(it) }
                    if (item.entry.isDirectory || item.entry.isSymlink || item.entry.isSpecialEntry) {
                        session.markDirectoryTested(item.entry.path)
                        verifiedCount++
                    } else {
                        fileItems += item
                    }
                }

                val workers = minOf(Runtime.getRuntime().availableProcessors().coerceAtLeast(1), maxWorkers.coerceAtLeast(1))
                val useParallel = workers > 1 &&
                    channel is FileChannel &&
                    fileItems.size >= 2 &&
                    totalExpected >= PARALLEL_MIN_TOTAL_BYTES

                if (useParallel && channel is FileChannel) {
                    testParallel(
                        channel = channel,
                        baseOffset = parsed.baseOffset,
                        fileItems = fileItems,
                        password = password,
                        session = session,
                        totalEntries = parsed.entries.size,
                        totalExpected = totalExpected,
                        initialVerified = verifiedCount,
                        cancellationToken = cancellationToken,
                        progressListener = progressListener,
                        workers = workers,
                    )?.let { return ArchiveResult.Failure(it) }
                    verifiedCount += fileItems.size
                } else {
                    for (item in fileItems) {
                        val err = extractSingleEntry(channel, parsed.baseOffset, item, password) { stream, expectedCrc ->
                            session.testStream(item.entry, stream, expectedCrc)
                        }
                        if (err != null) return ArchiveResult.Failure(err)
                        verifiedCount++
                    }
                }
                ArchiveResult.Success(
                    TestReport(
                        format = ArchiveFormat.ZIP,
                        entriesVerified = verifiedCount,
                        totalBytesVerified = session.quota.totalBytesWritten,
                        warnings = session.quota.warnings.toList(),
                    ),
                )
            }
        } catch (_: ZipEntries.CancelledException) {
            ArchiveResult.Failure(ArchiveError.Cancelled)
        } catch (e: ZipEntries.ZipFormatException) {
            ArchiveResult.Failure(ArchiveError.CorruptArchive(e.message ?: "Invalid ZIP archive"))
        } catch (e: IOException) {
            ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "I/O error testing ZIP archive"))
        }
    }

    private fun testParallel(
        channel: FileChannel,
        baseOffset: Long,
        fileItems: List<ZipEntries.ParsedZipEntry>,
        password: CharArray?,
        session: ExtractionSession,
        totalEntries: Int,
        totalExpected: Long,
        initialVerified: Int,
        cancellationToken: CancellationToken?,
        progressListener: ProgressListener?,
        workers: Int,
    ): ArchiveError? {
        val abortFlag = AtomicBoolean(false)
        val firstError = AtomicReference<ArchiveError?>(null)
        val completed = AtomicInteger(initialVerified)
        val quotaLock = Any()
        val progressLock = Any()

        fun fail(err: ArchiveError): ArchiveError {
            firstError.compareAndSet(null, err)
            abortFlag.set(true)
            return err
        }

        val executor = ZipWriter.newWorkerPool(workers, "ks-zip-verify")
        val futures = ArrayList<Future<ArchiveError?>>(fileItems.size)
        try {
            for (item in fileItems) {
                futures += executor.submit(
                    Callable {
                        if (abortFlag.get()) return@Callable firstError.get() ?: ArchiveError.Cancelled
                        val entry = item.entry
                        val opened = when (val o = ZipEntries.openEntryStream(channel, baseOffset, item, password, positional = true)) {
                            is ZipEntries.EntryStream.Failed -> return@Callable fail(o.error)
                            is ZipEntries.EntryStream.Open -> o
                        }
                        val err = try {
                            opened.input.use { stream ->
                                val crc = if (opened.expectedCrc != null) CRC32() else null
                                val buffer = ByteArray(64 * 1024)
                                var entryBytes = 0L
                                while (true) {
                                    if (abortFlag.get() || cancellationToken?.isCancelled == true) {
                                        return@use fail(firstError.get() ?: ArchiveError.Cancelled)
                                    }
                                    val read = stream.read(buffer)
                                    if (read < 0) break
                                    if (read == 0) continue
                                    entryBytes += read
                                    val quotaErr = synchronized(quotaLock) {
                                        session.quota.onBytesDecompressedBlocking(entry, read.toLong(), entryBytes, entry.compressedSize)
                                    }
                                    if (quotaErr != null) return@use fail(quotaErr)
                                    crc?.update(buffer, 0, read)
                                }
                                if (crc != null && opened.expectedCrc != null && crc.value != opened.expectedCrc) {
                                    return@use ArchiveError.CorruptArchive("CRC-32 mismatch", entry.path)
                                }
                                null
                            }
                        } catch (e: Exception) {
                            ZipEntries.mapConsumeException(e, item) ?: throw e
                        }
                        val remapped = ZipEntries.remapConsumeError(err, item)
                        if (remapped != null) return@Callable fail(remapped)
                        val doneCount = completed.incrementAndGet()
                        progressListener?.let { listener ->
                            val processed = synchronized(quotaLock) { session.quota.totalBytesWritten }
                            synchronized(progressLock) {
                                listener.onProgress(ExtractProgress(doneCount, totalEntries, processed, totalExpected, entry.path))
                            }
                        }
                        null
                    },
                )
            }
            var orderedError: ArchiveError? = null
            for (fut in futures) {
                val res = try {
                    fut.get()
                } catch (e: ExecutionException) {
                    val cause = e.cause
                    if (cause is IOException) fail(ArchiveError.IoError(cause.message ?: "I/O error testing ZIP entry"))
                    else throw (cause ?: e)
                }
                if (res != null && orderedError == null) orderedError = res
            }
            return orderedError ?: firstError.get()
        } finally {
            abortFlag.set(true)
            for (fut in futures) fut.cancel(false)
            executor.shutdownNow()
            executor.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private suspend inline fun extractSingleEntry(
        channel: SeekableByteChannel,
        baseOffset: Long,
        item: ZipEntries.ParsedZipEntry,
        password: CharArray?,
        consume: (InputStream, Long?) -> ArchiveError?,
    ): ArchiveError? {
        val opened = when (val o = ZipEntries.openEntryStream(channel, baseOffset, item, password)) {
            is ZipEntries.EntryStream.Failed -> return o.error
            is ZipEntries.EntryStream.Open -> o
        }
        return try {
            opened.input.use { s -> ZipEntries.remapConsumeError(consume(s, opened.expectedCrc), item) }
        } catch (e: Exception) {
            ZipEntries.mapConsumeException(e, item) ?: throw e
        }
    }
}
