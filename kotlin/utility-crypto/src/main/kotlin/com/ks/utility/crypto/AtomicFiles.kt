package com.ks.utility.crypto

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.CopyOption
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/** The key of data that is still there cannot be found. The data is unchanged, and no new key was made. */
class KeyMissingException(message: String) : IOException(message)

/**
 * True only when there is certainly nothing at [path]. Throws [IOException] when that cannot be told (no
 * permission, a folder that cannot be read), unlike `Files.exists`, which answers "no" to an error.
 */
@Throws(IOException::class)
fun isMissing(path: Path): Boolean = try {
    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    false
} catch (_: NoSuchFileException) {
    true
}

/** Writes [target] as a whole, in place of an earlier one: a stop at any point leaves the old file or the new one. */
@Throws(IOException::class)
fun writeAtomically(target: Path, bytes: ByteArray): Unit =
    write(target, bytes, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)

/** Writes a new [target] as a whole. Throws [FileAlreadyExistsException], and changes nothing, when there is one. */
@Throws(IOException::class)
fun createAtomically(target: Path, bytes: ByteArray): Unit = write(target, bytes)

private fun write(target: Path, bytes: ByteArray, vararg options: CopyOption) {
    val parent = target.toAbsolutePath().parent
    Files.createDirectories(parent)
    val temp = Files.createTempFile(parent, ".write-", ".tmp")
    try {
        FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
            val rest = ByteBuffer.wrap(bytes)
            while (rest.hasRemaining()) channel.write(rest)
            // On the disk before it gets its name, so a power cut cannot leave an empty file under it.
            channel.force(true)
        }
        // Without REPLACE_EXISTING the move is refused when the target exists. In one folder it is a rename.
        Files.move(temp, target, *options)
    } finally {
        Files.deleteIfExists(temp)
    }
}
