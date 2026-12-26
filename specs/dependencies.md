---
type: Policy
title: Dependencies
description: Utilities use only the standard library, with named exceptions (the playback engine, the shared player screen, the archive engine, the file engine built on it with PDF through the OS renderers, the Android app lock, and Ed25519 verification for signed updates in Rust).
tags: [dependencies, policy]
---

# Dependencies

- A utility uses only its language's standard library: the Kotlin standard library (no Android SDK), the Rust standard library, and the JavaScript language and web-standard APIs for TypeScript.
- No third-party libraries. `package.json` has no `dependencies`, and `rust/Cargo.toml` has no `[dependencies]` except the one optional dependency below. If a utility cannot be written without one, it does not belong here; it goes into the app that needs it, under that app's own dependency rules.
- Tests use only what ships with the toolchain: `kotlin("test")`, `cargo test`, and Node's built-in test runner.
- Never hand-write TLS, cryptography or other security-critical code as a utility. Apps use a maintained library for those.
- No analytics, crash-reporting or ad SDKs, ever.

## The one exception: the playback engine
`kotlin/playback-engine` (the owner, 2026-11-29) uses what playback needs: Media3, Compose Multiplatform, kotlinx-coroutines and JNA, builds FFmpeg's AC-3 and E-AC-3 decoders from pinned source, and bundles libVLC for desktop hosts from a pinned download ([licences](playback-licences.md)). Nothing else in this repository may use them, but the shared player screen below. A new dependency of the engine still needs the owner's approval.

## The shared player screen
`kotlin/playback-ui` (the owner's approval of the shared player screen plan, 2026-11-30) uses the engine and Compose Multiplatform: runtime, UI, foundation, Material 3 and resources, and on Android `activity-compose` (already part of Compose there) for Back; its tests use the coroutines test library. A new dependency needs the owner's approval.

## The archive engine
`kotlin/archive-engine` (owner-approved execution plan, 2026-12-13) is a plain Kotlin/JVM module (`com.ks:archive-engine`, package `com.ks.utility.archive`) providing format detection, security guards, clean-room ZIP/ZIP64/ZipCrypto/WinZip AES-256, official RAR4/RAR5 extraction via JNI, and container/codec support for `.7z`, `.tar*`, `.gz`, `.bz2`, and `.xz`. It uses `kotlinx-coroutines-core` (`1.11.0`, Apache-2.0; `kotlinx-coroutines-test` in tests), `org.apache.commons:commons-compress` (`1.28.0`, Apache-2.0, pulling Apache-2.0 transitive libraries `commons-codec`, `commons-io`, `commons-lang3`), `org.tukaani:xz` (`1.12`, 0BSD / Public Domain), and pinned official RARLAB UnRAR C++ library source `7.3.2` (`https://www.rarlab.com/rar/unrarsrc-7.3.2.tar.gz`, SHA-256 `f61a1160d6e2ebbda2ad353c8e82f62ab4312f97fde23c6c2c982d25e0014f99`, UnRAR freeware license in `native/unrar/license.txt`, compiled per host OS at build time with zero prebuilt binaries in git) — see [Archive engine licences](archive-licences.md). Why approved: re-implementing RAR4/RAR5, LZMA2, BZip2, Deflate64, PAX/GNU TAR, and AES-256 7z stream codecs in scratch Kotlin is error-prone and high-risk, whereas Apache Commons Compress + XZ for Java are standard, permissive (Apache-2.0 / 0BSD), zero-network JVM libraries and RARLAB's official UnRAR is the authoritative RAR4/RAR5 decompressor; all cryptography for WinZip AES uses JDK JCE (`PBKDF2WithHmacSHA1`, `AES/ECB/NoPadding`, `HmacSHA1`), never hand-rolled primitives. Nothing outside `kotlin/archive-engine` may use these dependencies, and adding any new library requires the owner's approval.

## The file engine
`kotlin/file-engine` is a standalone plain Kotlin/JVM module (`com.ks:file-engine`, package `com.ks.utility.file`) providing magic-byte/extension file detection, safe read-only document parsers (`TXT`, `MD`, `CSV`, `DOCX`, `XLSX`), legacy `.doc`/`.xls` OLE2 detection, seekable chunked AES-256-GCM storage (`KSENC1`), symlink-loop-safe traversal, and atomic writes ([File engine](file-engine.md)). It adds **zero new third-party dependencies**: it uses only the JDK 17 standard library (including `javax.crypto` and hardened SAX XML parsing from `javax.xml.parsers`, which Android also ships; never StAX), `kotlin-stdlib`, `kotlinx-coroutines-core` (`1.11.0`, matching `archive-engine`), and `com.ks:archive-engine` via `includeBuild("../archive-engine")` for safe `.zip`/OOXML extraction and archive delegation.

The [encrypted store](encrypted-store.md) (`com.ks.utility.file.crypto`, and `AndroidKeystoreKeyWrapper` in `kotlin/file-engine-android`) adds **no library** either. It hand-writes no primitive: AES-256-GCM, `SecureRandom` and the Android Keystore come from the JDK's `javax.crypto` and Android's `AndroidKeyStore` provider, and the OS secure stores are reached through the OS's own `/usr/bin/security` and Windows PowerShell (DPAPI). What is written here is the file layout around those calls (a chunked, index-bound GCM construction like Tink's streaming AEAD), which is why the rule above against hand-written cryptography is met: a library such as Google Tink would add Protobuf and about 2 MB to every app for the same construction. Its design and review are in the encrypted store page; a move to Tink stays open for the owner.

PDF adds **no library** (owner-approved HomeHub plan, "PDF uses OS renderers (no PDF library)"): it uses each OS's own renderer, macOS CoreGraphics/ImageIO through a small C helper built with the Mac's `clang` at build time, Windows `Windows.Data.Pdf` through the Windows PowerShell that ships with Windows, and Android's `android.graphics.pdf.PdfRenderer` in the small Android library `kotlin/file-engine-android` (`com.ks:file-engine-android`). That module's only dependency is `com.ks:file-engine`; it builds with the Android Gradle plugin and the Kotlin Gradle plugin at the versions `playback-engine` and `file-engine` already use (build tools, not shipped code). Nothing is installed on the user's machine.

`kotlin/media-core` (`com.ks:media-core`, package `com.ks.utility.media`) adds **no library**: it depends on the Kotlin standard library alone (not even coroutines), so a Kotlin app, the server or a desktop build can take it without new licences. Its parsers are written clean-room from free public specifications ([clean-room rule](clean-room.md), [media engine plan](plan-media-engine.md)); FFmpeg is only a test oracle on the dev Mac and is never a dependency. `playback-engine` takes it on Android (`includeBuild("../media-core")`) for the Matroska SeekHead and Cues reading in `ChainedCues`.

The Rust feature `media` (`rust/src/media`, the Rust twin of `media-core`: probe, MP4/Matroska merge, TS to MP4; [plan](plan-media-engine.md), phase 1) adds **no crate**: `media = []` in `rust/Cargo.toml`, standard library only, so the dependency test still finds no dependency in a build with it. Written clean-room like `media-core` (`rust/src/media/SOURCES.md`); its tests use `ffprobe` only as an oracle where it is installed and skip it otherwise.

## The encryption parts
`kotlin/utility-crypto` (`com.ks:utility-crypto`; [Encryption standard](encryption-standard.md)) adds **no library** to any app: its code came from `file-engine`, `utility-applock-android` and two apps, and keeps the one library it had there, `kotlinx-coroutines-core` 1.11.0 (Apache-2.0), for key derivation off the interface thread. No Android SDK and no archive library. `RecordDatabase` uses the JDK's `java.sql`; the SQLite driver `org.xerial:sqlite-jdbc` 3.55.0.0 (Apache-2.0) is for its tests only, at the version the two apps ship, and never reaches an app through this module. It hand-writes no cryptography.

## The app lock for Android
`kotlin/utility-applock-android` (the owner, 2026-12-15, decision D58; [App lock for Android](applock-android.md)) is an Android library with a Gradle build of its own (`com.ks:utility-applock-android`). It may use the Android SDK and:

| Library | Version | Licence | Why |
|---|---|---|---|
| `androidx.biometric:biometric` | 1.1.0 | Apache-2.0 | Android's fingerprint and face prompt, the same on every Android version |
| `androidx.compose.ui:ui`, `androidx.compose.foundation:foundation` | 1.12.1 | Apache-2.0 | The PIN and pattern pads, at the version the suite's Android apps already ship |
| `androidx.compose.material3:material3` | 1.4.0 | Apache-2.0 | Buttons and the app's theme |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.11.0 | Apache-2.0 | Key derivation off the main thread, as `playback-engine` |

Its tests add only test libraries (`kotlin-test-junit`, `kotlinx-coroutines-test`, AndroidX Test, Compose UI test). It hand-writes no cryptography: PBKDF2, AES-GCM and `SecureRandom` are the platform's `javax.crypto` and Android Keystore. Navigation, DataStore, SQLCipher and WorkManager stay out: they belong to the app. Nothing else in this repository may use these libraries because of this entry, and a new one needs the owner's approval.

## The shared updater's screens
`kotlin/utility-app-update-ui` (the owner, 2026-12-18, decision D67; [App updates](app-update.md#the-shared-updater)) has a Gradle build of its own (`com.ks:utility-app-update-ui`). It may use Compose Multiplatform (runtime, foundation, Material 3, resources) and `kotlinx-coroutines-core` at the versions of `playback-ui`, the Android SDK, and `androidx.core:core` (Apache-2.0) for the `FileProvider` that hands the file to Android's installer. Requests use `HttpURLConnection`. It stays out of apps that never go online beyond its `OfflineUpdatesSection`.

`kotlin/utility-app-update` checks Ed25519 signatures with the platform and, where it has none (Android before 15, a JDK image without `jdk.crypto.ec`), with its own verifier (`Ed25519.kt`): verification of public data only, no key and no secret, tested against the RFC 8032 vectors and against the JDK's answers. It adds no library.

## Ed25519 verification for signed updates (Rust)
The owner, 2026-12-04: the Rust part may use `ed25519-dalek` to check the suite's update signature ([signed updates](app-update.md#signed-updates)), so the Tauri apps install Mac updates in place as the Kotlin apps do. The Kotlin part needs nothing (above). The plan is [Rust signed updates](plan-rust-signed-update.md).

- **Verification only.** `ed25519-dalek` 2.x, an exact version (`=2.x.y`) at least two weeks old, with `default-features = false` and no features turned on: no `std`, `fast`, `zeroize`, `pkcs8`, `pem`, `rand_core`, `serde`, `batch` or `hazmat`. Nothing in this repository signs, makes keys or reads private keys; signing stays in `typescript/tools/update-sign.mjs` (Node's own crypto).
- **No key parsing library.** A public key is the 44-byte X.509 `SubjectPublicKeyInfo` that `update-sign.mjs keygen` prints. The code checks the fixed 12-byte header (`30 2a 30 05 06 03 2b 65 70 03 21 00`) itself and passes the 32 bytes after it to `VerifyingKey::from_bytes`; any other length or header is not a key. The signature is the 64 bytes of `SHA256SUMS.sig`. Base64 is decoded by our own small decoder (parsing, not cryptography). Signatures are checked with `verify_strict`.
- **Behind a feature, inside `app_update`.** The dependency is `optional = true` and turned on only by the Cargo feature `signed-update`, which is off by default. Only `app_update::signature` and the Mac in-place install use it; no other module may. A build without the feature has no third-party crate at all, and an app that does not install updates in place does not turn it on.
- **What it brings.** Its tree is small and all from the dalek and RustCrypto projects (`curve25519-dalek`, `ed25519`, `signature`, `sha2`, `digest`, `subtle` and their helpers); the exact list, from `cargo tree -e normal --features signed-update`, is recorded in [the plan](plan-rust-signed-update.md) and in `log.md` in the commit that adds it. No crate in it may use C or assembly that is built by a build script.
- **Kept in check by tests.** A test runs `cargo tree` and fails if the default build has any dependency, or if the `signed-update` build has a crate not on the recorded list, so a version bump that pulls in something new stops CI. `Cargo.lock` is committed. Versions below the known RustSec advisories are refused (`ed25519-dalek` 2.0 or later, `curve25519-dalek` 4.1.3 or later).
- **A newer version** is a PATCH change of ks-utility when its tree is unchanged; a new crate in the tree, a new feature turned on, or any other use of the crate needs the owner's approval.
