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
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.tukaani.xz.CorruptedInputException
import org.tukaani.xz.LZMA2Options
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.crypto.BadPaddingException

internal object SevenZBackend {
    private const val UNIX_DIR_MODE = 0x41ED // 040755
    private const val UNIX_FILE_MODE = 0x81A4 // 0100644
    private const val UNIX_EXTENSION_FLAG = 0x8000
    private const val WIN_DIRECTORY = 0x10
    private const val WIN_ARCHIVE = 0x20

    fun list(
        source: ArchiveSource,
        password: CharArray?,
        cancellationToken: CancellationToken?,
        maxMemoryKb: Int? = null,
    ): ArchiveResult<ArchiveListing> {
        if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
        return try {
            openSevenZ(source, password, maxMemoryKb).use { sevenZ ->
                val rawEntries = sevenZ.entries.toList()
                var inferredEncrypted = false
                var inferredCodec: String? = null
                val firstStreamEntry = rawEntries.firstOrNull { !it.isDirectory && it.hasStream() }
                if (firstStreamEntry != null && firstStreamEntry.contentMethods == null) {
                    try {
                        sevenZ.getInputStream(firstStreamEntry)?.use { }
                        val methods = firstStreamEntry.contentMethods?.toList().orEmpty()
                        inferredEncrypted = methods.any { it.method == SevenZMethod.AES256SHA256 }
                        inferredCodec = methods.firstOrNull { it.method != SevenZMethod.AES256SHA256 }?.method?.name
                    } catch (_: PasswordRequiredException) {
                        inferredEncrypted = true
                    } catch (e: IOException) {
                        CompressorStreams.findMemoryLimitError(e, firstStreamEntry.name)?.let {
                            return ArchiveResult.Failure(it)
                        }
                        // Ignore stream probe errors during listing; extraction/test validates streams.
                    }
                }
                val entries = rawEntries.map { toArchiveEntry(it, inferredEncrypted, inferredCodec) }
                val totalUncompressed = entries.filter { !it.isDirectory }.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
                val totalCompressed = sourceByteLength(source)
                ArchiveResult.Success(
                    ArchiveListing(
                        format = ArchiveFormat.SEVEN_Z,
                        entries = entries,
                        totalUncompressedSize = totalUncompressed,
                        totalCompressedSize = totalCompressed,
                        isHeaderEncrypted = SevenZHeaderEncryption.isHeaderEncrypted(source),
                    ),
                )
            }
        } catch (e: PasswordRequiredException) {
            ArchiveResult.Failure(ArchiveError.PasswordRequired(headerEncrypted = true))
        } catch (e: IOException) {
            ArchiveResult.Failure(mapOpenOrReadError(e, password != null, null))
        }
    }

    suspend fun extract(
        source: ArchiveSource,
        destination: Path,
        options: ExtractOptions,
        archiveNameHint: String,
        originCollector: OriginMarkCollector = OriginMarkCollector.NONE,
    ): ArchiveResult<ExtractReport> {
        return try {
            openSevenZ(source, options.password, options.security.maxMemoryKb).use { sevenZ ->
                val allEntries = sevenZ.entries.map { toArchiveEntry(it) }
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

                val selectedCount = allEntries.count { options.entryFilter?.invoke(it) ?: true }
                val totalExpected = allEntries
                    .filter { !it.isDirectory && (options.entryFilter?.invoke(it) ?: true) }
                    .sumOf { it.uncompressedSize.coerceAtLeast(0L) }

                val session = ExtractionSession(
                    format = ArchiveFormat.SEVEN_Z,
                    destinationReal = effectiveDest,
                    options = options,
                    smartPlan = smartPlan,
                    totalEntriesHint = selectedCount,
                    totalExpectedBytesHint = totalExpected,
                    coroutineContext = currentCoroutineContext(),
                    checkDiskSpace = true,
                    originCollector = originCollector,
                )

                while (true) {
                    val rawEntry = sevenZ.nextEntry ?: break
                    val entry = toArchiveEntry(rawEntry)
                    if (options.entryFilter != null && !options.entryFilter.invoke(entry)) {
                        continue
                    }
                    when (val outcome = session.prepareEntry(entry)) {
                        is ExtractionSession.PrepareOutcome.Abort -> return ArchiveResult.Failure(outcome.error)
                        ExtractionSession.PrepareOutcome.SkipEntry -> continue
                        is ExtractionSession.PrepareOutcome.ExtractToFile -> {
                            val err = try {
                                val stream = sevenZ.getInputStream(rawEntry)
                                session.writeStreamToTarget(entry, outcome.targetPath, stream, expectedCrc32 = null)
                            } catch (e: PasswordRequiredException) {
                                ArchiveError.PasswordRequired(headerEncrypted = false, entryPath = entry.path)
                            } catch (e: IOException) {
                                mapOpenOrReadError(e, options.password != null && entry.isEncrypted, entry.path)
                            }
                            if (err != null) return ArchiveResult.Failure(err)
                        }
                    }
                }
                ArchiveResult.Success(session.buildReport())
            }
        } catch (_: PasswordRequiredException) {
            ArchiveResult.Failure(ArchiveError.PasswordRequired(headerEncrypted = true))
        } catch (e: IOException) {
            ArchiveResult.Failure(mapOpenOrReadError(e, options.password != null, null))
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
            openSevenZ(source, password, security.maxMemoryKb).use { sevenZ ->
                val allEntries = sevenZ.entries.map { toArchiveEntry(it) }
                val totalExpected = allEntries.filter { !it.isDirectory }.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
                val dummyDest = Path.of(".").toAbsolutePath().normalize()
                val session = ExtractionSession(
                    format = ArchiveFormat.SEVEN_Z,
                    destinationReal = dummyDest,
                    options = ExtractOptions(
                        password = password,
                        security = security,
                        cancellationToken = cancellationToken,
                        progressListener = progressListener,
                    ),
                    smartPlan = null,
                    totalEntriesHint = allEntries.size,
                    totalExpectedBytesHint = totalExpected,
                    coroutineContext = currentCoroutineContext(),
                )

                var verified = 0
                while (true) {
                    val rawEntry = sevenZ.nextEntry ?: break
                    val entry = toArchiveEntry(rawEntry)
                    session.quota.checkNextEntry()?.let { return ArchiveResult.Failure(it) }
                    if (entry.isDirectory || entry.isSymlink || entry.isSpecialEntry) {
                        session.markDirectoryTested(entry.path)
                        verified++
                        continue
                    }
                    val err = try {
                        session.testStream(entry, sevenZ.getInputStream(rawEntry), expectedCrc32 = null)
                    } catch (e: PasswordRequiredException) {
                        ArchiveError.PasswordRequired(headerEncrypted = false, entryPath = entry.path)
                    } catch (e: IOException) {
                        mapOpenOrReadError(e, password != null && entry.isEncrypted, entry.path)
                    }
                    if (err != null) return ArchiveResult.Failure(err)
                    verified++
                }
                ArchiveResult.Success(
                    TestReport(
                        format = ArchiveFormat.SEVEN_Z,
                        entriesVerified = verified,
                        totalBytesVerified = session.quota.totalBytesWritten,
                        warnings = session.quota.warnings.toList(),
                    ),
                )
            }
        } catch (_: PasswordRequiredException) {
            ArchiveResult.Failure(ArchiveError.PasswordRequired(headerEncrypted = true))
        } catch (e: IOException) {
            ArchiveResult.Failure(mapOpenOrReadError(e, password != null, null))
        }
    }

    suspend fun create(
        output: Path,
        inputs: List<CreateInput>,
        options: CreateOptions,
    ): ArchiveResult<CreateReport> {
        var encryptHeaders = false
        val password: CharArray? = when (val enc = options.encryption) {
            CreateEncryption.None -> null
            is CreateEncryption.SevenZipAes256 -> {
                encryptHeaders = enc.encryptHeaders
                enc.password
            }
            is CreateEncryption.WinZipAes256 -> {
                return ArchiveResult.Failure(
                    ArchiveError.UnsupportedFeature("WinZipAes256 encryption is only valid for .zip", ArchiveFormat.SEVEN_Z),
                )
            }
        }

        val items = try {
            CreateInputHelper.collect(inputs, options.followSymlinks)
        } catch (e: IOException) {
            return ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Failed reading inputs", output))
        }

        val absOut = output.toAbsolutePath().normalize()
        val parentDir = absOut.parent ?: Path.of(".").toAbsolutePath().normalize()
        Files.createDirectories(parentDir)
        val tempFile = Files.createTempFile(parentDir, ".ks-7z-create-", ".tmp")
        var promoted = false
        val totalExpectedBytes = items.filter { !it.isDirectory }.sumOf { it.sizeBytes }
        var totalWritten = 0L

        try {
            val writer = if (password != null) {
                SevenZOutputFile(tempFile.toFile(), password)
            } else {
                SevenZOutputFile(tempFile.toFile())
            }
            writer.use { sz ->
                val methodConfig = when (options.compressionLevel) {
                    CompressionLevel.STORE -> SevenZMethodConfiguration(SevenZMethod.COPY)
                    CompressionLevel.FAST -> SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(1))
                    CompressionLevel.NORMAL -> SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(6))
                    CompressionLevel.BEST -> SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(8))
                }
                sz.setContentMethods(listOf(methodConfig))

                val buffer = ByteArray(64 * 1024)
                var processed = 0
                for (item in items) {
                    CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }
                    val entry = SevenZArchiveEntry().apply {
                        name = if (item.isDirectory) item.archivePath.trimEnd('/') + "/" else item.archivePath
                        isDirectory = item.isDirectory
                        setLastModifiedTime(java.nio.file.attribute.FileTime.fromMillis(item.lastModifiedMs))
                        // Windows attribute bits, the "Unix extension" flag (0x8000) and the Unix mode in the high
                        // 16 bits: 040755 for a directory, 0100644 for a file, so Unix tools extract them usable.
                        setHasWindowsAttributes(true)
                        windowsAttributes = if (item.isDirectory) {
                            (UNIX_DIR_MODE shl 16) or UNIX_EXTENSION_FLAG or WIN_DIRECTORY
                        } else {
                            (UNIX_FILE_MODE shl 16) or UNIX_EXTENSION_FLAG or WIN_ARCHIVE
                        }
                    }
                    sz.putArchiveEntry(entry)
                    if (!item.isDirectory && item.sourcePath != null) {
                        Files.newInputStream(item.sourcePath).use { input ->
                            while (true) {
                                CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                sz.write(buffer, 0, read)
                                totalWritten += read
                                options.progressListener?.onProgress(
                                    ExtractProgress(processed, items.size, totalWritten, totalExpectedBytes, item.archivePath),
                                )
                            }
                        }
                    }
                    sz.closeArchiveEntry()
                    processed++
                    options.progressListener?.onProgress(
                        ExtractProgress(processed, items.size, totalWritten, totalExpectedBytes, item.archivePath),
                    )
                }
                sz.finish()
            }

            if (password != null && encryptHeaders) {
                // "Encrypt file names": hide the header (names, sizes, dates) behind the same password.
                SevenZHeaderEncryption.encryptInPlace(tempFile, password)
            }
            Files.move(tempFile, absOut, StandardCopyOption.REPLACE_EXISTING)
            promoted = true
            return ArchiveResult.Success(
                CreateReport(
                    outputPath = absOut,
                    format = ArchiveFormat.SEVEN_Z,
                    entryCount = items.size,
                    totalUncompressedBytes = totalWritten,
                    archiveSizeBytes = Files.size(absOut),
                ),
            )
        } catch (e: IOException) {
            return ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Failed writing 7z archive", absOut))
        } finally {
            if (!promoted) {
                runCatching { Files.deleteIfExists(tempFile) }
            }
        }
    }

    private fun openSevenZ(source: ArchiveSource, password: CharArray?, maxMemoryKb: Int? = null): SevenZFile {
        val channel: SeekableByteChannel = ZipSpec.openChannel(source)
        return try {
            SevenZFile.builder()
                .setSeekableByteChannel(channel)
                .apply {
                    if (password != null) setPassword(password)
                    if (maxMemoryKb != null) setMaxMemoryLimitKiB(maxMemoryKb)
                }
                .get()
        } catch (t: Throwable) {
            runCatching { channel.close() }
            throw t
        }
    }

    private fun toArchiveEntry(
        entry: SevenZArchiveEntry,
        inferredEncrypted: Boolean = false,
        inferredCodec: String? = null,
    ): ArchiveEntry {
        val methods = entry.contentMethods?.toList()
        val encrypted = when {
            methods != null -> methods.any { it.method == SevenZMethod.AES256SHA256 }
            !entry.isDirectory && entry.hasStream() -> inferredEncrypted
            else -> false
        }
        val codecName = methods?.firstOrNull { it.method != SevenZMethod.AES256SHA256 }?.method?.name
            ?: if (!entry.isDirectory && entry.hasStream()) inferredCodec else null
        val winAttrs = entry.windowsAttributes
        val isSymlink = entry.hasWindowsAttributes && (
            ((winAttrs ushr 16) and 0xF000) == 0xA000 || (winAttrs and 0x0400) != 0
            )
        val isSpecial = entry.isAntiItem || (entry.hasWindowsAttributes && (((winAttrs ushr 16) and 0xF000) in setOf(0x1000, 0x2000, 0x6000, 0xC000)))
        val mtimeMs = if (entry.hasLastModifiedDate) entry.lastModifiedTime?.toMillis() else null
        return ArchiveEntry(
            path = entry.name.orEmpty(),
            isDirectory = entry.isDirectory,
            uncompressedSize = if (entry.isDirectory) 0L else entry.size,
            compressedSize = -1L,
            lastModifiedEpochMs = mtimeMs,
            crc32 = if (entry.hasCrc) entry.crcValue else null,
            isEncrypted = encrypted,
            encryptionMethod = if (encrypted) EncryptionMethod.SEVEN_Z_AES_256 else EncryptionMethod.NONE,
            compressionMethod = codecName,
            isSymlink = isSymlink,
            isSpecialEntry = isSpecial,
        )
    }

    private fun mapOpenOrReadError(e: IOException, hasPassword: Boolean, entryPath: String?): ArchiveError {
        CompressorStreams.findMemoryLimitError(e, entryPath)?.let { return it }
        val msg = e.message.orEmpty()
        val lower = msg.lowercase()
        val wrongPasswordCause = e.cause is BadPaddingException ||
            e is CorruptedInputException ||
            lower.contains("corrupted") ||
            lower.contains("checksum") ||
            lower.contains("crc") ||
            lower.contains("encrypted") ||
            lower.contains("header") ||
            lower.contains("password") ||
            lower.contains("padding")
        return if (hasPassword && wrongPasswordCause) {
            ArchiveError.WrongPassword(entryPath)
        } else {
            ArchiveError.CorruptArchive(msg.ifBlank { "Corrupt 7z archive" }, entryPath)
        }
    }

    private fun sourceByteLength(source: ArchiveSource): Long = when (source) {
        is ArchiveSource.File -> runCatching { Files.size(source.path) }.getOrDefault(-1L)
        is ArchiveSource.MultiVolume -> source.parts.sumOf { runCatching { Files.size(it) }.getOrDefault(0L) }
        is ArchiveSource.Bytes -> source.data.size.toLong()
    }
}
