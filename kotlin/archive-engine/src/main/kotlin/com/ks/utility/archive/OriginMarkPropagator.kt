package com.ks.utility.archive

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Propagates OS internet-origin marks (`com.apple.quarantine` on macOS, NTFS `Zone.Identifier`
 * alternate data stream on Windows) from the source archive onto files and newly created
 * directories produced by an extraction call.
 *
 * The source archive is probed once upfront before extraction starts. When no origin mark is
 * present (or on Linux/in-memory [ArchiveSource.Bytes]), zero post-extraction calls occur.
 */
internal object OriginMarkPropagator {
    const val QUARANTINE_ATTR: String = "com.apple.quarantine"
    const val XATTR_BINARY: String = "/usr/bin/xattr"
    const val MAX_QUARANTINE_HEX_CHARS: Int = 8192
    const val MAX_ZONE_IDENTIFIER_BYTES: Int = 4096
    const val XATTR_BATCH_SIZE: Int = 200
    private const val XATTR_TIMEOUT_SECONDS: Long = 30L
    private const val ZONE_PREFIX: String = "[ZoneTransfer]"
    private const val ZONE_ID_KEY: String = "ZoneId="

    sealed interface OriginMark {
        data object None : OriginMark

        data class MacQuarantine(val hexValue: String) : OriginMark

        data class WindowsZoneIdentifier(val bytes: ByteArray) : OriginMark {
            override fun equals(other: Any?): Boolean =
                this === other || (other is WindowsZoneIdentifier && bytes.contentEquals(other.bytes))

            override fun hashCode(): Int = bytes.contentHashCode()
        }
    }

    fun isMacHost(osName: String = System.getProperty("os.name").orEmpty()): Boolean {
        val lower = osName.lowercase(Locale.ROOT)
        return lower.contains("mac") || lower.contains("darwin")
    }

    fun isWindowsHost(osName: String = System.getProperty("os.name").orEmpty()): Boolean =
        osName.lowercase(Locale.ROOT).contains("win")

    fun sourcePathFor(source: ArchiveSource): Path? = when (source) {
        is ArchiveSource.File -> source.path
        is ArchiveSource.MultiVolume -> source.parts.first()
        is ArchiveSource.Bytes -> null
    }

    /**
     * Strips ASCII whitespace from `xattr -px` output and validates that it is a non-empty,
     * even-length hex string of at most [MAX_QUARANTINE_HEX_CHARS] characters.
     */
    fun sanitizeQuarantineHex(raw: String): String? {
        val sb = StringBuilder(raw.length.coerceAtMost(MAX_QUARANTINE_HEX_CHARS + 1))
        for (ch in raw) {
            when (ch) {
                ' ', '\t', '\r', '\n' -> continue
                in '0'..'9', in 'a'..'f' -> sb.append(ch)
                in 'A'..'F' -> sb.append(ch.lowercaseChar())
                else -> return null
            }
            if (sb.length > MAX_QUARANTINE_HEX_CHARS) return null
        }
        if (sb.isEmpty() || sb.length % 2 != 0) return null
        return sb.toString()
    }

    /**
     * Validates Windows `Zone.Identifier` ADS content: bounded to [MAX_ZONE_IDENTIFIER_BYTES],
     * starts with `[ZoneTransfer]` (after optional UTF-8 BOM), and contains `ZoneId=`.
     */
    fun isValidZoneIdentifier(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_ZONE_IDENTIFIER_BYTES) return false
        val text = bytes.toString(Charsets.UTF_8)
        val normalized = if (text.startsWith('\uFEFF')) text.substring(1) else text
        return normalized.startsWith(ZONE_PREFIX) && normalized.contains(ZONE_ID_KEY)
    }

    /** Probes [source] once for an OS origin mark. Always returns [OriginMark.None] on error or absence. */
    fun readOriginMark(source: ArchiveSource): OriginMark {
        val path = sourcePathFor(source) ?: return OriginMark.None
        return readOriginMark(path)
    }

    fun readOriginMark(archivePath: Path): OriginMark = when {
        isMacHost() -> runCatching { readMacQuarantine(archivePath) }.getOrDefault(OriginMark.None)
        isWindowsHost() -> runCatching { readWindowsZoneIdentifier(archivePath) }.getOrDefault(OriginMark.None)
        else -> OriginMark.None
    }

    internal fun readMacQuarantine(archivePath: Path): OriginMark {
        val process = ProcessBuilder(XATTR_BINARY, "-s", "-px", QUARANTINE_ATTR, "--", archivePath.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val stdout = try {
            readBounded(process.inputStream, MAX_QUARANTINE_HEX_CHARS * 4)
        } finally {
            runCatching { process.inputStream.close() }
        }
        val finished = process.waitFor(XATTR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return OriginMark.None
        }
        if (process.exitValue() != 0 || stdout == null) return OriginMark.None
        val hex = sanitizeQuarantineHex(stdout.toString(Charsets.UTF_8)) ?: return OriginMark.None
        return OriginMark.MacQuarantine(hex)
    }

    internal fun readWindowsZoneIdentifier(archivePath: Path): OriginMark {
        val adsPath = Path.of("${archivePath}:Zone.Identifier")
        val bytes = Files.newInputStream(adsPath).use { input ->
            readBounded(input, MAX_ZONE_IDENTIFIER_BYTES)
        } ?: return OriginMark.None
        if (!isValidZoneIdentifier(bytes)) return OriginMark.None
        return OriginMark.WindowsZoneIdentifier(bytes)
    }

    fun applyOriginMark(
        mark: OriginMark,
        extractedFiles: Collection<Path>,
        createdDirectories: Collection<Path> = emptyList(),
        macBatchRunner: (List<String>) -> Unit = ::runXattrBatch,
    ) {
        when (mark) {
            OriginMark.None -> return
            is OriginMark.MacQuarantine -> {
                val targets = LinkedHashSet<Path>(createdDirectories.size + extractedFiles.size)
                for (path in createdDirectories) {
                    if (isEligibleTarget(path)) targets.add(path)
                }
                for (path in extractedFiles) {
                    if (isEligibleTarget(path)) targets.add(path)
                }
                if (targets.isEmpty()) return
                applyMacQuarantine(mark.hexValue, targets, macBatchRunner)
            }
            is OriginMark.WindowsZoneIdentifier -> {
                val targets = LinkedHashSet<Path>(extractedFiles.size)
                for (path in extractedFiles) {
                    if (isEligibleFileTarget(path)) targets.add(path)
                }
                for (target in targets) {
                    runCatching {
                        Files.write(Path.of("${target}:Zone.Identifier"), mark.bytes)
                    }
                }
            }
        }
    }

    internal fun applyMacQuarantine(
        hexValue: String,
        targets: Collection<Path>,
        batchRunner: (List<String>) -> Unit = ::runXattrBatch,
    ) {
        val safeHex = sanitizeQuarantineHex(hexValue) ?: return
        if (targets.isEmpty()) return
        for (chunk in targets.chunked(XATTR_BATCH_SIZE)) {
            val command = ArrayList<String>(chunk.size + 6)
            command += XATTR_BINARY
            command += "-s"
            command += "-wx"
            command += QUARANTINE_ATTR
            command += safeHex
            command += "--"
            for (path in chunk) {
                command += path.toString()
            }
            runCatching { batchRunner(command) }
        }
    }

    private fun isEligibleTarget(path: Path): Boolean =
        runCatching {
            Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)
        }.getOrDefault(false)

    private fun isEligibleFileTarget(path: Path): Boolean =
        runCatching {
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)
        }.getOrDefault(false)

    private fun runXattrBatch(command: List<String>) {
        val process = ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val finished = process.waitFor(XATTR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}

/** Thread-safe collector bound to a single [ArchiveEngine.extract] call. */
internal class OriginMarkCollector(val mark: OriginMarkPropagator.OriginMark) {
    private val active: Boolean = mark !is OriginMarkPropagator.OriginMark.None
    private val files: MutableList<Path>? =
        if (active) Collections.synchronizedList(mutableListOf()) else null
    private val directories: MutableList<Path>? =
        if (mark is OriginMarkPropagator.OriginMark.MacQuarantine) Collections.synchronizedList(mutableListOf()) else null

    fun recordFile(path: Path) {
        files?.add(path)
    }

    fun recordDirectory(path: Path) {
        directories?.add(path)
    }

    fun applyAll() {
        if (!active) return
        val fileSnapshot = files?.let { synchronized(it) { it.toList() } }.orEmpty()
        val dirSnapshot = directories?.let { synchronized(it) { it.toList() } }.orEmpty()
        OriginMarkPropagator.applyOriginMark(mark, fileSnapshot, dirSnapshot)
    }

    companion object {
        val NONE: OriginMarkCollector = OriginMarkCollector(OriginMarkPropagator.OriginMark.None)
    }
}
