package com.ks.utility.archive.unrar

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
import com.ks.utility.archive.UnsafeEntryReason
import kotlinx.coroutines.currentCoroutineContext
import java.io.BufferedOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.zip.CRC32

internal object RarBackend {
    private data class ResolvedRarSource(
        val primaryPath: Path,
        val volumes: List<Path>,
        val tempFileToDelete: Path? = null,
    ) : AutoCloseable {
        override fun close() {
            tempFileToDelete?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    fun list(
        source: ArchiveSource,
        password: CharArray?,
        cancellationToken: CancellationToken?,
    ): ArchiveResult<ArchiveListing> {
        if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
        unavailableError()?.let { return ArchiveResult.Failure(it) }

        return try {
            resolveSource(source).use { resolved ->
                listResolved(resolved, password, cancellationToken)
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Failed opening RAR archive"))
        }
    }

    suspend fun extract(
        source: ArchiveSource,
        destination: Path,
        options: ExtractOptions,
        archiveNameHint: String,
        originCollector: OriginMarkCollector = OriginMarkCollector.NONE,
    ): ArchiveResult<ExtractReport> {
        if (options.cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
        unavailableError()?.let { return ArchiveResult.Failure(it) }

        return try {
            resolveSource(source).use { resolved ->
                val listingResult = listResolved(resolved, options.password, options.cancellationToken)
                val listing = when (listingResult) {
                    is ArchiveResult.Failure -> return listingResult
                    is ArchiveResult.Success -> listingResult.value
                }

                val baseDest = DestinationHelper.prepareRealDirectory(destination)
                val smartPlan: SmartExtractPlan? = if (options.smartExtract) {
                    SmartExtractPlanner.plan(archiveNameHint, listing.entries, baseDest, options.security)
                } else {
                    null
                }
                val effectiveDest = if (smartPlan != null && smartPlan.usedSubfolder) {
                    DestinationHelper.prepareRealDirectory(smartPlan.targetDirectory, originCollector::recordDirectory)
                } else {
                    baseDest
                }

                val selectedCount = listing.entries.count { options.entryFilter?.invoke(it) ?: true }
                val totalExpected = listing.entries
                    .filter { !it.isDirectory && (options.entryFilter?.invoke(it) ?: true) }
                    .sumOf { it.uncompressedSize.coerceAtLeast(0L) }

                val session = ExtractionSession(
                    format = ArchiveFormat.RAR,
                    destinationReal = effectiveDest,
                    options = options,
                    smartPlan = smartPlan,
                    totalEntriesHint = selectedCount,
                    totalExpectedBytesHint = totalExpected,
                    coroutineContext = currentCoroutineContext(),
                    checkDiskSpace = true,
                    originCollector = originCollector,
                )

                val volumeStrings = resolved.volumes.map { it.toString() }.toTypedArray()
                val opened = UnrarNative.open(
                    path = resolved.primaryPath.toString(),
                    openMode = UnrarNative.RAR_OM_EXTRACT,
                    password = options.password,
                    volumes = volumeStrings,
                )
                if (opened.handle == 0L || opened.openResult != UnrarNative.ERAR_SUCCESS) {
                    return ArchiveResult.Failure(mapOpenError(opened, options.password != null, resolved.primaryPath))
                }

                val headerEncrypted = (opened.archiveFlags and UnrarNative.ROADF_ENCHEADERS) != 0
                val hdr = RarHeaderInfo()
                val status = IntArray(3)
                try {
                    while (true) {
                        session.quota.checkCancelled()?.let { return ArchiveResult.Failure(it) }
                        val readCode = UnrarNative.readHeader(opened.handle, hdr)
                        if (readCode == UnrarNative.ERAR_END_ARCHIVE) break
                        if (readCode != UnrarNative.ERAR_SUCCESS) {
                            return ArchiveResult.Failure(
                                mapHeaderError(readCode, hdr, headerEncrypted, options.password != null),
                            )
                        }

                        if ((hdr.flags and UnrarNative.RHDF_SPLITBEFORE) != 0) {
                            val skipCode = UnrarNative.processFile(opened.handle, UnrarNative.RAR_SKIP, null, status)
                            if (skipCode != UnrarNative.ERAR_SUCCESS) {
                                return ArchiveResult.Failure(
                                    mapProcessError(skipCode, status, false, options.password != null, normalizePath(hdr.fileName)),
                                )
                            }
                            continue
                        }

                        val entry = toArchiveEntry(hdr, headerEncrypted)
                        if (options.entryFilter != null && !options.entryFilter.invoke(entry)) {
                            val skipCode = UnrarNative.processFile(opened.handle, UnrarNative.RAR_SKIP, null, status)
                            if (skipCode != UnrarNative.ERAR_SUCCESS) {
                                return ArchiveResult.Failure(
                                    mapProcessError(skipCode, status, entry.isEncrypted, options.password != null, entry.path),
                                )
                            }
                            continue
                        }

                        when (val outcome = session.prepareEntry(entry)) {
                            is ExtractionSession.PrepareOutcome.Abort -> return ArchiveResult.Failure(outcome.error)
                            ExtractionSession.PrepareOutcome.SkipEntry -> {
                                val skipCode = UnrarNative.processFile(opened.handle, UnrarNative.RAR_SKIP, null, status)
                                if (skipCode != UnrarNative.ERAR_SUCCESS) {
                                    return ArchiveResult.Failure(
                                        mapProcessError(skipCode, status, entry.isEncrypted, options.password != null, entry.path),
                                    )
                                }
                            }
                            is ExtractionSession.PrepareOutcome.ExtractToFile -> {
                                val err = streamEntryToTarget(
                                    handle = opened.handle,
                                    entry = entry,
                                    targetPath = outcome.targetPath,
                                    session = session,
                                    hasPassword = options.password != null,
                                    preserveModificationTime = options.preserveModificationTime,
                                    status = status,
                                )
                                if (err != null) return ArchiveResult.Failure(err)
                            }
                        }
                    }
                    ArchiveResult.Success(session.buildReport())
                } finally {
                    UnrarNative.close(opened.handle)
                }
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Failed extracting RAR archive", destination))
        }
    }

    suspend fun test(
        source: ArchiveSource,
        password: CharArray?,
        security: SecurityOptions,
        cancellationToken: CancellationToken?,
        progressListener: ProgressListener?,
    ): ArchiveResult<TestReport> {
        if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
        unavailableError()?.let { return ArchiveResult.Failure(it) }

        return try {
            resolveSource(source).use { resolved ->
                val listingResult = listResolved(resolved, password, cancellationToken)
                val listing = when (listingResult) {
                    is ArchiveResult.Failure -> return listingResult
                    is ArchiveResult.Success -> listingResult.value
                }

                val totalExpected = listing.entries
                    .filter { !it.isDirectory }
                    .sumOf { it.uncompressedSize.coerceAtLeast(0L) }
                val dummyDest = Path.of(".").toAbsolutePath().normalize()
                val session = ExtractionSession(
                    format = ArchiveFormat.RAR,
                    destinationReal = dummyDest,
                    options = ExtractOptions(
                        password = password,
                        security = security,
                        cancellationToken = cancellationToken,
                        progressListener = progressListener,
                    ),
                    smartPlan = null,
                    totalEntriesHint = listing.entries.size,
                    totalExpectedBytesHint = totalExpected,
                    coroutineContext = currentCoroutineContext(),
                )

                val volumeStrings = resolved.volumes.map { it.toString() }.toTypedArray()
                val opened = UnrarNative.open(
                    path = resolved.primaryPath.toString(),
                    openMode = UnrarNative.RAR_OM_EXTRACT,
                    password = password,
                    volumes = volumeStrings,
                )
                if (opened.handle == 0L || opened.openResult != UnrarNative.ERAR_SUCCESS) {
                    return ArchiveResult.Failure(mapOpenError(opened, password != null, resolved.primaryPath))
                }

                val headerEncrypted = (opened.archiveFlags and UnrarNative.ROADF_ENCHEADERS) != 0
                val hdr = RarHeaderInfo()
                val status = IntArray(3)
                var verified = 0
                try {
                    while (true) {
                        session.quota.checkCancelled()?.let { return ArchiveResult.Failure(it) }
                        val readCode = UnrarNative.readHeader(opened.handle, hdr)
                        if (readCode == UnrarNative.ERAR_END_ARCHIVE) break
                        if (readCode != UnrarNative.ERAR_SUCCESS) {
                            return ArchiveResult.Failure(
                                mapHeaderError(readCode, hdr, headerEncrypted, password != null),
                            )
                        }

                        if ((hdr.flags and UnrarNative.RHDF_SPLITBEFORE) != 0) {
                            val skipCode = UnrarNative.processFile(opened.handle, UnrarNative.RAR_SKIP, null, status)
                            if (skipCode != UnrarNative.ERAR_SUCCESS) {
                                return ArchiveResult.Failure(
                                    mapProcessError(skipCode, status, false, password != null, normalizePath(hdr.fileName)),
                                )
                            }
                            continue
                        }

                        val entry = toArchiveEntry(hdr, headerEncrypted)
                        session.quota.checkNextEntry()?.let { return ArchiveResult.Failure(it) }

                        if (entry.isDirectory || entry.isSymlink || entry.isSpecialEntry) {
                            val skipCode = UnrarNative.processFile(opened.handle, UnrarNative.RAR_SKIP, null, status)
                            if (skipCode != UnrarNative.ERAR_SUCCESS) {
                                return ArchiveResult.Failure(
                                    mapProcessError(skipCode, status, entry.isEncrypted, password != null, entry.path),
                                )
                            }
                            session.markDirectoryTested(entry.path)
                            verified++
                            continue
                        }

                        var streamError: ArchiveError? = null
                        var entryBytes = 0L
                        val sink = RarDataSink { _, length ->
                            session.quota.checkCancelled()?.let {
                                streamError = it
                                return@RarDataSink false
                            }
                            if (length > 0) {
                                entryBytes += length
                                session.quota.onBytesDecompressedBlocking(
                                    entry = entry,
                                    deltaBytes = length.toLong(),
                                    entryBytesSoFar = entryBytes,
                                    entryCompressedSize = entry.compressedSize,
                                )?.let {
                                    streamError = it
                                    return@RarDataSink false
                                }
                                session.emitProgress(entry.path)
                            }
                            true
                        }

                        val processCode = UnrarNative.processFile(opened.handle, UnrarNative.RAR_TEST, sink, status)
                        streamError?.let { return ArchiveResult.Failure(it) }
                        if (processCode != UnrarNative.ERAR_SUCCESS) {
                            return ArchiveResult.Failure(
                                mapProcessError(processCode, status, entry.isEncrypted, password != null, entry.path),
                            )
                        }
                        session.markFileTested(entry.path)
                        verified++
                    }

                    ArchiveResult.Success(
                        TestReport(
                            format = ArchiveFormat.RAR,
                            entriesVerified = verified,
                            totalBytesVerified = session.quota.totalBytesWritten,
                            warnings = session.quota.warnings.toList(),
                        ),
                    )
                } finally {
                    UnrarNative.close(opened.handle)
                }
            }
        } catch (e: IOException) {
            ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Failed testing RAR archive"))
        }
    }

    private fun streamEntryToTarget(
        handle: Long,
        entry: ArchiveEntry,
        targetPath: Path,
        session: ExtractionSession,
        hasPassword: Boolean,
        preserveModificationTime: Boolean,
        status: IntArray,
    ): ArchiveError? {
        val parent = targetPath.parent ?: session.destinationReal
        val tempFile = Files.createTempFile(parent, ".ks-part-", ".tmp")
        var promoted = false
        var streamError: ArchiveError? = null
        var entryBytes = 0L

        try {
            val processCode = BufferedOutputStream(Files.newOutputStream(tempFile), 64 * 1024).use { out ->
                val sink = RarDataSink { chunk, length ->
                    session.quota.checkCancelled()?.let {
                        streamError = it
                        return@RarDataSink false
                    }
                    if (length > 0) {
                        entryBytes += length
                        session.quota.onBytesDecompressedBlocking(
                            entry = entry,
                            deltaBytes = length.toLong(),
                            entryBytesSoFar = entryBytes,
                            entryCompressedSize = entry.compressedSize,
                        )?.let {
                            streamError = it
                            return@RarDataSink false
                        }
                        try {
                            out.write(chunk, 0, length)
                        } catch (ioe: IOException) {
                            streamError = ArchiveError.IoError(ioe.message ?: "Failed writing extracted file", targetPath)
                            return@RarDataSink false
                        }
                        session.emitProgress(entry.path)
                    }
                    true
                }
                val code = UnrarNative.processFile(handle, UnrarNative.RAR_TEST, sink, status)
                out.flush()
                code
            }

            streamError?.let { return it }
            if (processCode != UnrarNative.ERAR_SUCCESS) {
                return mapProcessError(processCode, status, entry.isEncrypted, hasPassword, entry.path)
            }
            if (Files.isSymbolicLink(targetPath)) {
                return ArchiveError.SecurityViolation(entry.path, UnsafeEntryReason.SYMLINK_ESCAPE)
            }

            Files.move(tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING)
            promoted = true
            if (preserveModificationTime) {
                entry.lastModifiedEpochMs?.let { mtime ->
                    runCatching { Files.setLastModifiedTime(targetPath, FileTime.fromMillis(mtime)) }
                }
            }
            session.markExtractedFile(targetPath, entry.path)
            return null
        } finally {
            if (!promoted) {
                runCatching { Files.deleteIfExists(tempFile) }
            }
        }
    }

    private fun listResolved(
        resolved: ResolvedRarSource,
        password: CharArray?,
        cancellationToken: CancellationToken?,
    ): ArchiveResult<ArchiveListing> {
        val volumeStrings = resolved.volumes.map { it.toString() }.toTypedArray()
        val opened = UnrarNative.open(
            path = resolved.primaryPath.toString(),
            openMode = UnrarNative.RAR_OM_LIST_INCSPLIT,
            password = password,
            volumes = volumeStrings,
        )
        if (opened.handle == 0L || opened.openResult != UnrarNative.ERAR_SUCCESS) {
            return ArchiveResult.Failure(mapOpenError(opened, password != null, resolved.primaryPath))
        }

        val headerEncrypted = (opened.archiveFlags and UnrarNative.ROADF_ENCHEADERS) != 0
        val entries = mutableListOf<ArchiveEntry>()
        val hdr = RarHeaderInfo()
        val status = IntArray(3)
        try {
            while (true) {
                if (cancellationToken?.isCancelled == true) return ArchiveResult.Failure(ArchiveError.Cancelled)
                val readCode = UnrarNative.readHeader(opened.handle, hdr)
                if (readCode == UnrarNative.ERAR_END_ARCHIVE) break
                if (readCode != UnrarNative.ERAR_SUCCESS) {
                    return ArchiveResult.Failure(
                        mapHeaderError(readCode, hdr, headerEncrypted, password != null),
                    )
                }

                val isSplitBefore = (hdr.flags and UnrarNative.RHDF_SPLITBEFORE) != 0
                if (isSplitBefore) {
                    val normPath = normalizePath(hdr.fileName)
                    val lastIdx = entries.indexOfLast { it.path == normPath }
                    if (lastIdx >= 0 && hdr.packSize > 0L) {
                        val prev = entries[lastIdx]
                        val updatedPack = if (prev.compressedSize >= 0L) prev.compressedSize + hdr.packSize else hdr.packSize
                        entries[lastIdx] = prev.copy(compressedSize = updatedPack)
                    }
                } else {
                    entries.add(toArchiveEntry(hdr, headerEncrypted))
                }

                val skipCode = UnrarNative.processFile(opened.handle, UnrarNative.RAR_SKIP, null, status)
                if (skipCode != UnrarNative.ERAR_SUCCESS) {
                    return ArchiveResult.Failure(
                        mapProcessError(skipCode, status, headerEncrypted, password != null, normalizePath(hdr.fileName)),
                    )
                }
            }

            if (entries.isEmpty()) {
                validateMainHeader(resolved.primaryPath)?.let { return ArchiveResult.Failure(it) }
            }

            val totalUncompressed = entries.filter { !it.isDirectory }.sumOf { it.uncompressedSize.coerceAtLeast(0L) }
            val totalCompressed = resolved.volumes.sumOf { runCatching { Files.size(it) }.getOrDefault(0L) }
            return ArchiveResult.Success(
                ArchiveListing(
                    format = ArchiveFormat.RAR,
                    entries = entries,
                    totalUncompressedSize = totalUncompressed,
                    totalCompressedSize = totalCompressed,
                    isHeaderEncrypted = headerEncrypted,
                ),
            )
        } finally {
            UnrarNative.close(opened.handle)
        }
    }

    private fun resolveSource(source: ArchiveSource): ResolvedRarSource = when (source) {
        is ArchiveSource.File -> {
            val normalized = source.path.toAbsolutePath().normalize()
            val discovered = ArchiveDetector.discoverVolumes(normalized).map { it.toAbsolutePath().normalize() }
            val primary = if (discovered.size > 1) discovered.first() else normalized
            ResolvedRarSource(primaryPath = primary, volumes = discovered)
        }
        is ArchiveSource.MultiVolume -> {
            val normalized = source.parts.map { it.toAbsolutePath().normalize() }
            ResolvedRarSource(primaryPath = normalized.first(), volumes = normalized)
        }
        is ArchiveSource.Bytes -> {
            val tmp = Files.createTempFile("ks-rar-src-", ".rar")
            try {
                Files.write(tmp, source.data)
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(tmp) }
                throw t
            }
            ResolvedRarSource(primaryPath = tmp, volumes = listOf(tmp), tempFileToDelete = tmp)
        }
    }

    private fun toArchiveEntry(hdr: RarHeaderInfo, headerEncrypted: Boolean): ArchiveEntry {
        val isDir = (hdr.flags and UnrarNative.RHDF_DIRECTORY) != 0
        val isEncrypted = (hdr.flags and UnrarNative.RHDF_ENCRYPTED) != 0 || headerEncrypted
        val isSymlink = hdr.redirType == UnrarNative.FSREDIR_UNIXSYMLINK ||
            hdr.redirType == UnrarNative.FSREDIR_WINSYMLINK ||
            hdr.redirType == UnrarNative.FSREDIR_JUNCTION ||
            (hdr.hostOs == UnrarNative.HOST_UNIX && ((hdr.fileAttr and 0xF000) == 0xA000)) ||
            (hdr.hostOs == UnrarNative.HOST_WIN32 && ((hdr.fileAttr and 0x0400) != 0) && !isDir)
        val isSpecial = hdr.redirType == UnrarNative.FSREDIR_HARDLINK ||
            (hdr.hostOs == UnrarNative.HOST_UNIX && ((hdr.fileAttr and 0xF000) in setOf(0x1000, 0x2000, 0x6000, 0xC000)))
        val normPath = normalizePath(hdr.fileName)
        val crc = if (hdr.hashType == UnrarNative.RAR_HASH_CRC32) (hdr.fileCrc and 0xFFFFFFFFL) else null
        val mtime = if (hdr.mtimeEpochMs == Long.MIN_VALUE) null else hdr.mtimeEpochMs
        val verTag = if (hdr.unpVer >= 50) "RAR5" else "RAR4"
        val methodLabel = when (hdr.method) {
            0x30 -> "$verTag-STORE"
            0x31 -> "$verTag-FASTEST"
            0x32 -> "$verTag-FAST"
            0x33 -> "$verTag-NORMAL"
            0x34 -> "$verTag-GOOD"
            0x35 -> "$verTag-BEST"
            else -> verTag
        }
        return ArchiveEntry(
            path = normPath,
            isDirectory = isDir,
            uncompressedSize = if (isDir) 0L else hdr.unpSize.coerceAtLeast(0L),
            compressedSize = if (isDir) 0L else hdr.packSize,
            lastModifiedEpochMs = mtime,
            crc32 = crc,
            isEncrypted = isEncrypted,
            encryptionMethod = if (isEncrypted) EncryptionMethod.RAR else EncryptionMethod.NONE,
            compressionMethod = methodLabel,
            isSymlink = isSymlink,
            isSpecialEntry = isSpecial,
            symlinkTarget = if (isSymlink) hdr.redirName else null,
        )
    }

    private fun normalizePath(raw: String): String = raw.replace('\\', '/')

    /**
     * UnRAR's `RAROpenArchiveEx` calls `Archive::IsArchive(EnableBroken = true)`, which can return
     * `ERAR_END_ARCHIVE` with zero entries on files truncated right after the 7/8-byte magic header.
     * When a listing yields zero entries, verify the archive's main header block is present and intact.
     */
    private fun validateMainHeader(path: Path): ArchiveError? {
        val bytes = runCatching {
            Files.newInputStream(path).use { input ->
                val buf = ByteArray(1024)
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                }
                if (total == buf.size) buf else buf.copyOf(total)
            }
        }.getOrNull() ?: return null

        val isRar5 = bytes.size >= 8 &&
            bytes[0] == 0x52.toByte() && bytes[1] == 0x61.toByte() && bytes[2] == 0x72.toByte() && bytes[3] == 0x21.toByte() &&
            bytes[4] == 0x1A.toByte() && bytes[5] == 0x07.toByte() && bytes[6] == 0x01.toByte() && bytes[7] == 0x00.toByte()
        if (isRar5) {
            if (bytes.size < 16) {
                return ArchiveError.CorruptArchive("Truncated RAR5 archive header")
            }
            val expectedCrc = (bytes[8].toLong() and 0xFF) or
                ((bytes[9].toLong() and 0xFF) shl 8) or
                ((bytes[10].toLong() and 0xFF) shl 16) or
                ((bytes[11].toLong() and 0xFF) shl 24)
            var pos = 12
            var hdrSize = 0L
            var shift = 0
            while (pos < bytes.size && shift < 28) {
                val b = bytes[pos++].toInt() and 0xFF
                hdrSize = hdrSize or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            val hdrEnd = pos + hdrSize.toInt()
            if (hdrSize <= 0L || hdrEnd > bytes.size) {
                return ArchiveError.CorruptArchive("Truncated RAR5 main header block")
            }
            val crc = CRC32().apply { update(bytes, 12, hdrEnd - 12) }.value
            if (crc != expectedCrc) {
                return ArchiveError.CorruptArchive("Corrupt RAR5 main header CRC")
            }
            return null
        }

        val isRar4 = bytes.size >= 7 &&
            bytes[0] == 0x52.toByte() && bytes[1] == 0x61.toByte() && bytes[2] == 0x72.toByte() && bytes[3] == 0x21.toByte() &&
            bytes[4] == 0x1A.toByte() && bytes[5] == 0x07.toByte() && bytes[6] == 0x00.toByte()
        if (isRar4) {
            if (bytes.size < 20) {
                return ArchiveError.CorruptArchive("Truncated RAR4 archive header")
            }
            val hdrType = bytes[9].toInt() and 0xFF
            val hdrSize = (bytes[12].toInt() and 0xFF) or ((bytes[13].toInt() and 0xFF) shl 8)
            if (hdrType != 0x73 || hdrSize < 13 || 7 + hdrSize > bytes.size) {
                return ArchiveError.CorruptArchive("Corrupt or truncated RAR4 main header")
            }
            val expectedCrc = (bytes[7].toInt() and 0xFF) or ((bytes[8].toInt() and 0xFF) shl 8)
            val crc = (CRC32().apply { update(bytes, 9, hdrSize - 2) }.value and 0xFFFFL).toInt()
            if (crc != expectedCrc) {
                return ArchiveError.CorruptArchive("Corrupt RAR4 main header CRC")
            }
        }
        return null
    }

    private fun unavailableError(): ArchiveError.NativeLibraryUnavailable? {
        return when (val st = UnrarNative.state()) {
            is UnrarNative.LoadState.Ready -> null
            is UnrarNative.LoadState.Unavailable -> ArchiveError.NativeLibraryUnavailable(
                format = ArchiveFormat.RAR,
                platform = st.platform,
                detail = st.reason,
            )
        }
    }

    private fun mapOpenError(outcome: RarOpenOutcome, hasPassword: Boolean, path: Path): ArchiveError {
        if (outcome.passwordMissing || outcome.openResult == UnrarNative.ERAR_MISSING_PASSWORD) {
            return ArchiveError.PasswordRequired(headerEncrypted = true)
        }
        if (outcome.passwordWrong || outcome.openResult == UnrarNative.ERAR_BAD_PASSWORD) {
            return ArchiveError.WrongPassword(null)
        }
        val headerEncrypted = (outcome.archiveFlags and UnrarNative.ROADF_ENCHEADERS) != 0
        if (headerEncrypted && hasPassword &&
            (outcome.openResult == UnrarNative.ERAR_BAD_DATA || outcome.openResult == UnrarNative.ERAR_BAD_ARCHIVE)
        ) {
            return ArchiveError.WrongPassword(null)
        }
        return when (outcome.openResult) {
            UnrarNative.ERAR_EOPEN, UnrarNative.ERAR_EREAD ->
                ArchiveError.IoError("Failed opening RAR archive (code ${outcome.openResult})", path)
            UnrarNative.ERAR_LARGE_DICT ->
                ArchiveError.UnsupportedFeature("RAR dictionary exceeds safe memory limit", ArchiveFormat.RAR)
            UnrarNative.ERAR_UNKNOWN_FORMAT ->
                ArchiveError.CorruptArchive("Not a valid RAR archive")
            else ->
                ArchiveError.CorruptArchive("Corrupt RAR archive (code ${outcome.openResult})")
        }
    }

    private fun mapHeaderError(
        code: Int,
        hdr: RarHeaderInfo,
        headerEncrypted: Boolean,
        hasPassword: Boolean,
    ): ArchiveError {
        if (hdr.passwordMissing || code == UnrarNative.ERAR_MISSING_PASSWORD) {
            return ArchiveError.PasswordRequired(headerEncrypted = true)
        }
        if (hdr.passwordWrong || code == UnrarNative.ERAR_BAD_PASSWORD) {
            return ArchiveError.WrongPassword(null)
        }
        if (headerEncrypted && hasPassword && (code == UnrarNative.ERAR_BAD_DATA || code == UnrarNative.ERAR_BAD_ARCHIVE)) {
            return ArchiveError.WrongPassword(null)
        }
        return when (code) {
            UnrarNative.ERAR_EOPEN, UnrarNative.ERAR_EREAD ->
                ArchiveError.IoError("Missing or unreadable RAR volume (code $code)")
            UnrarNative.ERAR_LARGE_DICT ->
                ArchiveError.UnsupportedFeature("RAR dictionary exceeds safe memory limit", ArchiveFormat.RAR)
            else ->
                ArchiveError.CorruptArchive("Corrupt RAR header (code $code)")
        }
    }

    private fun mapProcessError(
        code: Int,
        status: IntArray,
        entryEncrypted: Boolean,
        hasPassword: Boolean,
        entryPath: String?,
    ): ArchiveError {
        val pwMissing = status[0] != 0
        val pwWrong = status[1] != 0
        val abortedBySink = status[2] != 0
        if (abortedBySink) return ArchiveError.Cancelled
        if (pwMissing || code == UnrarNative.ERAR_MISSING_PASSWORD) {
            return ArchiveError.PasswordRequired(headerEncrypted = false, entryPath = entryPath)
        }
        if (pwWrong || code == UnrarNative.ERAR_BAD_PASSWORD) {
            return ArchiveError.WrongPassword(entryPath)
        }
        if (entryEncrypted && hasPassword && code == UnrarNative.ERAR_BAD_DATA) {
            return ArchiveError.WrongPassword(entryPath)
        }
        return when (code) {
            UnrarNative.ERAR_EOPEN, UnrarNative.ERAR_EREAD ->
                ArchiveError.IoError("Missing or unreadable RAR volume (code $code)")
            UnrarNative.ERAR_LARGE_DICT ->
                ArchiveError.UnsupportedFeature("RAR dictionary exceeds safe memory limit", ArchiveFormat.RAR)
            UnrarNative.ERAR_BAD_DATA ->
                ArchiveError.CorruptArchive("RAR checksum or decompression error", entryPath)
            else ->
                ArchiveError.CorruptArchive("RAR processing failed (code $code)", entryPath)
        }
    }
}
