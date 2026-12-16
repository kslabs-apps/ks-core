package com.ks.utility.archive

import com.ks.utility.archive.zip.ZipSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.jupiter.api.io.TempDir
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ZipEdgeCasesAndPoliciesTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun zipCp437AndInfoZipUnicodePathExtraField() = runTest {
        // Legacy CP437 entry: 0x82 = 'é', 0x81 = 'ü', plus a second entry carrying Info-ZIP 0x7075 UTF-8 override
        val cp437Bytes = byteArrayOf('c'.code.toByte(), 'a'.code.toByte(), 'f'.code.toByte(), 0x82.toByte(), '.'.code.toByte(), 't'.code.toByte(), 'x'.code.toByte(), 't'.code.toByte())
        val fallbackAscii = "hindi_fallback.txt".toByteArray(Charsets.US_ASCII)
        val unicodePath = "नमस्ते.txt".toByteArray(Charsets.UTF_8)
        val crcFallback = CRC32().apply { update(fallbackAscii) }.value
        val extra7075 = ZipSpec.leBuffer(4 + 5 + unicodePath.size).apply {
            ZipSpec.putU16(this, ZipSpec.EXTRA_INFOZIP_UNICODE_PATH)
            ZipSpec.putU16(this, 5 + unicodePath.size)
            put(1.toByte())
            ZipSpec.putU32(this, crcFallback)
            put(unicodePath)
        }.array()

        val payload = "content".toByteArray(Charsets.UTF_8)
        val crcData = CRC32().apply { update(payload) }.value

        val out = ByteArrayOutputStream()
        fun writeEntry(nameBytes: ByteArray, extra: ByteArray, offset: Long): ByteArray {
            val lfh = ZipSpec.leBuffer(30).apply {
                putInt(ZipSpec.SIG_LOCAL_FILE_HEADER)
                ZipSpec.putU16(this, 20)
                ZipSpec.putU16(this, 0) // NO UTF-8 flag!
                ZipSpec.putU16(this, ZipSpec.METHOD_STORE)
                ZipSpec.putU16(this, 0)
                ZipSpec.putU16(this, (1 shl 5) or 1)
                ZipSpec.putU32(this, crcData)
                ZipSpec.putU32(this, payload.size.toLong())
                ZipSpec.putU32(this, payload.size.toLong())
                ZipSpec.putU16(this, nameBytes.size)
                ZipSpec.putU16(this, extra.size)
            }.array()
            out.write(lfh)
            out.write(nameBytes)
            out.write(extra)
            out.write(payload)

            val cd = ZipSpec.leBuffer(46).apply {
                putInt(ZipSpec.SIG_CENTRAL_DIRECTORY)
                ZipSpec.putU16(this, 20)
                ZipSpec.putU16(this, 20)
                ZipSpec.putU16(this, 0)
                ZipSpec.putU16(this, ZipSpec.METHOD_STORE)
                ZipSpec.putU16(this, 0)
                ZipSpec.putU16(this, (1 shl 5) or 1)
                ZipSpec.putU32(this, crcData)
                ZipSpec.putU32(this, payload.size.toLong())
                ZipSpec.putU32(this, payload.size.toLong())
                ZipSpec.putU16(this, nameBytes.size)
                ZipSpec.putU16(this, extra.size)
                ZipSpec.putU16(this, 0)
                ZipSpec.putU16(this, 0)
                ZipSpec.putU16(this, 0)
                ZipSpec.putU32(this, 0)
                ZipSpec.putU32(this, offset)
            }.array()
            val cdOut = ByteArrayOutputStream()
            cdOut.write(cd)
            cdOut.write(nameBytes)
            cdOut.write(extra)
            return cdOut.toByteArray()
        }

        val cd1 = writeEntry(cp437Bytes, ByteArray(0), 0L)
        val offset2 = out.size().toLong()
        val cd2 = writeEntry(fallbackAscii, extra7075, offset2)
        val cdOffset = out.size().toLong()
        out.write(cd1)
        out.write(cd2)
        val cdSize = out.size().toLong() - cdOffset
        out.write(
            ZipSpec.leBuffer(22).apply {
                putInt(ZipSpec.SIG_EOCD)
                ZipSpec.putU16(this, 0)
                ZipSpec.putU16(this, 0)
                ZipSpec.putU16(this, 2)
                ZipSpec.putU16(this, 2)
                ZipSpec.putU32(this, cdSize)
                ZipSpec.putU32(this, cdOffset)
                ZipSpec.putU16(this, 0)
            }.array(),
        )

        val dest = tempDir.resolve("cp437_out")
        val res = ArchiveEngine.extract(ArchiveSource.Bytes(out.toByteArray(), "cp437.zip"), dest)
        assertIs<ArchiveResult.Success<ExtractReport>>(res)
        assertTrue(Files.exists(dest.resolve("café.txt")))
        assertTrue(Files.exists(dest.resolve("नमस्ते.txt")))
    }

    @Test
    fun rareZipCodecsBZip2AndLzmaExtractCleanly() = runTest {
        fun buildSingleMethodZip(name: String, method: Int, flags: Int, payload: ByteArray, uncompressedSize: Long, crc: Long): ByteArray {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val zipOut = ByteArrayOutputStream()
            zipOut.write(
                ZipSpec.leBuffer(30).apply {
                    putInt(ZipSpec.SIG_LOCAL_FILE_HEADER)
                    ZipSpec.putU16(this, 63)
                    ZipSpec.putU16(this, flags)
                    ZipSpec.putU16(this, method)
                    ZipSpec.putU16(this, 0)
                    ZipSpec.putU16(this, (1 shl 5) or 1)
                    ZipSpec.putU32(this, crc)
                    ZipSpec.putU32(this, payload.size.toLong())
                    ZipSpec.putU32(this, uncompressedSize)
                    ZipSpec.putU16(this, nameBytes.size)
                    ZipSpec.putU16(this, 0)
                }.array(),
            )
            zipOut.write(nameBytes)
            zipOut.write(payload)
            val cdOff = zipOut.size().toLong()
            zipOut.write(
                ZipSpec.leBuffer(46).apply {
                    putInt(ZipSpec.SIG_CENTRAL_DIRECTORY)
                    ZipSpec.putU16(this, 63)
                    ZipSpec.putU16(this, 63)
                    ZipSpec.putU16(this, flags)
                    ZipSpec.putU16(this, method)
                    ZipSpec.putU16(this, 0)
                    ZipSpec.putU16(this, (1 shl 5) or 1)
                    ZipSpec.putU32(this, crc)
                    ZipSpec.putU32(this, payload.size.toLong())
                    ZipSpec.putU32(this, uncompressedSize)
                    ZipSpec.putU16(this, nameBytes.size)
                    ZipSpec.putU16(this, 0)
                    ZipSpec.putU16(this, 0)
                    ZipSpec.putU16(this, 0)
                    ZipSpec.putU16(this, 0)
                    ZipSpec.putU32(this, 0)
                    ZipSpec.putU32(this, 0)
                }.array(),
            )
            zipOut.write(nameBytes)
            val cdSize = zipOut.size().toLong() - cdOff
            zipOut.write(
                ZipSpec.leBuffer(22).apply {
                    putInt(ZipSpec.SIG_EOCD)
                    ZipSpec.putU16(this, 0)
                    ZipSpec.putU16(this, 0)
                    ZipSpec.putU16(this, 1)
                    ZipSpec.putU16(this, 1)
                    ZipSpec.putU32(this, cdSize)
                    ZipSpec.putU32(this, cdOff)
                    ZipSpec.putU16(this, 0)
                }.array(),
            )
            return zipOut.toByteArray()
        }

        val bzip2Payload = "Rare ZIP BZip2 codec payload! ".repeat(50).toByteArray(Charsets.UTF_8)
        val bzip2Compressed = ByteArrayOutputStream().use { baos ->
            BZip2CompressorOutputStream(baos).use { it.write(bzip2Payload) }
            baos.toByteArray()
        }
        val bzCrc = CRC32().apply { update(bzip2Payload) }.value
        val bzip2ZipBytes = buildSingleMethodZip(
            name = "bzip2.txt",
            method = ZipSpec.METHOD_BZIP2,
            flags = ZipSpec.FLAG_UTF8,
            payload = bzip2Compressed,
            uncompressedSize = bzip2Payload.size.toLong(),
            crc = bzCrc,
        )
        val bzOut = tempDir.resolve("bz_zip_out")
        val bzRes = ArchiveEngine.extract(ArchiveSource.Bytes(bzip2ZipBytes, "bzip2.zip"), bzOut)
        assertIs<ArchiveResult.Success<ExtractReport>>(bzRes, "bzip2 failed: $bzRes")
        assertContentEquals(bzip2Payload, Files.readAllBytes(bzOut.resolve("bzip2.txt")))

        // ZIP method-14 (LZMA): 4-byte [verMaj, verMin, propSize=5] + 5-byte [props, dictSizeLE] + raw LZMA stream
        val lzmaPayload = "Rare ZIP LZMA method 14 payload! ".repeat(50).toByteArray(Charsets.UTF_8)
        val rawLzma = ByteArrayOutputStream().use { baos ->
            val lzmaOpts = LZMA2Options(1)
            val bodyOut = ByteArrayOutputStream()
            val lzmaOut = LZMAOutputStream(bodyOut, lzmaOpts, true)
            lzmaOut.write(lzmaPayload)
            lzmaOut.finish()
            val propHdr = ZipSpec.leBuffer(9).apply {
                put(9.toByte())
                put(20.toByte())
                ZipSpec.putU16(this, 5)
                put(lzmaOut.props.toByte())
                putInt(lzmaOpts.dictSize)
            }.array()
            baos.write(propHdr)
            baos.write(bodyOut.toByteArray())
            baos.toByteArray()
        }
        val crc = CRC32().apply { update(lzmaPayload) }.value
        val lzmaZipBytes = buildSingleMethodZip(
            name = "lzma.txt",
            method = ZipSpec.METHOD_LZMA,
            flags = ZipSpec.FLAG_UTF8 or ZipSpec.FLAG_LZMA_EOS,
            payload = rawLzma,
            uncompressedSize = lzmaPayload.size.toLong(),
            crc = crc,
        )
        val lzOut = tempDir.resolve("lzma_out")
        val lzRes = ArchiveEngine.extract(ArchiveSource.Bytes(lzmaZipBytes, "lzma.zip"), lzOut)
        assertIs<ArchiveResult.Success<ExtractReport>>(lzRes, "lzma failed: $lzRes")
        assertContentEquals(lzmaPayload, Files.readAllBytes(lzOut.resolve("lzma.txt")))
    }

    @Test
    fun conflictPromptAndFailAndSecurityPoliciesAndCapabilities() = runTest {
        val f = Files.writeString(tempDir.resolve("item.txt"), "new-content")
        val zipPath = tempDir.resolve("conflict.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(zipPath, listOf(CreateInput(f)), CreateOptions(ArchiveFormat.ZIP)),
        )

        val dest = Files.createDirectories(tempDir.resolve("conflict_dest"))
        Files.writeString(dest.resolve("item.txt"), "old-content")

        // ConflictPolicy.FAIL
        val failRes = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(conflictPolicy = ConflictPolicy.FAIL),
        )
        assertIs<ArchiveResult.Failure>(failRes)
        assertIs<ArchiveError.TargetExists>(failRes.error)

        // ConflictPolicy.PROMPT -> CANCEL
        val promptCancel = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(
                conflictPolicy = ConflictPolicy.PROMPT,
                conflictHandler = ConflictHandler { _, _ -> ConflictDecision.CANCEL },
            ),
        )
        assertIs<ArchiveResult.Failure>(promptCancel)
        assertEquals(ArchiveError.Cancelled, promptCancel.error)

        // ConflictPolicy.PROMPT -> AUTO_RENAME
        val promptRename = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            dest,
            ExtractOptions(
                conflictPolicy = ConflictPolicy.PROMPT,
                conflictHandler = ConflictHandler { _, _ -> ConflictDecision.AUTO_RENAME },
            ),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(promptRename)
        assertEquals("old-content", Files.readString(dest.resolve("item.txt")))
        assertEquals("new-content", Files.readString(dest.resolve("item (1).txt")))

        // EntryLimitExceeded
        val entryLimitRes = ArchiveEngine.extract(
            ArchiveSource.File(zipPath),
            tempDir.resolve("entry_limit"),
            ExtractOptions(security = SecurityOptions(maxEntries = 0)),
        )
        assertIs<ArchiveResult.Failure>(entryLimitRes)
        assertIs<ArchiveError.EntryLimitExceeded>(entryLimitRes.error)

        // Capabilities matrix
        val caps = ArchiveEngine.capabilities()
        assertTrue(caps.formats[ArchiveFormat.ZIP]!!.canCreate)
        assertTrue(caps.formats[ArchiveFormat.SEVEN_Z]!!.supportsEncryption)
        assertTrue(caps.formats[ArchiveFormat.RAR]!!.canExtract)
        assertFalse(caps.formats[ArchiveFormat.RAR]!!.canCreate)

        // Coroutine Job cancellation
        val big = Files.write(tempDir.resolve("job_big.bin"), ByteArray(512 * 1024))
        val bigZip = tempDir.resolve("job_cancel.zip")
        assertIs<ArchiveResult.Success<CreateReport>>(
            ArchiveEngine.create(bigZip, listOf(CreateInput(big)), CreateOptions(ArchiveFormat.ZIP, CompressionLevel.STORE)),
        )
        val jobOut = Files.createDirectories(tempDir.resolve("job_out"))
        var resultOrNull: ArchiveResult<ExtractReport>? = null
        val job = launch {
            resultOrNull = try {
                ArchiveEngine.extract(
                    ArchiveSource.File(bigZip),
                    jobOut,
                    ExtractOptions(
                        progressListener = ProgressListener {
                            throw CancellationException("caller job cancelled")
                        },
                    ),
                )
            } catch (_: CancellationException) {
                ArchiveResult.Failure(ArchiveError.Cancelled)
            }
        }
        job.join()
        assertTrue(resultOrNull is ArchiveResult.Failure)
        Files.walk(jobOut).use { s ->
            assertTrue(s.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }
    }
}
