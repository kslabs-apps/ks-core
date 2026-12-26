package com.ks.utility.archive.compress

import com.ks.utility.archive.ArchiveError
import org.apache.commons.compress.MemoryLimitException as CommonsMemoryLimitException
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.MemoryLimitException as XzMemoryLimitException
import java.io.InputStream
import java.io.OutputStream

internal object CompressorStreams {
    fun openGzip(input: InputStream, decompressConcatenated: Boolean = true): GzipCompressorInputStream =
        GzipCompressorInputStream.builder()
            .setInputStream(input)
            .setDecompressConcatenated(decompressConcatenated)
            .get()

    fun openBzip2(input: InputStream, decompressConcatenated: Boolean = true): BZip2CompressorInputStream =
        BZip2CompressorInputStream(input, decompressConcatenated)

    fun openXz(
        input: InputStream,
        decompressConcatenated: Boolean = true,
        memoryLimitInKb: Int? = null,
    ): XZCompressorInputStream =
        XZCompressorInputStream.builder()
            .setInputStream(input)
            .setDecompressConcatenated(decompressConcatenated)
            .apply {
                if (memoryLimitInKb != null) {
                    setMemoryLimitKiB(memoryLimitInKb)
                }
            }
            .get()

    fun openXzOutput(output: OutputStream, preset: Int): XZCompressorOutputStream =
        XZCompressorOutputStream.builder()
            .setOutputStream(output)
            .setLzma2Options(LZMA2Options(preset))
            .get()

    /** Returns an [ArchiveError.MemoryLimitExceeded] if [t] (or a cause within its chain) is a memory limit exception. */
    fun findMemoryLimitError(t: Throwable, entryPath: String? = null): ArchiveError.MemoryLimitExceeded? {
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 10) {
            when (current) {
                is XzMemoryLimitException -> return ArchiveError.MemoryLimitExceeded(
                    requiredKb = current.memoryNeeded,
                    limitKb = current.memoryLimit,
                    entryPath = entryPath,
                )
                is CommonsMemoryLimitException -> return ArchiveError.MemoryLimitExceeded(
                    requiredKb = current.memoryNeededInKb.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    limitKb = current.memoryLimitInKb,
                    entryPath = entryPath,
                )
            }
            current = current.cause
            depth++
        }
        return null
    }
}
