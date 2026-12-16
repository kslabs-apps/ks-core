package com.ks.utility.file.pdf

import com.ks.utility.file.FileResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Base64

/**
 * PDF through each OS's own renderer, no PDF library (specs/file-engine.md, "PDF").
 *
 * [desktop] picks the renderer of the running desktop OS: macOS CoreGraphics (a small helper
 * built with this module) or Windows.Data.Pdf (through the Windows PowerShell that ships with
 * Windows). Other desktops get a renderer whose [PdfRenderer.isAvailable] is false. Android uses
 * `android.graphics.pdf.PdfRenderer` behind the same [PdfRenderer] interface.
 */
object PdfEngine {
    private val desktopRenderer: PdfRenderer by lazy {
        when (val helper = desktopHelper()) {
            is PdfSessionHelper -> SessionPdfRenderer(helper)
            is PdfHelper -> ProcessPdfRenderer(helper)
            else -> ProcessPdfRenderer(UnavailablePdfHelper(helper.platform, helper.unavailableReason() ?: "No renderer"))
        }
    }

    /** The renderer for the running desktop OS. */
    fun desktop(): PdfRenderer = desktopRenderer

    /** Page 1 of [source], [widthPx] pixels wide, as PNG: a document thumbnail. */
    fun thumbnail(
        renderer: PdfRenderer,
        source: PdfSource,
        widthPx: Int = 256,
        limits: PdfLimits = PdfLimits(),
    ): FileResult<PdfPageImage> = when (val opened = renderer.open(source, limits)) {
        is FileResult.Failure -> opened
        is FileResult.Success -> opened.value.use { it.renderPage(0, widthPx) }
    }

    internal fun desktopHelper(
        osName: String = System.getProperty("os.name").orEmpty(),
        osArch: String = System.getProperty("os.arch").orEmpty(),
    ): PdfPlatform {
        val os = osName.lowercase()
        val arm64 = osArch.lowercase().let { it == "aarch64" || it == "arm64" }
        return when {
            os.contains("mac") || os.contains("darwin") -> MacPdfHelper(arm64)
            os.contains("win") -> WindowsPdfHelper()
            else -> UnavailablePdfHelper("$osName-$osArch", "No OS PDF renderer on $osName yet")
        }
    }
}

internal class UnavailablePdfHelper(override val platform: String, private val reason: String) : PdfHelper {
    override fun unavailableReason(): String = reason
    override fun command(mode: String, src: String, args: List<String>): Pair<List<String>, Map<String, String>> =
        error(reason)
}

/** macOS: `ks_pdf_mac`, built by the Gradle task `compilePdfHelper` and staged in the user's caches. */
internal class MacPdfHelper(private val arm64: Boolean) : PdfHelper {
    override val platform = "macos-coregraphics"

    private val executable: Result<Path> by lazy { runCatching { stage() } }

    override fun unavailableReason(): String? = when {
        !arm64 -> "macOS builds are Apple silicon only"
        else -> executable.exceptionOrNull()?.let { "macOS PDF helper unavailable: ${it.message}" }
    }

    override fun command(mode: String, src: String, args: List<String>): Pair<List<String>, Map<String, String>> =
        (listOf(executable.getOrThrow().toString(), mode, src) + args) to emptyMap()

    private fun stage(): Path {
        val resource = "/natives/macos-arm64/ks_pdf_mac"
        val bytes = PdfEngine::class.java.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: error("not bundled in this build (built on a Mac only)")
        val expected = PdfEngine::class.java.getResourceAsStream("$resource.sha256")
            ?.use { it.readBytes().toString(Charsets.US_ASCII).trim().lowercase() }
        val actual = sha256(bytes)
        check(expected == null || expected == actual) { "checksum mismatch" }
        val home = System.getProperty("user.home").orEmpty()
        check(home.isNotBlank()) { "no home folder" }
        val dir = Path.of(home, "Library", "Caches", "com.ks.utility.file", "pdf")
        Files.createDirectories(dir)
        val target = dir.resolve("${actual.take(16)}-ks_pdf_mac")
        if (Files.isRegularFile(target) && sha256(Files.readAllBytes(target)) == actual) return target
        val temp = Files.createTempFile(dir, ".ks_pdf_mac-", ".tmp")
        try {
            Files.write(temp, bytes)
            Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rwx------"))
            check(sha256(Files.readAllBytes(temp)) == actual) { "staged copy differs" }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
        return target
    }
}

/**
 * Windows: Windows.Data.Pdf through `powershell.exe` (Windows PowerShell 5.1, in every Windows 10
 * and 11), one long-lived process per open document ([SessionPdfRenderer]). Started by its
 * absolute path with the script from the JAR as `-EncodedCommand`, so no script file is written
 * and no execution policy applies (there is no script file for it to judge), with `-NoProfile`
 * (no user profile code), `-NonInteractive` (never waits for a prompt) and no network access.
 * The PDF and the requests travel over stdin, the answers over stdout.
 */
internal class WindowsPdfHelper : PdfSessionHelper {
    override val platform = "windows-data-pdf"

    private val powershell: Path? by lazy {
        val root = System.getenv("SystemRoot")?.takeIf { it.isNotBlank() } ?: "C:\\Windows"
        Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").takeIf { Files.isRegularFile(it) }
    }

    /** The script as `-EncodedCommand` text (UTF-16LE Base64); the Windows command line is at most 32,767 characters. */
    internal val encodedScript: String? by lazy {
        PdfEngine::class.java.getResourceAsStream("/com/ks/utility/file/pdf/ks-pdf-windows.ps1")?.use {
            // Comment lines are dropped to keep the command line short.
            val script = it.readBytes().toString(Charsets.UTF_8).lines()
                .filterNot { line -> line.trimStart().startsWith("#") }
                .joinToString("\n")
            Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        }
    }

    override fun unavailableReason(): String? = when {
        powershell == null -> "Windows PowerShell not found"
        encodedScript == null -> "Windows PDF script missing from this build"
        encodedScript!!.length > MAX_ENCODED_SCRIPT -> "Windows PDF script too long for a command line"
        else -> null
    }

    override fun sessionCommand(): Pair<List<String>, Map<String, String>> {
        val command = listOf(
            powershell.toString(), "-NoLogo", "-NoProfile", "-NonInteractive",
            "-EncodedCommand", encodedScript!!,
        )
        return command to emptyMap()
    }

    companion object {
        /** Leaves room for the path and flags within the 32,767-character command line. */
        const val MAX_ENCODED_SCRIPT = 30_000
    }
}

private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
