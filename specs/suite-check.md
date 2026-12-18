---
type: Specification
title: ks-suite-check
description: The conformance check every KS-Suite app's release runs before anything is built, so the suite rules that code can check (platform folders, no hardcoded versions, no tracking SDKs, no default icons, language files, ks-utility's updater, the newest ks-utility pin) stop a release that breaks them.
tags: [ci, release, conformance, rules]
---

# ks-suite-check

From `v0.15.0`. The suite rules that code can check are checked by code: `typescript/tools/suite-check.mjs`, Node's standard library only. Both shared release workflows run it on the app's checkout before anything is built, from ks-utility's **newest** tag, so a rule added here reaches every app at its next release:

- `kotlin-app-release.yml`, in the version job;
- `tauri-app-release-check.yml`, after the tag check.

A problem fails the run, rehearsal or tag, and nothing is built or published. To run it by hand:

```bash
node <ks-utility>/typescript/tools/suite-check.mjs <app dir> [--newest <tag> --newest-commit <sha>] [--rehearsal]
```

## The rules
| Rule | Fails when |
|---|---|
| Platform folders | One of `tv/google-tv/`, `desktop/mac/`, `desktop/windows/`, `mobile/android/`, `mobile/ios/` is missing ([platform folders](https://github.com/kumasumit/ks-suite/blob/main/specs/platform-folders.md)) |
| Versions from the tag | A `*.gradle.kts` sets `versionName`, `versionCode`, `packageVersion` or `version` to a literal; a `tauri.conf.json`, `package.json`, extension `manifest.json` or `Cargo.toml` `[package]` has a version other than `0.0.0` |
| DEV version only in DEV | From `v0.20.0`: a `*.gradle.kts` reads `ksDevVersion` but not `ksVariant`. It cannot see whether the code really tests the variant; the [built version check](release-workflow.md#the-built-version) reads the result |
| Production identity | From `v0.20.0`: an `applicationId` or `bundleID` written as one literal, or a `tauri.conf.json` `identifier`, does not start with `com.ks.` or ends in `.dev` or `.debug`; its `productName` says DEV; a `*.gradle.kts` builds an msi without `upgradeUuid`. IDs computed in the build are checked on the built files ([draft, verify, publish](release-workflow.md#draft-verify-publish)) |
| macOS Apple silicon only | From `v0.21.0`: a workflow or `package.json` sets `mac-intel` to anything but `false`, uses an Intel runner (`macos-…-intel`, `macos-13`, `macos-1x-large`), or names an `x86_64-apple-darwin` or `universal-apple-darwin` target or a `macos-x64`/`macos-universal` file ([rule](release-workflow.md#macos-apple-silicon-only)). Comment lines and source code are not looked at |
| No tracking | A dependency file (`*.gradle.kts`, `libs.versions.toml`, `package.json`, `Cargo.toml`) names an analytics, crash-reporting or ad SDK (Firebase Analytics or Crashlytics, Sentry, Bugsnag, AdMob, Mixpanel, Amplitude, App Center, PostHog and others: `TRACKING_SDKS`) |
| The app's own icons | A launcher icon is Android Studio's robot; a Compose Desktop `nativeDistributions` has no `iconFile` (the Kotlin logo); a file under an `icons/` folder is one of Tauri's template icons (by SHA-256) ([app icons](https://github.com/kumasumit/ks-suite/blob/main/specs/conventions.md)) |
| Language files | No `en.json` with a `hi.json`, or the [language-file check](usage.md#language-files) fails on them (and on any Chrome `_locales`) |
| ks-utility's updater | No source file uses `com.ks.utility.appupdate`, `ks_utility::app_update` or `appUpdate` from `ks-utility` (or `ks-utility/app-update`) |
| ks-utility's modules only | From `v0.22.0`: a `*.gradle.kts` or `libs.versions.toml` names a `com.ks:utility…` module other than `utility`, `utility-app-update`, `utility-app-update-ui`, `utility-applock-android`, `utility-lang`, `utility-theme` and `utility-selftest` (`utility-json` is internal); `utility-selftest` only in a test, `androidTest` or dev configuration (D61, [Self-test helpers for Kotlin apps](self-test-kotlin.md)) |
| No app depends on another | From `v0.22.0`: `.gitmodules` adds a `kslabs-apps/…` (or older `kumasumit/ks-…`) repository other than `ks-utility` |
| The newest ks-utility | From the version after `v0.30.0` (AST-023, `KU-050`, `typescript/tools/pin-check.mjs`; statuses as the suite's `scripts/suite-status.mjs`, AST-012). The app's stack must declare its pin, and the pin must be ks-utility's newest tag: **Kotlin**: `.gitmodules` names the `ks-utility` submodule, the committed tree holds a submodule link there (MISSING when there is none, and a folder of files is refused), the link is the newest tag's commit (STALE otherwise), and where the submodule is checked out its HEAD is that commit (DRIFT); with `--require-submodule` it must be checked out (UNINITIALIZED). **Tauri**: at least one `package.json` depends on ks-utility, and a `Cargo.toml` when Rust code uses `ks_utility`; every `package.json` and `Cargo.toml` that names it, the engine crates included (`shared/src-tauri/engine/Cargo.toml`), pins the newest tag and they agree (CONFLICT); the lock next to each (`package-lock.json`, the workspace's `Cargo.lock`) exists, resolves ks-utility, and resolves to the commit of that tag, with the same tag recorded (a missing or stale lock fails). A branch, a path, a version, an untagged git URL, an older tag, or a commit fails. The one exception, in a DEV build only (manual run, `--rehearsal`, with `--dev-commit` a commit the release workflow found on ks-utility's `main`): a pin on that commit, in the submodule or as `#<sha>` / `rev = "<sha>"`, with the locks on it too; the check then comes from the tip of `main`. A release or a production rehearsal never may. Without `--newest` nothing is checked (a local run); an app whose stack cannot be told (no `settings.gradle.kts`, no `tauri.conf.json`, no manifest naming ks-utility) fails. Move the pin first (the suite's [release cycle](https://github.com/kumasumit/ks-suite/blob/main/specs/release-cycle.md), step 1) |
| Shared workflows at `@release` | From `v0.32.0` (before: `@main`): a file in the app's `.github/workflows/` calls one of ks-utility's shared workflows or actions at anything but `@release`, the branch that moves only with a tag ([which version an app calls](release-workflow.md#which-version-an-app-calls)). A DEV build (`--rehearsal`) also accepts `@main` or a full commit SHA, for an app's pilot branch |
| Production secrets | From `v0.32.0`: a workflow names a secret of the environment `production` ([`shared/release-secrets.json`](../shared/release-secrets.json)) in a job without `environment: production` (or an expression that gives it), outside the jobs, or to pass it to a called workflow (pass `secrets: inherit`); reads every secret at once (`toJSON(secrets)`) there; or uses `pull_request_target` ([secrets](release-workflow.md#secrets)). Also checked in ks-utility itself |
| Capabilities | From the version after `v0.30.0` (AST-045, `KU-052`, `typescript/tools/capability-check.mjs`; the ABI checks of the modules are separate and keep running). **An app**: every `com.ks:` coordinate in its `*.gradle.kts`, written out or through a `libs.ks.*` catalogue alias, is a module of ks-utility or a capability of one (`archive-engine-no-unrar` selects the archive engine's variant without UnRAR; it counts as `archive-engine` in the list below) (an app depends on no other app); a test kit (`playback-ui-testkit`) only in a test configuration or source set; an Android-only module (`file-engine-android`, `utility-applock-android`) only in `mobile/` and `tv/` targets or an Android source set; and, when `ks-suite-check.json` lists `"ks-utility-modules": ["utility", "archive-engine"]`, nothing else and nothing outside what the listed modules bring along (ks-utility's resolved graph), so a minimal host cannot take an engine by accident. **ks-utility itself** (its own CI): each module needs only the modules its policy names (`MODULE_POLICY`), through production edges and in its whole resolved closure (`utility-lang` reaches no engine; `media-core`, `archive-engine` and `file-engine` stay free of Media3, libVLC, FFmpeg and UI toolkits), no test kit on a production edge, no build file names an app, every `com.ks:` coordinate is a ks-utility module or a capability of one (`archive-engine-no-unrar` selects the archive engine's variant without UnRAR and counts as `archive-engine` in `"ks-utility-modules"`; `KU-057`). A module with no policy yet is held only to the last three; write its policy with the module |
| Issue ledger | From the next version: `specs/issues.md` is missing; a table row is not 7 columns (ID, Found, Platform, Issue, Status, Fixed in, Test); an ID is not `<PREFIX>-<NNN>` with the repository's prefix (the first ID's, or `"issue-prefix"` in `ks-suite-check.json`) or is repeated; Status is not `open`, `fixed`, `manual`, `upstream` or `won't fix`; Found is not `YYYY-MM-DD HH:MM` (or `--:--`); a `fixed` row has no `// issue: <ID>` (or `# issue:`) marker in a test file (a `test` or `tests` folder, or any source-set folder named `…Test` such as `androidHostTest`, `desktopTest` or `commonTest`, `*.test.ts`, `*.test.js`, `*_test.rs`); a marker names an ID not in the ledger; `@Ignore`, `@Disabled`, `#[ignore]`, `.skip(`, `xit(` or `xdescribe(` stands within 3 lines below a marker. An empty ledger passes; `open`, `manual`, `upstream` and `won't fix` rows need no marker. It cannot tell whether a test really reproduces its issue ([issue tracking](https://github.com/kumasumit/ks-suite/blob/main/specs/issue-tracking.md)) |

Build output, dependencies and the ks-utility copy (`build/`, `.gradle/`, `node_modules/`, `target/`, `dist/`, `ks-utility/`) are not looked into.

## ks-utility's own rule
From `v0.22.0`: run on ks-utility itself (its CI does), the check has two rules, the Issue ledger (ks-utility's own is `specs/issues.md`, prefix `KU`) and this one: no source an app builds (`kotlin/`, `rust/src/`, `typescript/src/`) is in, or names, a `com.ks.` package other than ks-utility's own (`utility`, `playbackengine`, `playbackui`).

## The one exception
An app with no in-app updater at all says so in `ks-suite-check.json` at its root, with the reason: `{"no-updater": "no in-app updater: an open owner question (specs/plan-v1.md)"}`. Nothing else can be switched off: an unknown key, or `no-updater` without a reason, fails the check. The settings are `{"issue-prefix": "JP"}`, `"ks-utility-modules"` (a list, see Capabilities), the repository's issue-ID prefix, needed only while the ledger has no rows and tests already carry markers, and `{"no-ffmpeg": true}`, which switches on the artifact scan below (a boolean; off when missing).

## The artifact scan
Opt-in, off by default, so no app breaks. An app that has dropped FFmpeg and libVLC ([FFmpeg-free media engine](plan-media-engine.md), [clean-room rule](clean-room.md)) sets `"no-ffmpeg": true`. The source check cannot see what a build bundles, so the scan runs on the **built** files, after the build:

```bash
node <ks-utility>/typescript/tools/suite-check.mjs <app dir> --artifacts <file or folder>...
```

It exits 0 with a note when `no-ffmpeg` is not `true`. Otherwise it fails on any built file that:
- is named like an FFmpeg, libav or libVLC library or program (`libavcodec`, `libavformat`, `libavutil`, `libswscale`, `libswresample`, `libavfilter`, `libavdevice`, `libpostproc`, `libvlc`, `libvlccore` with `.so`, `.dylib`, `.dll`, `.a`, `.lib`; `ffmpeg`, `ffprobe`, `ffplay`, also with a target suffix such as `ffmpeg-aarch64-apple-darwin`, or `.exe`); or
- carries one of those library names, or "FFmpeg version", in its bytes (a renamed library).

ZIP-like files (APK, AAB, jar, aar, zip) are opened, entry by entry and nested up to four levels, with entries inflated in memory (512 MiB limit per entry). Any other file is read as bytes, and a folder is walked. A DMG or MSI cannot be opened by Node alone: the workflow passes its extracted contents (`hdiutil attach` for a DMG, `msiexec /a` for an MSI), or the app folder that goes into it. The scan cannot see a library that is both renamed and compressed in a format other than ZIP; it is a guard against a returned dependency, not a licence audit.


## What it cannot see
The icon rule knows the default icons by their files: Android Studio's template robot, Compose Desktop without an icon, and Tauri's current template icons. An older or resized copy of a framework logo is not recognised; the owner's look at the built app is still the check for that.
