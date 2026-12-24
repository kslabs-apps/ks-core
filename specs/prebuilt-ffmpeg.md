---
type: Reference
title: Pre-built LGPL FFmpeg archives (ARC-011 / D79)
description: How ks-core builds, hashes, attests, and publishes pinned LGPL FFmpeg archives for Griha Hub and Garuda Downloader on GitHub-hosted runners.
tags: [ffmpeg, lgpl, dependencies, attestations, d45, d79, arc-011]
---

# Pre-built LGPL FFmpeg archives

## Purpose and policy (D45 / D79)

Compiling FFmpeg from source on every app release slows down builds and wastes runner minutes. Under decision **D79** (approved 2026-12-23), pre-built **LGPL-2.1-or-later** FFmpeg archives built once per version/flag pin by `kslabs-apps/ks-core` on named GitHub-hosted runners (`ubuntu-24.04`, `macos-15`, `windows-2025`) count as **pinned third-party dependencies** under D45 when published with:

1. `SHA256SUMS` covering every archive and source tarball in the release.
2. GitHub build provenance attestations created by `actions/attest-build-provenance`.
3. LGPL license texts and build/source notices (`LICENSE.txt`, `SOURCE.txt`, and for Garuda Windows `zlib-LICENSE.txt`, `mingw-w64-runtime-COPYING.txt`, `BUILD.txt`).
4. The exact pinned LGPL source tarball (`ffmpeg-<version>.tar.xz`, plus `zlib-<version>.tar.xz` for Garuda Windows).

The workflow `.github/workflows/build-ffmpeg.yml` is strictly `workflow_dispatch` only. It never runs on pull requests or pushes, never uses `self-hosted` or `-latest` runners, and scopes write permissions (`contents: write`, `id-token: write`, `attestations: write`) strictly to the `publish` job.

## Pinned source inputs

Both apps currently pin the same official FFmpeg release:

| Component | Version | Source URL | SHA-256 |
| --- | --- | --- | --- |
| FFmpeg (Griha Hub & Garuda) | `9.1` | `https://ffmpeg.org/releases/ffmpeg-9.1.tar.xz` | `1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433` |
| zlib (Garuda Windows only) | `1.3.2` | `https://github.com/madler/zlib/releases/download/v1.3.2/zlib-1.3.2.tar.xz` | `d7a0654783a4da529d1bb793b7ad9c3318020af77667bcae35f95d0e42a792f3` |

Every build job verifies the source tarball SHA-256 before extraction and fails immediately on mismatch.

## Release archive naming

All archives use `.tar.gz` and contain the binaries, required libraries (for shared builds), license texts, and `SOURCE.txt`:

| Archive | App | Target | Runner | Linking |
| --- | --- | --- | --- | --- |
| `griha-ffmpeg-macos-arm64.tar.gz` | Griha Hub | macOS ARM64 | `macos-15` | Shared (`.dylib` with `@rpath`) |
| `griha-ffmpeg-windows-x64.tar.gz` | Griha Hub | Windows x64 | `windows-2025` (MSYS2 `MINGW64`) | Shared (`.dll` + MinGW runtime DLLs) |
| `garuda-ffmpeg-macos-arm64.tar.gz` | Garuda Downloader | macOS ARM64 | `macos-15` | Static (system zlib + Secure Transport) |
| `garuda-ffmpeg-windows-x64.tar.gz` | Garuda Downloader | Windows x64 | `ubuntu-24.04` (`mingw-w64` cross-build) | Static (`gcc-win32`, pinned zlib + Schannel) |

When `publish_tag` is set (e.g. `ffmpeg-9.1-r1`), the `publish` job refuses to overwrite an existing Git tag or Release, stages all archives and verified source tarballs, generates `SHA256SUMS`, calls `actions/attest-build-provenance`, and publishes the GitHub Release. When `publish_tag` is left empty, the workflow builds and uploads workflow artifacts without creating a Release.

## LGPL compliance

- Neither GPL nor non-free components are ever enabled. Each build asserts `#define CONFIG_GPL 0` and `#define CONFIG_NONFREE 0` in FFmpeg's generated `config.h` before compiling.
- Griha Hub builds shared libraries so end users can relink against modified LGPL libraries.
- Garuda Downloader ships `COPYING.LGPLv2.1`, `LICENSE.md`, `LICENSE.txt`, `SOURCE.txt`, and for Windows `zlib-LICENSE.txt`, `mingw-w64-runtime-COPYING.txt`, and `BUILD.txt`.
- Every release hosts the exact corresponding source tarballs alongside the archives.

## Verification contract for consumers

Downstream apps (`griha-hub` and `garuda-downloader`) consume a pinned release tag and MUST:

1. Download the platform archive from the pinned `kslabs-apps/ks-core` release tag.
2. Verify its SHA-256 digest against the pinned digest (matching `SHA256SUMS`).
3. Verify GitHub build provenance before trusting a new release pin:

```bash
gh attestation verify <archive>.tar.gz --repo kslabs-apps/ks-core
```

4. Fail closed on any checksum or attestation mismatch.

## Manual from-source fallback

If a consumer cannot download a pre-built release (or needs to rebuild locally for audit/relinking), keep the existing from-source build paths working:

- **Griha Hub:** `gradle/bundled-ffmpeg.gradle.kts`
- **Garuda Downloader:** `shared/scripts/build-ffmpeg.sh` (using `shared/src-tauri/sidecars.json`)
