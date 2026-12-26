package com.ks.utility.archive.zip

import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveListing
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.CancellationToken
import com.ks.utility.archive.DestinationHelper
import com.ks.utility.archive.ExtractOptions
import com.ks.utility.archive.ExtractReport
import com.ks.utility.archive.ProgressListener
import com.ks.utility.archive.QuotaTracker
import com.ks.utility.archive.SecurityOptions
import com.ks.utility.archive.SmartExtractPlan
import com.ks.utility.archive.SmartExtractPlanner
import com.ks.utility.archive.TestReport
import kotlinx.coroutines.currentCoroutineContext
import java.io.IOException
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import java.nio.file.Path

internal object ZipReader {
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
                    DestinationHelper.prepareRealDirectory(smartPlan.targetDirectory)
                } else {
                    baseDest
                }

                val selected = parsed.entries.filter { options.entryFilter?.invoke(it.entry) ?: true }
                val totalExpected = selected.filter { !it.entry.isDirectory }.sumOf { it.entry.uncompressedSize.coerceAtLeast(0L) }
                val session = com.ks.utility.archive.ExtractionSession(
                    format = ArchiveFormat.ZIP,
                    destinationReal = effectiveDest,
                    options = options,
                    smartPlan = smartPlan,
                    totalEntriesHint = selected.size,
                    totalExpectedBytesHint = totalExpected,
                    coroutineContext = currentCoroutineContext(),
                    checkDiskSpace = true,
                )

                for (item in selected) {
                    when (val outcome = session.prepareEntry(item.entry)) {
                        is com.ks.utility.archive.ExtractionSession.PrepareOutcome.Abort -> {
                            return ArchiveResult.Failure(outcome.error)
                        }
                        com.ks.utility.archive.ExtractionSession.PrepareOutcome.SkipEntry -> continue
                        is com.ks.utility.archive.ExtractionSession.PrepareOutcome.ExtractToFile -> {
                            val err = extractSingleEntry(channel, parsed.baseOffset, item, options.password) { stream, expectedCrc ->
                                session.writeStreamToTarget(item.entry, outcome.targetPath, stream, expectedCrc)
                            }
                            if (err != null) return ArchiveResult.Failure(err)
                        }
                    }
                }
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

    suspend fun test(
        source: ArchiveSource,
        password: CharArray?,
        security: SecurityOptions,
        cancellationToken: CancellationToken?,
        progressListener: ProgressListener?,
    ): ArchiveResult<TestReport> {
        return try {
            ZipSpec.openChannel(source).use { channel ->
                val parsed = ZipEntries.parseCentralDirectory(channel, cancellationToken)
                val totalExpected = parsed.entries.filter { !it.entry.isDirectory }.sumOf { it.entry.uncompressedSize.coerceAtLeast(0L) }
                val dummyDest = Path.of(".").toAbsolutePath().normalize()
                val session = com.ks.utility.archive.ExtractionSession(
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
                var verifiedCount = 0
                for (item in parsed.entries) {
                    session.quota.checkNextEntry()?.let { return ArchiveResult.Failure(it) }
                    if (item.entry.isDirectory || item.entry.isSymlink || item.entry.isSpecialEntry) {
                        session.markDirectoryTested(item.entry.path)
                        verifiedCount++
                        continue
                    }
                    val err = extractSingleEntry(channel, parsed.baseOffset, item, password) { stream, expectedCrc ->
                        session.testStream(item.entry, stream, expectedCrc)
                    }
                    if (err != null) return ArchiveResult.Failure(err)
                    verifiedCount++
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
