package com.ks.utility.archive.zip

import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.ArchiveResult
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
import java.util.zip.CRC32
import java.util.zip.Deflater

internal object ZipWriter {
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

    suspend fun createWithReport(
        output: Path,
        inputs: List<CreateInput>,
        options: CreateOptions,
        forceZip64ForTests: Boolean = false,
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

        try {
            FileChannel.open(
                tempFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { channel ->
                var entriesProcessed = 0
                val deflaterLevel = when (options.compressionLevel) {
                    CompressionLevel.STORE -> 0
                    CompressionLevel.FAST -> Deflater.BEST_SPEED
                    CompressionLevel.NORMAL -> Deflater.DEFAULT_COMPRESSION
                    CompressionLevel.BEST -> Deflater.BEST_COMPRESSION
                }

                for (item in items) {
                    CreateInputHelper.checkCancelled(options)?.let { return ArchiveResult.Failure(it) }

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

                    val localOffset = channel.position()
                    // Write placeholder LFH; reserve 20 bytes for ZIP64 extra if needed (or always 20 bytes if forceZip64ForTests / >= 4GiB)
                    val lfhExtraPlaceholder = buildLocalExtra(
                        useZip64 = useZip64Slot,
                        uncompressedSize = 0L,
                        compressedSize = 0L,
                        aesEnabled = aesEnabled,
                        actualMethod = actualMethod,
                    )
                    writeLocalHeader(
                        channel = channel,
                        versionNeeded = versionNeeded,
                        flags = flags,
                        rawMethod = rawMethod,
                        dosTime = dosTime,
                        dosDate = dosDate,
                        crc32 = 0L,
                        compressedSize = if (useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else 0L,
                        uncompressedSize = if (useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else 0L,
                        nameBytes = nameBytes,
                        extraBytes = lfhExtraPlaceholder,
                    )

                    var crcValue = 0L
                    var uncompressedSize = 0L
                    var compressedSize = 0L

                    if (!item.isDirectory && item.sourcePath != null) {
                        val dataStart = channel.position()
                        val channelOut = ChannelOutputStream(channel)
                        val crc = CRC32()
                        var aesOut: WinZipAesOutputStream? = null
                        val payloadSink: OutputStream = if (encryptionPassword != null && !item.isDirectory) {
                            WinZipAesOutputStream(channelOut, encryptionPassword, WinZipAes.Strength.AES_256).also {
                                aesOut = it
                            }
                        } else {
                            channelOut
                        }

                        val buffer = ByteArray(64 * 1024)
                        val deflater = if (actualMethod == ZipSpec.METHOD_DEFLATE) Deflater(deflaterLevel, true) else null
                        try {
                            Files.newInputStream(item.sourcePath).use { input ->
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
                                            ExtractProgress(entriesProcessed, items.size, totalUncompressedWritten, totalExpectedBytes, item.archivePath),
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
                                            ExtractProgress(entriesProcessed, items.size, totalUncompressedWritten, totalExpectedBytes, item.archivePath),
                                        )
                                    }
                                }
                            }
                        } finally {
                            deflater?.end()
                        }
                        aesOut?.finishAuthentication()
                        val dataEnd = channel.position()
                        compressedSize = dataEnd - dataStart
                        crcValue = if (aesEnabled) 0L else crc.value

                        // Patch Local File Header in place!
                        val actualZip64 = forceZip64ForTests ||
                            uncompressedSize >= ZipSpec.ZIP64_LIMIT_U32 ||
                            compressedSize >= ZipSpec.ZIP64_LIMIT_U32
                        if (actualZip64 && !useZip64Slot) {
                            throw IOException("Entry exceeded 4 GiB unexpectedly without preallocated ZIP64 slot")
                        }
                        val patchedExtra = buildLocalExtra(
                            useZip64 = useZip64Slot,
                            uncompressedSize = uncompressedSize,
                            compressedSize = compressedSize,
                            aesEnabled = aesEnabled,
                            actualMethod = actualMethod,
                        )
                        channel.position(localOffset)
                        writeLocalHeader(
                            channel = channel,
                            versionNeeded = versionNeeded,
                            flags = flags,
                            rawMethod = rawMethod,
                            dosTime = dosTime,
                            dosDate = dosDate,
                            crc32 = crcValue,
                            compressedSize = if (useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else compressedSize,
                            uncompressedSize = if (useZip64Slot) ZipSpec.ZIP64_LIMIT_U32 else uncompressedSize,
                            nameBytes = nameBytes,
                            extraBytes = patchedExtra,
                        )
                        channel.position(dataEnd)
                    }

                    entriesProcessed++
                    options.progressListener?.onProgress(
                        ExtractProgress(entriesProcessed, items.size, totalUncompressedWritten, totalExpectedBytes, item.archivePath),
                    )

                    records += WrittenRecord(
                        archivePathBytes = nameBytes,
                        isDirectory = item.isDirectory,
                        flags = flags,
                        rawMethod = rawMethod,
                        actualMethod = actualMethod,
                        versionNeeded = versionNeeded,
                        dosTime = dosTime,
                        dosDate = dosDate,
                        crc32 = crcValue,
                        compressedSize = compressedSize,
                        uncompressedSize = uncompressedSize,
                        localHeaderOffset = localOffset,
                        aesEnabled = aesEnabled,
                    )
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
                    // Unix mode in the high 16 bits: 040755 (0x41ED) for a directory, 0100644 (0x81A4) for a file;
                    // the low byte keeps the MS-DOS directory bit (0x10). The made-by host above is 3 (Unix).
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
                    ZipSpec.putI64(z64, 44L) // size of remaining fields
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
            if (!promoted) {
                runCatching { Files.deleteIfExists(tempFile) }
            }
        }
    }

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
