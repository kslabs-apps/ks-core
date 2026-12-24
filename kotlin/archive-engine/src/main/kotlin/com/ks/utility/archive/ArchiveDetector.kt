package com.ks.utility.archive

import com.ks.utility.archive.compress.CompressorStreams
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/** Magic-byte archive format detector, compound-extension fallback, and multi-volume grouper. */
object ArchiveDetector {
    private val MAGIC_7Z = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
    private val MAGIC_RAR5 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)
    private val MAGIC_RAR4 = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
    private val MAGIC_XZ = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
    private val MAGIC_USTAR = byteArrayOf(0x75, 0x73, 0x74, 0x61, 0x72) // "ustar"

    private val SEVEN_Z_SPLIT_REGEX = Regex("^(.+\\.7z)\\.(\\d{3,})$", RegexOption.IGNORE_CASE)
    private val ZIP_SPLIT_REGEX = Regex("^(.+\\.zip)\\.(\\d{3,})$", RegexOption.IGNORE_CASE)
    private val NUMERIC_SPLIT_REGEX = Regex("^(.+)\\.(\\d{3,})$")
    private val RAR_PART_REGEX = Regex("^(.+)\\.part(\\d+)\\.rar$", RegexOption.IGNORE_CASE)
    private val RAR_OLD_VOL_REGEX = Regex("^(.+)\\.(rar|r\\d{2})$", RegexOption.IGNORE_CASE)

    private val COMPOUND_TAR_SUFFIXES = listOf(
        ".tar.gz" to ArchiveFormat.TAR_GZ,
        ".tgz" to ArchiveFormat.TAR_GZ,
        ".tar.bz2" to ArchiveFormat.TAR_BZ2,
        ".tbz2" to ArchiveFormat.TAR_BZ2,
        ".tbz" to ArchiveFormat.TAR_BZ2,
        ".tar.xz" to ArchiveFormat.TAR_XZ,
        ".txz" to ArchiveFormat.TAR_XZ,
    )

    private val SINGLE_SUFFIXES = listOf(
        ".zip" to ArchiveFormat.ZIP,
        ".cbz" to ArchiveFormat.ZIP,
        ".rar" to ArchiveFormat.RAR,
        ".cbr" to ArchiveFormat.RAR,
        ".7z" to ArchiveFormat.SEVEN_Z,
        ".cb7" to ArchiveFormat.SEVEN_Z,
        ".tar" to ArchiveFormat.TAR,
        ".gz" to ArchiveFormat.GZIP,
        ".bz2" to ArchiveFormat.BZIP2,
        ".xz" to ArchiveFormat.XZ,
    )

    fun detect(source: ArchiveSource): ArchiveDetection? = when (source) {
        is ArchiveSource.File -> detect(source.path)
        is ArchiveSource.MultiVolume -> {
            val base = detect(source.parts.first())
            base?.copy(isMultiVolume = source.parts.size > 1)
        }
        is ArchiveSource.Bytes -> detect(source.data, source.nameHint)
    }

    fun detect(path: Path): ArchiveDetection? {
        if (!Files.isRegularFile(path)) return null
        val header = ByteArray(512)
        val readCount = Files.newInputStream(path).use { input ->
            readUpTo(input, header)
        }
        val slice = if (readCount == header.size) header else header.copyOf(readCount)
        val fileName = path.fileName?.toString()
        val initial = detect(slice, fileName) ?: return null

        if (initial.detectedByMagic && initial.format in setOf(
                ArchiveFormat.GZIP, ArchiveFormat.TAR_GZ,
                ArchiveFormat.BZIP2, ArchiveFormat.TAR_BZ2,
                ArchiveFormat.XZ, ArchiveFormat.TAR_XZ,
            )
        ) {
            val refined = peekCompressedTar(path, initial.format)
            if (refined != null) {
                return ArchiveDetection(refined, detectedByMagic = true, isMultiVolume = isMultiVolumeName(fileName))
            }
        }
        return initial.copy(isMultiVolume = isMultiVolumeName(fileName))
    }

    fun detect(header: ByteArray, fileName: String? = null): ArchiveDetection? {
        val multi = isMultiVolumeName(fileName)
        val magicFormat = detectMagicOnly(header)
        if (magicFormat != null) {
            val refined = refineCompressedFormatWithFileName(magicFormat, fileName)
            return ArchiveDetection(refined, detectedByMagic = true, isMultiVolume = multi)
        }
        val byExt = detectByExtension(fileName) ?: return null
        return ArchiveDetection(byExt, detectedByMagic = false, isMultiVolume = multi)
    }

    fun detectByExtension(fileName: String?): ArchiveFormat? {
        if (fileName.isNullOrBlank()) return null
        val lower = fileName.lowercase()
        SEVEN_Z_SPLIT_REGEX.matchEntire(lower)?.let { return ArchiveFormat.SEVEN_Z }
        ZIP_SPLIT_REGEX.matchEntire(lower)?.let { return ArchiveFormat.ZIP }
        RAR_PART_REGEX.matchEntire(lower)?.let { return ArchiveFormat.RAR }
        if (Regex("^.+\\.r\\d{2}$", RegexOption.IGNORE_CASE).matches(lower)) return ArchiveFormat.RAR

        for ((suffix, format) in COMPOUND_TAR_SUFFIXES) {
            if (lower.endsWith(suffix)) return format
        }
        for ((suffix, format) in SINGLE_SUFFIXES) {
            if (lower.endsWith(suffix)) return format
        }
        return null
    }

    fun isArchiveFileName(fileName: String): Boolean = detectByExtension(fileName) != null

    fun stripArchiveExtension(fileName: String): String {
        val lower = fileName.lowercase()
        RAR_PART_REGEX.matchEntire(fileName)?.let { return it.groupValues[1] }
        SEVEN_Z_SPLIT_REGEX.matchEntire(fileName)?.let { match ->
            val beforeNum = match.groupValues[1]
            return beforeNum.dropLast(3) // drops ".7z"
        }
        ZIP_SPLIT_REGEX.matchEntire(fileName)?.let { match ->
            val beforeNum = match.groupValues[1]
            return beforeNum.dropLast(4) // drops ".zip"
        }
        for ((suffix, _) in COMPOUND_TAR_SUFFIXES + SINGLE_SUFFIXES) {
            if (lower.endsWith(suffix) && fileName.length > suffix.length) {
                return fileName.substring(0, fileName.length - suffix.length)
            }
        }
        return fileName
    }

    /** Discovers ordered volume files belonging to [path], or returns `[path]` if standalone. */
    fun discoverVolumes(path: Path): List<Path> {
        val parent = path.parent ?: return listOf(path)
        val name = path.fileName?.toString() ?: return listOf(path)

        // 1. .7z.001, .zip.001, or generic .001/.002...
        NUMERIC_SPLIT_REGEX.matchEntire(name)?.let { match ->
            val stem = match.groupValues[1]
            val width = match.groupValues[2].length
            val found = collectSequential(parent, width) { index ->
                "$stem.${index.toString().padStart(width, '0')}"
            }
            if (found.size > 1) return found
        }

        // 2. .part01.rar / .part1.rar
        RAR_PART_REGEX.matchEntire(name)?.let { match ->
            val stem = match.groupValues[1]
            val width = match.groupValues[2].length
            val found = collectSequential(parent, width) { index ->
                "$stem.part${index.toString().padStart(width, '0')}.rar"
            }
            if (found.size > 1) return found
        }

        // 3. Old RAR .rar + .r00, .r01, ...
        RAR_OLD_VOL_REGEX.matchEntire(name)?.let { match ->
            val stem = match.groupValues[1]
            val first = findCaseInsensitiveSibling(parent, "$stem.rar")
            if (first != null) {
                val volumes = mutableListOf(first)
                var idx = 0
                while (idx < 10_000) {
                    val ext = if (idx < 100) "r${idx.toString().padStart(2, '0')}" else "s${(idx - 100).toString().padStart(2, '0')}"
                    val next = findCaseInsensitiveSibling(parent, "$stem.$ext") ?: break
                    volumes.add(next)
                    idx++
                }
                if (volumes.size > 1) return volumes
            }
        }

        return listOf(path)
    }

    private fun collectSequential(parent: Path, width: Int, nameForIndex: (Int) -> String): List<Path> {
        val out = mutableListOf<Path>()
        var index = 1
        while (index < 10_000) {
            val candidate = findCaseInsensitiveSibling(parent, nameForIndex(index)) ?: break
            out.add(candidate)
            index++
        }
        return out
    }

    private fun findCaseInsensitiveSibling(parent: Path, targetName: String): Path? {
        val direct = parent.resolve(targetName)
        if (Files.isRegularFile(direct)) return direct
        if (!Files.isDirectory(parent)) return null
        return Files.list(parent).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().equals(targetName, ignoreCase = true) }
                .findFirst()
                .orElse(null)
        }
    }

    private fun isMultiVolumeName(fileName: String?): Boolean {
        if (fileName.isNullOrBlank()) return false
        return SEVEN_Z_SPLIT_REGEX.matches(fileName) ||
            ZIP_SPLIT_REGEX.matches(fileName) ||
            RAR_PART_REGEX.matches(fileName) ||
            Regex("^.+\\.r\\d{2}$", RegexOption.IGNORE_CASE).matches(fileName)
    }

    private fun detectMagicOnly(header: ByteArray): ArchiveFormat? {
        if (startsWith(header, MAGIC_7Z)) return ArchiveFormat.SEVEN_Z
        if (startsWith(header, MAGIC_RAR5)) return ArchiveFormat.RAR
        if (startsWith(header, MAGIC_RAR4)) return ArchiveFormat.RAR
        if (header.size >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()) {
            val b2 = header[2].toInt() and 0xFF
            val b3 = header[3].toInt() and 0xFF
            if ((b2 == 0x03 && b3 == 0x04) || (b2 == 0x05 && b3 == 0x06) || (b2 == 0x07 && b3 == 0x08)) {
                return ArchiveFormat.ZIP
            }
        }
        if (startsWith(header, MAGIC_XZ)) return ArchiveFormat.XZ
        if (header.size >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()) {
            return ArchiveFormat.GZIP
        }
        if (header.size >= 4 &&
            header[0] == 0x42.toByte() &&
            header[1] == 0x5A.toByte() &&
            header[2] == 0x68.toByte() &&
            header[3] in '1'.code.toByte()..'9'.code.toByte()
        ) {
            return ArchiveFormat.BZIP2
        }
        if (isTarHeader(header)) return ArchiveFormat.TAR
        return null
    }

    private fun refineCompressedFormatWithFileName(magicFormat: ArchiveFormat, fileName: String?): ArchiveFormat {
        val extFormat = detectByExtension(fileName) ?: return magicFormat
        return when (magicFormat) {
            ArchiveFormat.GZIP -> if (extFormat == ArchiveFormat.TAR_GZ) ArchiveFormat.TAR_GZ else ArchiveFormat.GZIP
            ArchiveFormat.BZIP2 -> if (extFormat == ArchiveFormat.TAR_BZ2) ArchiveFormat.TAR_BZ2 else ArchiveFormat.BZIP2
            ArchiveFormat.XZ -> if (extFormat == ArchiveFormat.TAR_XZ) ArchiveFormat.TAR_XZ else ArchiveFormat.XZ
            else -> magicFormat
        }
    }

    private fun peekCompressedTar(path: Path, containerFormat: ArchiveFormat): ArchiveFormat? {
        val (tarFormat, singleFormat) = when (containerFormat) {
            ArchiveFormat.GZIP, ArchiveFormat.TAR_GZ -> ArchiveFormat.TAR_GZ to ArchiveFormat.GZIP
            ArchiveFormat.BZIP2, ArchiveFormat.TAR_BZ2 -> ArchiveFormat.TAR_BZ2 to ArchiveFormat.BZIP2
            ArchiveFormat.XZ, ArchiveFormat.TAR_XZ -> ArchiveFormat.TAR_XZ to ArchiveFormat.XZ
            else -> return null
        }
        return runCatching {
            Files.newInputStream(path).use { raw ->
                val buffered = BufferedInputStream(raw)
                val compressor: InputStream = when (tarFormat) {
                    ArchiveFormat.TAR_GZ -> CompressorStreams.openGzip(buffered, decompressConcatenated = false)
                    ArchiveFormat.TAR_BZ2 -> CompressorStreams.openBzip2(buffered, decompressConcatenated = false)
                    ArchiveFormat.TAR_XZ -> CompressorStreams.openXz(
                        buffered,
                        decompressConcatenated = false,
                        memoryLimitInKb = PEEK_XZ_MEMORY_LIMIT_KB,
                    )
                    else -> return null
                }
                compressor.use { stream ->
                    val block = ByteArray(512)
                    val read = readUpTo(stream, block)
                    if (read == 512 && isTarHeader(block)) tarFormat else singleFormat
                }
            }
        }.getOrNull()
    }

    internal fun isTarHeader(block: ByteArray): Boolean {
        if (block.size < 512) return false
        var hasNameByte = false
        for (i in 0 until 100) {
            if (block[i] != 0.toByte()) {
                hasNameByte = true
                break
            }
        }
        if (!hasNameByte) return false
        // POSIX "ustar\0" or GNU "ustar " at offset 257
        var ustarMatch = true
        for (i in MAGIC_USTAR.indices) {
            if (block[257 + i] != MAGIC_USTAR[i]) {
                ustarMatch = false
                break
            }
        }
        if (ustarMatch && (block[262] == 0.toByte() || block[262] == 0x20.toByte())) {
            return true
        }
        // Fallback: verify classic v7 tar 512-byte unsigned header checksum at bytes 148..155
        val expectedChecksum = parseOctal(block, 148, 8) ?: return false
        var unsignedSum = 0L
        for (i in 0 until 512) {
            val b = if (i in 148 until 156) 0x20 else (block[i].toInt() and 0xFF)
            unsignedSum += b
        }
        return unsignedSum == expectedChecksum
    }

    private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long? {
        var result = 0L
        var sawDigit = false
        for (i in offset until offset + length) {
            val b = buf[i].toInt() and 0xFF
            if (b == 0 || b == 0x20) {
                if (sawDigit) break
                continue
            }
            if (b !in '0'.code..'7'.code) return null
            sawDigit = true
            result = (result shl 3) or (b - '0'.code).toLong()
        }
        return if (sawDigit) result else null
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if (data[i] != prefix[i]) return false
        }
        return true
    }

    // xz -9 (64 MiB dictionary) requires ~65,640 KiB in xz-java; 80 MiB allows -9 tar peeking while capping bombs.
    private const val PEEK_XZ_MEMORY_LIMIT_KB = 80 * 1024

    private fun readUpTo(input: InputStream, target: ByteArray): Int {
        var total = 0
        while (total < target.size) {
            val n = input.read(target, total, target.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }
}
