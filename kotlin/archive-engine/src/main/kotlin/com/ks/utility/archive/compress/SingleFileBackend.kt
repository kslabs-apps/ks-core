package com.ks.utility.archive.compress

import com.ks.utility.archive.ArchiveDetector
import com.ks.utility.archive.ArchiveEntry
import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveListing
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.CancellationToken
import com.ks.utility.archive.DestinationHelper
import com.ks.utility.archive.EncryptionMethod
import com.ks.utility.archive.ExtractOptions
import com.ks.utility.archive.ExtractReport
import com.ks.utility.archive.ExtractionSession
import com.ks.utility.archive.OriginMarkCollector
import com.ks.utility.archive.ProgressListener
import com.ks.utility.archive.SecurityOptions
import com.ks.utility.archive.SmartExtractPlan
import com.ks.utility.archive.SmartExtractPlanner
import com.ks.utility.archive.TestReport
import com.ks.utility.archive.zip.ZipSpec
import kotlinx.coroutines.currentCoroutineContext
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path

internal object SingleFileBackend {
    fun list(
        source: ArchiveSource,
        format: ArchiveFormat,
        archiveNameHint: String,
        cancellationToken: CancellationToken?,
        maxMemoryKb: Int? = null,
    ): ArchiveResult<ArchiveListing> {
        if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
        return try {
            openStream(source, format, maxMemoryKb).use { stream ->
                val entry = buildSingleEntry(source, format, archiveNameHint, stream)
                if (format == ArchiveFormat.XZ && maxMemoryKb != null) {
                    // XZInputStream parses the block header (and checks memory limit) lazily on first read.
                    stream.read(ByteArray(1))
                }
                ArchiveResult.Success(
                    ArchiveListing(
                        format = format,
                        entries = listOf(entry),
                        totalUncompressedSize = -1L,
                        totalCompressedSize = entry.compressedSize,
                        isHeaderEncrypted = false,
                    ),
                )
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(
                CompressorStreams.findMemoryLimitError(e)
                    ?: ArchiveError.CorruptArchive(e.message ?: "Failed reading ${format.id} stream"),
            )
        }
    }

    suspend fun extract(
        source: ArchiveSource,
        format: ArchiveFormat,
        destination: Path,
        options: ExtractOptions,
        archiveNameHint: String,
        originCollector: OriginMarkCollector = OriginMarkCollector.NONE,
    ): ArchiveResult<ExtractReport> {
        val baseDest = try {
            DestinationHelper.prepareRealDirectory(destination)
        } catch (e: IOException) {
            return ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Invalid destination", destination))
        }

        var currentEntryPath: String? = null
        return try {
            openStream(source, format, options.security.maxMemoryKb).use { stream ->
                val entry = buildSingleEntry(source, format, archiveNameHint, stream)
                currentEntryPath = entry.path
                if (options.entryFilter != null && !options.entryFilter.invoke(entry)) {
                    return ArchiveResult.Success(
                        ExtractReport(
                            format = format,
                            targetDirectory = baseDest,
                            extractedFiles = emptyList(),
                            createdDirectories = emptyList(),
                            skippedConflicts = emptyList(),
                            skippedUnsafeEntries = emptyList(),
                            warnings = emptyList(),
                            totalBytesWritten = 0L,
                        ),
                    )
                }

                val smartPlan: SmartExtractPlan? = if (options.smartExtract) {
                    SmartExtractPlanner.plan(archiveNameHint, listOf(entry), baseDest, options.security)
                } else {
                    null
                }
                val session = ExtractionSession(
                    format = format,
                    destinationReal = smartPlan?.targetDirectory ?: baseDest,
                    options = options,
                    smartPlan = smartPlan,
                    totalEntriesHint = 1,
                    totalExpectedBytesHint = -1L,
                    coroutineContext = currentCoroutineContext(),
                    checkDiskSpace = true,
                    originCollector = originCollector,
                )
                when (val outcome = session.prepareEntry(entry)) {
                    is ExtractionSession.PrepareOutcome.Abort -> ArchiveResult.Failure(outcome.error)
                    ExtractionSession.PrepareOutcome.SkipEntry -> ArchiveResult.Success(session.buildReport())
                    is ExtractionSession.PrepareOutcome.ExtractToFile -> {
                        val err = session.writeStreamToTarget(entry, outcome.targetPath, stream)
                        if (err != null) ArchiveResult.Failure(err) else ArchiveResult.Success(session.buildReport())
                    }
                }
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(
                CompressorStreams.findMemoryLimitError(e, currentEntryPath)
                    ?: ArchiveError.CorruptArchive(e.message ?: "Corrupt ${format.id} stream", currentEntryPath),
            )
        }
    }

    suspend fun test(
        source: ArchiveSource,
        format: ArchiveFormat,
        archiveNameHint: String,
        security: SecurityOptions,
        cancellationToken: CancellationToken?,
        progressListener: ProgressListener?,
    ): ArchiveResult<TestReport> {
        var currentEntryPath: String? = null
        return try {
            openStream(source, format, security.maxMemoryKb).use { stream ->
                val entry = buildSingleEntry(source, format, archiveNameHint, stream)
                currentEntryPath = entry.path
                val dummyDest = Path.of(".").toAbsolutePath().normalize()
                val session = ExtractionSession(
                    format = format,
                    destinationReal = dummyDest,
                    options = ExtractOptions(
                        security = security,
                        cancellationToken = cancellationToken,
                        progressListener = progressListener,
                    ),
                    smartPlan = null,
                    totalEntriesHint = 1,
                    totalExpectedBytesHint = -1L,
                    coroutineContext = currentCoroutineContext(),
                )
                session.quota.checkNextEntry()?.let { return ArchiveResult.Failure(it) }
                val err = session.testStream(entry, stream)
                if (err != null) return ArchiveResult.Failure(err)
                ArchiveResult.Success(
                    TestReport(
                        format = format,
                        entriesVerified = 1,
                        totalBytesVerified = session.quota.totalBytesWritten,
                        warnings = session.quota.warnings.toList(),
                    ),
                )
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(
                CompressorStreams.findMemoryLimitError(e, currentEntryPath)
                    ?: ArchiveError.CorruptArchive(e.message ?: "Corrupt ${format.id} stream", currentEntryPath),
            )
        }
    }

    private fun openStream(source: ArchiveSource, format: ArchiveFormat, maxMemoryKb: Int? = null): InputStream {
        val channel = ZipSpec.openChannel(source)
        return try {
            val buffered = BufferedInputStream(Channels.newInputStream(channel), 64 * 1024)
            when (format) {
                ArchiveFormat.GZIP -> CompressorStreams.openGzip(buffered, decompressConcatenated = true)
                ArchiveFormat.BZIP2 -> CompressorStreams.openBzip2(buffered, decompressConcatenated = true)
                ArchiveFormat.XZ -> CompressorStreams.openXz(buffered, decompressConcatenated = true, memoryLimitInKb = maxMemoryKb)
                else -> throw IOException("Unsupported single-file format: $format")
            }
        } catch (t: Throwable) {
            runCatching { channel.close() }
            throw t
        }
    }

    private fun buildSingleEntry(
        source: ArchiveSource,
        format: ArchiveFormat,
        archiveNameHint: String,
        stream: InputStream,
    ): ArchiveEntry {
        val gzipFname = (stream as? GzipCompressorInputStream)?.metaData?.fileName?.takeIf { it.isNotBlank() }
        val fallbackName = ArchiveDetector.stripArchiveExtension(archiveNameHint).ifBlank { "data" }
        val entryName = gzipFname ?: fallbackName
        val gzipMtime = (stream as? GzipCompressorInputStream)?.metaData?.modificationTime?.takeIf { it > 0L }?.let { it * 1000L }
        val compressedSize = when (source) {
            is ArchiveSource.File -> runCatching { Files.size(source.path) }.getOrDefault(-1L)
            is ArchiveSource.MultiVolume -> source.parts.sumOf { runCatching { Files.size(it) }.getOrDefault(0L) }
            is ArchiveSource.Bytes -> source.data.size.toLong()
        }
        return ArchiveEntry(
            path = entryName,
            isDirectory = false,
            uncompressedSize = -1L,
            compressedSize = compressedSize,
            lastModifiedEpochMs = gzipMtime,
            crc32 = null,
            isEncrypted = false,
            encryptionMethod = EncryptionMethod.NONE,
            compressionMethod = format.id.uppercase(),
        )
    }
}
