package com.ks.utility.archive.unrar

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal class RarOpenOutcome(
    @JvmField var handle: Long = 0L,
    @JvmField var openResult: Int = 0,
    @JvmField var archiveFlags: Int = 0,
    @JvmField var passwordMissing: Boolean = false,
    @JvmField var passwordWrong: Boolean = false,
)

internal class RarHeaderInfo(
    @JvmField var fileName: String = "",
    @JvmField var flags: Int = 0,
    @JvmField var packSize: Long = 0L,
    @JvmField var unpSize: Long = 0L,
    @JvmField var hostOs: Int = 0,
    @JvmField var fileCrc: Long = 0L,
    @JvmField var hashType: Int = 0,
    @JvmField var mtimeEpochMs: Long = Long.MIN_VALUE,
    @JvmField var unpVer: Int = 0,
    @JvmField var method: Int = 0,
    @JvmField var fileAttr: Int = 0,
    @JvmField var redirType: Int = 0,
    @JvmField var redirName: String? = null,
    @JvmField var passwordMissing: Boolean = false,
    @JvmField var passwordWrong: Boolean = false,
)

internal fun interface RarDataSink {
    /** Return true to keep streaming, or false to abort UnRAR immediately (-1). */
    fun onData(chunk: ByteArray, length: Int): Boolean
}

/**
 * Loads the bundled official RARLAB UnRAR JNI shared library (`natives/<os>-<arch>/...`) into a
 * SHA-256-verified per-user cache file and exposes thin native bindings (`Java_com_ks_utility_archive_unrar_UnrarNative_*`).
 */
internal object UnrarNative {
    // Error codes from native/unrar/dll.hpp
    const val ERAR_SUCCESS = 0
    const val ERAR_END_ARCHIVE = 10
    const val ERAR_NO_MEMORY = 11
    const val ERAR_BAD_DATA = 12
    const val ERAR_BAD_ARCHIVE = 13
    const val ERAR_UNKNOWN_FORMAT = 14
    const val ERAR_EOPEN = 15
    const val ERAR_ECREATE = 16
    const val ERAR_ECLOSE = 17
    const val ERAR_EREAD = 18
    const val ERAR_EWRITE = 19
    const val ERAR_SMALL_BUF = 20
    const val ERAR_UNKNOWN = 21
    const val ERAR_MISSING_PASSWORD = 22
    const val ERAR_EREFERENCE = 23
    const val ERAR_BAD_PASSWORD = 24
    const val ERAR_LARGE_DICT = 25
    const val ERAR_USER_LIMIT = 26

    // Open modes from dll.hpp
    const val RAR_OM_LIST = 0
    const val RAR_OM_EXTRACT = 1
    const val RAR_OM_LIST_INCSPLIT = 2

    // Operations from dll.hpp (RAR_EXTRACT is intentionally never exposed)
    const val RAR_SKIP = 0
    const val RAR_TEST = 1

    // Header flags from dll.hpp
    const val RHDF_SPLITBEFORE = 0x01
    const val RHDF_SPLITAFTER = 0x02
    const val RHDF_ENCRYPTED = 0x04
    const val RHDF_SOLID = 0x10
    const val RHDF_DIRECTORY = 0x20

    // Archive open flags from dll.hpp
    const val ROADF_VOLUME = 0x0001
    const val ROADF_SOLID = 0x0008
    const val ROADF_ENCHEADERS = 0x0080

    // Hash types from dll.hpp
    const val RAR_HASH_NONE = 0
    const val RAR_HASH_CRC32 = 1
    const val RAR_HASH_BLAKE2 = 2

    // Host OS from headers.hpp
    const val HOST_WIN32 = 2
    const val HOST_UNIX = 3

    // RedirType from headers.hpp
    const val FSREDIR_NONE = 0
    const val FSREDIR_UNIXSYMLINK = 1
    const val FSREDIR_WINSYMLINK = 2
    const val FSREDIR_JUNCTION = 3
    const val FSREDIR_HARDLINK = 4

    internal sealed interface LoadState {
        data class Ready(val platform: String, val dllVersion: Int, val libraryPath: Path) : LoadState
        data class Unavailable(val platform: String, val reason: String) : LoadState
    }

    internal data class PlatformSpec(
        val id: String,
        val libraryFileName: String,
    )

    /**
     * The library is packaged as `libks_unrar.dylib.bin` (and `.so.bin`, `.dll.bin`), never under its real name:
     * Compose Desktop's macOS packaging ad-hoc re-signs every `*.dylib` and `*.jnilib` inside app jars, which changes
     * the bytes and would fail the checksum (KU-046). The verified bytes are staged into the cache under the real name.
     */
    internal const val BUNDLED_SUFFIX = ".bin"

    private val loadState: LoadState by lazy { loadBundledLibrary() }

    fun state(): LoadState = loadState

    fun isAvailable(): Boolean = loadState is LoadState.Ready

    fun detectPlatform(
        osName: String = System.getProperty("os.name").orEmpty(),
        osArch: String = System.getProperty("os.arch").orEmpty(),
    ): PlatformSpec {
        val os = osName.lowercase()
        val arch = osArch.lowercase()
        val normalizedArch = when {
            arch == "aarch64" || arch == "arm64" -> "arm64"
            arch == "amd64" || arch == "x86_64" || arch == "x64" -> "x64"
            else -> arch.ifBlank { "unknown" }
        }
        return when {
            os.contains("mac") || os.contains("darwin") -> PlatformSpec("macos-$normalizedArch", "libks_unrar.dylib")
            os.contains("win") -> PlatformSpec("windows-$normalizedArch", "ks_unrar.dll")
            os.contains("linux") -> PlatformSpec("linux-$normalizedArch", "libks_unrar.so")
            else -> PlatformSpec("${os.replace(Regex("[^a-z0-9]+"), "-")}-$normalizedArch", "libks_unrar.so")
        }
    }

    /** The packaged resource name: the library name plus `.bin` (see [BUNDLED_SUFFIX]). */
    internal fun bundledResourceName(platform: PlatformSpec): String =
        "natives/${platform.id}/${platform.libraryFileName}$BUNDLED_SUFFIX"

    /** Result of reading and checking the packaged library bytes. */
    internal sealed interface Bundled {
        class Verified(val bytes: ByteArray, val sha256: String) : Bundled
        class Rejected(val reason: String) : Bundled
    }

    /**
     * Reads `natives/<id>/<lib>.bin` and its `.sha256` sidecar through [open] and checks them against each other.
     * Only the `.bin` name is ever read (KU-046), and a missing or different sidecar rejects the library.
     */
    internal fun readBundled(platform: PlatformSpec, open: (String) -> java.io.InputStream?): Bundled {
        val resource = bundledResourceName(platform)
        val bytes = try {
            open(resource)?.use { it.readBytes() }
        } catch (t: Throwable) {
            return Bundled.Rejected("Failed reading bundled native resource: ${t.message}")
        } ?: return Bundled.Rejected("No bundled UnRAR library for ${platform.id}")

        val actualSha = sha256Hex(bytes)
        val expectedSha = runCatching {
            open("$resource.sha256")?.bufferedReader(Charsets.UTF_8)?.use { it.readText().trim().lowercase() }
        }.getOrNull()
        if (expectedSha.isNullOrBlank()) {
            return Bundled.Rejected("Bundled UnRAR library has no checksum for ${platform.id}")
        }
        if (expectedSha != actualSha) {
            return Bundled.Rejected("Bundled UnRAR library checksum mismatch for ${platform.id}")
        }
        return Bundled.Verified(bytes, actualSha)
    }

    private fun loadBundledLibrary(): LoadState {
        val platform = detectPlatform()
        val classLoader = UnrarNative::class.java.classLoader
        val bundled = readBundled(platform) { name ->
            UnrarNative::class.java.getResourceAsStream("/$name") ?: classLoader?.getResourceAsStream(name)
        }
        val verified = when (bundled) {
            is Bundled.Rejected -> return LoadState.Unavailable(platform.id, bundled.reason)
            is Bundled.Verified -> bundled
        }
        val bytes = verified.bytes
        val actualSha = verified.sha256

        val cachedLib = try {
            extractVerifiedToCache(platform, bytes, actualSha)
        } catch (t: Throwable) {
            return LoadState.Unavailable(platform.id, "Failed staging UnRAR native library: ${t.message}")
        }

        return try {
            @Suppress("UnsafeDynamicallyLoadedCode")
            System.load(cachedLib.toAbsolutePath().toString())
            val dllVersion = nativeGetDllVersion()
            if (dllVersion <= 0) {
                LoadState.Unavailable(platform.id, "Unexpected UnRAR DLL version: $dllVersion")
            } else {
                LoadState.Ready(platform.id, dllVersion, cachedLib)
            }
        } catch (t: Throwable) {
            LoadState.Unavailable(platform.id, "Failed loading UnRAR native library: ${t.message}")
        }
    }

    internal fun extractVerifiedToCache(
        platform: PlatformSpec,
        bytes: ByteArray,
        expectedSha256: String,
    ): Path {
        val cacheDir = resolveCacheDirectory(platform.id)
        val fileName = "${expectedSha256.take(16)}-${platform.libraryFileName}"
        val target = cacheDir.resolve(fileName)

        if (Files.isRegularFile(target)) {
            val existingSha = runCatching { sha256Hex(Files.readAllBytes(target)) }.getOrNull()
            if (existingSha == expectedSha256) {
                return target
            }
        }

        val temp = Files.createTempFile(cacheDir, ".ks-unrar-", ".tmp")
        var moved = false
        try {
            Files.write(temp, bytes)
            val stagedSha = sha256Hex(Files.readAllBytes(temp))
            check(stagedSha == expectedSha256) { "Staged native library SHA-256 verification failed" }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                moved = true
            } catch (_: Exception) {
                // Another JVM process may have loaded/locked the identical content-hashed library.
                if (Files.isRegularFile(target) && runCatching { sha256Hex(Files.readAllBytes(target)) }.getOrNull() == expectedSha256) {
                    return target
                }
                throw IllegalStateException("Could not place verified native library at $target")
            }
            return target
        } finally {
            if (!moved) {
                runCatching { Files.deleteIfExists(temp) }
            }
        }
    }

    private fun resolveCacheDirectory(platformId: String): Path {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val userHome = System.getProperty("user.home").orEmpty()
        val primary: Path? = when {
            os.contains("mac") || os.contains("darwin") ->
                if (userHome.isNotBlank()) Path.of(userHome, "Library", "Caches", "com.ks.utility.archive", "natives", platformId) else null
            os.contains("win") -> {
                val localAppData = System.getenv("LOCALAPPDATA")
                if (!localAppData.isNullOrBlank()) {
                    Path.of(localAppData, "KS-Suite", "archive-engine", "natives", platformId)
                } else if (userHome.isNotBlank()) {
                    Path.of(userHome, "AppData", "Local", "KS-Suite", "archive-engine", "natives", platformId)
                } else {
                    null
                }
            }
            else -> {
                val xdg = System.getenv("XDG_CACHE_HOME")
                if (!xdg.isNullOrBlank()) {
                    Path.of(xdg, "ks-utility-archive", "natives", platformId)
                } else if (userHome.isNotBlank()) {
                    Path.of(userHome, ".cache", "ks-utility-archive", "natives", platformId)
                } else {
                    null
                }
            }
        }

        if (primary != null) {
            val ok = runCatching {
                Files.createDirectories(primary)
                Files.isWritable(primary)
            }.getOrDefault(false)
            if (ok) return primary
        }

        val fallback = Path.of(System.getProperty("java.io.tmpdir", "/tmp"), "ks-utility-archive-natives", platformId)
        Files.createDirectories(fallback)
        return fallback
    }

    internal fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        val hex = CharArray(digest.size * 2)
        val chars = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }

    fun open(
        path: String,
        openMode: Int,
        password: CharArray?,
        volumes: Array<String>?,
    ): RarOpenOutcome {
        val outcome = RarOpenOutcome()
        nativeOpen(path, openMode, password, volumes, outcome)
        return outcome
    }

    fun readHeader(handle: Long, outHeader: RarHeaderInfo): Int = nativeReadHeader(handle, outHeader)

    fun processFile(handle: Long, operation: Int, sink: RarDataSink?, outStatus: IntArray): Int =
        nativeProcessFile(handle, operation, sink, outStatus)

    fun close(handle: Long): Int = nativeClose(handle)

    @JvmStatic
    private external fun nativeGetDllVersion(): Int

    @JvmStatic
    private external fun nativeOpen(
        path: String,
        openMode: Int,
        password: CharArray?,
        volumes: Array<String>?,
        outOutcome: RarOpenOutcome,
    )

    @JvmStatic
    private external fun nativeReadHeader(handle: Long, outHeader: RarHeaderInfo): Int

    @JvmStatic
    private external fun nativeProcessFile(
        handle: Long,
        operation: Int,
        sink: RarDataSink?,
        outStatus: IntArray,
    ): Int

    @JvmStatic
    private external fun nativeClose(handle: Long): Int
}
