---
type: Specification
title: Archive engine
description: The ks-utility module kotlin/archive-engine - formats, public API, security guards, smart extraction planning, and how apps include it.
tags: [archive, api, module, security, zip, 7z, tar]
---

# Archive engine

`kotlin/archive-engine` is a standalone plain Kotlin/JVM Gradle module (`com.ks:archive-engine`, package `com.ks.utility.archive`) targeting JDK 17. It has zero Android SDK, Compose, UI, storage, or network dependencies, so desktop apps (`ks-zipextractor`) and future shared engines (`file-engine`) or Android/JVM hosts can use it directly without pulling UI or platform SDKs.

## Formats

| Format | Extract | Test | Create | Encryption / Notes |
|---|---|---|---|---|
| `.zip` / `.cbz` | Yes | Yes | Yes | Clean-room Kotlin ZIP/ZIP64 reader & writer + JDK `Inflater`/`Deflater` + `javax.crypto`. Reads WinZip AES-128/192/256 (AE-1 & AE-2) and ZipCrypto; creates optional **WinZip AES-256** (AE-2). Rare ZIP codecs (`Deflate64`, `BZip2`) decode via `commons-compress`, and `LZMA` (method 14) via `org.tukaani:xz`. |
| `.rar` / `.cbr` | Yes | Yes | No | RAR4 & RAR5, solid archives, multi-volume (`.part01.rar`, `.part1.rar`, `.rar` + `.r00`), encrypted data and `-hp` encrypted headers via a thin JNI bridge (`com.ks.utility.archive.unrar.UnrarNative`) over pinned official RARLAB UnRAR `7.3.2` C++ source. Compiled per host OS (`macos-arm64`, `windows-x64`, `linux-x64`) into JAR resources under `natives/<os>-<arch>/` with SHA-256 verification into a per-user cache. Returns `ArchiveError.NativeLibraryUnavailable` on unsupported hosts. |
| `.7z` / `.cb7` | Yes | Yes | Yes | Extract, list, test, split `.7z.001` multi-volume (`MultiReadOnlySeekableByteChannel`), and AES-256 create/read via `commons-compress` + `org.tukaani:xz`; with `encryptHeaders = true` (default) the end header is stored encrypted (encoded header, 7z AES coder, written here from the public format description) so names need the password (`-mhe=on`); entries carry Unix modes (040755 / 0100644). |
| `.tar` | Yes | Yes | Yes | GNU & PAX long names and >8 GiB sizes via `commons-compress`. |
| `.tar.gz` / `.tgz` | Yes | Yes | Yes | Streaming gzip + tar via `commons-compress`. |
| `.tar.bz2` / `.tbz2` / `.tbz` | Yes | Yes | Yes | Streaming bzip2 + tar via `commons-compress`. |
| `.tar.xz` / `.txz` | Yes | Yes | Yes | Streaming LZMA2 + tar via `commons-compress` + `org.tukaani:xz`. |
| `.gz`, `.bz2`, `.xz` | Yes | Yes | No | Single-file compressed streams (`FNAME` metadata read for `.gz`). |

## API summary

| Area | Public entry points |
|---|---|
| Unified facade | `ArchiveEngine.detect`, `discoverVolumes`, `capabilities`, `planSmartExtract`, `list`, `extract`, `test`, `create` |
| Sources | `ArchiveSource.File(path)`, `ArchiveSource.MultiVolume(parts)`, `ArchiveSource.Bytes(data, nameHint)` |
| Inspection | `ArchiveListing` with flat `ArchiveEntry` items, encryption metadata, and hierarchical `ArchiveTreeNode` (`rootTree`) |
| Extraction & Creation | `ExtractOptions` (password, `entryFilter`, `smartExtract`, `ConflictPolicy` + `ConflictHandler`, `SecurityOptions`, `CancellationToken`, `ProgressListener`) and `CreateOptions` (`CompressionLevel`, `CreateEncryption.None` / `WinZipAes256` / `SevenZipAes256`) |
| Errors | Sealed `ArchiveResult<T>` (`Success` / `Failure`) and `ArchiveError` (`UnsupportedFormat`, `NativeLibraryUnavailable`, `UnsupportedFeature`, `PasswordRequired`, `WrongPassword`, `AuthenticationFailed`, `CorruptArchive`, `SecurityViolation`, `QuotaExceeded`, `SuspiciousCompressionRatio`, `EntryLimitExceeded`, `TargetExists`, `Cancelled`, `IoError`) — structured codes with zero hardcoded UI sentences |
| In-memory ZIP reads | `BoundedZipReader.open(source, maxEntries, cancellationToken)` parses the central directory once (refusing more than `maxEntries`); `entries` can be checked first, then `read(ZipReadOptions, select, ZipEntryConsumer)` streams selected entries to a consumer, or `readBytes(...)` returns them as `ZipEntryBytes`, with a `ZipReadReport`. Never writes a file (invariant 7). The shared bounded ZIP contract for document readers and later modules (KU-053, AST-046/039/040) |
| Smart planning | `SmartExtractPlanner.plan(...)` collapses single-root folders/files directly into `baseDirectory` (ignoring `__MACOSX` clutter when real entries share one root) and isolates multi-item archives inside `<archive-name>/` |

## Security invariants

1. **WinZip AES-256 & ZipCrypto safety:** WinZip AES derives keys with `PBKDF2WithHmacSHA1` (1,000 iterations), decrypts with little-endian 16-byte counter starting at `1, 0, ..., 0` (`AES/ECB/NoPadding`), and verifies the trailing **10-byte HMAC-SHA1** tag (`MessageDigest.isEqual`) before promoting any temp file to its destination path. ZipCrypto checks the header check byte AND entry CRC-32 before promoting.
2. **UnRAR streaming callback isolation (zero C++ disk writes):** The JNI bridge (`native/jni/ks_unrar_jni.cpp`) never permits `RAR_EXTRACT`; it opens archives with `RAROpenArchiveEx` and streams decompressed chunks strictly through `RAR_TEST` + `UCM_PROCESSDATA` callbacks into Kotlin. Returning `-1` aborts UnRAR immediately on cancellation, quota breach, or ratio abort, so Kotlin enforces identical Zip-Slip, symlink, Windows sanitization, conflict, quota, and atomic temp-file rules for `.rar` as for `.zip`/`.7z`/`.tar*`. Oversized >4 GiB RAR7 dictionaries (`UCM_LARGEDICT`) are refused by default, and native password buffers are zeroed on close.
3. **Zip-Slip & symlink escape prevention (`SecurityGuards`):** Raw paths containing `\u0000` or `..` traversal are rejected. Windows drive prefixes (`C:\`, `C:`), UNC prefixes (`\\`), and leading `/` are rejected by default (`AbsolutePathPolicy.REJECT`, or stripped cleanly if `AbsolutePathPolicy.STRIP_ROOT` is selected). Every existing parent segment and target path is checked with `LinkOption.NOFOLLOW_LINKS` and `toRealPath()` containment so pre-existing symlinks on disk cannot redirect writes outside the destination.
4. **Symlink & special entry filtering:** Symlinks, hardlinks, FIFOs, device nodes, and 7z anti-items are skipped by default (`SymlinkPolicy.SKIP_AND_REPORT`, recorded in `ExtractReport.skippedUnsafeEntries`) and never materialized as symlinks on disk (`SymlinkPolicy.FAIL` aborts on sight).
5. **Windows filename sanitization:** When running on Windows or `SecurityOptions.sanitizeForWindows = true`, strips invisible bidirectional/format characters (`U+202E`, `FEFF`, etc.), replaces `< > : " / \ | ? *` and ASCII control chars with `_`, trims trailing spaces/dots, guards Windows reserved device stems (`CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9` matched before the first dot), and truncates segments to 200 UTF-8 bytes preserving extensions.
7. **In-memory reads never touch disk (`BoundedZipReader`, KU-053):** the read path (`BoundedZipReader`, `zip/ZipEntries`, `ZipSpec`, the ZipCrypto and WinZip AES streams, `QuotaTracker`) refers to no file-writing API, checked on the compiled classes by file-engine's `EncryptedOoxmlNoDiskTest`. Each read applies the checks of extraction without a destination: selected-entry count, actual bytes per entry and in total, compression ratio and its handler, NUL/absolute/`..` paths (`UnsafePathPolicy`, `AbsolutePathPolicy`), symlink and special entries (`SymlinkPolicy`), the `CancellationToken`, and CRC-32 or WinZip AES authentication at the end of every entry, also of bytes the consumer left unread. A failed check is kept even if a consumer swallows the stream's `IOException`, and the read returns it, never part of the entries. A consumer's own exception is rethrown.
6. **Decompression bomb guard, free-space check & atomic writes:** Actual decompressed bytes written are counted continuously against the destination's available free disk space (via `SecurityOptions.freeSpaceProvider`, defaulting to `Files.getFileStore(dest).usableSpace`; returning `ArchiveError.InsufficientDiskSpace` unless `insufficientSpaceHandler` confirms) as well as optional caller-supplied `maxTotalBytes` (default `Long.MAX_VALUE`, no fixed 20 GiB wall), `maxEntryBytes`, `maxEntries`, and `maxCompressionRatio` (`RatioWarningHandler`). All writes stream to sibling `.ks-part-*.tmp` files deleted automatically on error, failed authentication, bomb quota/free-space cutoff, or mid-stream cancellation.

## Native build & CI caching

- `compileUnrarNative` compiles the vendored UnRAR library + JNI bridge for the host OS (`macos-arm64` via `clang++`, `windows-x64` via MSVC `cl.exe /MT` auto-discovered through `vswhere.exe` with `clang++`/`g++` fallback, `linux-x64` via `g++`/`clang++`) and places `<lib>.bin` + `<lib>.bin.sha256` (for example `libks_unrar.dylib.bin`) under `natives/<os>-<arch>/` inside the module JAR.
- **The packaged name ends in `.bin`, on every platform (`KU-046`).** Compose Desktop's macOS packaging ad-hoc re-signs every `*.dylib` and `*.jnilib` inside app jars, even with signing off, which changes the bytes and would fail the checksum. `UnrarNative` reads only `<lib>.bin` and its `.sha256` sidecar (a missing or different sidecar refuses the library), then stages the verified bytes into the per-user cache as `<sha16>-<lib>` (temp file with owner-only permissions, re-checked, atomic move) and `System.load`s that. No packaged resource may end in `.dylib`, `.jnilib`, `.so` or `.dll`; `NativePackagingTest` scans the built jar.
- Zero prebuilt binaries are committed to git.
- Setting `ARCHIVE_ENGINE_NATIVE_CACHE` caches compiled binaries keyed by host OS/arch and a SHA-256 fingerprint of all native sources, avoiding recompiles on warm CI runners (`.github/workflows/archive-engine.yml`).

## Adding it to an app

1. Include `includeBuild("ks-utility/kotlin/archive-engine")` in the app's `settings.gradle.kts`.
2. Add `implementation("com.ks:archive-engine")` to dependencies (Gradle substitutes the local included build).
3. Match JDK 17 and Kotlin `2.4.21` (`kotlin/archive-engine/gradle/libs.versions.toml`).

### Without RAR: the no-UnRAR variant (AST-040, 2026-12-14)

**Who takes which (D47, owner, 2026-12-14):** `com.ks:file-engine`, and so KS StreamFlix, takes the no-UnRAR variant; only ZipExtractor takes the full engine. See [File engine](file-engine.md), "Archive engine without UnRAR".

`com.ks:archive-engine` is unchanged: every format, with the UnRAR library in its jar (what ZipExtractor ships and its `BundledNativesTest` checks). An app that needs no RAR (ZIP, 7z, TAR and the single-file compressors only) asks for the capability `com.ks:archive-engine-no-unrar`:

```kotlin
implementation("com.ks:archive-engine") { capabilities { requireCapability("com.ks:archive-engine-no-unrar") } }
```

It gets the same classes in `archive-engine-no-unrar.jar`, with no `natives/` folder, and its build never runs `compileUnrarNative` (no C++ toolchain, no UnRAR sources compiled). RAR then gives an explicit result: `capabilities()` reports RAR as not extractable and `list`/`extract`/`test` of a RAR return `ArchiveError.NativeLibraryUnavailable`; nothing is written. Its dependency graph is the engine's own (Kotlin, coroutines, Commons Compress, XZ), so 7z, TAR and the extended ZIP methods keep working. A ZIP compression method the engine lacks is `ArchiveError.UnsupportedFeature` (no half-written entry is left). Never take both variants in one app: the classes would be on the classpath twice. Checked by `NoUnrarVariantTest` on the files a consumer resolves (`noUnrarConsumer`), loaded in a class loader of their own. Measured on an Apple silicon Mac: 422,734 bytes against 576,340 for the full jar (the UnRAR library is 326,592 bytes uncompressed per desktop OS). Nothing uses it yet: moving file-engine (and so StreamFlix) to it drops RAR from file-engine's archive delegates and needs the owner's decision; splitting 7z, TAR and writers waits for graph and size data (AST-040).

## Building and testing here

```bash
cd kotlin/archive-engine
./gradlew apiCheck test assemble
```

Run `./gradlew apiDump` after any intentional public API change so `api/archive-engine.api` stays up to date (`./gradlew apiDump apiCheck test` is also supported).
