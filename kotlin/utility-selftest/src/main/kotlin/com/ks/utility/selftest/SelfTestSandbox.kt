package com.ks.utility.selftest

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitor
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * A random temporary folder a self-test works in, so it never touches user data (D61 section 4).
 * [resolve] gives a path inside it and refuses anything outside, also through a symbolic link;
 * [close] deletes it all, never following a link, and throws [IOException] when something stayed.
 */
class SelfTestSandbox private constructor(
    /** The real path of the folder. */
    val root: Path,
) : AutoCloseable {

    /** [name] relative to the folder (`a/b.txt`); [IllegalArgumentException] when it leaves the folder. */
    fun resolve(name: String): Path {
        val path = try {
            require(name.isNotEmpty() && '\u0000' !in name) { "empty or invalid sandbox name" }
            root.resolve(name).normalize()
        } catch (e: java.nio.file.InvalidPathException) {
            throw IllegalArgumentException("invalid sandbox name: ${e.message}")
        }
        require(path != root && path.startsWith(root)) { "outside the sandbox: $name" }
        // The nearest part that exists, with links followed, must still be inside (a dangling link is refused).
        var existing: Path = path
        while (!Files.exists(existing, NOFOLLOW_LINKS)) existing = existing.parent
        val real = try { existing.toRealPath() } catch (e: IOException) { throw IllegalArgumentException("unusable sandbox path: $name") }
        require(real.startsWith(root)) { "outside the sandbox (a link): $name" }
        return path
    }

    override fun close() {
        if (!Files.exists(root, NOFOLLOW_LINKS)) return
        val failures = mutableListOf<String>()
        val visitor: FileVisitor<Path> = object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes) = remove(file)
            override fun postVisitDirectory(dir: Path, exc: IOException?) = remove(dir)
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                failures += "$file: ${exc.message}"
                return FileVisitResult.CONTINUE
            }
            private fun remove(path: Path): FileVisitResult {
                try { Files.delete(path) } catch (e: IOException) { failures += "$path: ${e.message}" }
                return FileVisitResult.CONTINUE
            }
        }
        Files.walkFileTree(root, visitor) // no FOLLOW_LINKS: a link is deleted, never entered
        if (failures.isNotEmpty() || Files.exists(root, NOFOLLOW_LINKS)) throw IOException("self-test cleanup left ${failures.size} item(s) in $root: ${failures.take(3)}")
    }

    companion object {
        /** A new folder with a random name under [parent] (the system's temporary folder by default). */
        fun create(prefix: String = "ks-selftest-", parent: Path? = null): SelfTestSandbox {
            val dir = if (parent == null) Files.createTempDirectory(prefix) else Files.createTempDirectory(parent, prefix)
            return SelfTestSandbox(dir.toRealPath())
        }
    }
}
