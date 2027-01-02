package com.ks.utility.archive

import com.ks.utility.archive.compress.SevenZBackend
import com.ks.utility.archive.compress.SingleFileBackend
import com.ks.utility.archive.compress.TarBackend
import com.ks.utility.archive.unrar.RarBackend
import com.ks.utility.archive.unrar.UnrarNative
import com.ks.utility.archive.zip.ZipReader
import com.ks.utility.archive.zip.ZipWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/**
 * Unified archive engine facade for format detection, inspection, extraction, creation, integrity
 * testing, and Smart Extraction planning across ZIP/ZIP64, RAR4/RAR5, 7z, TAR/TAR.GZ/TAR.BZ2/TAR.XZ,
 * and single-file compressed streams (`.gz`, `.bz2`, `.xz`).
 */
object ArchiveEngine {
    fun detect(path: Path): ArchiveDetection? = ArchiveDetector.detect(path)

    fun detect(source: ArchiveSource): ArchiveDetection? = ArchiveDetector.detect(source)

    fun detect(header: ByteArray, fileName: String? = null): ArchiveDetection? =
        ArchiveDetector.detect(header, fileName)

    fun discoverVolumes(path: Path): List<Path> = ArchiveDetector.discoverVolumes(path)

    fun capabilities(): ArchiveCapabilities {
        val rarAvailable = UnrarNative.isAvailable()
        val map = ArchiveFormat.entries.associateWith { format ->
            val extractable = if (format == ArchiveFormat.RAR) rarAvailable else format.canExtract
            FormatCapability(
                format = format,
                canExtract = extractable,
                canCreate = format.canCreate,
                supportsEncryption = format.supportsEncryption,
            )
        }
        return ArchiveCapabilities(map)
    }

    fun planSmartExtract(
        archiveName: String,
        entries: List<ArchiveEntry>,
        baseDirectory: Path,
        security: SecurityOptions = SecurityOptions(),
        autoRenameSubfolder: Boolean = true,
    ): SmartExtractPlan = SmartExtractPlanner.plan(archiveName, entries, baseDirectory, security, autoRenameSubfolder)

    suspend fun list(
        source: ArchiveSource,
        password: CharArray? = null,
        cancellationToken: CancellationToken? = null,
    ): ArchiveResult<ArchiveListing> = list(
        source = source,
        password = password,
        cancellationToken = cancellationToken,
        maxMemoryKb = null,
    )

    suspend fun list(
        source: ArchiveSource,
        password: CharArray? = null,
        cancellationToken: CancellationToken? = null,
        maxMemoryKb: Int?,
    ): ArchiveResult<ArchiveListing> = withContext(Dispatchers.IO) {
        if (cancellationToken?.isCancelled == true) return@withContext ArchiveResult.Failure(ArchiveError.Cancelled)
        validateSource(source)?.let { return@withContext ArchiveResult.Failure(it) }
        val detection = ArchiveDetector.detect(source)
            ?: return@withContext ArchiveResult.Failure(ArchiveError.UnsupportedFormat())
        val nameHint = nameHintFor(source)
        when (detection.format) {
            ArchiveFormat.ZIP -> ZipReader.list(source, cancellationToken)
            ArchiveFormat.SEVEN_Z -> SevenZBackend.list(source, password, cancellationToken, maxMemoryKb)
            ArchiveFormat.TAR,
            ArchiveFormat.TAR_GZ,
            ArchiveFormat.TAR_BZ2,
            ArchiveFormat.TAR_XZ -> TarBackend.list(source, detection.format, cancellationToken, maxMemoryKb)
            ArchiveFormat.GZIP,
            ArchiveFormat.BZIP2,
            ArchiveFormat.XZ -> SingleFileBackend.list(source, detection.format, nameHint, cancellationToken, maxMemoryKb)
            ArchiveFormat.RAR -> RarBackend.list(source, password, cancellationToken)
        }
    }

    suspend fun extract(
        source: ArchiveSource,
        destination: Path,
        options: ExtractOptions = ExtractOptions(),
    ): ArchiveResult<ExtractReport> = withContext(Dispatchers.IO) {
        if (options.cancellationToken?.isCancelled == true) return@withContext ArchiveResult.Failure(ArchiveError.Cancelled)
        validateSource(source)?.let { return@withContext ArchiveResult.Failure(it) }
        val detection = ArchiveDetector.detect(source)
            ?: return@withContext ArchiveResult.Failure(ArchiveError.UnsupportedFormat())
        val nameHint = nameHintFor(source)
        val originCollector = OriginMarkCollector(OriginMarkPropagator.readOriginMark(source))
        try {
            when (detection.format) {
                ArchiveFormat.ZIP -> ZipReader.extract(source, destination, options, nameHint, originCollector = originCollector)
                ArchiveFormat.SEVEN_Z -> SevenZBackend.extract(source, destination, options, nameHint, originCollector = originCollector)
                ArchiveFormat.TAR,
                ArchiveFormat.TAR_GZ,
                ArchiveFormat.TAR_BZ2,
                ArchiveFormat.TAR_XZ -> TarBackend.extract(source, detection.format, destination, options, nameHint, originCollector = originCollector)
                ArchiveFormat.GZIP,
                ArchiveFormat.BZIP2,
                ArchiveFormat.XZ -> SingleFileBackend.extract(source, detection.format, destination, options, nameHint, originCollector = originCollector)
                ArchiveFormat.RAR -> RarBackend.extract(source, destination, options, nameHint, originCollector = originCollector)
            }
        } finally {
            originCollector.applyAll()
        }
    }

    suspend fun test(
        source: ArchiveSource,
        password: CharArray? = null,
        security: SecurityOptions = SecurityOptions(),
        cancellationToken: CancellationToken? = null,
        progressListener: ProgressListener? = null,
    ): ArchiveResult<TestReport> = withContext(Dispatchers.IO) {
        if (cancellationToken?.isCancelled == true) return@withContext ArchiveResult.Failure(ArchiveError.Cancelled)
        validateSource(source)?.let { return@withContext ArchiveResult.Failure(it) }
        val detection = ArchiveDetector.detect(source)
            ?: return@withContext ArchiveResult.Failure(ArchiveError.UnsupportedFormat())
        val nameHint = nameHintFor(source)
        when (detection.format) {
            ArchiveFormat.ZIP -> ZipReader.test(source, password, security, cancellationToken, progressListener)
            ArchiveFormat.SEVEN_Z -> SevenZBackend.test(source, password, security, cancellationToken, progressListener)
            ArchiveFormat.TAR,
            ArchiveFormat.TAR_GZ,
            ArchiveFormat.TAR_BZ2,
            ArchiveFormat.TAR_XZ -> TarBackend.test(source, detection.format, security, cancellationToken, progressListener)
            ArchiveFormat.GZIP,
            ArchiveFormat.BZIP2,
            ArchiveFormat.XZ -> SingleFileBackend.test(source, detection.format, nameHint, security, cancellationToken, progressListener)
            ArchiveFormat.RAR -> RarBackend.test(source, password, security, cancellationToken, progressListener)
        }
    }

    suspend fun create(
        output: Path,
        inputs: List<CreateInput>,
        options: CreateOptions,
    ): ArchiveResult<CreateReport> = withContext(Dispatchers.IO) {
        if (options.cancellationToken?.isCancelled == true) return@withContext ArchiveResult.Failure(ArchiveError.Cancelled)
        when (options.format) {
            ArchiveFormat.ZIP -> ZipWriter.createWithReport(output, inputs, options)
            ArchiveFormat.SEVEN_Z -> SevenZBackend.create(output, inputs, options)
            ArchiveFormat.TAR,
            ArchiveFormat.TAR_GZ,
            ArchiveFormat.TAR_BZ2,
            ArchiveFormat.TAR_XZ -> TarBackend.create(output, inputs, options)
            ArchiveFormat.RAR,
            ArchiveFormat.GZIP,
            ArchiveFormat.BZIP2,
            ArchiveFormat.XZ -> ArchiveResult.Failure(
                ArchiveError.UnsupportedFormat(options.format, "Creation is not supported for ${options.format.id}"),
            )
        }
    }

    private fun validateSource(source: ArchiveSource): ArchiveError? = when (source) {
        is ArchiveSource.File -> {
            if (!Files.exists(source.path)) ArchiveError.IoError("Archive file not found", source.path)
            else if (!Files.isRegularFile(source.path)) ArchiveError.IoError("Archive source is not a regular file", source.path)
            else null
        }
        is ArchiveSource.MultiVolume -> {
            val missing = source.parts.firstOrNull { !Files.isRegularFile(it) }
            if (missing != null) ArchiveError.IoError("Archive volume not found", missing) else null
        }
        is ArchiveSource.Bytes -> null
    }

    private fun nameHintFor(source: ArchiveSource): String = when (source) {
        is ArchiveSource.File -> source.path.fileName?.toString().orEmpty().ifBlank { "archive" }
        is ArchiveSource.MultiVolume -> source.parts.first().fileName?.toString().orEmpty().ifBlank { "archive" }
        is ArchiveSource.Bytes -> source.nameHint.ifBlank { "archive" }
    }
}
