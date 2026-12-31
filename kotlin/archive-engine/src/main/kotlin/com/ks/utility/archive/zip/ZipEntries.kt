package com.ks.utility.archive.zip

import com.ks.utility.archive.ArchiveEntry
import com.ks.utility.archive.ArchiveError
import com.ks.utility.archive.ArchiveFormat
import com.ks.utility.archive.CancellationToken
import com.ks.utility.archive.EncryptionMethod
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.deflate64.Deflate64CompressorInputStream
import org.tukaani.xz.CorruptedInputException
import org.tukaani.xz.LZMAInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException

/**
 * The read-only ZIP primitives: central directory parsing and opening an entry's decrypted,
 * decompressed stream. Nothing here writes a file; extraction ([ZipReader]) and the in-memory
 * [com.ks.utility.archive.BoundedZipReader] both build on it (KU-053, AST-046/AST-040).
 */
internal object ZipEntries {
    private const val MAX_EOCD_SCAN = 65_535 + 22
    private const val MAX_CENTRAL_DIR_BYTES = 512L * 1024 * 1024

    internal data class ParsedZipEntry(
        val entry: ArchiveEntry,
        val flags: Int,
        val dosTime: Int,
        val rawMethod: Int,
        val actualMethod: Int,
        val localHeaderOffset: Long,
        val winZipVendorVersion: Int,
        val aesStrength: WinZipAes.Strength?,
    )

    internal data class ParsedArchive(
        val baseOffset: Long,
        val entries: List<ParsedZipEntry>,
    )

    /** An entry's decrypted, decompressed stream, or why it cannot be opened. */
    internal sealed interface EntryStream {
        class Open(val input: InputStream, val expectedCrc: Long?) : EntryStream
        class Failed(val error: ArchiveError) : EntryStream
    }

    /**
     * Opens [item]'s payload as a decrypted, decompressed stream (no disk access beyond reading
     * [channel]). Shared by extraction, testing and the in-memory [com.ks.utility.archive.BoundedZipReader].
     */
    internal fun openEntryStream(
        channel: SeekableByteChannel,
        baseOffset: Long,
        item: ParsedZipEntry,
        password: CharArray?,
        positional: Boolean = false,
    ): EntryStream {
        if (item.entry.isEncrypted && password == null) {
            return EntryStream.Failed(ArchiveError.PasswordRequired(headerEncrypted = false, entryPath = item.entry.path))
        }
        val localOffset = baseOffset + item.localHeaderOffset
        val lfh = try {
            ZipSpec.readFully(channel, localOffset, 30)
        } catch (e: EOFException) {
            return EntryStream.Failed(ArchiveError.CorruptArchive(e.message ?: "Truncated local file header", item.entry.path))
        }
        if (ZipSpec.i32(lfh, 0) != ZipSpec.SIG_LOCAL_FILE_HEADER) {
            return EntryStream.Failed(ArchiveError.CorruptArchive("Invalid local file header signature", item.entry.path))
        }
        val lfhNameLen = ZipSpec.u16(lfh, 26)
        val lfhExtraLen = ZipSpec.u16(lfh, 28)
        val dataStart = localOffset + 30L + lfhNameLen + lfhExtraLen
        val compressedSize = item.entry.compressedSize
        if (compressedSize < 0L || dataStart + compressedSize > channel.size()) {
            return EntryStream.Failed(ArchiveError.CorruptArchive("Entry payload extends past end of ZIP file", item.entry.path))
        }

        val rawBounded: InputStream = if (positional && channel is FileChannel) {
            PositionalFileChannelInputStream(channel, dataStart, compressedSize)
        } else {
            BoundedChannelInputStream(channel, dataStart, compressedSize)
        }
        var winZipStream: WinZipAesInputStream? = null
        val stream = try {
            val decrypted: InputStream = when (item.entry.encryptionMethod) {
                EncryptionMethod.NONE -> rawBounded
                EncryptionMethod.ZIP_CRYPTO -> {
                    val checkByte = if ((item.flags and ZipSpec.FLAG_DATA_DESCRIPTOR) != 0) {
                        (item.dosTime ushr 8) and 0xFF
                    } else {
                        ((item.entry.crc32 ?: 0L) ushr 24).toInt() and 0xFF
                    }
                    ZipCryptoInputStream(rawBounded, password!!, checkByte)
                }
                EncryptionMethod.WINZIP_AES_128,
                EncryptionMethod.WINZIP_AES_192,
                EncryptionMethod.WINZIP_AES_256 -> {
                    val strength = item.aesStrength
                        ?: return EntryStream.Failed(ArchiveError.UnsupportedFeature("Unknown WinZip AES strength", ArchiveFormat.ZIP))
                    WinZipAesInputStream(rawBounded, compressedSize, password!!, strength).also {
                        winZipStream = it
                    }
                }
                else -> return EntryStream.Failed(
                    ArchiveError.UnsupportedFeature(
                        "Unsupported ZIP encryption: ${item.entry.encryptionMethod}",
                        ArchiveFormat.ZIP,
                    ),
                )
            }

            val decompressed = wrapDecompressor(decrypted, item)
            winZipStream?.let { aes ->
                AuthenticatingEofInputStream(decompressed) { aes.verifyAuthenticationIfNeeded() }
            } ?: decompressed
        } catch (e: ZipWrongPasswordException) {
            return EntryStream.Failed(ArchiveError.WrongPassword(item.entry.path))
        } catch (e: WinZipAuthenticationException) {
            return EntryStream.Failed(ArchiveError.AuthenticationFailed(item.entry.path))
        } catch (e: UnsupportedCodecException) {
            return EntryStream.Failed(ArchiveError.UnsupportedFeature(e.message ?: "Unsupported ZIP codec", ArchiveFormat.ZIP))
        } catch (e: IOException) {
            return EntryStream.Failed(mapStreamError(e, item))
        }

        val expectedCrc = if (item.entry.encryptionMethod in setOf(
                EncryptionMethod.WINZIP_AES_128,
                EncryptionMethod.WINZIP_AES_192,
                EncryptionMethod.WINZIP_AES_256,
            ) && item.winZipVendorVersion == ZipSpec.WINZIP_AE2
        ) {
            null
        } else {
            item.entry.crc32
        }
        return EntryStream.Open(stream, expectedCrc)
    }

    /** A CRC failure of a ZipCrypto entry means a wrong password, as in extraction. */
    internal fun remapConsumeError(err: ArchiveError?, item: ParsedZipEntry): ArchiveError? =
        if (err != null && err is ArchiveError.CorruptArchive && item.entry.encryptionMethod == EncryptionMethod.ZIP_CRYPTO) {
            ArchiveError.WrongPassword(item.entry.path)
        } else {
            err
        }

    /** Maps an exception thrown while an entry's stream was read; null when it is not a stream failure. */
    internal fun mapConsumeException(e: Exception, item: ParsedZipEntry): ArchiveError? = when (e) {
        is ZipWrongPasswordException -> ArchiveError.WrongPassword(item.entry.path)
        is WinZipAuthenticationException -> ArchiveError.AuthenticationFailed(item.entry.path)
        is IOException -> mapStreamError(e, item)
        is DataFormatException -> if (item.entry.encryptionMethod == EncryptionMethod.ZIP_CRYPTO) {
            ArchiveError.WrongPassword(item.entry.path)
        } else {
            ArchiveError.CorruptArchive(e.message ?: "Corrupt deflate stream", item.entry.path)
        }
        else -> null
    }

    private fun mapStreamError(e: IOException, item: ParsedZipEntry): ArchiveError {
        val isZipCrypto = item.entry.encryptionMethod == EncryptionMethod.ZIP_CRYPTO
        if (isZipCrypto && (e is ZipException || e is EOFException || e is CorruptedInputException || e.cause is DataFormatException)) {
            return ArchiveError.WrongPassword(item.entry.path)
        }
        return ArchiveError.CorruptArchive(e.message ?: "Corrupt ZIP entry stream", item.entry.path)
    }

    private fun wrapDecompressor(decrypted: InputStream, item: ParsedZipEntry): InputStream {
        return when (item.actualMethod) {
            ZipSpec.METHOD_STORE -> decrypted
            ZipSpec.METHOD_DEFLATE -> OwnedInflaterInputStream(decrypted)
            ZipSpec.METHOD_DEFLATE64 -> Deflate64CompressorInputStream(decrypted)
            ZipSpec.METHOD_BZIP2 -> BZip2CompressorInputStream(decrypted)
            ZipSpec.METHOD_LZMA -> {
                val hdr = ByteArray(4)
                WinZipAes.readExact(decrypted, hdr, "ZIP LZMA header")
                val propSize = ZipSpec.u16(hdr, 2)
                if (propSize < 5 || propSize > 64) {
                    throw ZipFormatException("Invalid ZIP LZMA property size: $propSize")
                }
                val props = ByteArray(propSize)
                WinZipAes.readExact(decrypted, props, "ZIP LZMA properties")
                val propByte = props[0]
                val dictSize = ZipSpec.i32(props, 1)
                val uncomp = if ((item.flags and ZipSpec.FLAG_LZMA_EOS) != 0) -1L else item.entry.uncompressedSize
                LZMAInputStream(decrypted, uncomp, propByte, dictSize)
            }
            else -> throw UnsupportedCodecException("ZIP compression method ${item.actualMethod}")
        }
    }

    internal fun parseCentralDirectory(
        channel: SeekableByteChannel,
        cancellationToken: CancellationToken?,
        maxEntries: Int = Int.MAX_VALUE,
    ): ParsedArchive {
        val fileSize = channel.size()
        if (fileSize < 22L) throw ZipFormatException("File too small to be a ZIP archive ($fileSize bytes)")

        val scanLen = minOf(fileSize, MAX_EOCD_SCAN.toLong()).toInt()
        val tailOffset = fileSize - scanLen
        val tail = ZipSpec.readFully(channel, tailOffset, scanLen)

        var eocdPosInTail = -1
        for (i in scanLen - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() &&
                tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() &&
                tail[i + 3] == 0x06.toByte()
            ) {
                val commentLen = ZipSpec.u16(tail, i + 20)
                if (i + 22 + commentLen == scanLen) {
                    eocdPosInTail = i
                    break
                }
            }
        }
        if (eocdPosInTail < 0) throw ZipFormatException("End of Central Directory signature not found")

        val eocdFileOffset = tailOffset + eocdPosInTail
        val eocdEntries = ZipSpec.u16(tail, eocdPosInTail + 10).toLong()
        val eocdCdSize = ZipSpec.u32(tail, eocdPosInTail + 12)
        val eocdCdOffset = ZipSpec.u32(tail, eocdPosInTail + 16)

        var totalEntries = eocdEntries
        var cdSize = eocdCdSize
        var cdOffset = eocdCdOffset
        var isZip64 = false

        val needsZip64 = eocdEntries == ZipSpec.ZIP64_LIMIT_U16.toLong() ||
            eocdCdSize == ZipSpec.ZIP64_LIMIT_U32 ||
            eocdCdOffset == ZipSpec.ZIP64_LIMIT_U32

        if (eocdFileOffset >= 20L) {
            val locBytes = ZipSpec.readFully(channel, eocdFileOffset - 20L, 20)
            if (ZipSpec.i32(locBytes, 0) == ZipSpec.SIG_ZIP64_EOCD_LOCATOR) {
                val zip64EocdOffset = ZipSpec.i64(locBytes, 8)
                if (zip64EocdOffset < 0 || zip64EocdOffset + 56L > eocdFileOffset) {
                    throw ZipFormatException("Invalid ZIP64 EOCD offset: $zip64EocdOffset")
                }
                val z64 = ZipSpec.readFully(channel, zip64EocdOffset, 56)
                if (ZipSpec.i32(z64, 0) != ZipSpec.SIG_ZIP64_EOCD) {
                    throw ZipFormatException("Invalid ZIP64 EOCD record signature")
                }
                totalEntries = ZipSpec.i64(z64, 32)
                cdSize = ZipSpec.i64(z64, 40)
                cdOffset = ZipSpec.i64(z64, 48)
                isZip64 = true
            } else if (needsZip64) {
                throw ZipFormatException("EOCD specifies ZIP64 sentinel values without a ZIP64 locator")
            }
        } else if (needsZip64) {
            throw ZipFormatException("EOCD specifies ZIP64 sentinel values without a ZIP64 locator")
        }

        if (totalEntries > maxEntries) throw EntryLimitException(totalEntries, maxEntries)
        if (cdSize < 0 || cdSize > MAX_CENTRAL_DIR_BYTES) {
            throw ZipFormatException("Invalid central directory size: $cdSize")
        }
        if (totalEntries == 0L || cdSize == 0L) {
            return ParsedArchive(baseOffset = 0L, entries = emptyList())
        }

        // Detect prepended SFX stub offset when applicable.
        var baseOffset = 0L
        if (!isZip64 && cdOffset + cdSize < eocdFileOffset) {
            val directStartsCd = cdOffset + 4 <= fileSize &&
                ZipSpec.i32(ZipSpec.readFully(channel, cdOffset, 4), 0) == ZipSpec.SIG_CENTRAL_DIRECTORY
            if (!directStartsCd) {
                val candidate = eocdFileOffset - cdSize - cdOffset
                if (candidate > 0 && candidate + cdOffset + cdSize <= eocdFileOffset) {
                    if (ZipSpec.i32(ZipSpec.readFully(channel, candidate + cdOffset, 4), 0) == ZipSpec.SIG_CENTRAL_DIRECTORY) {
                        baseOffset = candidate
                    }
                }
            }
        }

        val effectiveCdOffset = baseOffset + cdOffset
        if (effectiveCdOffset < 0 || effectiveCdOffset + cdSize > fileSize) {
            throw ZipFormatException("Central directory offset/size out of bounds")
        }

        val cdBytes = ZipSpec.readFully(channel, effectiveCdOffset, cdSize.toInt())
        val parsed = ArrayList<ParsedZipEntry>(minOf(totalEntries, 16_384L).toInt())
        var pos = 0
        var count = 0L
        while (pos < cdBytes.size) {
            if (cancellationToken?.isCancelled == true) throw CancelledException()
            if (pos + 46 > cdBytes.size) throw ZipFormatException("Truncated central directory header")
            if (ZipSpec.i32(cdBytes, pos) != ZipSpec.SIG_CENTRAL_DIRECTORY) {
                throw ZipFormatException("Invalid central directory entry signature at $pos")
            }

            val versionMadeBy = ZipSpec.u16(cdBytes, pos + 4)
            val flags = ZipSpec.u16(cdBytes, pos + 8)
            val rawMethod = ZipSpec.u16(cdBytes, pos + 10)
            val dosTime = ZipSpec.u16(cdBytes, pos + 12)
            val dosDate = ZipSpec.u16(cdBytes, pos + 14)
            val crc32 = ZipSpec.u32(cdBytes, pos + 16)
            var compressedSize = ZipSpec.u32(cdBytes, pos + 20)
            var uncompressedSize = ZipSpec.u32(cdBytes, pos + 24)
            val nameLen = ZipSpec.u16(cdBytes, pos + 28)
            val extraLen = ZipSpec.u16(cdBytes, pos + 30)
            val commentLen = ZipSpec.u16(cdBytes, pos + 32)
            var diskStart = ZipSpec.u16(cdBytes, pos + 34)
            val externalAttrs = ZipSpec.u32(cdBytes, pos + 38)
            var localHeaderOffset = ZipSpec.u32(cdBytes, pos + 42)

            val varStart = pos + 46
            if (varStart + nameLen + extraLen + commentLen > cdBytes.size) {
                throw ZipFormatException("Central directory entry variable fields overflow")
            }
            val rawName = cdBytes.copyOfRange(varStart, varStart + nameLen)
            val extra = cdBytes.copyOfRange(varStart + nameLen, varStart + nameLen + extraLen)
            pos = varStart + nameLen + extraLen + commentLen
            count++
            if (count > maxEntries) throw EntryLimitException(count, maxEntries)

            var aesVendorVersion = 0
            var aesStrength: WinZipAes.Strength? = null
            var actualMethod = rawMethod
            var extraMtimeMs: Long? = null

            var ePos = 0
            while (ePos + 4 <= extra.size) {
                val id = ZipSpec.u16(extra, ePos)
                val len = ZipSpec.u16(extra, ePos + 2)
                ePos += 4
                if (ePos + len > extra.size) break
                when (id) {
                    ZipSpec.EXTRA_ZIP64 -> {
                        var zPos = ePos
                        val zEnd = ePos + len
                        if (uncompressedSize == ZipSpec.ZIP64_LIMIT_U32 && zPos + 8 <= zEnd) {
                            uncompressedSize = ZipSpec.i64(extra, zPos)
                            zPos += 8
                        }
                        if (compressedSize == ZipSpec.ZIP64_LIMIT_U32 && zPos + 8 <= zEnd) {
                            compressedSize = ZipSpec.i64(extra, zPos)
                            zPos += 8
                        }
                        if (localHeaderOffset == ZipSpec.ZIP64_LIMIT_U32 && zPos + 8 <= zEnd) {
                            localHeaderOffset = ZipSpec.i64(extra, zPos)
                            zPos += 8
                        }
                        if (diskStart == ZipSpec.ZIP64_LIMIT_U16 && zPos + 4 <= zEnd) {
                            diskStart = ZipSpec.i32(extra, zPos)
                        }
                    }
                    ZipSpec.EXTRA_WINZIP_AES -> if (len >= 7) {
                        val vendorId = ZipSpec.u16(extra, ePos + 2)
                        if (vendorId == ZipSpec.WINZIP_AES_VENDOR_ID) {
                            aesVendorVersion = ZipSpec.u16(extra, ePos)
                            aesStrength = WinZipAes.Strength.fromCode(extra[ePos + 4].toInt() and 0xFF)
                            actualMethod = ZipSpec.u16(extra, ePos + 5)
                        }
                    }
                    ZipSpec.EXTRA_EXTENDED_TIMESTAMP -> if (len >= 5 && (extra[ePos].toInt() and 0x01) != 0) {
                        val secs = ZipSpec.u32(extra, ePos + 1)
                        extraMtimeMs = secs * 1000L
                    }
                    ZipSpec.EXTRA_NTFS -> {
                        var nPos = ePos + 4
                        while (nPos + 4 <= ePos + len) {
                            val tag = ZipSpec.u16(extra, nPos)
                            val tagLen = ZipSpec.u16(extra, nPos + 2)
                            nPos += 4
                            if (nPos + tagLen > ePos + len) break
                            if (tag == 0x0001 && tagLen >= 8) {
                                val fileTime = ZipSpec.i64(extra, nPos)
                                extraMtimeMs = (fileTime - 116444736000000000L) / 10_000L
                            }
                            nPos += tagLen
                        }
                    }
                }
                ePos += len
            }

            val name = ZipSpec.decodeEntryName(rawName, flags, extra)
            val hostOs = (versionMadeBy ushr 8) and 0xFF
            val unixMode = if (hostOs == 3 || hostOs == 19) ((externalAttrs ushr 16).toInt() and 0xFFFF) else 0
            val unixType = unixMode and 0xF000
            val isSymlink = unixType == 0xA000
            val isSpecial = unixType in setOf(0x1000, 0x2000, 0x6000, 0xC000)
            val isDir = !isSymlink && !isSpecial && (
                name.endsWith('/') ||
                    name.endsWith('\\') ||
                    unixType == 0x4000 ||
                    ((hostOs == 0 || hostOs == 10 || hostOs == 14) && (externalAttrs and 0x10L) != 0L)
                )

            val encrypted = (flags and ZipSpec.FLAG_ENCRYPTED) != 0 || rawMethod == ZipSpec.METHOD_WINZIP_AES
            val encryptionMethod = when {
                !encrypted -> EncryptionMethod.NONE
                rawMethod == ZipSpec.METHOD_WINZIP_AES -> when (aesStrength) {
                    WinZipAes.Strength.AES_128 -> EncryptionMethod.WINZIP_AES_128
                    WinZipAes.Strength.AES_192 -> EncryptionMethod.WINZIP_AES_192
                    WinZipAes.Strength.AES_256 -> EncryptionMethod.WINZIP_AES_256
                    null -> EncryptionMethod.UNKNOWN
                }
                else -> EncryptionMethod.ZIP_CRYPTO
            }

            val compressionName = when (actualMethod) {
                ZipSpec.METHOD_STORE -> "Store"
                ZipSpec.METHOD_DEFLATE -> "Deflate"
                ZipSpec.METHOD_DEFLATE64 -> "Deflate64"
                ZipSpec.METHOD_BZIP2 -> "BZip2"
                ZipSpec.METHOD_LZMA -> "LZMA"
                else -> "Method-$actualMethod"
            }

            parsed += ParsedZipEntry(
                entry = ArchiveEntry(
                    path = name,
                    isDirectory = isDir,
                    uncompressedSize = uncompressedSize,
                    compressedSize = compressedSize,
                    lastModifiedEpochMs = extraMtimeMs ?: ZipSpec.dosToEpochMs(dosTime, dosDate),
                    crc32 = if (rawMethod == ZipSpec.METHOD_WINZIP_AES && aesVendorVersion == ZipSpec.WINZIP_AE2) null else crc32,
                    isEncrypted = encrypted,
                    encryptionMethod = encryptionMethod,
                    compressionMethod = compressionName,
                    isSymlink = isSymlink,
                    isSpecialEntry = isSpecial,
                ),
                flags = flags,
                dosTime = dosTime,
                rawMethod = rawMethod,
                actualMethod = actualMethod,
                localHeaderOffset = localHeaderOffset,
                winZipVendorVersion = aesVendorVersion,
                aesStrength = aesStrength,
            )
        }
        return ParsedArchive(baseOffset = baseOffset, entries = parsed)
    }

    private class OwnedInflaterInputStream(
        input: InputStream,
        private val ownedInflater: Inflater = Inflater(true),
    ) : InflaterInputStream(input, ownedInflater, 64 * 1024) {
        override fun close() {
            try {
                super.close()
            } finally {
                ownedInflater.end()
            }
        }
    }

    private class AuthenticatingEofInputStream(
        delegate: InputStream,
        private val onEof: () -> Unit,
    ) : FilterInputStream(delegate) {
        private var checked = false
        private val single = ByteArray(1)

        override fun read(): Int {
            val n = read(single, 0, 1)
            return if (n < 0) -1 else (single[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n < 0 && !checked) {
                checked = true
                onEof()
            }
            return n
        }
    }

    internal class CancelledException : RuntimeException()
    internal class ZipFormatException(message: String) : IOException(message)
    internal class EntryLimitException(val count: Long, val limit: Int) : IOException("ZIP entry count exceeds $limit")
    private class UnsupportedCodecException(message: String) : IOException(message)
}
