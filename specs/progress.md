---
type: Reference
title: Progress
description: The checkpoint of ks-utility's work, where a new session starts.
tags: [progress]
---

# Progress

## 2026-12-19: the shared updater (D67) (on `feat/d67-updater`, untagged, for `v0.33.0`)
- **Behaviour ([app update](app-update.md)):** apps read `updates.json` from the KS Labs site instead of asking GitHub; the switch is off by default; an answer counts for 3 days and a failure for 1; only a check by hand falls back to GitHub's release list. Decided in Kotlin, Rust and TypeScript from the same cases (`shared/app-update/manifest-cases.json`).
- **`utility-app-update-ui` (Compose):** engine, network, "Updates" section, pop-up and installers for Android, Google TV, macOS and Windows. JaiPlayer is the first app on it.
- **Rust:** `lang::{COMMON_EN, COMMON_HI}`, the shared texts for an app without a web page (Karya Code).
- **Breaking:** `STARTUP_DELAY` and `RECHECK_EVERY` are gone. Garuda Downloader, Griha Hub, Potli Zip and Kiran Beam stay on their pin until they move to the shared updater; Agni Forge has to move in the same change, or its privacy text would be wrong.
- **Checked:** all tests of the three languages, the ABI check, and JaiPlayer on the phone and Google TV emulators. **Not checked:** an update installed from a real release, and any real device.

## 2026-12-14 (P1 CI, workflow, cache, and safety optimizations on `dev`, untagged, on top of `84cad49`)
- **`dev-loop.sh` safety (`typescript/tools/dev-loop.sh`):** default macOS install root moved from `/Applications` to `$HOME/Applications/aiDevTest`; added canonical target validation refusing `/Applications*` and `/System*` and `safe_rm_rf` restricting every `rm -rf` to non-empty paths inside `$HOME/Applications/aiDevTest` or `$HOME/`.
- **App dispatch routing (`typescript/tools/affected-apps.mjs`, `.github/workflows/notify-apps.yml`):** added `repoFullName`/`APP_REPOS` (`--repos-json`) so `ks-tv-launcher` dispatches to `kslabs-apps/sushma-tv` while preserving `--json` and `ALL_APPS`, and handled cross-owner dispatch 403/404 gracefully with daily-cron fallback notice.
- **Shared workflow & cache optimizations:** aligned `file-engine.yml` UnRAR cache key (`archive-engine-unrar-...`) with `archive-engine.yml`; replaced `kotlin-app-release.yml` post-job `actions/cache` Gradle deps step with a `lookup-only: true` probe + `actions/cache/save` on miss; set `fetch-depth: 1` on `android`/`mac`/`windows`/`sizes` (`sparse-checkout: specs/` in `sizes`); added docs-only trailing-commit (`specs/**`, `**/*.md`, `docs/**`) fallback to `ci-passed` in `kotlin-app-release.yml` and `tauri-app-release-check.yml`; pinned `Swatinem/rust-cache` in `ci.yml` (`rust` job) and `ks-utility-bump.yml` (`kind == 'tauri'`).
- **Size check (`typescript/tools/size-check.mjs`):** mapped `-windows-x64-setup.exe` NSIS installers to `windowsSetupExe`.

## 2026-12-14: file-engine, playback-engine encrypted media source, and KU-040 (`JP-021`) (on `dev`, untagged, on top of `v0.28.0` / `19f6de1`)
- **`file-engine` (`kotlin/file-engine/`, `com.ks:file-engine`):** standalone plain Kotlin/JVM module with `FileTypeDetector`, clean-room read-only parsers (`TXT`, `MD`, `CSV`, `DOCX`, `XLSX` via `ArchiveEngine` + hardened DTD/entity-disabled StAX/DOM XML, 200 MiB default byte cap), legacy `.doc`/`.xls` OLE2 detection (`DocumentResult.UnsupportedLegacyFormat`), `extractSearchableText`, seekable chunked AES-256-GCM store (`ChunkedAesGcm` `KSENC1` + `KeyWrapper`), unified `FileEngine` facade, and `.github/workflows/file-engine.yml`.
- **Encrypted media playback (`kotlin/playback-engine/`):** added `EncryptedMediaSource`, `SeekableDataSource`, `SeekableDataSourceFactory`, `ChannelSeekableDataSource`, Android Media3 `SeekableEncryptedDataSource` / `EncryptedRoutingDataSourceFactory`, and Desktop libVLC `libvlc_media_new_callbacks` (`CallbackMediaSession`), keeping existing public APIs compatible.
- **Desktop title wrapping (`KU-040` / `JP-021`, `kotlin/playback-ui/`):** updated `DesktopControlsAt` top bar to weighted `Row` spacing + `softWrap = false, maxLines = 1, overflow = TextOverflow.Ellipsis` and capped `AudioOnly` center title to one ellipsized line; regression test in `ScreenTest.kt`.
- **CI & selective notifications:** routed `kotlin/file-engine/` and `.github/workflows/file-engine.yml` to `FILE_APPS = ["ks-streamflix"]` in `typescript/tools/affected-apps.mjs`, and excluded `archive-engine`/`file-engine` from `ci.yml` Kotlin helper fanout in `.github/ci-changes.sh`.

## 2026-12-13: archive-engine Phase 1+2, Hindi terms, affected-apps, and verify polish (on `dev`, untagged, on top of `v0.27.0` / `f895c58`)
- **`archive-engine` Phase 1 (`6fcc506`) & Phase 2 (`2383883`, `933577e`):** standalone Kotlin/JVM module `kotlin/archive-engine/` (`com.ks:archive-engine`) with clean-room ZIP/ZIP64/ZipCrypto/WinZip-AES, `commons-compress` + `xz` backends (`.7z`/`.7z.001`, `.tar*`, `.gz`/`.bz2`/`.xz`), official RARLAB UnRAR `7.3.2` JNI bridge (`RAR_TEST` + `UCM_PROCESSDATA` streaming with zero C++ disk writes), `SecurityGuards`, `SmartExtractPlanner`, and `.github/workflows/archive-engine.yml`. CI run `49115581468` green on `dev`.
- **Hindi glossary terms:** added 8 owner-approved Forge terms (`d7d25f8`) and 4 archive-domain terms (`Archive`, `Extract`, `Compress`, `Overwrite` — marked `owner review`) to `lang/hindi-terms.json` and `specs/hindi-style.md`.
- **Selective app notifications (`typescript/tools/affected-apps.mjs`):** registered `"ks-zipextractor"` in `KOTLIN_APPS`, added `ARCHIVE_APPS = ["ks-zipextractor"]`, and routed `kotlin/archive-engine/` and `.github/workflows/archive-engine.yml` to `ARCHIVE_APPS`.
- **Windows release verification (`typescript/tools/release-verify.mjs`):** `stopProcessTree` waits for the process tree to exit after `taskkill /PID ... /T /F` (with descendant PID polling), and `uninstallWindows` passes `/l*v` to `msiexec /x` with actionable log capture on failure (stripping `Property(S/C)` dumps).

## 2026-12-05: closing the waiting gaps (on `dev`, untagged, on top of `35e267f`)
`67d508d`: `scripts/prepush.sh` ([usage](usage.md#the-local-check-before-a-push)), `ci-workflow`/`ci-passed` and the `tauri-dev-cache` action ([release workflow](release-workflow.md#faster-tauri-dev-builds)), `paths-ignore` on `ci.yml`. CI green. **Not measured:** the 5-minute Tauri DEV build needs an app's build jobs to call the action and pass `ci-workflow`; Download Manager is the first.

## Checkpoint 2026-12-04 (Rust signed updates, theme)

On `dev`, untagged, from the orchestrator's approved plans (the owner, 2026-12-04):
- **[Rust signed updates](plan-rust-signed-update.md)**, implemented: feature `signed-update` (`ed25519-dalek =2.2.0`, verification only), `app_update::signature` and `install::install` (the in-place Mac install), the `cargo tree` guard test, the TypeScript `"installing"` and `"refused"` results, signing and the `try-update-key` rehearsal in `tauri-app-release-publish.yml`, Rust CI on Ubuntu and macOS. KU-035 found and fixed on the way. Tested locally (Rust default and feature builds including the macOS disk-image swap, TypeScript, language check); **not yet run on GitHub and not yet tried in an app**. Download Manager pins the `dev` commit named in the hand-over note, with callers at `@dev`.
- **[Theme mode](plan-theme.md)**, the helpers only (Kotlin `utility-theme`, TypeScript `theme.ts`, Rust `theme`, four catalogue keys); no app uses them. Open for the orchestrator: which apps first, and whether it becomes a suite rule. The Hindi "System default", "Light" and "Dark" await the owner's review.
- Differences from the plan, for the orchestrator: the mount point is our own temporary folder (`-mountpoint`, as Kotlin) instead of `-mountrandom`, so no output is parsed; `install` takes `app_name` for the handed case; a production rehearsal of a Tauri app now waits for the owner's approval in a new job, `try-update-key`.

## Checkpoint 2026-11-30 (end of phase 1)

- **Released:** `v0.22.0` at `d937932` ([usage](usage.md)); `main` is there. The suite's orchestrator reports all eight app releases published.
- **On `dev`, untagged:** `5b01922` and later.
  - [Release workflow](release-workflow.md): one Mac job per Kotlin release (build, then verify the dmg), a named "macOS runner" failure when none comes, and the engine's Mac check left out of the release pull request (`ce3e477`).
  - The Windows build makes the app image the version check reads (`5f4f96f`).
  - A DEV build fails on the release's version check, allowing for its own DEV version (`5b01922`).
- **Checked:** CI, and the Playback engine check on all three systems at `5b01922` (run 46473333804, the Mac job on its runner).
- **Not yet verified:** the release workflow's changes have not run in an app's build. Try them in a DEV build with the app pinned at the `dev` commit and its caller at `@dev`.

## Phase 2

**Pending for the next tag (2026-12-04, on `dev`):** the Issue ledger rule in `ks-suite-check` ([rule](suite-check.md), [ledger](issues.md), 33 KU rows): **every app needs `specs/issues.md` (an empty one passes) before its first release on the tag that ships this rule** (ks-download-manager may release before then); and Gatekeeper tip in `common.appUpdate.openedMac`, `openedMacCloses` and `installing` (every Mac update message) (Done, not Move to Trash, then Open Anyway), English and Hindi; the Hindi keeps the macOS labels in English quotes (not confirmed in Hindi). Not tagged; JaiPlayer and StreamFlix get it with their next pin.

Checkpoint 2026-12-01: the candidate is the `dev` commit "fix(playback-ui): the TV resume hint follows the focus" (after `3dfb211`), untagged, for StreamFlix and JaiPlayer to pin. Checked: the repository's tests; the phone emulator (MKV seek, a file that cannot be sought, songs); the real Mac with the bundled libVLC (subtitles above the controls, the song screen) and a packaged probe app (a foreign signature refused, a signed update installed and reopened). The candidate to pin is `68c0a27` (CI green): the controls are measured on every layout so subtitles stand above them (KS JaiPlayer's finding), the resume answers stack on an upright phone, and Sound level names are no longer cut; checked on the phone sideways and upright and on the 32, 55 and 100 inch emulators. Before it, `fae0a69` (TV resume hint, openssl key tests; CI green). Emulator rounds on it with `sample-host` (release, R8), 2026-12-01, no crash: the API 36 phone (MKV resume at 5:00 and skip, a file that cannot be sought, songs and their queue, the Sound panel opens); Google TV at 55 inch (resume hint by focus, songs, the next song by itself, cannot-seek notice, Sound panel with Auto reached by Right, hint on its own line) and at 32, 43, 50, 65, 75, 85 and 100 inch (resume hint both ways, Sound panel, song screen; 43 and 65 inch had a system font scale of 1.3 left by another session, where the Sound panel scrolls and nothing overlaps). The Pixel and the TV were not available (owner, 2026-12-01). Tag only after the owner passes both apps' hand tests. Later changes: see the next build below.

### Next build, 2026-12-02 (checkpoint, 2026-12-01 night)

The owner moved the next build to 2026-12-02. Round 1 of the next build: code `8844510` (all three CI workflows green, including the libVLC tests on a Mac runner), untagged; sent to the orchestrator, StreamFlix and JaiPlayer on 2026-12-02. **Sent:** `14bcbdd` (round 1's final commit) went to the orchestrator, StreamFlix and JaiPlayer on 2026-12-02; JaiPlayer has pinned it and StreamFlix was pinning it. Round 2 (collected findings, one commit): so far the phone queue rows end in an ellipsis (and the list is as wide as the audio list), and a long dotted file name on the resume card breaks after its dots; both with tests and pictures, not sent. Round 2 also: the TV resume card keeps its time line and both answers on one row with a large system font, and the Fill toast on TV and desktop stands under the title instead of the middle where subtitles are (KS JaiPlayer); tests and pictures, not sent.

All device checks below are on emulators with `sample-host`; nothing in the batch was tried on a real Pixel, TV, Mac window or Windows.

| In the batch, since `0d6f2df` | Checked | Not checked |
|---|---|---|
| Fit/Fill button, four-corner icon | Tests; phone emulator (fills and fits back); 55 inch TV emulator by remote (earlier icon, 16:9 file) | A music video on a device; a Mac window |
| Phone call pauses, nothing starts during one | Phone emulator, simulated call: ringing, play and open during it, no resume after | A real call; an internet call |
| Media Play only plays, Pause only pauses | Tests; phone emulator | A headset; a TV remote |
| Pause reasons in logcat (`playback-engine`) | Phone emulator | - |
| Opaque Queue and speed panels | Tests | Not looked at on a device |
| Phone controls clear of revealed system bars | Phone emulator, bars hidden then swiped in | Three-button navigation |
| Subtitles keep fitted size, laid out against the screen in Fill (Android) | Phone emulator (16:9); 55 inch TV emulator (2.39:1 file: same size and place in Fit and Fill) | A real TV; bitmap subtitles |
| Desktop (libVLC) subtitle text keeps its size in Fill | The Mac, with the bundled libVLC: a test measures the text drawn at half scale and back | A real window with a wide film; Windows |
| TV: Fit/Fill reached by remote, OK toggles, named below the rows while focused | 55 inch TV emulator | A real TV. With five choices and the button, the episodes button wraps to a second row |
| MediaTek VP9: rows covered only where the decoder's picture is taller than the stream | Unit test | **Whether the green line goes.** JaiPlayer saw none on the same files and TV (crop 0 0 3840 2026). With a crop that is correct, as there, nothing is covered: if the line shows with such a crop, it stays open. StreamFlix compares its crop |

- **Unexplained pauses** (one in each app on the Pixel, not reproduced): no cause found. The media keys toggling was one possible path, now closed; read the logged reason if it happens again.
- Also given at `0d6f2df` and still untried: the gesture bar hidden in picture-in-picture; the edge swipe on a real Pixel.

### Released 2026-12-04
`v0.23.0` on `d4a6b00` and `v0.23.1` on `954810d` (the owner passed both apps' DEV builds on the Google TV and the Pixel); `main` is at `954810d`; release PR #3 merged. The apps release on `v0.23.1`. **Open item:** ks-beam's automatic move to `v0.23.0` failed (a paused app; [the run](https://github.com/kslabs-apps/kiran-beam/actions/runs/47230589465), 2026-12-04 05:17 IST): look at it after today's releases, before ks-beam's next release. No bump run for `v0.23.1` had shown in any app when this was written.

### Done in v0.23.1: the loading state (the owner, 2026-12-04)
After Home, or on Resume, the player never starts black: while no frame is on the screen it shows loading and offers Play only once the first frame has loaded (phone and TV). Built on `dev`: `PlaybackState.pictureReady`, Loading.kt, the transport's spinner, keys gated; the two silent-frame commits reverted. Checked: tests, the phone emulator (Home and back, Play returns at once). **Not checked on the TV or the Pixel: the owner judges the real panel.** The owner then saw it show loading long after the frame came back (JaiPlayer 2816ed8 on the Google TV): the 12 s MediaTek hold is gone; loading ends at the first drawn frame or when the position moves on, with an 8 s cap, and the notice never shows over a playing picture.

### Round 4 findings from the Google TV (KS StreamFlix, 2026-12-03), on `dev`, not sent
- **Green line:** on 3840x2026 VP9 the crop is right but the decoder leaves the bottom rows of the right tile green (x from 2048, last ~8 rows). The earlier rule (cover only when the picture is taller than the stream) missed it; MediaTek VP9 pictures of 2000 rows or more now lose the rows past the last whole 16 (10 of 2026, black bars in that film). It showed in 2 of 4 shots, so KS JaiPlayer may not have caught it. To check on the TV with "Aaj Ki Raat" and "KALYANI".
- **Why StreamFlix and not JaiPlayer (2026-12-03, from the two SurfaceFlinger dumps):** same decoder and crop; StreamFlix's video layer is composed by the hardware overlay (DEVICE), JaiPlayer's by the GPU (CLIENT). The overlay reads the unwritten rows; the GPU path does not show them. The row cover trims the picture whichever way it is composed, so both apps are safe; the cause of the different composition is not found.
- **Black picture after Home while paused:** when the surface comes back while paused the engine seeks to where it stands. Emulator: the redraw fires after Home and back; the black picture itself was never seen there. To check on the TV with "Lust Stories".
- **Uneven seek steps with the controls hidden:** not a bug as far as the rule goes: each press is 10 s (30 s and 60 s only for six or sixteen presses in a row within 0.4 s). The measured +15..19 and -7..-3 are 10 s plus the 3 to 9 s of playing that went by before the reading.

### Owner's hand check on real devices
In each app's DEV build on the candidate:
- **TV (55 inch, remote):** the resume question (the hint says "OK resumes" or "OK starts over" by the focused button); the Sound panel (Auto beside Custom equalizer, Left and Right between them, the hint on its own line, all readable from the sofa); an MKV that could not be sought before (for example "The Vvaan") skips and resumes; a video that cannot be sought says so and still plays; a song without a picture (cover, names, queue, Previous and Next, controls stay, Back leaves) and a music video; the next song follows by itself.
- **Pixel:** the same MKV and songs; a song goes on playing with the screen off or the app in the background, with its media notification (the app's own part); the song screen held upright and on its side, with real cover art.
- **Mac:** subtitles stand above the controls while they show and go back after, in a window, full screen, and with the video filling the window; songs.
- **Mac in-app update:** only from the second signed release: the first signed version installs by dragging; then Update installs in `/Applications` and reopens. Check the release page lists `SHA256SUMS.sig` (a warning in the run says why if not).
- **Windows (not tried on real hardware):** subtitles with controls shown; an update still opens the installer.

Known limit seen on the Mac: for a web server that ignores byte ranges, libVLC says it can seek, and a seek ends playback (as before this phase).

- [x] Mac-runner and Windows fixes (on `dev`, above; still to be seen in an app's DEV build).
- [x] In-app updates with our own signature ([app updates](app-update.md#signed-updates), [release workflow](release-workflow.md#update-signature)): `DesktopInstaller.install` (Mac in place; Windows checked, then its installer), `UpdateSignature`, `update-sign.mjs`, signing after the approval. Tried end to end with a packaged probe app on the Mac. The suite's two public keys are in `DesktopInstaller`; the owner set `KS_UPDATE_KEY` in ks-streamflix and ks-jaiplayer (2026-12-01). **Not tried:** the signing steps in a real run (a production rehearsal shows the key path), an app's own build, `/Applications`. Android, Google TV and Windows without a prompt were not built; Rust later.
- [x] MKV seek (`972df28`): Media3 1.12.0-rc01 does the same, so a wrapper hands Media3 the Cues position ([playback contract](playback-contract.md), "Seeking"). Upstream already has open pull requests (androidx/media 3588 among them), so no report was filed.
- [x] Seeking said and refused seeks shown (`cb34a63`): `PlaybackState.seekable`, `refusedSeeks`.
- [x] U21 songs (`e94a7b1`): `EpisodeItem.song`; media session and background stay the apps' ([shared player screen](playback-ui.md)).
- [x] The Audio button always shown (done in `v0.22.0`).
- [x] TV Sound panel overlap (`a3a5636`).
- [x] Mac: subtitles above the controls (`61f81b0`), through libVLC's core; checked with the bundled libVLC.
- [ ] Phone: playback goes on after returning from the app switcher (see the suite's plan).
- [ ] TV resume question: the hint says "OK resumes" while Start over has the focus.
- [ ] Open from earlier: desktop sound modes are not matched in loudness; a Windows HLS stall; `download-baseline.json`'s `earlier` list is for the suite's download report to take off.
- Left alone until the owner asks: the DEV build profile's other speed options.
