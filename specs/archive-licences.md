---
type: Reference
title: Archive engine licences
description: The licence of every library used or planned in kotlin/archive-engine and their transitive dependencies.
tags: [licences, dependencies, archive]
---

# Archive engine licences

`ks-utility` and KS-Suite apps are MIT-licensed. Every dependency in `kotlin/archive-engine` is verified against the suite rule that third-party components must allow MIT distribution without copyleft propagation. Checked 2026-12-13.

| Component | Version | Used for | Licence | Fits MIT | Scope |
|---|---|---|---|---|---|
| Clean-room ZIP/ZIP64, ZipCrypto decrypt, WinZip AES-128/192/256 | In-tree | `.zip` parsing, creation, and encryption via JDK `Inflater`/`Deflater` and JCE (`PBKDF2WithHmacSHA1`, `AES/ECB/NoPadding`, `HmacSHA1`) | MIT | Yes | Production (`main`) |
| RARLAB official UnRAR C++ library (`native/unrar/`) | `7.3.2` | `.rar` (RAR4 & RAR5, solid, multi-volume, encrypted data & `-hp` headers) decompression via thin JNI bridge (`native/jni/ks_unrar_jni.cpp`) | UnRAR Freeware License (`native/unrar/license.txt`) | Yes (decompression only; see below) | Production (`main`, compiled per host OS) |
| `org.jetbrains.kotlin:kotlin-stdlib` | `2.4.21` | Kotlin standard library | Apache-2.0 | Yes | Production (`main`) |
| `org.jetbrains.kotlinx:kotlinx-coroutines-core` | `1.11.0` | Cooperative cancellation & `Dispatchers.IO` suspending engine API | Apache-2.0 | Yes | Production (`main`) |
| `org.apache.commons:commons-compress` | `1.28.0` | `.7z` (`SevenZFile`/`SevenZOutputFile`), `.tar*`, `.gz`/`.bz2` codecs, ZIP `Deflate64`/`BZip2` decode, `MultiReadOnlySeekableByteChannel` | Apache-2.0 | Yes | Production (`main`) |
| `commons-codec:commons-codec` (transitive of `commons-compress`) | `1.19.0` | Checksum / codec utilities inside `commons-compress` | Apache-2.0 | Yes | Production (transitive) |
| `commons-io:commons-io` (transitive of `commons-compress`) | `2.20.0` | Stream builders and I/O helpers inside `commons-compress` | Apache-2.0 | Yes | Production (transitive) |
| `org.apache.commons:commons-lang3` (transitive of `commons-compress`) | `3.18.0` | String/reflection utilities inside `commons-compress` | Apache-2.0 | Yes | Production (transitive) |
| `org.tukaani:xz` | `1.12` | `.xz`, `.tar.xz`, 7z LZMA2, and ZIP LZMA (method 14) codecs | 0BSD / Public Domain | Yes | Production (`main`) |
| `org.jetbrains:annotations` | `23.0.0` | JetBrains nullability annotations (transitive) | Apache-2.0 | Yes | Compile/runtime (transitive) |
| `org.jetbrains.kotlinx:kotlinx-coroutines-test` & `kotlin("test")` | `1.11.0` / `2.4.21` | Unit test suite only | Apache-2.0 | Yes | Test-only (`test`) |
| `org.jetbrains.kotlinx.binary-compatibility-validator` | `0.18.2` | Build-time public ABI validation (`apiCheck` / `apiDump`) | Apache-2.0 | Yes | Build plugin only (not shipped) |

## Official RARLAB UnRAR source provenance & licence terms

- **Upstream version:** `7.3.2`
- **Official source URL:** `https://www.rarlab.com/rar/unrarsrc-7.3.2.tar.gz`
- **Tarball SHA-256:** `f61a1160d6e2ebbda2ad353c8e82f62ab4312f97fde23c6c2c982d25e0014f99`
- **Vendored location:** `kotlin/archive-engine/native/unrar/` (unmodified library `.cpp`/`.hpp` sources for `-DRARDLL -DSILENT` plus unmodified `license.txt` and `acknow.txt`; CLI-only and IDE project files omitted; zero prebuilt binaries committed).
- **Licence summary (`native/unrar/license.txt`):** Freeware copyright Alexander L. Roshal. UnRAR source code may be used and distributed inside other software packages free of charge without limitations to handle (list, test, extract) RAR archives, provided it is **never** used to develop a RAR/WinRAR-compatible archiver or re-create the proprietary RAR compression algorithm. `archive-engine` strictly refuses RAR creation (`ArchiveError.UnsupportedFormat`) and uses UnRAR solely for read/test/decompression.
- **Not used:** `junrar` (only supports RAR4, lacks RAR5), `sevenzipjbinding` (LGPL/unmaintained multi-arch JNI), `zip4j` (replaced by our clean-room ZIP/WinZip-AES implementation to avoid extra third-party footprint and keep WinZip AE-1/AE-2 + Zip-Slip guards fully transparent).
