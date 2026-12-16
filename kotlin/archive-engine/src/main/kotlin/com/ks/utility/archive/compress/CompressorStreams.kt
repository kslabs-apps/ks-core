package com.ks.utility.archive.compress

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.tukaani.xz.LZMA2Options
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

    fun openXz(input: InputStream, decompressConcatenated: Boolean = true): XZCompressorInputStream =
        XZCompressorInputStream.builder()
            .setInputStream(input)
            .setDecompressConcatenated(decompressConcatenated)
            .get()

    fun openXzOutput(output: OutputStream, preset: Int): XZCompressorOutputStream =
        XZCompressorOutputStream.builder()
            .setOutputStream(output)
            .setLzma2Options(LZMA2Options(preset))
            .get()
}
