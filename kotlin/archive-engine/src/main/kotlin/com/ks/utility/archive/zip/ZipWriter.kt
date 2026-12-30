package com.ks.utility.archive.zip

import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.CollectedInputItem
import com.ks.utility.archive.CompressionLevel
import com.ks.utility.archive.CreateEncryption
import com.ks.utility.archive.CreateInput
import com.ks.utility.archive.CreateInputHelper
import com.ks.utility.archive.CreateOptions
import com.ks.utility.archive.CreateReport
import com.ks.utility.archive.ExtractProgress
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.Deflater

internal object ZipWriter {
    internal const val DEFAULT_MAX_WORKERS: Int = 8
    private const val MULTI_FILE_MIN_TOTAL_BYTES: Long = 256L * 1024
    private const val SINGLE_FILE_BLOCK_BYTES: Int = 1024 * 1024
    private const val SINGLE_FILE_PARALLEL_MIN_BYTES: Long = 2L * 1024 * 1024
    private const val IN_MEMORY_ENTRY_CAP_BYTES: Int = 4 * 1024 * 1024

    private data class WrittenRecord(
        val archivePathBytes: ByteArray,
        val isDirectory: Boolean,
        val flags: Int,
        val rawMethod: Int,
        val actualMethod: Int,
        val versionNeeded: Int,
        val dosTime: Int,
        val dosDate: Int,
        val crc32: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
        val aesEnabled: Boolean,
    )

    private class PreparedEntryMeta(
        val item: CollectedInputItem,
        val nameBytes: ByteArray,
        val dosTime: Int,
        val dosDate: Int,
        val aesEnabled: Boolean,
        val actualMethod: Int,
        val rawMethod: Int,
        val flags: Int,
        val useZip64Slot: Boolean,
        val versionNeeded: Int,
    )

    /** Holds a compressed entry payload in memory up to [IN_MEMORY_ENTRY_CAP_BYTES], then spills to a temp file. */
    private class SpillableCompressedPayload(
        private val tempParentDir: Path,
        private val spillFiles: MutableSet<Path>? = null,
        private val memCapBytes: Int = IN_MEMORY_ENTRY_CAP_BYTES,
    ) : AutoCloseable {
        private var mem: ByteArrayOutputStream? = ByteArrayOutputStream()
        private var spillPath: Path? = null
        private var spillOut: OutputStream? = null
        var size: Long = 0L
            private set

        val outputStream: OutputStream = object : OutputStream() {
            private val single = ByteArray(1)

            override fun write(b: Int) {
                single[0] = b.toByte()
                write(single, 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len <= 0) return
                val out = spillOut
                if (out != null) {
                    out.write(b, off, len)
                    size += len
                    return
                }
                val currentMem = mem!!
                if (currentMem.size().toLong() + len > memCapBytes) {
                    val tmp = Files.createTempFile(tempParentDir, ".ks-zip-part-", ".tmp")
                    spillFiles?.add(tmp)
                    spillPath = tmp
                    val fileOut = Files.newOutputStream(tmp)
                    spillOut = fileOut
                    currentMem.writeTo(fileOut)
                    mem = null
                    fileOut.write(b, off, len)
                } else {
                    currentMem.write(b, off, len)
                }
                size += len
            }
        }

        fun finish() {
            spillOut?.close()
            spillOut = null
        }

        fun writeTo(channel: FileChannel) {
            val currentMem = mem
            if (currentMem != null) {
                val bytes = currentMem.toByteArray()
                if (bytes.isNotEmpty()) writeFull(channel, ByteBuffer.wrap(bytes))
                return
            }
            val tmp = spillPath ?: return
            FileChannel.open(tmp, StandardOpenOption.READ).use { src ->
                val buf = ByteBuffer.allocate(64 * 1024)
                while (true) {
                    buf.clear()
                    val n = src.read(buf)
                    if (n <= 0) break
                    buf.flip()
                    writeFull(channel, buf)
                }
            }
        }

        override fun close() {
            runCatching { spillOut?.close() }
            spillOut = null
            mem = null
            spillPath?.let {
                runCatching { Files.deleteIfExists(it) }
                spillFiles?.remove(it)
            }
            spillPath = null
        }
    }

    private class CompressedEntryResult(
        val payload: SpillableCompressedPayload,
        val crcValue: Long,
        val uncompressedSize: Long,
        val compressedSize: Long,
    ) : AutoCloseable {
        override fun close() = payload.close()
    }

    private class CompressedBlockResult(
        val compressedBytes: ByteArray,
        val uncompressedLength: Int,
        val crc32: Long,
    )

    suspend fun createWithReport(
        output: Path,
        inputs: List<CreateInput>,
        options: CreateOptions,
        forceZip64ForTests: Boolean = false,
        maxWorkers: Int = DEFAULT_MAX_WORKERS,
    ): ArchiveResult<CreateReport> {
        val encryptionPassword: CharArray? = when (val enc = options.encryption) {
            CreateEncryption.None -> null
            is CreateEncryption.WinZipAes256 -> enc.password
            is CreateEncryption.SevenZipAes256 -> {
                return ArchiveResult.Failure(
                    ArchiveError.UnsupportedFeature("SevenZipAes256 encryption is only valid for .7z", ArchiveFormat.ZIP),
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
        val tempFile = Files.createTempFile(parentDir, ".ks-zip-create-", ".tmp")
        var promoted = false
        val records = ArrayList<WrittenRecord>(items.size)
        val totalExpectedBytes = items.filter { !it.isDirectory }.sumOf { it.sizeBytes }
        var totalUncompressedWritten = 0L

        val workers = minOf(Runtime.getRuntime().availableProcessors().coerceAtLeast(1), maxWorkers.coerceAtLeast(1))
        val deflaterLevel = when (options.compressionLevel) {
            CompressionLevel.STORE -> 0
            CompressionLevel.FAST -> Deflater.BEST_SPEED
            CompressionLevel.NORMAL -> Deflater.DEFAULT_COMPRESSION
            CompressionLevel.BEST -> Deflater.BEST_COMPRESSION
        }

        val prepared = items.map { item ->
            val nameBytes = item.archivePath.toByteArray(Charsets.UTF_8)
            val (dosTime, dosDate) = ZipSpec.epochMsToDos(item.lastModifiedMs)
            val aesEnabled = !item.isDirectory && encryptionPassword != null
            val actualMethod = if (item.isDirectory || options.compressionLevel == CompressionLevel.STORE) {
                ZipSpec.METHOD_STORE
            } else {
                ZipSpec.METHOD_DEFLATE
            }
            val rawMethod = if (aesEnabled) ZipSpec.METHOD_WINZIP_AES else actualMethod
            val flags = ZipSpec.FLAG_UTF8 or (if (aesEnabled) ZipSpec.FLAG_ENCRYPTED else 0)
            val useZip64Slot = !item.isDirectory &&
                (forceZip64ForTests || item.sizeBytes >= ZipSpec.ZIP64_LIMIT_U32 - 16L * 1024 * 1024)
            val versionNeeded = when {
                aesEnabled -> 51
                useZip64Slot -> 45
                else -> 20
            }
            PreparedEntryMeta(
                item = item,
                nameBytes = nameBytes,
                dosTime = dosTime,
                dosDate = dosDate,
                aesEnabled = aesEnabled,
                actualMethod = actualMethod,
                rawMethod = rawMethod,
                flags = flags,
                useZip64Slot = useZip64Slot,
                versionNeeded = versionNeeded,
            )
        }

        val compressibleFiles = prepared.count { !it.item.isDirectory && it.actualMethod == ZipSpec.METHOD_DEFLATE }
        val useParallelMultiFile = workers > 1 &&
            compressibleFiles >= 2 &&
            totalExpectedBytes >= MULTI_FILE_MIN_TOTAL_BYTES
        val useParallelSingleFile = !useParallelMultiFile &&
            workers > 1 &&
            options.compressionLevel != CompressionLevel.STORE &&
            prepared.any { !it.item.isDirectory && it.actualMethod == ZipSpec.METHOD_DEFLATE && it.item.sizeBytes >= SINGLE_FILE_PARALLEL_MIN_BYTES }

        val abortFlag = AtomicBoolean(false)
        val spillFiles: MutableSet<Path> = ConcurrentHashMap.newKeySet()
        var executor: ExecutorService? = null

        try {
            if (useParallelMultiFile || useParallelSingleFile) {
                executor = newWorkerPool(workers, "ks-zip-deflate")
            }

            FileChannel.open(
                tempFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { channel ->
                var entriesProcessed = 0

                if (useParallelMultiFile && executor != null) {
                    val maxInFlight = workers * 2
                    val pending = ArrayDeque<Pair<PreparedEntryMeta, Future<CompressedEntryResult>?>>(maxInFlight)

                    fun submitFile(meta: PreparedEntryMeta): Future<CompressedEntryResult>? {
                        if (meta.item.isDirectory || meta.item.sourcePath == null) return null
                        return executor.submit(
                            Callable {
                                compressEntryToPayload(
                                    meta = meta,
                                    deflaterLevel = deflaterLevel,
                                    encryptionPassword = encryptionPassword,
                                    tempParentDir = parentDir,
                                    spillFiles = spillFiles,
                                    abortFlag = abortFlag,
                                    cancellationToken = options.cancellationToken,
                                )
                            },
                        )
                    }

                    suspend fun drainOne(): ArchiveError? {
                        CreateInputHelper.checkCancelled(options)?.let {
                            abortFlag.set(true)
                            return it
                        }
                        val (meta, future) = pending.removeFirst()
                        val localOffset = channel.position()
                        var crcValue = 0L
                        var uncompressedSize = 0L
                        var compressedSize = 0L

                        if (future == null) {
                            val lfhExtra = buildLocalExtra(
                                useZip64 = meta.useZip64Slot,
                                uncompressedSize = 0L,
                                compressedSize = 0L,
                                aesEnabled = meta.aesEnabled,
                                actualMethod = meta.actualMethod,
                            )
                            writeLocalHeader(
                                channel = channel,
                                versionNeeded = meta.versionNeeded,
                                flags = meta.flags,
                                rawMethod = meta.rawMethod,
                                dosTime = meta.dosTime,
                                dosDate = meta.dosDate,
                                crc32 = 0L,
                                compressedSize = if (meta.useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else 0L,
                                uncompressedSize = if (meta.useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else 0L,
                                nameBytes = meta.nameBytes,
                                extraBytes = lfhExtra,
                            )
                        } else {
                            val compressed = try {
                                future.get()
                            } catch (e: ExecutionException) {
                                abortFlag.set(true)
                                var cause: Throwable? = e.cause
                                while (cause is ExecutionException && cause.cause != null) cause = cause.cause
                                when (cause) {
                                    is CancelledSignalException -> return ArchiveError.Cancelled
                                    is IOException -> throw cause
                                    else -> throw (cause ?: e)
                                }
                            }
                            compressed.use { res ->
                                val actualZip64 = forceZip64ForTests ||
                                    res.uncompressedSize >= ZipSpec.ZIP64_LIMIT_U32 ||
                                    res.compressedSize >= ZipSpec.ZIP64_LIMIT_U32
                                if (actualZip64 && !meta.useZip64Slot) {
                                    throw IOException("Entry exceeded 4 GiB unexpectedly without preallocated ZIP64 slot")
                                }
                                val lfhExtra = buildLocalExtra(
                                    useZip64 = meta.useZip64Slot,
                                    uncompressedSize = res.uncompressedSize,
                                    compressedSize = res.compressedSize,
                                    aesEnabled = meta.aesEnabled,
                                    actualMethod = meta.actualMethod,
                                )
                                writeLocalHeader(
                                    channel = channel,
                                    versionNeeded = meta.versionNeeded,
                                    flags = meta.flags,
                                    rawMethod = meta.rawMethod,
                                    dosTime = meta.dosTime,
                                    dosDate = meta.dosDate,
                                    crc32 = res.crcValue,
                                    compressedSize = if (meta.useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else res.compressedSize,
                                    uncompressedSize = if (meta.useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else res.uncompressedSize,
                                    nameBytes = meta.nameBytes,
                                    extraBytes = lfhExtra,
                                )
                                res.payload.writeTo(channel)
                                crcValue = res.crcValue
                                uncompressedSize = res.uncompressedSize
                                compressedSize = res.compressedSize
                                totalUncompressedWritten += uncompressedSize
                            }
                        }

                        entriesProcessed++
                        options.progressListener?.onProgress(
                            ExtractProgress(entriesProcessed, prepared.size, totalUncompressedWritten, totalExpectedBytes, meta.item.archivePath),
                        )
                        records += WrittenRecord(
                            archivePathBytes = meta.nameBytes,
                            isDirectory = meta.item.isDirectory,
                            flags = meta.flags,
                            rawMethod = meta.rawMethod,
                            actualMethod = meta.actualMethod,
                            versionNeeded = meta.versionNeeded,
                            dosTime = meta.dosTime,
                            dosDate = meta.dosDate,
                            crc32 = crcValue,
                            compressedSize = compressedSize,
                            uncompressedSize = uncompressedSize,
                            localHeaderOffset = localOffset,
                            aesEnabled = meta.aesEnabled,
                        )
                        return null
                    }

                    try {
                        for (meta in prepared) {
                            CreateInputHelper.checkCancelled(options)?.let {
                                abortFlag.set(true)
                                return ArchiveResult.Failure(it)
                            }
                            if (pending.size >= maxInFlight) {
                                drainOne()?.let { return ArchiveResult.Failure(it) }
                            }
                            pending.addLast(meta to submitFile(meta))
                        }
                        while (pending.isNotEmpty()) {
                            drainOne()?.let { return ArchiveResult.Failure(it) }
                        }
                    } finally {
                        abortFlag.set(true)
                        while (pending.isNotEmpty()) {
                            val (_, fut) = pending.removeFirst()
                            if (fut != null) {
                                fut.cancel(false)
                                try {
                                    fut.get().close()
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                } else {
                    for (meta in prepared) {
                        CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }

                        val localOffset = channel.position()
                        val lfhExtraPlaceholder = buildLocalExtra(
                            useZip64 = meta.useZip64Slot,
                            uncompressedSize = 0L,
                            compressedSize = 0L,
                            aesEnabled = meta.aesEnabled,
                            actualMethod = meta.actualMethod,
                        )
                        writeLocalHeader(
                            channel = channel,
                            versionNeeded = meta.versionNeeded,
                            flags = meta.flags,
                            rawMethod = meta.rawMethod,
                            dosTime = meta.dosTime,
                            dosDate = meta.dosDate,
                            crc32 = 0L,
                            compressedSize = if (meta.useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else 0L,
                            uncompressedSize = if (meta.useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else 0L,
                            nameBytes = meta.nameBytes,
                            extraBytes = lfhExtraPlaceholder,
                        )

                        var crcValue = 0L
                        var uncompressedSize = 0L
                        var compressedSize = 0L
                        val srcPath = meta.item.sourcePath

                        if (!meta.item.isDirectory && srcPath != null) {
                            val dataStart = channel.position()
                            val channelOut = ChannelOutputStream(channel)
                            var aesOut: WinZipAesOutputStream? = null
                            val payloadSink: OutputStream = if (encryptionPassword != null) {
                                WinZipAesOutputStream(channelOut, encryptionPassword, WinZipAes.Strength.AES_256).also {
                                    aesOut = it
                                }
                            } else {
                                channelOut
                            }

                            if (executor != null && meta.actualMethod == ZipSpec.METHOD_DEFLATE && meta.item.sizeBytes >= SINGLE_FILE_PARALLEL_MIN_BYTES) {
                                val (combinedCrc, readTotal, err) = writeSingleFileParallelDeflate(
                                    sourcePath = srcPath,
                                    archivePath = meta.item.archivePath,
                                    payloadSink = payloadSink,
                                    deflaterLevel = deflaterLevel,
                                    executor = executor,
                                    workers = workers,
                                    abortFlag = abortFlag,
                                    options = options,
                                    entriesProcessed = entriesProcessed,
                                    totalEntries = prepared.size,
                                    baseUncompressed = totalUncompressedWritten,
                                    totalExpectedBytes = totalExpectedBytes,
                                )
                                if (err != null) return ArchiveResult.Failure(err)
                                uncompressedSize = readTotal
                                totalUncompressedWritten += readTotal
                                crcValue = if (meta.aesEnabled) 0L else combinedCrc
                            } else {
                                val crc = CRC32()
                                val buffer = ByteArray(64 * 1024)
                                val deflater = if (meta.actualMethod == ZipSpec.METHOD_DEFLATE) Deflater(deflaterLevel, true) else null
                                try {
                                    Files.newInputStream(srcPath).use { input ->
                                        if (deflater != null) {
                                            val defOut = ByteArray(64 * 1024)
                                            while (true) {
                                                CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }
                                                val read = input.read(buffer)
                                                if (read < 0) break
                                                if (read == 0) continue
                                                uncompressedSize += read
                                                totalUncompressedWritten += read
                                                crc.update(buffer, 0, read)
                                                deflater.setInput(buffer, 0, read)
                                                while (!deflater.needsInput()) {
                                                    val produced = deflater.deflate(defOut, 0, defOut.size)
                                                    if (produced > 0) payloadSink.write(defOut, 0, produced)
                                                }
                                                options.progressListener?.onProgress(
                                                    ExtractProgress(entriesProcessed, prepared.size, totalUncompressedWritten, totalExpectedBytes, meta.item.archivePath),
                                                )
                                            }
                                            deflater.finish()
                                            while (!deflater.finished()) {
                                                val produced = deflater.deflate(defOut, 0, defOut.size)
                                                if (produced > 0) payloadSink.write(defOut, 0, produced)
                                            }
                                        } else {
                                            while (true) {
                                                CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }
                                                val read = input.read(buffer)
                                                if (read < 0) break
                                                if (read == 0) continue
                                                uncompressedSize += read
                                                totalUncompressedWritten += read
                                                crc.update(buffer, 0, read)
                                                payloadSink.write(buffer, 0, read)
                                                options.progressListener?.onProgress(
                                                    ExtractProgress(entriesProcessed, prepared.size, totalUncompressedWritten, totalExpectedBytes, meta.item.archivePath),
                                                )
                                            }
                                        }
                                    }
                                } finally {
                                    deflater?.end()
                                }
                                crcValue = if (meta.aesEnabled) 0L else crc.value
                            }
                            aesOut?.finishAuthentication()
                            val dataEnd = channel.position()
                            compressedSize = dataEnd - dataStart

                            val actualZip64 = forceZip64ForTests ||
                                uncompressedSize >= ZipSpec.ZIP64_LIMIT_U32 ||
                                compressedSize >= ZipSpec.ZIP64_LIMIT_U32
                            if (actualZip64 && !meta.useZip64Slot) {
                                throw IOException("Entry exceeded 4 GiB unexpectedly without preallocated ZIP64 slot")
                            }
                            val patchedExtra = buildLocalExtra(
                                useZip64 = meta.useZip64Slot,
                                uncompressedSize = uncompressedSize,
                                compressedSize = compressedSize,
                                aesEnabled = meta.aesEnabled,
                                actualMethod = meta.actualMethod,
                            )
                            channel.position(localOffset)
                            writeLocalHeader(
                                channel = channel,
                                versionNeeded = meta.versionNeeded,
                                flags = meta.flags,
                                rawMethod = meta.rawMethod,
                                dosTime = meta.dosTime,
                                dosDate = meta.dosDate,
                                crc32 = crcValue,
                                compressedSize = if (meta.useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else compressedSize,
                                uncompressedSize = if (meta.useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else uncompressedSize,
                                nameBytes = meta.nameBytes,
                                extraBytes = patchedExtra,
                            )
                            channel.position(dataEnd)
                        }

                        entriesProcessed++
                        options.progressListener?.onProgress(
                            ExtractProgress(entriesProcessed, prepared.size, totalUncompressedWritten, totalExpectedBytes, meta.item.archivePath),
                        )

                        records += WrittenRecord(
                            archivePathBytes = meta.nameBytes,
                            isDirectory = meta.item.isDirectory,
                            flags = meta.flags,
                            rawMethod = meta.rawMethod,
                            actualMethod = meta.actualMethod,
                            versionNeeded = meta.versionNeeded,
                            dosTime = meta.dosTime,
                            dosDate = meta.dosDate,
                            crc32 = crcValue,
                            compressedSize = compressedSize,
                            uncompressedSize = uncompressedSize,
                            localHeaderOffset = localOffset,
                            aesEnabled = meta.aesEnabled,
                        )
                    }
                }

                // Write Central Directory
                val cdOffset = channel.position()
                for (rec in records) {
                    CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }
                    val needsZip64Uncomp = forceZip64ForTests || rec.uncompressedSize >= ZipSpec.ZIP64_LIMIT_U32
                    val needsZip64Comp = forceZip64ForTests || rec.compressedSize >= ZipSpec.ZIP64_LIMIT_U32
                    val needsZip64Offset = forceZip64ForTests || rec.localHeaderOffset >= ZipSpec.ZIP64_LIMIT_U32
                    val needsZip64Entry = needsZip64Uncomp || needsZip64Comp || needsZip64Offset

                    val cdExtra = buildCdExtra(
                        needsUncomp = needsZip64Uncomp,
                        needsComp = needsZip64Comp,
                        needsOffset = needsZip64Offset,
                        uncompressedSize = rec.uncompressedSize,
                        compressedSize = rec.compressedSize,
                        localHeaderOffset = rec.localHeaderOffset,
                        aesEnabled = rec.aesEnabled,
                        actualMethod = rec.actualMethod,
                    )

                    val hdr = ZipSpec.leBuffer(46)
                    hdr.putInt(ZipSpec.SIG_CENTRAL_DIRECTORY)
                    ZipSpec.putU16(hdr, (3 shl 8) or (if (needsZip64Entry) 45 else rec.versionNeeded))
                    ZipSpec.putU16(hdr, if (needsZip64Entry && !rec.aesEnabled) 45 else rec.versionNeeded)
                    ZipSpec.putU16(hdr, rec.flags)
                    ZipSpec.putU16(hdr, rec.rawMethod)
                    ZipSpec.putU16(hdr, rec.dosTime)
                    ZipSpec.putU16(hdr, rec.dosDate)
                    ZipSpec.putU32(hdr, rec.crc32)
                    ZipSpec.putU32(hdr, if (needsZip64Comp) ZipSpec.ZIP64_LIMIT_U32 else rec.compressedSize)
                    ZipSpec.putU32(hdr, if (needsZip64Uncomp) ZipSpec.ZIP64_LIMIT_U32 else rec.uncompressedSize)
                    ZipSpec.putU16(hdr, rec.archivePathBytes.size)
                    ZipSpec.putU16(hdr, cdExtra.size)
                    ZipSpec.putU16(hdr, 0) // comment length
                    ZipSpec.putU16(hdr, 0) // disk start
                    ZipSpec.putU16(hdr, 0) // internal attrs
                    val extAttrs = if (rec.isDirectory) (0x41EDL shl 16) or 0x10L else (0x81A4L shl 16)
                    ZipSpec.putU32(hdr, extAttrs)
                    ZipSpec.putU32(hdr, if (needsZip64Offset) ZipSpec.ZIP64_LIMIT_U32 else rec.localHeaderOffset)
                    hdr.flip()
                    writeFull(channel, hdr)
                    if (rec.archivePathBytes.isNotEmpty()) writeFull(channel, ByteBuffer.wrap(rec.archivePathBytes))
                    if (cdExtra.isNotEmpty()) writeFull(channel, ByteBuffer.wrap(cdExtra))
                }
                val cdEnd = channel.position()
                val cdSize = cdEnd - cdOffset

                val needsZip64Eocd = forceZip64ForTests ||
                    records.size >= ZipSpec.ZIP64_LIMIT_U16 ||
                    cdSize >= ZipSpec.ZIP64_LIMIT_U32 ||
                    cdOffset >= ZipSpec.ZIP64_LIMIT_U32

                if (needsZip64Eocd) {
                    val zip64EocdOffset = channel.position()
                    val z64 = ZipSpec.leBuffer(56)
                    z64.putInt(ZipSpec.SIG_ZIP64_EOCD)
                    ZipSpec.putI64(z64, 44L)
                    ZipSpec.putU16(z64, (3 shl 8) or 45)
                    ZipSpec.putU16(z64, 45)
                    ZipSpec.putU32(z64, 0L)
                    ZipSpec.putU32(z64, 0L)
                    ZipSpec.putI64(z64, records.size.toLong())
                    ZipSpec.putI64(z64, records.size.toLong())
                    ZipSpec.putI64(z64, cdSize)
                    ZipSpec.putI64(z64, cdOffset)
                    z64.flip()
                    writeFull(channel, z64)

                    val loc = ZipSpec.leBuffer(20)
                    loc.putInt(ZipSpec.SIG_ZIP64_EOCD_LOCATOR)
                    ZipSpec.putU32(loc, 0L)
                    ZipSpec.putI64(loc, zip64EocdOffset)
                    ZipSpec.putU32(loc, 1L)
                    loc.flip()
                    writeFull(channel, loc)
                }

                val eocd = ZipSpec.leBuffer(22)
                eocd.putInt(ZipSpec.SIG_EOCD)
                ZipSpec.putU16(eocd, 0)
                ZipSpec.putU16(eocd, 0)
                val count16 = if (records.size >= ZipSpec.ZIP64_LIMIT_U16 || forceZip64ForTests) ZipSpec.ZIP64_LIMIT_U16 else records.size
                ZipSpec.putU16(eocd, count16)
                ZipSpec.putU16(eocd, count16)
                ZipSpec.putU32(eocd, if (cdSize >= ZipSpec.ZIP64_LIMIT_U32 || forceZip64ForTests) ZipSpec.ZIP64_LIMIT_U32 else cdSize)
                ZipSpec.putU32(eocd, if (cdOffset >= ZipSpec.ZIP64_LIMIT_U32 || forceZip64ForTests) ZipSpec.ZIP64_LIMIT_U32 else cdOffset)
                ZipSpec.putU16(eocd, 0)
                eocd.flip()
                writeFull(channel, eocd)
            }

            Files.move(tempFile, absOut, StandardCopyOption.REPLACE_EXISTING)
            promoted = true
            val archiveSize = Files.size(absOut)
            return ArchiveResult.Success(
                CreateReport(
                    outputPath = absOut,
                    format = ArchiveFormat.ZIP,
                    entryCount = records.size,
                    totalUncompressedBytes = totalUncompressedWritten,
                    archiveSizeBytes = archiveSize,
                ),
            )
        } catch (e: IOException) {
            return ArchiveResult.Failure(ArchiveError.IoError(e.message ?: "Failed writing ZIP archive", absOut))
        } finally {
            abortFlag.set(true)
            executor?.let { exec ->
                exec.shutdownNow()
                runCatching { exec.awaitTermination(30, TimeUnit.SECONDS) }
            }
            for (tmp in spillFiles) {
                runCatching { Files.deleteIfExists(tmp) }
            }
            spillFiles.clear()
            if (!promoted) {
                runCatching { Files.deleteIfExists(tempFile) }
            }
        }
    }

    private fun compressEntryToPayload(
        meta: PreparedEntryMeta,
        deflaterLevel: Int,
        encryptionPassword: CharArray?,
        tempParentDir: Path,
        spillFiles: MutableSet<Path>,
        abortFlag: AtomicBoolean,
        cancellationToken: com.ks.utility.archive.CancellationToken?,
    ): CompressedEntryResult {
        val payload = SpillableCompressedPayload(tempParentDir, spillFiles)
        var succeeded = false
        try {
            var aesOut: WinZipAesOutputStream? = null
            val sink: OutputStream = if (encryptionPassword != null && meta.aesEnabled) {
                WinZipAesOutputStream(payload.outputStream, encryptionPassword, WinZipAes.Strength.AES_256).also {
                    aesOut = it
                }
            } else {
                payload.outputStream
            }
            val crc = CRC32()
            val buffer = ByteArray(64 * 1024)
            var uncompressedSize = 0L
            val deflater = if (meta.actualMethod == ZipSpec.METHOD_DEFLATE) Deflater(deflaterLevel, true) else null
            try {
                Files.newInputStream(meta.item.sourcePath!!).use { input ->
                    if (deflater != null) {
                        val defOut = ByteArray(64 * 1024)
                        while (true) {
                            if (abortFlag.get() || cancellationToken?.isCancelled == true) throw CancelledSignalException()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            uncompressedSize += read
                            crc.update(buffer, 0, read)
                            deflater.setInput(buffer, 0, read)
                            while (!deflater.needsInput()) {
                                val produced = deflater.deflate(defOut, 0, defOut.size)
                                if (produced > 0) sink.write(defOut, 0, produced)
                            }
                        }
                        deflater.finish()
                        while (!deflater.finished()) {
                            val produced = deflater.deflate(defOut, 0, defOut.size)
                            if (produced > 0) sink.write(defOut, 0, produced)
                        }
                    } else {
                        while (true) {
                            if (abortFlag.get() || cancellationToken?.isCancelled == true) throw CancelledSignalException()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            uncompressedSize += read
                            crc.update(buffer, 0, read)
                            sink.write(buffer, 0, read)
                        }
                    }
                }
            } finally {
                deflater?.end()
            }
            aesOut?.finishAuthentication()
            payload.finish()
            val crcValue = if (meta.aesEnabled) 0L else crc.value
            succeeded = true
            return CompressedEntryResult(
                payload = payload,
                crcValue = crcValue,
                uncompressedSize = uncompressedSize,
                compressedSize = payload.size,
            )
        } finally {
            if (!succeeded) payload.close()
        }
    }

    private suspend fun writeSingleFileParallelDeflate(
        sourcePath: Path,
        archivePath: String,
        payloadSink: OutputStream,
        deflaterLevel: Int,
        executor: ExecutorService,
        workers: Int,
        abortFlag: AtomicBoolean,
        options: CreateOptions,
        entriesProcessed: Int,
        totalEntries: Int,
        baseUncompressed: Long,
        totalExpectedBytes: Long,
    ): Triple<Long, Long, ArchiveError?> {
        val pending = ArrayDeque<Future<CompressedBlockResult>>(workers)
        var combinedCrc = 0L
        var totalRead = 0L

        suspend fun drainBlock(): ArchiveError? {
            val fut = pending.removeFirst()
            CreateInputHelper.checkCancelled(options)?.let {
                abortFlag.set(true)
                return it
            }
            val block = try {
                fut.get()
            } catch (e: ExecutionException) {
                abortFlag.set(true)
                var cause: Throwable? = e.cause
                while (cause is ExecutionException && cause.cause != null) cause = cause.cause
                when (cause) {
                    is CancelledSignalException -> return ArchiveError.Cancelled
                    is IOException -> throw cause
                    else -> throw (cause ?: e)
                }
            }
            if (block.compressedBytes.isNotEmpty()) {
                payloadSink.write(block.compressedBytes)
            }
            combinedCrc = if (totalRead == 0L) block.crc32 else crc32Combine(combinedCrc, block.crc32, block.uncompressedLength.toLong())
            totalRead += block.uncompressedLength
            options.progressListener?.onProgress(
                ExtractProgress(entriesProcessed, totalEntries, baseUncompressed + totalRead, totalExpectedBytes, archivePath),
            )
            return null
        }

        try {
            Files.newInputStream(sourcePath).use { input ->
                var current = readFullBlock(input, SINGLE_FILE_BLOCK_BYTES)
                while (current != null) {
                    CreateInputHelper.checkCancelled(options)?.let {
                        abortFlag.set(true)
                        return Triple(0L, totalRead, it)
                    }
                    val next = readFullBlock(input, SINGLE_FILE_BLOCK_BYTES)
                    val isFinal = next == null
                    val blockBytes = current
                    if (pending.size >= workers) {
                        drainBlock()?.let { return Triple(0L, totalRead, it) }
                    }
                    pending.addLast(
                        executor.submit(
                            Callable {
                                compressBlock(blockBytes, deflaterLevel, isFinal, abortFlag, options.cancellationToken)
                            },
                        ),
                    )
                    current = next
                }
            }
            while (pending.isNotEmpty()) {
                drainBlock()?.let { return Triple(0L, totalRead, it) }
            }
            return Triple(combinedCrc, totalRead, null)
        } finally {
            abortFlag.set(true)
            while (pending.isNotEmpty()) {
                val fut = pending.removeFirst()
                fut.cancel(false)
                try {
                    fut.get()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun readFullBlock(input: java.io.InputStream, maxBytes: Int): ByteArray? {
        val buf = ByteArray(maxBytes)
        var filled = 0
        while (filled < maxBytes) {
            val n = input.read(buf, filled, maxBytes - filled)
            if (n < 0) break
            filled += n
        }
        return when {
            filled == 0 -> null
            filled == maxBytes -> buf
            else -> buf.copyOf(filled)
        }
    }

    private fun compressBlock(
        data: ByteArray,
        deflaterLevel: Int,
        isFinal: Boolean,
        abortFlag: AtomicBoolean,
        cancellationToken: com.ks.utility.archive.CancellationToken?,
    ): CompressedBlockResult {
        if (abortFlag.get() || cancellationToken?.isCancelled == true) throw CancelledSignalException()
        val crc = CRC32()
        crc.update(data)
        val deflater = Deflater(deflaterLevel, true)
        try {
            val out = ByteArrayOutputStream(maxOf(256, data.size / 2))
            val tmp = ByteArray(64 * 1024)
            deflater.setInput(data)
            if (isFinal) {
                deflater.finish()
                while (!deflater.finished()) {
                    val produced = deflater.deflate(tmp, 0, tmp.size)
                    if (produced > 0) out.write(tmp, 0, produced)
                }
            } else {
                while (true) {
                    val produced = deflater.deflate(tmp, 0, tmp.size, Deflater.SYNC_FLUSH)
                    if (produced > 0) out.write(tmp, 0, produced)
                    if (produced == 0 && deflater.needsInput()) break
                }
            }
            return CompressedBlockResult(
                compressedBytes = out.toByteArray(),
                uncompressedLength = data.size,
                crc32 = crc.value,
            )
        } finally {
            deflater.end()
        }
    }

    /** Combines two CRC-32 values given the byte length of the second chunk (standard zlib GF(2) method). */
    internal fun crc32Combine(crc1: Long, crc2: Long, len2: Long): Long {
        if (len2 <= 0L) return crc1 and 0xFFFFFFFFL
        val odd = LongArray(32)
        val even = LongArray(32)

        odd[0] = 0xEDB88320L // CRC-32 polynomial
        var row = 1L
        for (n in 1 until 32) {
            odd[n] = row
            row = row shl 1
        }
        gf2MatrixSquare(even, odd)
        gf2MatrixSquare(odd, even)

        var c1 = crc1 and 0xFFFFFFFFL
        var remaining = len2
        do {
            gf2MatrixSquare(even, odd)
            if ((remaining and 1L) != 0L) c1 = gf2MatrixTimes(even, c1)
            remaining = remaining ushr 1
            if (remaining == 0L) break

            gf2MatrixSquare(odd, even)
            if ((remaining and 1L) != 0L) c1 = gf2MatrixTimes(odd, c1)
            remaining = remaining ushr 1
        } while (remaining != 0L)

        return (c1 xor (crc2 and 0xFFFFFFFFL)) and 0xFFFFFFFFL
    }

    private fun gf2MatrixTimes(mat: LongArray, vec: Long): Long {
        var sum = 0L
        var v = vec
        var i = 0
        while (v != 0L) {
            if ((v and 1L) != 0L) sum = sum xor mat[i]
            v = v ushr 1
            i++
        }
        return sum
    }

    private fun gf2MatrixSquare(square: LongArray, mat: LongArray) {
        for (n in 0 until 32) {
            square[n] = gf2MatrixTimes(mat, mat[n])
        }
    }

    internal fun newWorkerPool(workers: Int, prefix: String): ExecutorService {
        val nextId = AtomicInteger(1)
        return Executors.newFixedThreadPool(workers) { runnable ->
            Thread(runnable, "$prefix-${nextId.getAndIncrement()}").apply { isDaemon = true }
        }
    }

    private class CancelledSignalException : RuntimeException()

    private fun writeLocalHeader(
        channel: FileChannel,
        versionNeeded: Int,
        flags: Int,
        rawMethod: Int,
        dosTime: Int,
        dosDate: Int,
        crc32: Long,
        compressedSize: Long,
        uncompressedSize: Long,
        nameBytes: ByteArray,
        extraBytes: ByteArray,
    ) {
        val hdr = ZipSpec.leBuffer(30)
        hdr.putInt(ZipSpec.SIG_LOCAL_FILE_HEADER)
        ZipSpec.putU16(hdr, versionNeeded)
        ZipSpec.putU16(hdr, flags)
        ZipSpec.putU16(hdr, rawMethod)
        ZipSpec.putU16(hdr, dosTime)
        ZipSpec.putU16(hdr, dosDate)
        ZipSpec.putU32(hdr, crc32)
        ZipSpec.putU32(hdr, compressedSize)
        ZipSpec.putU32(hdr, uncompressedSize)
        ZipSpec.putU16(hdr, nameBytes.size)
        ZipSpec.putU16(hdr, extraBytes.size)
        hdr.flip()
        writeFull(channel, hdr)
        if (nameBytes.isNotEmpty()) writeFull(channel, ByteBuffer.wrap(nameBytes))
        if (extraBytes.isNotEmpty()) writeFull(channel, ByteBuffer.wrap(extraBytes))
    }

    private fun buildLocalExtra(
        useZip64: Boolean,
        uncompressedSize: Long,
        compressedSize: Long,
        aesEnabled: Boolean,
        actualMethod: Int,
    ): ByteArray {
        if (!useZip64 && !aesEnabled) return ByteArray(0)
        val out = ByteArrayOutputStream()
        if (useZip64) {
            val z = ZipSpec.leBuffer(20)
            ZipSpec.putU16(z, ZipSpec.EXTRA_ZIP64)
            ZipSpec.putU16(z, 16)
            ZipSpec.putI64(z, uncompressedSize)
            ZipSpec.putI64(z, compressedSize)
            out.write(z.array())
        }
        if (aesEnabled) {
            out.write(buildAesExtra(actualMethod))
        }
        return out.toByteArray()
    }

    private fun buildCdExtra(
        needsUncomp: Boolean,
        needsComp: Boolean,
        needsOffset: Boolean,
        uncompressedSize: Long,
        compressedSize: Long,
        localHeaderOffset: Long,
        aesEnabled: Boolean,
        actualMethod: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val payloadSize = (if (needsUncomp) 8 else 0) + (if (needsComp) 8 else 0) + (if (needsOffset) 8 else 0)
        if (payloadSize > 0) {
            val z = ZipSpec.leBuffer(4 + payloadSize)
            ZipSpec.putU16(z, ZipSpec.EXTRA_ZIP64)
            ZipSpec.putU16(z, payloadSize)
            if (needsUncomp) ZipSpec.putI64(z, uncompressedSize)
            if (needsComp) ZipSpec.putI64(z, compressedSize)
            if (needsOffset) ZipSpec.putI64(z, localHeaderOffset)
            out.write(z.array())
        }
        if (aesEnabled) {
            out.write(buildAesExtra(actualMethod))
        }
        return out.toByteArray()
    }

    private fun buildAesExtra(actualMethod: Int): ByteArray {
        val buf = ZipSpec.leBuffer(11)
        ZipSpec.putU16(buf, ZipSpec.EXTRA_WINZIP_AES)
        ZipSpec.putU16(buf, 7)
        ZipSpec.putU16(buf, ZipSpec.WINZIP_AE2)
        ZipSpec.putU16(buf, ZipSpec.WINZIP_AES_VENDOR_ID)
        buf.put(WinZipAes.Strength.AES_256.code.toByte())
        ZipSpec.putU16(buf, actualMethod)
        return buf.array()
    }

    private fun writeFull(channel: FileChannel, buf: ByteBuffer) {
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
    }

    private class ChannelOutputStream(private val channel: FileChannel) : OutputStream() {
        private val single = ByteArray(1)

        override fun write(b: Int) {
            single[0] = b.toByte()
            writeFull(channel, ByteBuffer.wrap(single))
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            writeFull(channel, ByteBuffer.wrap(b, off, len))
        }
    }
}
