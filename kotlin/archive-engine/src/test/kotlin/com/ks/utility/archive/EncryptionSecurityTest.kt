package com.ks.utility.archive

import com.ks.utility.archive.zip.WinZipAes
import com.ks.utility.archive.zip.ZipSpec
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EncryptionSecurityTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun winZipAes256ZipRoundTripAndAuthFailures() = runTest {
        val srcDir = Files.createDirectories(tempDir.resolve("secret_src"))
        val secretText = "Top secret payload for WinZip AES-256 verification! ".repeat(50)
        Files.writeString(srcDir.resolve("secret.txt"), secretText)
        Files.write(srcDir.resolve("empty.txt"), ByteArray(0))

        val archive = tempDir.resolve("encrypted.zip")
        val password = "S3cur3-P@ssword-हिंदी".toCharArray()
        val created = ArchiveEngine.create(
            archive,
            listOf(CreateInput(srcDir)),
            CreateOptions(
                format = ArchiveFormat.ZIP,
                compressionLevel = CompressionLevel.NORMAL,
                encryption = CreateEncryption.WinZipAes256(password),
            ),
        )
        assertIs<ArchiveResult.Success<CreateReport>>(created)

        val listing = ArchiveEngine.list(ArchiveSource.File(archive))
        assertIs<ArchiveResult.Success<ArchiveListing>>(listing)
        assertTrue(listing.value.hasEncryptedEntries)
        assertEquals(
            EncryptionMethod.WINZIP_AES_256,
            listing.value.entries.first { !it.isDirectory }.encryptionMethod,
        )

        // 1. Missing password fails cleanly
        val noPw = ArchiveEngine.extract(ArchiveSource.File(archive), tempDir.resolve("out_nopw"))
        assertIs<ArchiveResult.Failure>(noPw)
        assertIs<ArchiveError.PasswordRequired>(noPw.error)

        // 2. Wrong password fails cleanly without leaving files
        val wrongOut = tempDir.resolve("out_wrong")
        val wrongPw = ArchiveEngine.extract(
            ArchiveSource.File(archive),
            wrongOut,
            ExtractOptions(password = "wrong-pass".toCharArray()),
        )
        assertIs<ArchiveResult.Failure>(wrongPw)
        assertIs<ArchiveError.WrongPassword>(wrongPw.error)
        assertFalse(Files.exists(wrongOut.resolve("secret_src/secret.txt")))

        // 3. Tampered ciphertext / HMAC-SHA1 triggers AuthenticationFailed and leaves ZERO output
        val raw = Files.readAllBytes(archive)
        // Find secret.txt's local header (first local file header), flip a byte near the end of its encrypted stream
        // before central directory PK\x01\x02
        val cdPos = findSignature(raw, 0x02014B50)
        assertTrue(cdPos > 40)
        val tampered = raw.copyOf()
        // Flip last byte of the last entry's 10-byte HMAC auth tag (right before central directory)
        tampered[cdPos - 1] = (tampered[cdPos - 1].toInt() xor 0xFF).toByte()
        val tamperedZip = tempDir.resolve("tampered.zip")
        Files.write(tamperedZip, tampered)

        val tamperedOut = tempDir.resolve("out_tampered")
        val tamperedRes = ArchiveEngine.extract(
            ArchiveSource.File(tamperedZip),
            tamperedOut,
            ExtractOptions(password = password),
        )
        assertIs<ArchiveResult.Failure>(tamperedRes)
        assertIs<ArchiveError.AuthenticationFailed>(tamperedRes.error)
        assertFalse(Files.exists(tamperedOut.resolve("secret_src/secret.txt")))
        Files.walk(tamperedOut).use { stream ->
            assertTrue(stream.noneMatch { it.fileName.toString().endsWith(".tmp") })
        }

        // 4. Correct password extracts & passes integrity test
        val okOut = tempDir.resolve("out_ok")
        val okRes = ArchiveEngine.extract(
            ArchiveSource.File(archive),
            okOut,
            ExtractOptions(password = password),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(okRes)
        assertEquals(secretText, Files.readString(okOut.resolve("secret_src/secret.txt")))
        assertContentEquals(ByteArray(0), Files.readAllBytes(okOut.resolve("secret_src/empty.txt")))

        val testOk = ArchiveEngine.test(ArchiveSource.File(archive), password = password)
        assertIs<ArchiveResult.Success<TestReport>>(testOk)
    }

    @Test
    fun winZipAes128AndAes192Ae1DecryptAndVerify() = runTest {
        val plaintext = "WinZip AE-1 AES-128 & AES-192 payload".toByteArray(Charsets.UTF_8)
        val password = "ae1-password".toCharArray()

        for (strength in listOf(WinZipAes.Strength.AES_128, WinZipAes.Strength.AES_192)) {
            val zipBytes = buildSingleEntryWinZipAe1Zip(
                fileName = "data_${strength.name}.txt",
                plaintext = plaintext,
                password = password,
                strength = strength,
            )
            val source = ArchiveSource.Bytes(zipBytes, "test_${strength.name}.zip")
            val outDir = tempDir.resolve("out_${strength.name}")
            val res = ArchiveEngine.extract(source, outDir, ExtractOptions(password = password))
            assertIs<ArchiveResult.Success<ExtractReport>>(res, "failed for $strength")
            assertContentEquals(plaintext, Files.readAllBytes(outDir.resolve("data_${strength.name}.txt")))
        }
    }

    @Test
    fun zipCryptoDecryptWrongAndRightPassword() = runTest {
        val plaintext = "Traditional PKWARE ZipCrypto message! ".repeat(10).toByteArray(Charsets.UTF_8)
        val password = "legacy-zip-pw".toCharArray()
        val zipBytes = buildSingleEntryZipCryptoZip("legacy.txt", plaintext, password)
        val source = ArchiveSource.Bytes(zipBytes, "legacy.zip")

        val listing = ArchiveEngine.list(source)
        assertIs<ArchiveResult.Success<ArchiveListing>>(listing)
        assertEquals(EncryptionMethod.ZIP_CRYPTO, listing.value.entries.single().encryptionMethod)

        val noPw = ArchiveEngine.extract(source, tempDir.resolve("zc_nopw"))
        assertIs<ArchiveResult.Failure>(noPw)
        assertIs<ArchiveError.PasswordRequired>(noPw.error)

        val wrong = ArchiveEngine.extract(
            source,
            tempDir.resolve("zc_wrong"),
            ExtractOptions(password = "nope".toCharArray()),
        )
        assertIs<ArchiveResult.Failure>(wrong)
        assertIs<ArchiveError.WrongPassword>(wrong.error)

        val okOut = tempDir.resolve("zc_ok")
        val ok = ArchiveEngine.extract(source, okOut, ExtractOptions(password = password))
        assertIs<ArchiveResult.Success<ExtractReport>>(ok)
        assertContentEquals(plaintext, Files.readAllBytes(okOut.resolve("legacy.txt")))

        // Simulate 1-in-256 ZipCrypto check-byte false positive on a wrong password:
        // header byte 11 decrypts to expected check byte, yet payload CRC fails -> must report WrongPassword
        // and leave NO output file on disk.
        val spoofOut = tempDir.resolve("zc_spoof")
        val spoofZip = buildZipCryptoWithSpoofedCheckByte("spoof.txt", plaintext, "wrong-pw-collision".toCharArray())
        val spoofRes = ArchiveEngine.extract(
            ArchiveSource.Bytes(spoofZip, "spoof.zip"),
            spoofOut,
            ExtractOptions(password = "wrong-pw-collision".toCharArray()),
        )
        assertIs<ArchiveResult.Failure>(spoofRes)
        assertIs<ArchiveError.WrongPassword>(spoofRes.error)
        assertFalse(Files.exists(spoofOut.resolve("spoof.txt")))
    }

    @Test
    fun encrypted7zRoundTripAndWrongPassword() = runTest {
        val src = Files.createDirectories(tempDir.resolve("sz_secret"))
        Files.writeString(src.resolve("key.txt"), "7z AES-256 confidential contents")

        val archive = tempDir.resolve("secret.7z")
        val pw = "7zip-password-123".toCharArray()
        val created = ArchiveEngine.create(
            archive,
            listOf(CreateInput(src)),
            CreateOptions(
                format = ArchiveFormat.SEVEN_Z,
                compressionLevel = CompressionLevel.NORMAL,
                encryption = CreateEncryption.SevenZipAes256(pw),
            ),
        )
        assertIs<ArchiveResult.Success<CreateReport>>(created)

        // The header is encrypted by default (issue: KU-044), so listing needs the password too.
        val listing = ArchiveEngine.list(ArchiveSource.File(archive), password = pw)
        assertIs<ArchiveResult.Success<ArchiveListing>>(listing)
        assertTrue(listing.value.isHeaderEncrypted)
        assertTrue(listing.value.hasEncryptedEntries)
        assertEquals(EncryptionMethod.SEVEN_Z_AES_256, listing.value.entries.first { !it.isDirectory }.encryptionMethod)

        val noPw = ArchiveEngine.extract(ArchiveSource.File(archive), tempDir.resolve("sz_nopw"))
        assertIs<ArchiveResult.Failure>(noPw)
        assertIs<ArchiveError.PasswordRequired>(noPw.error)

        val wrongOut = tempDir.resolve("sz_wrong")
        val wrong = ArchiveEngine.extract(
            ArchiveSource.File(archive),
            wrongOut,
            ExtractOptions(password = "bad-password".toCharArray()),
        )
        assertIs<ArchiveResult.Failure>(wrong)
        assertIs<ArchiveError.WrongPassword>(wrong.error)
        assertFalse(Files.exists(wrongOut.resolve("sz_secret/key.txt")))

        val okOut = tempDir.resolve("sz_ok")
        val ok = ArchiveEngine.extract(
            ArchiveSource.File(archive),
            okOut,
            ExtractOptions(password = pw),
        )
        assertIs<ArchiveResult.Success<ExtractReport>>(ok)
        assertEquals("7z AES-256 confidential contents", Files.readString(okOut.resolve("sz_secret/key.txt")))
        assertIs<ArchiveResult.Success<TestReport>>(ArchiveEngine.test(ArchiveSource.File(archive), password = pw))
    }

    private fun findSignature(data: ByteArray, sig: Int): Int {
        val b0 = (sig and 0xFF).toByte()
        val b1 = ((sig ushr 8) and 0xFF).toByte()
        val b2 = ((sig ushr 16) and 0xFF).toByte()
        val b3 = ((sig ushr 24) and 0xFF).toByte()
        for (i in 0..data.size - 4) {
            if (data[i] == b0 && data[i + 1] == b1 && data[i + 2] == b2 && data[i + 3] == b3) return i
        }
        return -1
    }

    private fun buildSingleEntryWinZipAe1Zip(
        fileName: String,
        plaintext: ByteArray,
        password: CharArray,
        strength: WinZipAes.Strength,
    ): ByteArray {
        val crc = CRC32().apply { update(plaintext) }.value
        val salt = ByteArray(strength.saltBytes) { (it + 17).toByte() }
        val keys = WinZipAes.deriveKeys(password, salt, strength)
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.aesKey, "AES"))
        }
        val hmac = Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(keys.hmacKey, "HmacSHA1"))
        }
        val counter = ByteArray(16)
        val ks = ByteArray(16)
        var ksPos = 16
        val ciphertext = ByteArray(plaintext.size)
        for (i in plaintext.indices) {
            if (ksPos >= 16) {
                WinZipAes.incrementLittleEndianCounter(counter)
                ecb.update(counter, 0, 16, ks, 0)
                ksPos = 0
            }
            ciphertext[i] = ((plaintext[i].toInt() and 0xFF) xor (ks[ksPos++].toInt() and 0xFF)).toByte()
        }
        hmac.update(ciphertext)
        val authTag = hmac.doFinal().copyOf(10)

        val payload = ByteArrayOutputStream().apply {
            write(salt)
            write(keys.pwVerify)
            write(ciphertext)
            write(authTag)
        }.toByteArray()
        keys.wipe()

        val aesExtra = ZipSpec.leBuffer(11).apply {
            ZipSpec.putU16(this, ZipSpec.EXTRA_WINZIP_AES)
            ZipSpec.putU16(this, 7)
            ZipSpec.putU16(this, ZipSpec.WINZIP_AE1)
            ZipSpec.putU16(this, ZipSpec.WINZIP_AES_VENDOR_ID)
            put(strength.code.toByte())
            ZipSpec.putU16(this, ZipSpec.METHOD_STORE)
        }.array()

        return assembleRawZip(
            fileName = fileName,
            flags = ZipSpec.FLAG_UTF8 or ZipSpec.FLAG_ENCRYPTED,
            method = ZipSpec.METHOD_WINZIP_AES,
            crc32 = crc,
            compressedPayload = payload,
            uncompressedSize = plaintext.size.toLong(),
            extra = aesExtra,
        )
    }

    private fun buildSingleEntryZipCryptoZip(
        fileName: String,
        plaintext: ByteArray,
        password: CharArray,
    ): ByteArray = buildZipCryptoHelper(fileName, plaintext, password, tamperPayload = false)

    private fun buildZipCryptoWithSpoofedCheckByte(
        fileName: String,
        plaintext: ByteArray,
        password: CharArray,
    ): ByteArray = buildZipCryptoHelper(fileName, plaintext, password, tamperPayload = true)

    private fun buildZipCryptoHelper(
        fileName: String,
        plaintext: ByteArray,
        password: CharArray,
        tamperPayload: Boolean,
    ): ByteArray {
        val crc = CRC32().apply { update(plaintext) }.value
        val crcTable = IntArray(256) { index ->
            var c = index
            repeat(8) { c = if ((c and 1) != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
            c
        }
        var k0 = 0x12345678
        var k1 = 0x23456789
        var k2 = 0x34567890
        fun step(plainByte: Int) {
            k0 = (k0 ushr 8) xor crcTable[(k0 xor plainByte) and 0xFF]
            k1 = (k1 + (k0 and 0xFF)) * 134775813 + 1
            k2 = (k2 ushr 8) xor crcTable[(k2 xor ((k1 ushr 24) and 0xFF)) and 0xFF]
        }
        fun keyByte(): Int {
            val t = (k2 and 0xFFFF) or 2
            return ((t * (t xor 1)) ushr 8) and 0xFF
        }
        for (b in String(password).toByteArray(Charsets.UTF_8)) {
            step(b.toInt() and 0xFF)
        }
        val header = ByteArray(12) { i ->
            if (i < 11) (i * 7 + 3).toByte() else ((crc ushr 24) and 0xFF).toByte()
        }
        val out = ByteArray(12 + plaintext.size)
        for (i in 0 until 12) {
            val p = header[i].toInt() and 0xFF
            out[i] = (p xor keyByte()).toByte()
            step(p)
        }
        for (i in plaintext.indices) {
            val rawByte = if (tamperPayload && i == 0) (plaintext[i].toInt() xor 0xFF) else plaintext[i].toInt()
            val p = rawByte and 0xFF
            out[12 + i] = (p xor keyByte()).toByte()
            step(p)
        }
        return assembleRawZip(
            fileName = fileName,
            flags = ZipSpec.FLAG_UTF8 or ZipSpec.FLAG_ENCRYPTED,
            method = ZipSpec.METHOD_STORE,
            crc32 = crc,
            compressedPayload = out,
            uncompressedSize = plaintext.size.toLong(),
            extra = ByteArray(0),
        )
    }

    private fun assembleRawZip(
        fileName: String,
        flags: Int,
        method: Int,
        crc32: Long,
        compressedPayload: ByteArray,
        uncompressedSize: Long,
        extra: ByteArray,
    ): ByteArray {
        val nameBytes = fileName.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        val lfh = ZipSpec.leBuffer(30).apply {
            putInt(ZipSpec.SIG_LOCAL_FILE_HEADER)
            ZipSpec.putU16(this, 20)
            ZipSpec.putU16(this, flags)
            ZipSpec.putU16(this, method)
            ZipSpec.putU16(this, 0)
            ZipSpec.putU16(this, (1 shl 5) or 1)
            ZipSpec.putU32(this, crc32)
            ZipSpec.putU32(this, compressedPayload.size.toLong())
            ZipSpec.putU32(this, uncompressedSize)
            ZipSpec.putU16(this, nameBytes.size)
            ZipSpec.putU16(this, extra.size)
        }.array()
        out.write(lfh)
        out.write(nameBytes)
        out.write(extra)
        out.write(compressedPayload)

        val cdOffset = out.size().toLong()
        val cd = ZipSpec.leBuffer(46).apply {
            putInt(ZipSpec.SIG_CENTRAL_DIRECTORY)
            ZipSpec.putU16(this, (3 shl 8) or 20)
            ZipSpec.putU16(this, 20)
            ZipSpec.putU16(this, flags)
            ZipSpec.putU16(this, method)
            ZipSpec.putU16(this, 0)
            ZipSpec.putU16(this, (1 shl 5) or 1)
            ZipSpec.putU32(this, crc32)
            ZipSpec.putU32(this, compressedPayload.size.toLong())
            ZipSpec.putU32(this, uncompressedSize)
            ZipSpec.putU16(this, nameBytes.size)
            ZipSpec.putU16(this, extra.size)
            ZipSpec.putU16(this, 0)
            ZipSpec.putU16(this, 0)
            ZipSpec.putU16(this, 0)
            ZipSpec.putU32(this, 0)
            ZipSpec.putU32(this, 0)
        }.array()
        out.write(cd)
        out.write(nameBytes)
        out.write(extra)
        val cdSize = out.size() - cdOffset

        val eocd = ZipSpec.leBuffer(22).apply {
            putInt(ZipSpec.SIG_EOCD)
            ZipSpec.putU16(this, 0)
            ZipSpec.putU16(this, 0)
            ZipSpec.putU16(this, 1)
            ZipSpec.putU16(this, 1)
            ZipSpec.putU32(this, cdSize)
            ZipSpec.putU32(this, cdOffset)
            ZipSpec.putU16(this, 0)
        }.array()
        out.write(eocd)
        return out.toByteArray()
    }
}
