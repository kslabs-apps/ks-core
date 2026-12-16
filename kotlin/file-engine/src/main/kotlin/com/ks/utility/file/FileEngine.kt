package com.ks.utility.file

import com.ks.utility.archive.ArchiveCapabilities
import com.ks.utility.archive.ArchiveDetection
import com.ks.utility.archive.ArchiveEngine
import com.ks.utility.archive.ArchiveListing
import com.ks.utility.archive.ArchiveResult
import com.ks.utility.archive.ArchiveSource
import com.ks.utility.archive.BoundedZipReader
import com.ks.utility.archive.CancellationToken
import com.ks.utility.archive.CreateInput
import com.ks.utility.archive.CreateOptions
import com.ks.utility.archive.CreateReport
import com.ks.utility.archive.ExtractOptions
import com.ks.utility.archive.ExtractReport
import com.ks.utility.archive.ProgressListener
import com.ks.utility.archive.SecurityOptions
import com.ks.utility.archive.TestReport
import com.ks.utility.file.crypto.ChunkedAesGcm
import com.ks.utility.file.doc.DocumentReadOptions
import com.ks.utility.file.doc.DocumentReader
import com.ks.utility.file.doc.DocumentResult
import com.ks.utility.file.doc.ParsedDocument
import com.ks.utility.file.doc.cancellable
import com.ks.utility.file.doc.cancellableRead
import com.ks.utility.file.doc.throwIfCancelled
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import javax.crypto.SecretKey

/**
 * Unified `file-engine` facade combining type detection, safe read-only document parsing,
 * searchable text extraction, seekable chunked AES-256-GCM encryption, atomic temp-file writes,
 * symlink-loop-safe directory traversal, and archive delegation to [ArchiveEngine].
 */
object FileEngine {
    // ---- Format detection ----------------------------------------------------------------------

    fun detect(path: Path): FileDetection = FileTypeDetector.detect(path)

    fun detect(bytes: ByteArray, fileName: String? = null): FileDetection = FileTypeDetector.detect(bytes, fileName)

    fun detectByExtension(fileName: String?): FileType = FileTypeDetector.detectByExtension(fileName)

    // ---- Read-only documents & search indexing -------------------------------------------------

    fun readDocument(path: Path, options: DocumentReadOptions = DocumentReadOptions()): DocumentResult<ParsedDocument> =
        DocumentReader.read(path, options)

    fun readDocument(
        bytes: ByteArray,
        fileName: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<ParsedDocument> = DocumentReader.read(bytes, fileName, options)

    /**
     * Decrypts a `KSENC1` encrypted document strictly in memory (zero plaintext ever touches disk)
     * and parses it according to [fileNameHint] or magic-byte detection. A document read whole
     * (DOCX, XLSX) is limited to [EncryptedDocumentLimits.defaultMaxInMemoryBytes] for this
     * platform as well as to `options.maxBytes`.
     */
    fun readEncryptedDocument(
        encryptedPath: Path,
        key: SecretKey,
        fileNameHint: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): DocumentResult<ParsedDocument> =
        readEncryptedDocument(encryptedPath, key, fileNameHint, options, EncryptedDocumentLimits.defaultMaxInMemoryBytes)

    /**
     * As [readEncryptedDocument], with an explicit limit [maxInMemoryBytes] for a document read
     * whole: both its decrypted bytes and the parts decompressed from it stay within the smaller
     * of [maxInMemoryBytes] and `options.maxBytes`. Larger documents fail with
     * [FileEngineError.SizeLimitExceeded] before anything is buffered.
     */
    fun readEncryptedDocument(
        encryptedPath: Path,
        key: SecretKey,
        fileNameHint: String?,
        options: DocumentReadOptions,
        maxInMemoryBytes: Long,
    ): DocumentResult<ParsedDocument> {
        require(maxInMemoryBytes > 0L) { "maxInMemoryBytes must be positive" }
        return cancellableRead(options) { readEncrypted(encryptedPath, key, fileNameHint, options, maxInMemoryBytes) }
    }

    private fun readEncrypted(
        encryptedPath: Path,
        key: SecretKey,
        fileNameHint: String?,
        options: DocumentReadOptions,
        maxInMemoryBytes: Long,
    ): DocumentResult<ParsedDocument> {
        val channel = when (val opened = ChunkedAesGcm.openDecryptedChannel(encryptedPath, key)) {
            is FileResult.Success -> opened.value
            is FileResult.Failure -> return DocumentResult.Failure(opened.error)
        }
        return channel.use { ch ->
            val total = ch.size()
            if (total > options.maxBytes) {
                return@use DocumentResult.Failure(FileEngineError.SizeLimitExceeded(total, options.maxBytes))
            }
            val type = resolveEncryptedDocumentType(ch, fileNameHint)
            if (type == FileType.DOC || type == FileType.XLS) {
                val ext = fileNameHint?.substringAfterLast('.', "")?.lowercase()
                return@use DocumentResult.UnsupportedLegacyFormat(type, ext)
            }
            if (type == FileType.TXT || type == FileType.MD || type == FileType.CSV) {
                ch.position(0L)
                Channels.newInputStream(ch).cancellable(options).use { stream ->
                    DocumentReader.readStream(stream, type, title = fileNameHint, options = options)
                }
            } else {
                // DOCX/XLSX or unknown type: read bounded decrypted bytes strictly in memory. The
                // platform's in-memory limit bounds the buffer and the decompressed parts alike.
                val limit = minOf(options.maxBytes, maxInMemoryBytes, BoundedZipReader.MAX_ARRAY_BYTES)
                if (total > limit) {
                    return@use DocumentResult.Failure(FileEngineError.SizeLimitExceeded(total, limit))
                }
                ch.position(0L)
                val bytes = ByteArray(total.toInt())
                // Decrypt in 1 MiB slices so a cancellation is seen between them (AST-049).
                var filled = 0
                while (filled < bytes.size) {
                    options.throwIfCancelled()
                    val n = ch.read(java.nio.ByteBuffer.wrap(bytes, filled, minOf(DECRYPT_SLICE_BYTES, bytes.size - filled)))
                    if (n < 0) break
                    filled += n
                }
                DocumentReader.read(bytes, fileNameHint, if (limit < options.maxBytes) options.copy(maxBytes = limit) else options)
            }
        }
    }

    private fun resolveEncryptedDocumentType(channel: java.nio.channels.SeekableByteChannel, fileNameHint: String?): FileType {
        val probeLen = minOf(channel.size(), 8192L).toInt()
        if (probeLen > 0) {
            val buf = java.nio.ByteBuffer.allocate(probeLen)
            channel.position(0L)
            while (buf.hasRemaining()) {
                if (channel.read(buf) < 0) break
            }
            val detected = FileTypeDetector.detect(buf.array(), fileNameHint)
            if (detected.type != FileType.UNKNOWN) return detected.type
        }
        return FileTypeDetector.detectByExtension(fileNameHint)
    }

    fun extractSearchableText(
        path: Path,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): FileResult<String> = DocumentReader.extractSearchableText(path, options)

    fun extractSearchableText(
        bytes: ByteArray,
        fileName: String? = null,
        options: DocumentReadOptions = DocumentReadOptions(),
    ): FileResult<String> = DocumentReader.extractSearchableText(bytes, fileName, options)

    fun extractSearchableText(document: ParsedDocument): String = DocumentReader.extractSearchableText(document)

    // ---- Archive delegation --------------------------------------------------------------------

    fun archiveCapabilities(): ArchiveCapabilities = ArchiveEngine.capabilities()

    fun detectArchive(path: Path): ArchiveDetection? = ArchiveEngine.detect(path)

    fun detectArchive(source: ArchiveSource): ArchiveDetection? = ArchiveEngine.detect(source)

    fun discoverArchiveVolumes(path: Path): List<Path> = ArchiveEngine.discoverVolumes(path)

    suspend fun listArchive(
        source: ArchiveSource,
        password: CharArray? = null,
        cancellationToken: CancellationToken? = null,
    ): ArchiveResult<ArchiveListing> = ArchiveEngine.list(source, password, cancellationToken)

    suspend fun extractArchive(
        source: ArchiveSource,
        destination: Path,
        options: ExtractOptions = ExtractOptions(),
    ): ArchiveResult<ExtractReport> = ArchiveEngine.extract(source, destination, options)

    suspend fun testArchive(
        source: ArchiveSource,
        password: CharArray? = null,
        security: SecurityOptions = SecurityOptions(),
        cancellationToken: CancellationToken? = null,
        progressListener: ProgressListener? = null,
    ): ArchiveResult<TestReport> = ArchiveEngine.test(source, password, security, cancellationToken, progressListener)

    suspend fun createArchive(
        output: Path,
        inputs: List<CreateInput>,
        options: CreateOptions,
    ): ArchiveResult<CreateReport> = ArchiveEngine.create(output, inputs, options)

    // ---- Safe filesystem utilities -------------------------------------------------------------

    /** Writes [target] via a sibling temp file and atomic move so partial writes never corrupt existing data. */
    fun writeAtomically(target: Path, writer: (OutputStream) -> Unit): FileResult<Path> {
        val normalized = target.toAbsolutePath().normalize()
        val parent = normalized.parent ?: Path.of(".")
        var tmp: Path? = null
        return try {
            Files.createDirectories(parent)
            val created = parent.resolve(".ks-tmp-${UUID.randomUUID()}.tmp")
            tmp = created
            Files.newOutputStream(created).use(writer)
            try {
                Files.move(created, normalized, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(created, normalized, StandardCopyOption.REPLACE_EXISTING)
            }
            FileResult.Success(normalized)
        } catch (e: IOException) {
            tmp?.let { runCatching { Files.deleteIfExists(it) } }
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Atomic write failed", normalized))
        } catch (e: Exception) {
            tmp?.let { runCatching { Files.deleteIfExists(it) } }
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Atomic write failed", normalized))
        }
    }

    /** Atomically writes [bytes] to [target] using [writeAtomically]. */
    fun writeBytesAtomically(target: Path, bytes: ByteArray): FileResult<Path> =
        writeAtomically(target) { out -> out.write(bytes) }

    /**
     * Traverses [root] iteratively while guarding against symlink loops, escaping symlinks,
     * excessive depth, and runaway directory counts.
     */
    fun walkDirectorySafely(
        root: Path,
        maxDepth: Int = 64,
        maxEntries: Int = 100_000,
        followSymlinks: Boolean = false,
        includeHidden: Boolean = true,
    ): FileResult<List<TraversedEntry>> {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return FileResult.Failure(FileEngineError.IoError("Directory not found", root))
        }
        val rootReal = try {
            root.toRealPath()
        } catch (e: IOException) {
            return FileResult.Failure(FileEngineError.IoError(e.message ?: "Cannot resolve directory", root))
        }
        if (!Files.isDirectory(rootReal)) {
            return FileResult.Failure(FileEngineError.IoError("Path is not a directory", root))
        }

        val visitedDirs = HashSet<Any>()
        val results = mutableListOf<TraversedEntry>()
        data class DirFrame(val dir: Path, val depth: Int)
        val stack = ArrayDeque<DirFrame>()

        runCatching {
            val attrs = Files.readAttributes(rootReal, BasicFileAttributes::class.java)
            visitedDirs.add(attrs.fileKey() ?: rootReal)
        }.onFailure {
            visitedDirs.add(rootReal)
        }
        stack.addLast(DirFrame(rootReal, 0))

        return try {
            while (stack.isNotEmpty() && results.size < maxEntries) {
                val (dir, depth) = stack.removeLast()
                if (depth >= maxDepth) continue
                val children = Files.list(dir).use { stream ->
                    stream.sorted(Comparator.comparing { it.fileName.toString() }).toList()
                }
                for (child in children) {
                    if (results.size >= maxEntries) break
                    val name = child.fileName?.toString().orEmpty()
                    if (!includeHidden && name.startsWith('.')) continue

                    val isSymlink = Files.isSymbolicLink(child)
                    val linkOpts = if (followSymlinks) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)
                    val attrs = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java, *linkOpts) }.getOrNull()
                        ?: continue

                    if (isSymlink && !followSymlinks) {
                        results += TraversedEntry(
                            path = child,
                            relativePath = rootReal.relativize(child).toString().replace('\\', '/'),
                            isDirectory = false,
                            isSymbolicLink = true,
                            sizeBytes = 0L,
                            lastModifiedEpochMs = attrs.lastModifiedTime().toMillis(),
                        )
                        continue
                    }

                    if (attrs.isDirectory) {
                        val realChild = runCatching { child.toRealPath() }.getOrNull() ?: continue
                        if (!realChild.startsWith(rootReal)) {
                            // Never traverse out of root through a symlink.
                            continue
                        }
                        val realAttrs = runCatching { Files.readAttributes(realChild, BasicFileAttributes::class.java) }.getOrNull()
                        val visitKey: Any = realAttrs?.fileKey() ?: realChild
                        if (!visitedDirs.add(visitKey)) {
                            // Symlink loop or hardlink cycle detected: skip without crashing or looping.
                            continue
                        }
                        results += TraversedEntry(
                            path = child,
                            relativePath = rootReal.relativize(child).toString().replace('\\', '/'),
                            isDirectory = true,
                            isSymbolicLink = isSymlink,
                            sizeBytes = 0L,
                            lastModifiedEpochMs = attrs.lastModifiedTime().toMillis(),
                        )
                        stack.addLast(DirFrame(child, depth + 1))
                    } else if (attrs.isRegularFile) {
                        results += TraversedEntry(
                            path = child,
                            relativePath = rootReal.relativize(child).toString().replace('\\', '/'),
                            isDirectory = false,
                            isSymbolicLink = isSymlink,
                            sizeBytes = attrs.size(),
                            lastModifiedEpochMs = attrs.lastModifiedTime().toMillis(),
                        )
                    }
                }
            }
            FileResult.Success(results)
        } catch (e: IOException) {
            FileResult.Failure(FileEngineError.IoError(e.message ?: "Directory traversal failed", root))
        }
    }

    private const val DECRYPT_SLICE_BYTES = 1 shl 20
}
