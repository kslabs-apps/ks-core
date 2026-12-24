---
type: Log
title: Log archive
description: Earlier entries from ks-utility's specification log.
tags: [log, archive]
---

# 2026-12-13

* **Update**: [Hindi style guide](hindi-style.md) and [Progress](progress.md) (on `dev`, untagged):
  - Added 4 archive-domain Hindi glossary terms (`Archive`, `Extract`, `Compress`, `Overwrite`, marked `owner review`) to `lang/hindi-terms.json` and `specs/hindi-style.md`.
  - Updated `typescript/tools/affected-apps.mjs` to register `"ks-zipextractor"` in `KOTLIN_APPS`, define `ARCHIVE_APPS = ["ks-zipextractor"]`, and route `kotlin/archive-engine/` and `.github/workflows/archive-engine.yml` to `ARCHIVE_APPS`.
  - Hardened `typescript/tools/release-verify.mjs` Windows verification: `stopProcessTree` waits for the full process tree to exit after `taskkill /T /F`, and `uninstallWindows` passes `/l*v` to `msiexec /x` with failure log tail capture.
  - Added `CHANGELOG.md` with an unreleased `0.28.0` section and updated `specs/progress.md`.
* **Update**: [Archive engine](archive-engine.md), [Archive engine licences](archive-licences.md), [Dependencies](dependencies.md), and [Hindi style guide](hindi-style.md) (on `dev`, untagged):
  - Added 8 owner-approved Hindi glossary terms (Decision D6/D41: Workflow, Autocomplete, Command block, Workspace, Broadcast, Preview, Composer, Branch (Git)) to `lang/hindi-terms.json` and `specs/hindi-style.md`.
  - Implemented `archive-engine` Phase 2 (official RARLAB UnRAR `7.3.2` JNI native bridge, SHA-256 `f61a1160d6e2ebbda2ad353c8e82f62ab4312f97fde23c6c2c982d25e0014f99`): vendored clean `-DRARDLL -DSILENT` library source + `license.txt` under `kotlin/archive-engine/native/unrar/`, added thin JNI bridge `native/jni/ks_unrar_jni.cpp` (`com.ks.utility.archive.unrar.UnrarNative`, streaming strictly via `RAR_TEST` + `UCM_PROCESSDATA` with zero C++ disk writes, `UCM_NEEDPASSWORDW`, `UCM_CHANGEVOLUMEW`, and `UCM_LARGEDICT` guard), added cacheable Gradle native compilation (`compileUnrarNative` supporting `macos-arm64`, `windows-x64` MSVC `/MT` with fallback, `linux-x64`, and `ARCHIVE_ENGINE_NATIVE_CACHE`), wired `RarBackend` + `ArchiveError.NativeLibraryUnavailable` into `ArchiveEngine`, added real RAR4/RAR5/solid/multi-volume/encrypted/`-hp`/Zip-Slip/symlink/bomb/cancellation unit tests, and added `.github/workflows/archive-engine.yml`.
* **Creation**: [Archive engine](archive-engine.md), [Archive engine licences](archive-licences.md), and [Dependencies](dependencies.md) (on `dev`, untagged, Phase 1 of approved `ks-zipextractor` & `archive-engine` plan): added standalone Kotlin/JVM module `kotlin/archive-engine/` (`com.ks:archive-engine`, package `com.ks.utility.archive`, Gradle 9.9.1, JDK 17, `binary-compatibility-validator` `apiCheck`), implementing `ArchiveEngine`, `ArchiveDetector`, `SecurityGuards`, `SmartExtractPlanner`, clean-room ZIP/ZIP64 + ZipCrypto decrypt + WinZip AES-128/192/256, and `commons-compress` `1.28.0` + `org.tukaani:xz` `1.12` backends (`.7z` including `.7z.001` split volumes, `.tar`, `.tar.gz`, `.tar.bz2`, `.tar.xz`, `.gz`, `.bz2`, `.xz`) with unit tests covering round-trips, encryption/HMAC failures, Zip-Slip/symlink/Windows-sanitization security vectors, bomb quotas, smart extraction, and mid-stream cancellation cleanup.
* **Update**: [Release workflow](release-workflow.md) (on `dev`, untagged): suite-wide release & CI speed optimizations — merged Windows verification into the single Kotlin `windows` job (removing `verify-windows`), packaged `ks-tools` once and reused it across downstream jobs in both Kotlin and Tauri release workflows, added read-only PROD Gradle dependency download cache (`modules-2` + `wrapper`) paired with `--no-build-cache` on all 4 PROD Gradle builds, cached the Android API 34 emulator system image in `verify-release`, split tiny `release-meta` and folded `verify baseline` into `publish` (removing the separate `baseline` job and avoiding installer downloads in `publish`), set `compression-level: 0` on Tauri `release-files`, and added path-aware selective `notify-apps.yml` via `typescript/tools/affected-apps.mjs`.

# 2026-12-06

* **Update**: [Usage](usage.md): `v0.26.0` is tagged on `ed7c2cd` (the owner's approval of PR #5); `main` is there; GitHub release with `SHA256SUMS`; the bump workflow notified all eight apps.
* **Update**: [Issues](issues.md) (on `dev`, untagged): KU-039, the desktop player controls stack in two lines below 720 dp so nothing covers anything at the 480 x 360 dp window and 100-175% scales (English and Hindi); the title gets more room.

# 2026-12-05

* **Update**: [App updates](app-update.md) (on `dev`, untagged): the signed in-place install never puts a still-quarantined app in place: a failed strip or a mark left (`xattr -lr`) hands the update to the system with `QUARANTINE_REMAINS` (KU-038, [issues](issues.md)), Kotlin and Rust.
* **Update**: [App updates](app-update.md) (on `dev`, untagged): `AppUpdate.removeInstalledDownloads(dir, current)` deletes downloaded update files of the running version or older at start (KU-037, [issues](issues.md)); apps call it where they own the download folder. The Rust counterpart `app_update::remove_installed_downloads` has the same rules (Download Manager swaps its DM-007 code for it).
* **Update**: [Usage](usage.md): `v0.25.0` is tagged on `3318c4f` (PR #4, the owner's approval and exception, 2026-12-05); `main` is there; the first GitHub release of ks-utility, with notes and `SHA256SUMS`.
* **Update**: [Usage](usage.md): `v0.24.0` is tagged on `35e267f` (the owner's approval, "Approve both", 2026-12-05 about 08:25 IST); `main` is there. `dev` is ahead (KU-036, `prepush.sh`, the Tauri DEV caches, the Hindi approvals) for the next tag.
* **Update**: [Hindi style guide](hindi-style.md): "सिस्टम डिफ़ॉल्ट" (System default), "लाइट" (Light) and "डार्क" (Dark) are approved by the owner ("Approve all three", 2026-12-05); no Hindi term is left on owner review for the theme.
* **Update**: [Hindi style guide](hindi-style.md): Appearance is "दिखावट", replacing "रूप-रंग" (now avoided), approved by the owner on 2026-12-05. System default, Light and Dark stay owner review.
* **Update**: [App updates](app-update.md) (on `dev`, untagged): the signed in-place install mounts with `diskutil image attach` and lets go with `diskutil eject`, falling back to `hdiutil` on older macOS; a warning on stderr is never a failure (KU-036), in Rust and Kotlin.
* **Add**: [Usage](usage.md#the-local-check-before-a-push): `scripts/prepush.sh`, the template for the local check before every push (Kotlin, Tauri, TypeScript), with ks-utility's own config (on `dev`, untagged; the owner, 2026-12-05).
* **Add**: [Release workflow](release-workflow.md#faster-tauri-dev-builds) (on `dev`, untagged): `ci-workflow` and `ci-passed` in `tauri-app-release-check.yml`, the composite action `tauri-dev-cache` (rust-cache and the WiX cache, DEV builds only), and `paths-ignore` for docs-only pushes on `ci.yml`.

# 2026-12-04

* **Update**: [Theme mode](plan-theme.md): the owner's split (ks-utility owns the logic, the live system follow and the labels; each app builds its own control, always in Settings, then Appearance, then Theme, and owns its colours), the rollout (every app; JaiPlayer, StreamFlix and Download Manager first; a `ks-suite-check` rule later) and `ThemePreference` (Kotlin) and `createThemeStore` (TypeScript). [Rust signed updates](plan-rust-signed-update.md): Download Manager's build carries both, one pin.
* **Add**: [Theme mode](plan-theme.md) (on `dev`, untagged): implemented, the helpers only (no app uses them): Kotlin module `utility-theme` (`ThemeMode`), TypeScript `theme.ts` (`applyTheme`, subpath `ks-utility/theme`), Rust `theme`, the catalogue keys `common.theme.title|system|light|dark` in English and Hindi (three new Hindi terms, owner review). The plan's two owner questions (first apps, suite rule) stay open.
* **Update**: [Rust signed updates](plan-rust-signed-update.md) (on `dev`, untagged): implemented. `ed25519-dalek =2.2.0` (released 2025-07-09), `default-features = false`, optional behind the feature `signed-update`. **Recorded tree** (`cargo tree -e normal --features signed-update --target all --prefix none --locked`; the default build has none): block-buffer 0.10.4, cfg-if 1.0.5, cpufeatures 0.2.17, crypto-common 0.1.7, curve25519-dalek 4.1.3, curve25519-dalek-derive 0.1.1 (proc macro), digest 0.10.7, ed25519 2.2.3, ed25519-dalek 2.2.0, fiat-crypto 0.2.9, generic-array 0.14.7, libc 0.2.191, proc-macro2 1.0.107, quote 1.0.47, sha2 0.10.9, signature 2.2.0, subtle 2.6.1, syn 2.0.119, typenum 1.20.1, unicode-ident 1.0.27; none builds C or assembly. `rust/tests/dependencies.rs` fails on any other crate. Also: `app_update::signature` and `install::install` (Rust), `INSTALL_QUIT_AFTER_MS` and the `"installing"` and `"refused"` results (TypeScript, the catalogue keys were already there), signing in `tauri-app-release-publish.yml` with the `try-update-key` rehearsal job, and the Rust CI job on Ubuntu and macOS with the feature.
* **Update**: [Dependencies](dependencies.md): a third named exception, `ed25519-dalek` (verification only, optional behind the `signed-update` feature) for signed Mac updates in Rust (the owner).
* **Add**: [Rust signed updates](plan-rust-signed-update.md): approved plan (the owner).
* **Add**: [Theme mode](plan-theme.md): approved plan; its two open owner questions stay open.
* **Update**: [ks-suite-check](suite-check.md) (on `dev`): the Issue ledger rule (`specs/issues.md`, `// issue: XX-NNN` markers in tests); ks-utility's own [issue ledger](issues.md) is backfilled with 33 rows since 2026-11-30.
* **Update**: [App updates](app-update.md) (on `dev`): every Mac update message (both handed ones and the in-place `installing`) tells the user to choose Done, not Move to Trash, then Open Anyway in Privacy & Security (the owner, after losing JaiPlayer 1.15.0 twice).
* **Update**: [Usage](usage.md): `v0.23.0` (`d4a6b00`) and `v0.23.1` (`954810d`) are tagged; `main` is at `954810d`.
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): loading ends at the first drawn frame (no MediaTek hold) and never shows over a playing picture (the owner, JaiPlayer on the Google TV).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): a loading state instead of a black picture after Home and while the media opens: `PlaybackState.pictureReady`, no Play until a frame is drawn; the silent-frame attempts (`caf6e84`, `cfd285d`) are reverted (the owner).

# 2026-12-03

* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the Fill badge on a phone is under the title, not over the play button.
* **Update**: [Playback contract](playback-contract.md) (on `dev`): the Android engine also logs each seek and position jump (milliseconds and reason codes only).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): MediaTek 4K VP9 rows covered by the 16-row rule even with a correct crop; a paused picture is drawn again when the surface returns after Home (KS StreamFlix's TV findings).

# 2026-12-02

* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the TV resume card stays on one row with a large system font; the Fill badge on TV and desktop is under the title, clear of subtitles (KS JaiPlayer).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the phone queue rows end in an ellipsis, and a long dotted name on the resume card breaks after its dots (KS JaiPlayer).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): desktop subtitles keep their size when the picture is filled (the owner, via the next-build list).

# 2026-12-01

* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the TV Fit/Fill button is named while focused; subtitles keep their fitted size in Fill; MediaTek VP9 rows are covered only where the decoder's picture is taller than the stream.
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the broken bottom rows of MediaTek's VP9 decoder are covered (KS StreamFlix's TV finding).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): on Android subtitles keep their size and place in Fill (KS StreamFlix's TV finding).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the media Play key only plays and the Pause key only pauses.
* **Update**: [Playback contract](playback-contract.md) (on `dev`): on Android a phone call pauses playback and nothing starts during one; the engine logs why playback stopped by itself (the owner).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the Fit/Fill icon is a square's four corners; the Queue and speed panels are opaque; a phone's controls keep clear of system bars a swipe reveals.
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): a Fit/Fill button of its own on phone, TV and desktop, wherever there is a picture (the owner).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): a swipe from the top or bottom edge changes no volume or brightness, and picture-in-picture shows no gesture bar (KS JaiPlayer's finding).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): a file's only audio track is named by number, never by language, on the Audio button and in the list (the owner, "Hide the language whenever a file has only one audio track").
* **Update**: [Shared player screen](playback-ui.md): songs have no Skip intro or credits buttons; the ±10 s buttons stay (wording only).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): subtitles clear the controls as measured on every screen; both resume answers show on an upright phone; a Sound level's name is no longer cut with large text.
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): on TV, subtitles stand above a control bar whose choices wrapped to two rows (KS JaiPlayer's finding).
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the TV resume hint follows the focused button.
* **Update**: [App updates](app-update.md) and [Release workflow](release-workflow.md) (on `dev`): the suite's two update keys are in `DesktopInstaller`; the secret is `KS_UPDATE_KEY`; without it a release goes out unsigned.
* **Update**: [App updates](app-update.md) and [Release workflow](release-workflow.md) (on `dev`): signed updates: the release workflow signs `SHA256SUMS`, and a Mac app installs the update itself.
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): songs on the shared player (U21): song controls and a queue, music videos as video, a cover view for songs without a picture.
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): the Sound panel's Auto choice stands beside Custom equalizer and the compare hint has its own line, so they no longer meet on a TV.
* **Update**: [Shared player screen](playback-ui.md) (on `dev`): on desktop too, subtitles stand above the control bar.
* **Update**: [Playback contract](playback-contract.md) and [Shared player screen](playback-ui.md) (on `dev`): the engine says when media cannot be sought and counts refused seeks; the screen says both.
* **Update**: [Playback contract](playback-contract.md) "Seeking" (on `dev`): Android seeks Matroska files that name their Cues only in a chained SeekHead.

# 2026-11-30

* **Creation**: [Progress](progress.md): the checkpoint after `v0.22.0`, with phase 2's list.
* **Update**: [Release workflow](release-workflow.md) (on `dev`): a DEV build fails on the release's version check, allowing for its own DEV version.
* **Update**: [Release workflow](release-workflow.md) (on `dev`): the Windows build makes the app image the version check reads; a DEV build warns when there is none (KS StreamFlix's `windows-v1.5.1` release).
* **Update**: [Release workflow](release-workflow.md) "macOS runners" (on `dev`, for the next tag): one Mac job per Kotlin release, a named failure when no Mac runner comes, and the engine's Mac check left out of the release pull request.
* **Update**: [Usage](usage.md): `v0.22.0` tagged at `d937932` at 21:10 IST with the owner's approval in the ks-utility session ("Yes, tag d937932", to the question naming it the day's second tag and without GitHub's Mac check); `main` fast-forwarded and pull request #2 is merged. GitHub twice gave the engine's macOS job no runner; its steps passed on the owner's Mac (69 tests, none failed).
* **Update**: [Shared player screen](playback-ui.md): the Audio button is always shown, named with its language and track count; a phone's Audio, Subtitles and Sound buttons carry words (the owner).
* **Update**: [Shared player screen](playback-ui.md): the phone's volume and brightness show as vertical bars that go 5 s after the finger; a drag is no longer cut off, leaving its number on screen (the owner's test of JaiPlayer).
* **Update**: [Shared player screen](playback-ui.md): playback pauses while the audio, subtitle or speed panel is open and plays on afterwards, on by default; the Sound panel keeps playing (U2h).
* **Update**: [Shared player screen](playback-ui.md): the phone's seek bar ends where it is let go (the video's sideways gesture also seeked, so it jumped back), is taller and readable on white; the dimming covers the cutout side; the 2× badge clears a long title (StreamFlix's tests).
* **Update**: [Shared player screen](playback-ui.md): on TV and desktop, lines under each other stand 10 apart, so a focused line's ring no longer runs into the next one (the owner's TV test of StreamFlix).
* **Update**: [Release workflow](release-workflow.md): a DEV build uploads each system's files before its tests (a red test still fails the run); AABs are built only with the new `build-aab` input.
* **Update**: [Shared player screen](playback-ui.md): on a phone held upright the play buttons stand below the picture, so they no longer cover subtitles (StreamFlix's finding).
* **Update**: playback engine: desktop audio and subtitle tracks carry the language the file states, so the lists name them as on Android (JaiPlayer's finding).
* **Update**: [Shared player screen](playback-ui.md): on TV, Play takes the focus when the focused button goes (JaiPlayer's finding).
* **Update**: [Shared player screen](playback-ui.md): fixes from StreamFlix's tests: the chosen line, TV focus, a phone held upright, subtitles above the controls (the engine's new `LocalSubtitleBottomInset`).
* **Update**: [Release workflow](release-workflow.md): clean download counts: no draft is downloaded, DEV builds fetch no published file, and a last job attaches `download-baseline.json`.
* **Update**: [Shared player screen](playback-ui.md): Android's Back goes to the screen once per press (it closed the whole player on a phone); `activity-compose` noted in [dependencies](dependencies.md); what was checked on a Pixel 11 and the emulators.
* **Update**: [Shared player screen](playback-ui.md): the subtitle list as the owner's proposal B (U2f), language-only track names, and the two lists public for the apps' pages.
* **Update**: [Audio effects](playback-audio-effects.md): the modes offered on the desktop, where Auto plays videos as Original (confirmed by the orchestrator).
* **Update**: [Shared player screen](playback-ui.md): the desktop Sound panel offers only what its engine does well (the plan's U2e).
* **Update**: [Shared player screen](playback-ui.md): an Android sample host, and what was checked on the Android TV emulator.
* **Update**: [Shared player screen](playback-ui.md): the custom equalizer in the Sound panel; "near the end" for resume is less than 2 minutes or less than 5% (the orchestrator's answer).
* **Update**: [Shared player screen](playback-ui.md): the Sound panel (the plan's U2c and U2d), to the approved mockup.
* **Update**: [Audio effects](playback-audio-effects.md): loudness-matched modes (not met on desktop), compare, tuning per output, Auto, measured tests and the by-ear list (the shared screen plan's U2c and U2d).
* **Update**: [Shared player screen](playback-ui.md): built to the approved mockups; speeds, track lists, Back, resume or start over and position reports (the plan's U2a and U2b).
* **Creation**: [Shared player screen](playback-ui.md): `kotlin/playback-ui` made from KS JaiPlayer's screen (the owner's approved plan), untagged, used by no app. [ks-suite-check](suite-check.md): ks-utility itself fails on an app's package. [Dependencies](dependencies.md): the screen's Compose libraries.
* **Update**: playback engine: `PlaybackState.chapters` (name and start), read on desktop; Android gives none.
* **Update**: [Usage](usage.md): `v0.21.0` tagged at `da1b867` with the owner's approval ("Yes, tag da1b867" in the ks-utility session; "da1b867 now" in the orchestrator session, as it relayed). No release pull request records it: `main` fast-forwarded to the commit while `dev` was already ahead. What came after that commit (two desktop apps, Gradle properties, build secrets, one module per helper, the DEV loop, budgets, the engine fixes) is for `v0.22.0`; the specs say so.
* **Update**: playback engine ([contract](playback-contract.md), [module](playback-module.md), [progress](playback-progress.md)): `stop()` frees frame buffers only once libVLC has stopped; desktop reads a stream's HDR information; a stream that does not start within 30 s is `Network` with the new field `timedOut`.
* **Update**: [Release workflow](release-workflow.md) "Beta platforms and known limits" and "Tauri: release tools on a DEV pin" (new, drafted in the orchestrator session).
* **Update**: [Release workflow](release-workflow.md): `gradle-properties` is for DEV builds only; "Build secrets" (new): the optional `TMDB_API_KEY`.
* **Update**: [Release workflow](release-workflow.md) "Desktop shrinking and start-up" and "Measuring" (new, for the next tag): the suite's budgets' shared part: `kotlin/desktop/`, `typescript/tools/measure.sh`, and "Size budgets" (`size-budgets`). The libVLC plugin list is the engine's, unchanged.
* **Update**: [Release workflow](release-workflow.md): the rest of the faster DEV loop for the next tag: the `platforms` input, the Tauri DEV cache action and "The local DEV loop" (`typescript/tools/dev-loop.sh`); [ks-suite-check](suite-check.md) also checks the ref of ks-utility's actions.
* **Update**: [One module per helper](plan-modules.md) implemented on `dev` for `v0.22.0`, the owner's decision to include it; [Usage](usage.md): the modules and TypeScript subpaths; [ks-suite-check](suite-check.md): published modules only, and no app depends on another.
* **Update**: [Release workflow](release-workflow.md) "Gradle properties" (new, for the next tag): the `gradle-properties` input; one `release.yml` can build one desktop app by default and several on request. Asked for by `ks-streamflix`.
* **Update**: [Release workflow](release-workflow.md) "Two desktop apps from one tag" (new, for the next tag): the `desktop-apps` input builds, drafts and verifies each app by itself; [App updates](app-update.md): `forDesktopApp` (Kotlin, TypeScript). Asked for by `ks-streamflix` (phase 2, train 2A).

# 2026-11-29

* **Update**: [One module per helper](plan-modules.md) approved by the owner; implementation waits for StreamFlix phase 1's release and the playback-engine switch.
* **Update**: [One module per helper](plan-modules.md) corrected by the KS-Suite orchestrator session (Rust's modules, the shared JSON reader as `utility-json`, coordinates, the engine's name kept); still a draft awaiting the owner's approval.
* **Update**: [One module per helper](plan-modules.md) replaced by the KS-Suite orchestrator session's draft (still awaiting the owner's approval).
* **Creation**: [One module per helper](plan-modules.md), a draft plan awaiting the owner's approval; no code, layout or workflow changes.
* **Update**: [Release workflow](release-workflow.md) "macOS: Apple silicon only" (new, for the next tag, the owner's rule for every app): no Intel or universal macOS build, DEV or release; `mac-intel: true` fails; [ks-suite-check](suite-check.md) fails an app that still builds one; [App updates](app-update.md): an Intel Mac sees no newer version in an Apple silicon only release.
* **Update**: [Playback engine progress](playback-progress.md) (new): the open engine work taken over, and a crash seen once in CI.
* **Update**: the [playback engine](playback-module.md) moved here from KS JaiPlayer with its history (`kotlin/playback-engine`, packages `com.ks.utility.playbackengine`, untagged), with its [contract](playback-contract.md), [audio effects](playback-audio-effects.md), [licences](playback-licences.md) and [benchmark](playback-benchmark.md); the owner's exceptions for it are in `CLAUDE.md` and [Dependencies](dependencies.md).
* **Update**: [Release workflow](release-workflow.md) "Faster DEV builds": `native-cache-env` names a variable the app's build reads for a cache folder kept between DEV builds (never set in a release).
* **Update**: [Release workflow](release-workflow.md) "Faster DEV builds" (new, for the next tag): DEV builds write and read Gradle's cache and an optional native cache, and may leave out tests the app's CI passed for the commit; releases and production rehearsals use no cache and always test.
* **Update**: [Usage](usage.md): `v0.20.0` tagged at `d735e0a`, with the owner's approval of that commit.
* **Update**: fix in both release workflows ([Release workflow](release-workflow.md) "Production rehearsal"): the rehearsal's draft names no target commit; the first rehearsal stopped there with HTTP 403.
* **Update**: the next tag is `v0.20.0` (new behaviour raises MINOR); the specs name it. [Release workflow](release-workflow.md) "Production rehearsal": it waits for the `production` approval before anything is signed, and keeps no production-signed file as an artifact (encrypted between jobs, kept only in the draft).
* **Update**: [Release workflow](release-workflow.md) "Production rehearsal" (new, for the next tag, the owner's condition): a manual run with `production-commit` builds the production variant, drafts, verifies and deletes the draft, with no tag or publish. [App updates](app-update.md): the TypeScript and Rust updaters never give a phone the TV APK, as the spec and the Kotlin one already said.
* **Update**: [Release workflow](release-workflow.md) "Draft, verify, publish" (new, for the next tag, the owner's decision): both release workflows create a draft release, verify those exact files (version, identity, signing, `SHA256SUMS`, attestations, the updater now and in the previous release, install and start), publish only after the verification and the owner's approval, check the releases API afterwards, and delete a draft that fails. [ks-suite-check](suite-check.md): production IDs and names, and an msi's `upgradeUuid`.
* **Update**: [Release workflow](release-workflow.md) "DEV builds, approval and production" and "The built version" (new, for the next tag): a release no longer gets `ksDevVersion` (Kotlin) or `dev-version` (Tauri), and fails before publishing when a built file reports a DEV version or not the tag's (`typescript/tools/release-version.mjs`; Tauri: file names). [ks-suite-check](suite-check.md): a build file that reads `ksDevVersion` must read `ksVariant`. Found in KS JaiPlayer 1.12.0.

# 2026-11-28

* **Update**: [Rules](rules.md) is now a pointer to `CLAUDE.md` "Rules (non-negotiable)", the one place the rules are kept (the development-tools sentence moved there). `CLAUDE.md` "Working efficiently": targeted search by default, graphify only where it is proven to save tokens.
* **Update**: fix in the release workflows (no spec change): the ks-suite-check step no longer stops silently when the app is pinned at an untagged ks-utility commit (a `grep` with no match under `pipefail`); a Tauri commit pin is reported as `commit <sha>`. Found by KS JaiPlayer's DEV build.
* **Update**: [ks-suite-check](suite-check.md) and [Release workflow](release-workflow.md): Tauri apps too may pin a ks-utility `dev` commit in a DEV build (`#<commit>`, `rev = "<commit>"`); a commit pin fails a release and a branch pin always fails (before, a Tauri commit pin went unnoticed).
* **Update**: [ks-suite-check](suite-check.md) and [Release workflow](release-workflow.md): a DEV build may pin ks-utility at a commit on its `dev` ahead of the newest tag, to try unreleased ks-utility work in one app first; the move never moves a pin backwards.
* **Update**: [Hindi style guide](hindi-style.md): the term table has a Description column (optional, `description` in `lang/hindi-terms.json`), a short Hindi explanation an app may show under the word; first for Original and Passthrough, given by the owner.
* **Update**: [Hindi style guide](hindi-style.md): the owner approved KS JaiPlayer's 9 audio terms as proposed (Equalizer, Preset, Effect, Bass, Dialogue, Music, Custom, Original, Passthrough). No term is left for owner review.

# 2026-11-27

* **Update**: [Hindi style guide](hindi-style.md): 9 terms from KS JaiPlayer added for owner review (Equalizer इक्वलाइज़र, Preset प्रीसेट, Effect इफ़ेक्ट, Bass बेस, Dialogue डायलॉग, Music म्यूज़िक, Custom कस्टम, Original (unprocessed audio) ओरिजिनल, Passthrough पासथ्रू), in the table and `lang/hindi-terms.json`.
* **Update**: [Usage](usage.md) "Versioning" and `CLAUDE.md`: a ks-utility tag is made only with the owner's approval (it replaces "build, test, release, no waiting").
* **Update**: [Usage](usage.md): `v0.19.0` tagged, with the owner's approval.
* **Update**: [Release workflow](release-workflow.md) "DEV builds, approval and production" and [App updates](app-update.md) (for the next tag): the manual run builds the DEV variant (`-PksVariant=dev`, `X.Y.Z-dev+<commit>`, files `<app>-dev-…`), signs Android with the `DEV_KEYSTORE_*` secrets only and fails without them; `isDevBuild` in Kotlin, Rust and TypeScript.
* **Update**: [Release workflow](release-workflow.md) "DEV builds, approval and production" (new section, for the next tag): rehearsals are the DEV build (artifacts named `dev-…`, kept 14 days); the publish step runs in the environment `production` for the owner's approval; every release attaches `SHA256SUMS` and its notes record the ks-utility version and each platform's signing. The Tauri publish workflow takes `ks-utility` and `signing`.
* **Update**: [Release workflow](release-workflow.md): the Gradle jobs of the release workflow and the move set longer network timeouts and more retries, so one lost request no longer makes Gradle drop a repository (for the next tag).
* **Update**: [Usage](usage.md) "Versioning": ks-utility tags at most once a day, collecting changes on `dev`; an urgent security fix is the only exception.
* **Update**: [Release workflow](release-workflow.md) "Moving to the newest ks-utility" and [Usage](usage.md): `v0.18.4` tagged: a push rejected because `dev` moved during the tests is put on top of the new `dev` and retried.
* **Update**: [Usage](usage.md) "Kotlin apps": `v0.18.3` tagged; the Kotlin build also resolves from Google's mirror of Maven Central.
* **Update**: [Usage](usage.md): `v0.18.2` tagged.
* **Update**: [Release workflow](release-workflow.md) "Moving to the newest ks-utility": an issue for a failed commit or push after passing tests says so; repository_dispatch and the daily run use the caller on the app's main.
* **Update**: [Usage](usage.md): `v0.18.1` tagged.
* **Update**: [Release workflow](release-workflow.md) "Moving to the newest ks-utility": the move restores Gradle's cache, retries the tests once after a download failure, and names a download failure as such in its issue.
* **Update**: [Usage](usage.md): `v0.18.0` tagged.
* **Update**: [Release workflow](release-workflow.md) "Which version an app calls" (new section) and [ks-suite-check](suite-check.md): apps call the shared workflows at `@main` (the owner's decision: always the newest release, no token with "Workflows: write"); ks-utility's `main` moves only with a tag; a shared-workflow change is rehearsed from an app at `@dev` before its tag. The move no longer uses `KS_WORKFLOWS_TOKEN`.
* **Update**: [Usage](usage.md): `v0.17.0` tagged.
* **Update**: [App updates](app-update.md) "How each platform installs": the TypeScript store's `Opened` has `"macos-closes"` for the desktop helper's disk image (note `openedMacCloses`), and `MAC_QUIT_AFTER_MS`.
* **Update**: [Release workflow](release-workflow.md) "Moving to the newest ks-utility": the caller example passes `KS_WORKFLOWS_TOKEN` in block form; the inline `{ KS_WORKFLOWS_TOKEN: ${{ … }} }` is not valid YAML.
* **Update**: [Usage](usage.md): `v0.16.0` tagged.
* **Update**: [ks-suite-check](suite-check.md) and [Release workflow](release-workflow.md) "Moving to the newest ks-utility": the app's calls of ks-utility's shared workflows must be at the newest tag; the move changes them too when the caller passes `KS_WORKFLOWS_TOKEN` (GitHub's own token may not change workflow files).
* **Update**: [Usage](usage.md): `v0.15.0` tagged.
* **Creation**: [ks-suite-check](suite-check.md) added: the conformance check both release workflows run before building (platform folders, versions from the tag, no tracking SDKs, the app's own icons, language files, ks-utility's updater, the newest ks-utility pin), with one exception an app can state (`no-updater`).
* **Update**: [App updates](app-update.md) "How each platform installs": the desktop helper (`DesktopInstaller`, `app_update::install`) quarantines and opens the disk image, then the app quits after 6 s so Finder can replace it; Windows unchanged; new text `common.appUpdate.openedMacCloses`, `openedMac` kept.
* **Update**: [Release workflow](release-workflow.md) "Moving to the newest ks-utility": `ks-utility-bump.yml` moves an app's pin, tests and pushes to dev, or opens an issue; `notify-apps.yml` tells the apps about a new tag.

# 2026-11-26

* **Update**: [Usage](usage.md), [App updates](app-update.md), [Release workflow](release-workflow.md) and the README: links to the suite repository use its new name, `kumasumit/ks-suite`.
* **Update**: [Usage](usage.md): `v0.14.0` tagged (shared Tauri release workflows).
* **Update**: [Release workflow](release-workflow.md) "Tauri apps": `tauri-app-release-check.yml` and `tauri-app-release-publish.yml`, the checks before and the attesting and publishing after the Tauri apps' own build jobs.
* **Update**: [Usage](usage.md) and [rules](rules.md): every app moves to the newest ks-utility tag before each of its releases, in its own commit (the suite's release cycle).
* **Update**: [Usage](usage.md): `v0.13.2` tagged (Currency and Default approved).
* **Update**: [Hindi style guide](hindi-style.md): the owner approved Currency करेंसी and Default (setting) डिफ़ॉल्ट. No term is left for owner review.
* **Update**: [Usage](usage.md): `v0.13.1` tagged (Hindi terms from KS Expense Manager).
* **Update**: [Hindi style guide](hindi-style.md): 2 terms from KS Expense Manager added for owner review (Currency करेंसी, Default (setting) डिफ़ॉल्ट), in the table and `lang/hindi-terms.json`.
* **Update**: [Usage](usage.md): `v0.13.0` tagged (KS TV Launcher's Hindi terms approved; अनपिन करें avoided).
* **Update**: [Hindi style guide](hindi-style.md): the owner reviewed and approved KS TV Launcher's 15 terms. Changed: Pin (to Home) होम स्क्रीन पर जोड़ें, Unpin होम स्क्रीन से हटाएं (avoid अनपिन करें), Home (screen) होम स्क्रीन. No term is left for owner review.
* **Update**: [Usage](usage.md): `v0.12.1` tagged (पैनल allowed for Panel).
* **Update**: [Hindi style guide](hindi-style.md): Pane stays हिस्सा but no longer avoids पैनल; Panel पैनल added, approved (the owner: पैनल is right for a panel, the change is only for a pane).
* **Update**: [Usage](usage.md): `v0.12.0` tagged (44 Hindi terms approved; new words to avoid).
* **Update**: [Hindi style guide](hindi-style.md): the owner reviewed and approved 44 terms (app updates, KS Expense Manager, KS Vault, KS Forge). Changed: Amount राशि (avoid रकम), Transport यातायात (avoid ट्रांसपोर्ट), Shopping खरीदारी (avoid शॉपिंग), Health स्वास्थ्य (avoid सेहत), Over (budget) बजट से ज़्यादा, Title avoids टाइटल, Pane हिस्सा (avoid पैनल), Split avoids बाँटें. KS TV Launcher's 15 terms are still for owner review.
* **Update**: [Usage](usage.md): `v0.11.2` tagged (Hindi terms from KS TV Launcher).
* **Update**: [Hindi style guide](hindi-style.md): 15 terms from KS TV Launcher added for owner review (Subscription सब्सक्रिप्शन, Pin (to Home) पिन करें, Unpin अनपिन करें, Wallpaper वॉलपेपर, Weather मौसम, Renewal रिन्यूअल, Reminder रिमाइंडर, Storage स्टोरेज, Uninstall अनइंस्टॉल करें, Screensaver स्क्रीनसेवर, Input (HDMI) इनपुट, Home (screen) होम, Notification नोटिफ़िकेशन, Display डिस्प्ले, Control Center कंट्रोल सेंटर), in the table and `lang/hindi-terms.json`.
* **Update**: [Usage](usage.md): `v0.11.1` tagged (Hindi terms from KS Expense Manager).
* **Update**: [Hindi style guide](hindi-style.md): 5 more terms from KS Expense Manager added for owner review (Budget बजट, Result नतीजा, Results नतीजे, Left (remaining) बाकी, Over (budget) ज़्यादा), in the table and `lang/hindi-terms.json`; Filter फ़िल्टर was already in it.
* **Update**: [App updates](app-update.md) and [Usage](usage.md): `v0.11.0` tagged: the Google TV platform in Rust and TypeScript (`google-tv-` tags, the TV build) and a Chrome platform in all three languages (`chrome-` tags, no installer file).
* **Update**: [Usage](usage.md), [App updates](app-update.md), [Release workflow](release-workflow.md), the README and two Kotlin doc comments: the GitHub owner is now `kumasumit` (was `kumarsumit17`); apps call `kslabs-apps/ks-utility/.github/workflows/kotlin-app-release.yml@<tag>`.

# 2026-11-25

* **Update**: [App updates](app-update.md) "Platform tags" and [Release workflow](release-workflow.md): the "not used for now" note is removed; every app, one-platform apps included, releases with platform tags again.
* **Update**: [Usage](usage.md): `v0.10.1` tagged (Hindi terms from KS Vault and KS Forge; platform tags not used for now).
* **Update**: [App updates](app-update.md) "Platform tags" and [Release workflow](release-workflow.md): the suite does not use platform tags for now (one plain `vX.Y.Z` tag releases all of an app's builds); the `v0.10.0` helpers stay, unused.
* **Update**: [Hindi style guide](hindi-style.md): 13 terms from KS Forge added for owner review (Tab टैब, Pane पैनल, Split बांटें, Terminal टर्मिनल, Shell शेल, Theme थीम, Shortcut शॉर्टकट, Font फ़ॉन्ट, Command palette कमांड पैलेट, Shell integration शेल इंटीग्रेशन, Scrollback स्क्रॉलबैक, Accent colour मुख्य रंग, Appearance रूप-रंग), in the table and `lang/hindi-terms.json`.
* **Update**: [Hindi style guide](hindi-style.md): 7 terms from KS Vault added for owner review (Vault वॉल्ट, Pattern पैटर्न, Lock लॉक, Unlock अनलॉक करें, Title शीर्षक, Encrypt एन्क्रिप्ट, Dot बिंदु), in the table and `lang/hindi-terms.json`.
* **Update**: [Usage](usage.md): `v0.10.0` tagged (platform tags).
* **Update**: [App updates](app-update.md) "Platform tags" and [Release workflow](release-workflow.md): an app's platforms may have their own versions, tagged `android-v…`, `google-tv-v…`, `mac-v…`, `windows-v…`. Kotlin, Rust and TypeScript helpers read the release list (`releasesApiUrl`, `parseReleases`, `evaluateReleases`, `tagVersion`, the release page by tag); the workflow builds only the tagged platform (`platform` input for rehearsals) and does not mark a platform release latest; the bridge release. For `v0.10.0`, not tagged yet.
* **Update**: [Hindi style guide](hindi-style.md): 13 terms from KS Expense Manager added for owner review (Expense खर्च, Amount रकम, Note नोट, Date तारीख, Export एक्सपोर्ट, Spreadsheet स्प्रेडशीट, Food खाना, Transport ट्रांसपोर्ट, Shopping शॉपिंग, Bills बिल, Health सेहत, Entertainment मनोरंजन, Hidden छिपी हुई), in the table and `lang/hindi-terms.json`.
* **Update**: [Usage](usage.md): `v0.9.0` tagged (own translation tools, Crowdin removed).
* **Creation**: [Translation tools](translating.md) added: KS Utility's own translation tools, with no outside service: the translation editor (`lang.mjs translate`, served on 127.0.0.1 behind a token), quality checks, translation memory, glossaries per language (`lang/glossary/<code>.json`), translators' notes and length limits (`_context.json`), outdated and approved texts (`_state.json`), XLIFF export and import, pseudo-localisation (`--pseudo`, `en-XA`) and `lang.mjs status`.
* **Update**: [Translation file format](translation-format.md), [Languages](languages.md), [usage](usage.md), [utilities](utilities.md), [rules](rules.md): Crowdin removed (`crowdin-export`, `crowdin-import`, `toCrowdinSource`, `fromCrowdin` and the Crowdin playbook); `_`-files in a language folder are not languages; XLIFF section; the development tools are not shipped and the editor listens on 127.0.0.1 only.
* **Update**: [Usage](usage.md): `v0.8.0` tagged (more languages, Crowdin conversion).
* **Creation**: Translating in Crowdin (`crowdin.md`, removed later the same day) added: one Crowdin project for the suite, the owner's one-time setup, `crowdin.yml` and the sync steps.
* **Update**: [Translation file format](translation-format.md), [Languages](languages.md), [usage](usage.md), [utilities](utilities.md): any number of languages (one file per language code; English and Hindi required, others partial), fallback through the region to English, the check for every language (plural forms per language, digits 0-9), one Android/Compose `values-…` folder per language, `crowdin-export` and `crowdin-import`, Kotlin `LanguageRules` for 28 languages checked against `Intl`.

# 2026-11-24

* **Update**: [Release workflow](release-workflow.md) and [Usage](usage.md) (`v0.7.0`): `play-build-type` makes each AAB the Google Play build (no in-app updater, no `REQUEST_INSTALL_PACKAGES`); the APKs stay the GitHub build. `mac-intel` adds an Intel dmg (`-macos-x64.dmg`) built on the `macos-15-intel` runner.
* **Update**: [App updates](app-update.md), [Release workflow](release-workflow.md) and [Usage](usage.md) (`v0.6.0`): separate Google TV builds. `UpdatePlatform.GOOGLE_TV` picks the TV APK (`…-google-tv.apk`, else a plain APK) and `ANDROID` never picks a TV build; the workflow's `tv-module` input builds, verifies and publishes `<app>-v<version>-google-tv.apk` and `.aab`.
* **Update**: [Usage](usage.md): `v0.5.0` tagged (Compose resource output, Kotlin `Translator`).

# 2026-11-23

* **Update**: [Translation file format](translation-format.md), [usage](usage.md), [utilities](utilities.md): `lang.mjs compose` writes string resources escaped for Compose Multiplatform (no `\'`, `\"`, `\@`, `\?` or `%%`, which Compose showed as typed); Kotlin look-up `com.ks.utility.lang.Translator` (moved from `ks-streamflix`).
* **Update**: [Usage](usage.md): `v0.4.2` tagged (docs only: attestation check with `--signer-workflow`).
* **Update**: [Shared release workflow](release-workflow.md): how to verify an attestation (`--signer-workflow` names this workflow).
* **Update**: [Shared release workflow](release-workflow.md), [usage](usage.md): `v0.4.1` fixes the Android file names (a signed APK was named `-UNSIGNED`, so `ks-jaiplayer` v1.0.0's publish check stopped and nothing was released); `v0.4.0` is not to be used.
* **Update**: [How apps depend on KS Utility](usage.md): tag `v0.4.0` (shared release workflow).
* **Creation**: [Shared release workflow](release-workflow.md) added: `.github/workflows/kotlin-app-release.yml`, one reusable release workflow for the five Kotlin apps (Android, Google TV, macOS, Windows), with the signing check (moved here from `ks-tv-launcher`) embedded in it.
* **Update**: [App updates](app-update.md): apps with no network access (`ks-vault`, `ks-expense-manager`) have no check; their section shows the version and a Get the new version link that opens in the browser.
* **Creation**: [App updates](app-update.md) added: the shared behaviour of every app's update check (daily GitHub `releases/latest` request with a switch, version rules, asset matching per platform, GitHub `sha256:` digest required, never for `0.0.0`, privacy note), the "App updates" section, how macOS, Windows, Android and the Chrome extension install, and the API per language (`v0.3.0`).
* **Update**: [Utilities](utilities.md): Rust `app_update` and `sha256`; TypeScript app-update helpers and `createUpdateStore`; the first Kotlin helpers (`com.ks.utility.appupdate`); shared texts `common.appUpdate.*` (`v0.3.0`).
* **Update**: [Hindi style guide](hindi-style.md): 6 terms for app updates (App ऐप, Install इंस्टॉल करें, Installer इंस्टॉलर, Check जांच करें, Disk image डिस्क इमेज, Unknown apps अनजान ऐप), marked for the owner's review.
* **Update**: [How apps depend on KS Utility](usage.md): tag `v0.3.0`.

# 2026-11-21

* **Update**: [Hindi style guide](hindi-style.md): the owner's final review: every term approved with its current Hindi (इजाज़त, दिक्कत, इंतज़ार में, MP4 को पहले चुनें, जोड़ने की तारीख among them), except Yes, now हाँ (avoid हां): the one recorded exception to the anusvara spelling; `common.yes` is हाँ (`v0.2.4`).
* **Update**: [Hindi style guide](hindi-style.md): 5 terms from ks-download-manager's playlists (Playlist प्लेलिस्ट, Thumbnail थंबनेल, Select all सभी चुनें, Hide छिपाएं, Show दिखाएं), marked for the owner's review (`v0.2.3`).
* **Update**: [Hindi style guide](hindi-style.md): owner's wording: Status is स्टेटस (avoid स्थिति), Temporary folder is टेंप फ़ोल्डर (avoid अस्थायी), both approved; `common.language.system` is सिस्टम की भाषा (`v0.2.2`).
* **Update**: [Hindi style guide](hindi-style.md): 18 terms added from ks-download-manager (Queued, Paused, Size, Progress, Version, Quality, Permission and others), marked for the owner's review.
* **Update**: [How apps depend on KS Utility](usage.md), [Translation file format](translation-format.md): the language-file command is `typescript/tools/lang.mjs`, which runs the TypeScript tool from a temporary copy, because Node does not strip types inside `node_modules` (`v0.2.1`).
* **Creation**: [Translation file format](translation-format.md), [Languages](languages.md) and [Hindi style guide](hindi-style.md) added: every app supports English and Hindi through KS Utility; one JSON format with placeholders and CLDR plurals; shared catalogue in `lang/common`; the language rule (follow the system, allow a choice, remember it); the term list in `lang/hindi-terms.json`, checked against the guide's table.
* **Update**: [Utilities](utilities.md) and [How apps depend on KS Utility](usage.md): translator, language rule, language-file check and Android conversion (`typescript/tools/lang.ts`); Rust `message`, `token_bucket` and `media_type` (moved from `ks-download-manager`); locale-aware `formatBytes`, `formatSpeed`, `formatTimeLeft`; tag `v0.2.0`.
* **Update**: [How apps depend on KS Utility](usage.md), [Rules](rules.md), [Overview](overview.md): apps pin a version tag instead of a raw commit (`v0.1.0` = `f772fa8`); versioning rules (MINOR for new helpers or behaviour changes in 0.x, PATCH for fixes, tags never moved, apps move tags in their own commit); registry publishing deferred.
* **Update**: [Utilities](utilities.md): `parse_http_date` accepts only years 1970..=9999 and `parse_retry_after` returns `None` on overflow; `reserve_free_name` rejects anything but a single file name with `InvalidInput`; `gaps` clips every gap to `[0, size)`.
* **Update**: [Utilities](utilities.md): file names lose invisible format characters, reserved Windows names are matched before the first dot, `Content-Disposition` quoted values may hold `;`, `=` and escapes, `Range::len` saturates, and `write_atomic` documents that it allows one writer per path.
* **Creation**: [Utilities](utilities.md) added. Rust: HTTP-date and `Retry-After`, backoff with full jitter (jitter-only random source), `Content-Range`, `Content-Disposition` file name and percent-decoding, byte-range set, atomic file write, file-name sanitising and free-name reservation. TypeScript: byte, speed and time-left formatting. Moved from `ks-download-manager`.
* **Creation**: [How apps depend on KS Utility](usage.md) added: git submodule and Gradle included build for the Kotlin apps, npm and Cargo git dependencies for `ks-download-manager`.
* **Update**: [Rules](rules.md), [Overview](overview.md) and [Dependencies](dependencies.md): apps now take KS Utility as a pinned dependency instead of copying files; Kotlin, TypeScript and Rust parts added.
* **Initialization**: `specs/` created as an Open Knowledge Format (OKF) v0.2 bundle with this log and `index.md`.
* **Creation**: [Overview](overview.md), [Rules](rules.md) and [Dependencies](dependencies.md) added as drafts.
