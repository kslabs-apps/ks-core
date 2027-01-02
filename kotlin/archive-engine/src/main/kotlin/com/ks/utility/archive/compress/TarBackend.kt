package com.ks.utility.archive.compress

import com.ks.utility.archive.ArchiveEntry
import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveListing
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.CancellationToken
import com.ks.utility.archive.CompressionLevel
import com.ks.utility.archive.CreateEncryption
import com.ks.utility.archive.CreateInput
import com.ks.utility.archive.CreateInputHelper
import com.ks.utility.archive.CreateOptions
import com.ks.utility.archive.CreateReport
import com.ks.utility.archive.DestinationHelper
import com.ks.utility.archive.EncryptionMethod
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
import com.ks.utility.archive.zip.ZipSpec
import kotlinx.coroutines.currentCoroutineContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipParameters
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.zip.Deflater

internal object TarBackend {
    fun list(
        source: ArchiveSource,
        format: ArchiveFormat,
        cancellationToken: CancellationToken?,
        maxMemoryKb: Int? = null,
    ): ArchiveResult<ArchiveListing> {
        if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
        return try {
            openTarInput(source, format, maxMemoryKb).use { tar ->
                val entries = mutableListOf<ArchiveEntry>()
                while (true) {
                    if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
                    val entry = tar.nextEntry ?: break
                    entries += toArchiveEntry(entry)
                }
                val totalUncompressed = entries.filter { !it.isDirectory }.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
                ArchiveResult.Success(
                    ArchiveListing(
                        format = format,
                        entries = entries,
                        totalUncompressedSize = totalUncompressed,
                        totalCompressedSize = sourceByteLength(source),
                        isHeaderEncrypted = false,
                    ),
                )
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(
                CompressorStreams.findMemoryLimitError(e)
                    ?: ArchiveError.CorruptArchive(e.message ?: "Failed reading $format archive"),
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
        val preListing = if (options.smartExtract || options.progressListener != null) {
            when (val r = list(source, format, options.cancellationToken, options.security.maxMemoryKb)) {
                is ArchiveResult.Failure -> return r
                is ArchiveResult.Success -> r.value
            }
        } else {
            null
        }

        val baseDest = try {
            DestinationHelper.prepareRealDirectory(destination)
        } catch (e: IOException) {
            return ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Invalid destination", destination))
        }

        val smartPlan: SmartExtractPlan? = if (options.smartExtract && preListing != null) {
            SmartExtractPlanner.plan(archiveNameHint, preListing.entries, baseDest, options.security)
        } else {
            null
        }
        val effectiveDest = if (smartPlan != null && smartPlan.usedSubfolder) {
            DestinationHelper.prepareRealDirectory(smartPlan.targetDirectory, originCollector::recordDirectory)
        } else {
            baseDest
        }

        val selectedHint = preListing?.entries?.count { options.entryFilter?.invoke(it) ?: true } ?: -1
        val expectedBytesHint = preListing?.entries
            ?.filter { !it.isDirectory && (options.entryFilter?.invoke(it) ?: true) }
            ?.sumOf { it.uncompressedSize.coerceAtLeast(0L) } ?: -1L

        var currentEntryPath: String? = null
        return try {
            openTarInput(source, format, options.security.maxMemoryKb).use { tar ->
                val session = ExtractionSession(
                    format = format,
                    destinationReal = effectiveDest,
                    options = options,
                    smartPlan = smartPlan,
                    totalEntriesHint = selectedHint,
                    totalExpectedBytesHint = expectedBytesHint,
                    coroutineContext = currentCoroutineContext(),
                    checkDiskSpace = true,
                    originCollector = originCollector,
                )
                while (true) {
                    val raw = tar.nextEntry ?: break
                    val entry = toArchiveEntry(raw)
                    currentEntryPath = entry.path
                    if (options.entryFilter != null && !options.entryFilter.invoke(entry)) {
                        continue
                    }
                    when (val outcome = session.prepareEntry(entry)) {
                        is ExtractionSession.PrepareOutcome.Abort -> return ArchiveResult.Failure(outcome.error)
                        ExtractionSession.PrepareOutcome.SkipEntry -> continue
                        is ExtractionSession.PrepareOutcome.ExtractToFile -> {
                            val err = session.writeStreamToTarget(entry, outcome.targetPath, NonClosingInputStream(tar))
                            if (err != null) return ArchiveResult.Failure(err)
                        }
                    }
                }
                ArchiveResult.Success(session.buildReport())
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(
                CompressorStreams.findMemoryLimitError(e, currentEntryPath)
                    ?: ArchiveError.CorruptArchive(e.message ?: "Corrupt $format stream", currentEntryPath),
            )
        }
    }

    suspend fun test(
        source: ArchiveSource,
        format: ArchiveFormat,
        security: SecurityOptions,
        cancellationToken: CancellationToken?,
        progressListener: ProgressListener?,
    ): ArchiveResult<TestReport> {
        var currentEntryPath: String? = null
        return try {
            openTarInput(source, format, security.maxMemoryKb).use { tar ->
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
                    totalEntriesHint = -1,
                    totalExpectedBytesHint = -1L,
                    coroutineContext = currentCoroutineContext(),
                )
                var verified = 0
                while (true) {
                    val raw = tar.nextEntry ?: break
                    val entry = toArchiveEntry(raw)
                    currentEntryPath = entry.path
                    session.quota.checkNextEntry()?.let { return ArchiveResult.Failure(it) }
                    if (entry.isDirectory || entry.isSymlink || entry.isSpecialEntry) {
                        session.markDirectoryTested(entry.path)
                        verified++
                        continue
                    }
                    val err = session.testStream(entry, NonClosingInputStream(tar))
                    if (err != null) return ArchiveResult.Failure(err)
                    verified++
                }
                ArchiveResult.Success(
                    TestReport(
                        format = format,
                        entriesVerified = verified,
                        totalBytesVerified = session.quota.totalBytesWritten,
                        warnings = session.quota.warnings.toList(),
                    ),
                )
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(
                CompressorStreams.findMemoryLimitError(e, currentEntryPath)
                    ?: ArchiveError.CorruptArchive(e.message ?: "Corrupt $format archive", currentEntryPath),
            )
        }
    }

    suspend fun create(
        output: Path,
        inputs: List<CreateInput>,
        options: CreateOptions,
    ): ArchiveResult<CreateReport> {
        if (options.encryption != CreateEncryption.None) {
            return ArchiveResult.Failure(
                ArchiveError.UnsupportedFeature("${options.format.id} archives do not support encryption", options.format),
            )
        }

        val items = try {
            CreateInputHelper.collect(inputs, options.followSymlinks)
        } catch (e: IOException) {
            return ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Failed reading inputs", output))
        }

        val absOut = output.toAbsolutePath().normalize()
        val parentDir = absOut.parent ?: Path.of(".").toAbsolutePath().normalize()
        Files.createDirectories(parentDir)
        val tempFile = Files.createTempFile(parentDir, ".ks-tar-create-", ".tmp")
        var promoted = false
        val totalExpected = items.filter { !it.isDirectory }.sumOf { it.sizeBytes }
        var totalWritten = 0L

        try {
            Files.newOutputStream(tempFile).use { rawOut ->
                val bufferedOut = BufferedOutputStream(rawOut, 64 * 1024)
                val compressorOut = wrapCompressorOut(bufferedOut, options.format, options.compressionLevel)
                TarArchiveOutputStream(compressorOut, "UTF-8").apply {
                    setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                }.use { tarOut ->
                    val buffer = ByteArray(64 * 1024)
                    var processed = 0
                    for (item in items) {
                        CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }
                        val entryName = if (item.isDirectory) item.archivePath.trimEnd('/') + "/" else item.archivePath
                        val tarEntry = TarArchiveEntry(entryName).apply {
                            if (!item.isDirectory) size = item.sizeBytes
                            setModTime(FileTime.fromMillis(item.lastModifiedMs))
                        }
                        tarOut.putArchiveEntry(tarEntry)
                        if (!item.isDirectory && item.sourcePath != null) {
                            Files.newInputStream(item.sourcePath).use { input ->
                                while (true) {
                                    CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    if (read == 0) continue
                                    tarOut.write(buffer, 0, read)
                                    totalWritten += read
                                    options.progressListener?.onProgress(
                                        ExtractProgress(processed, items.size, totalWritten, totalExpected, item.archivePath),
                                    )
                                }
                            }
                        }
                        tarOut.closeArchiveEntry()
                        processed++
                        options.progressListener?.onProgress(
                            ExtractProgress(processed, items.size, totalWritten, totalExpected, item.archivePath),
                        )
                    }
                    tarOut.finish()
                }
            }

            Files.move(tempFile, absOut, StandardCopyOption.REPLACE_EXISTING)
            promoted = true
            return ArchiveResult.Success(
                CreateReport(
                    outputPath = absOut,
                    format = options.format,
                    entryCount = items.size,
                    totalUncompressedBytes = totalWritten,
                    archiveSizeBytes = Files.size(absOut),
                ),
            )
        } catch (e: IOException) {
            return ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Failed creating ${options.format.id} archive", absOut))
        } finally {
            if (!promoted) {
                runCatching { Files.deleteIfExists(tempFile) }
            }
        }
    }

    private fun openTarInput(source: ArchiveSource, format: ArchiveFormat, maxMemoryKb: Int? = null): TarArchiveInputStream {
        val channel = ZipSpec.openChannel(source)
        return try {
            val rawStream = Channels.newInputStream(channel)
            val buffered = BufferedInputStream(rawStream, 64 * 1024)
            val decompressed: InputStream = when (format) {
                ArchiveFormat.TAR -> buffered
                ArchiveFormat.TAR_GZ -> CompressorStreams.openGzip(buffered, decompressConcatenated = true)
                ArchiveFormat.TAR_BZ2 -> CompressorStreams.openBzip2(buffered, decompressConcatenated = true)
                ArchiveFormat.TAR_XZ -> CompressorStreams.openXz(buffered, decompressConcatenated = true, memoryLimitInKb = maxMemoryKb)
                else -> throw IOException("Unsupported TAR format: $format")
            }
            TarArchiveInputStream(decompressed, "UTF-8")
        } catch (t: Throwable) {
            runCatching { channel.close() }
            throw t
        }
    }

    private fun wrapCompressorOut(
        target: OutputStream,
        format: ArchiveFormat,
        level: CompressionLevel,
    ): OutputStream = when (format) {
        ArchiveFormat.TAR -> target
        ArchiveFormat.TAR_GZ -> {
            val params = GzipParameters().apply {
                compressionLevel = when (level) {
                    CompressionLevel.STORE -> Deflater.NO_COMPRESSION
                    CompressionLevel.FAST -> Deflater.BEST_SPEED
                    CompressionLevel.NORMAL -> Deflater.DEFAULT_COMPRESSION
                    CompressionLevel.BEST -> Deflater.BEST_COMPRESSION
                }
            }
            GzipCompressorOutputStream(target, params)
        }
        ArchiveFormat.TAR_BZ2 -> {
            val blockSize = when (level) {
                CompressionLevel.STORE -> BZip2CompressorOutputStream.MIN_BLOCKSIZE
                CompressionLevel.FAST -> 1
                CompressionLevel.NORMAL -> 5
                CompressionLevel.BEST -> BZip2CompressorOutputStream.MAX_BLOCKSIZE
            }
            BZip2CompressorOutputStream(target, blockSize)
        }
        ArchiveFormat.TAR_XZ -> {
            val preset = when (level) {
                CompressionLevel.STORE -> 0
                CompressionLevel.FAST -> 1
                CompressionLevel.NORMAL -> 6
                CompressionLevel.BEST -> 7
            }
            CompressorStreams.openXzOutput(target, preset)
        }
        else -> throw IOException("Unsupported TAR output format: $format")
    }

    private fun toArchiveEntry(entry: TarArchiveEntry): ArchiveEntry {
        val isSymlink = entry.isSymbolicLink || entry.isLink
        val isSpecial = entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO
        return ArchiveEntry(
            path = entry.name.orEmpty(),
            isDirectory = entry.isDirectory,
            uncompressedSize = if (entry.isDirectory) 0L else entry.size,
            compressedSize = -1L,
            lastModifiedEpochMs = entry.lastModifiedDate?.time,
            crc32 = null,
            isEncrypted = false,
            encryptionMethod = EncryptionMethod.NONE,
            compressionMethod = "TAR",
            isSymlink = isSymlink,
            isSpecialEntry = isSpecial,
            symlinkTarget = if (isSymlink) entry.linkName else null,
        )
    }

    private fun sourceByteLength(source: ArchiveSource): Long = when (source) {
        is ArchiveSource.File -> runCatching { Files.size(source.path) }.getOrDefault(-1L)
        is ArchiveSource.MultiVolume -> source.parts.sumOf { runCatching { Files.size(it) }.getOrDefault(0L) }
        is ArchiveSource.Bytes -> source.data.size.toLong()
    }

    private class NonClosingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        override fun close() {
            // Do not close underlying TarArchiveInputStream between entries.
        }
    }
}
