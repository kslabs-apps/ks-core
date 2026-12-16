package com.ks.utility.selftest

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SelfTestSandboxTest {
    private fun link(link: Path, target: Path): Boolean = try { Files.createSymbolicLink(link, target); true } catch (_: Exception) { false }

    @Test fun makesARandomFolderAndResolvesNamesInsideIt() {
        SelfTestSandbox.create().use { a ->
            SelfTestSandbox.create().use { b ->
                assertTrue(Files.isDirectory(a.root)); assertTrue(a.root != b.root)
                assertEquals(a.root.resolve("x/y.txt"), a.resolve("x/y.txt"))
                assertEquals(a.root.resolve("y"), a.resolve("x/../y"))
            }
        }
    }

    @Test fun refusesNamesThatLeave() {
        SelfTestSandbox.create().use { s ->
            for (bad in listOf("", ".", "..", "../x", "a/../../x", "/etc/passwd", "a\u0000b")) assertFailsWith<IllegalArgumentException>(bad) { s.resolve(bad) }
        }
    }

    @Test fun refusesALinkThatLeavesAndAFileBehindIt() {
        val outside = Files.createTempDirectory("ks-st-outside")
        try {
            SelfTestSandbox.create().use { s ->
                if (!link(s.root.resolve("out"), outside)) return
                assertFailsWith<IllegalArgumentException> { s.resolve("out") }
                assertFailsWith<IllegalArgumentException> { s.resolve("out/new.txt") }
                assertFailsWith<IllegalArgumentException> { s.resolve("out/deeper/new.txt") }
                assertTrue(link(s.root.resolve("dangling"), outside.resolve("missing")))
                assertFailsWith<IllegalArgumentException> { s.resolve("dangling") }
                Files.createDirectory(s.root.resolve("in")); assertTrue(link(s.root.resolve("ok"), s.root.resolve("in")))
                s.resolve("ok/file.txt")
            }
        } finally { outside.toFile().deleteRecursively() }
    }

    @Test fun cleanupDeletesEverythingAndNeverFollowsALink() {
        val outside = Files.createTempDirectory("ks-st-outside")
        val precious = Files.write(outside.resolve("keep.txt"), "keep".toByteArray())
        try {
            val s = SelfTestSandbox.create()
            Files.createDirectories(s.root.resolve("a/b")); Files.write(s.root.resolve("a/b/f.txt"), "x".toByteArray())
            val linked = link(s.root.resolve("a/out"), outside)
            s.close()
            assertFalse(Files.exists(s.root))
            assertTrue(Files.exists(precious), "the target of a link is untouched (links made: $linked)")
            s.close() // twice is fine
        } finally { outside.toFile().deleteRecursively() }
    }

    @Test fun aFailedCleanupIsReported() {
        val s = SelfTestSandbox.create()
        val locked = Files.createDirectory(s.root.resolve("locked"))
        Files.write(locked.resolve("f"), "x".toByteArray())
        if (!locked.toFile().setWritable(false) || Files.isWritable(locked)) { locked.toFile().setWritable(true); s.close(); return } // running as root, or a system without it
        try {
            assertFailsWith<IOException> { s.close() }
        } finally {
            locked.toFile().setWritable(true)
            s.close()
        }
        assertFalse(Files.exists(s.root))
    }
}
