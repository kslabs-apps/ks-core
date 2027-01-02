# Changelog

All notable changes to KS Utility. Versions follow [Semantic Versioning](https://semver.org/) and come from git tags.

## [Unreleased]

## [0.44.5] - 2027-01-02

### Fixed
- **Byte-wise UTF-8 journal reading & `.corrupt` dedup (`utility-journal`, `ks_utility::journal`, `KU-090`/`KU-091`):** switched line splitting to byte-wise scanning with strict UTF-8 line decoding, preserving raw invalid-UTF-8 lines verbatim in `user-notes.jsonl.corrupt` on save while keeping `load*` read-only and `fault-journal.jsonl` free of `.corrupt` (`D113`). Deduplicated corrupt sidecar lines on retry and surfaced `SaveNotesResult` plus a warning log when the 5 MiB cap is reached (additive `utility-journal.api` update).
- **Exact-SHA green CI reuse on prod Android/TV tags (`.github/workflows/kotlin-app-release.yml`, `KU-092`):** reused exact-`$GITHUB_SHA` green CI on PROD Android/TV tags (`D1`) while keeping the docs-only fallback DEV-only and cache-disabled untouched (`D45`).
- **Upfront Keychain check via `security -i` stdin (`typescript/tools/mac-keychain.mjs`, `release-build.mjs`, `KU-093`):** moved macOS Keychain verification upfront using hidden TTY input piped via `security -i` stdin (zero `-p` argv), immediate re-lock, ephemeral zeroed `Buffer` passed via stdin pipe to the worker, and a detached `Glass.aiff` + System Events alert (skipped under `NODE_TEST_CONTEXT`) (`D2`).
- **`suite-check.mjs` test marker discovery (`typescript/tools/suite-check.mjs`, `KU-094`):** extended `TEST_FILE` regex to recognize `.test.mjs` and `tests?.rs` (`D3`).
- **Guarded Skia chip strip, ad-hoc re-seal/verify & `whenReady` native-access (`kotlin/desktop/mac-runtime.gradle.kts`, `KU-095`/`KU-096`):** ported guarded `stripOtherChipSkia` failing the build if any wrong-arch `libskiko-macos-*.dylib` remains, wired `create${type}Distributable finalizedBy(strip)` and `mustRunAfter(strip)` on `create${type}Distributable*`, `*PackagedNatives*`, and `*SelfTestCheck*`, checked `codesign -dv` so non-ad-hoc cert signatures are never overwritten while re-signing ad-hoc/unsigned bundles and verifying `codesign --verify --deep --strict`, and added deduplicated `--enable-native-access=ALL-UNNAMED` inside `gradle.taskGraph.whenReady` so Compose Desktop 1.12.2 `afterEvaluate` overwrites do not drop it (`S1`/`R2`).

## [0.44.4] - 2027-01-02

### Fixed
- **OS origin-mark propagation across all archive extraction backends (`archive-engine`, `KU-089` / `B8`, #80):** added `OriginMarkPropagator` and wired `ArchiveEngine`, `ExtractionSession`, `SecurityGuards`, `SevenZBackend`, `SingleFileBackend`, `TarBackend`, `RarBackend`, and `ZipReader` to propagate OS origin marks across all extraction backends.

## [0.44.3] - 2027-01-02

### Fixed
- **Spec 105 — Read-only ledger loads & bounded `user-notes.jsonl.corrupt` sidecar (`utility-journal`, `ks_utility::journal`):** kept `load*` strictly read-only (zero disk writes on load), dropped `fault-journal.jsonl.corrupt` to enforce D113 zero-free-text & 5 MiB cap, and moved symlink-checked, `MAX_BYTES` (5 MiB)-capped `user-notes.jsonl.corrupt` preservation exclusively into `saveUserNotes` / `UserNotesJournal::save` immediately before atomic replace.

## [0.44.2] - 2027-01-02

### Fixed
- **Spec 103 A6 — Atomic ledger writes & corrupt line preservation (`utility-journal`):** `LedgerStore.writeAtomic` now writes via `FileChannel` with a full-write loop and `force(true)` before moving, falls back from `ATOMIC_MOVE` only on `AtomicMoveNotSupportedException`, always deletes temp files in `finally`, and propagates `IOException` on write failure. `loadFaultJournal` and `loadUserNotes` now preserve non-empty malformed lines in symlink-checked append-only `*.corrupt` sidecars before returning valid entries.

## [0.44.1] - 2027-01-02

### Fixed
- **Module registration (`utility-journal`):** registered `utility-journal` in `suite-check.mjs` `PUBLIC_MODULES`, `capability-check.mjs` `MODULE_POLICY` (`{ ks: ["utility-json"], pure: true }`), and `ciChanges.test.ts` expectations so apps pinning `utility-journal` pass `ks-suite-check`.

## [0.44.0] - 2027-01-02

### Added
- **Spec 96 local issue ledger — Rust (`ks_utility::journal`, #74):** added append-only local issue journal (`D113`/`D114`) under `ks_utility::journal` with structured event/ledger support.
- **Spec 96 local issue ledger — pure-Kotlin (`kotlin/utility-journal`, #75):** added pure-Kotlin `utility-journal` module implementing Spec 96 §2.

## [0.43.0] - 2027-01-01

### Added
- **Voice modules (`utility-voice`, `utility-voice-android`, #73):** added bilingual voice module and offline `utility-voice-android` module.
- **Crypto module (`utility-crypto`, #73):** ported `utility-crypto` into `ks-core`.
- **Presets & shared CLI tools (#73):** added Cargo/Gradle presets and shared CLI tools.
- **Pre-tag gate (`typescript/tools/ready-to-tag`, #69):** added `ready-to-tag` pre-tag gate with Cargo workspace inheritance, hybrid `release.yml` detection, optional 403/platform-only 404 handling, ad-hoc Apple fallback, and Temurin 25 (arm64) `KS_TEMURIN_25_HOME` macOS CI setup.

### Fixed
- **Open generation/deadline race (`playback-engine`, #72):** paired open generation and deadline in `PendingOpen` in `VlcPlayerEngine`.
- **Update download size limit (`app-update-ui`, #71):** enforced 500 MiB download cap in `HttpsUpdates`.
- **Checkpoint path containment (#73):** enforced path containment for `id`, `manifest`, `seed`, and `boardPath`.

### Docs
- **Slim `AGENTS.md` & `CLAUDE.md` shim (#70):** added slim `AGENTS.md` and 5-line `CLAUDE.md` shim.

## [0.42.0] - 2026-12-31

### Added
- **Event-driven track/chapter caching & HUD-aware poll cadence (`playback-engine`, `playback-ui`):** `VlcPlayerEngine` now refreshes track/chapter descriptions only on `vlcState` transitions or libVLC `EVENT_LENGTH_CHANGED` / `EVENT_ES_*` events (and on explicit open/stop/track changes) instead of every second (`ticks % 5 == 0`), and adds `PlayerEngine.setHudVisible(visible: Boolean)` (wired from `PlayerScreen` `controlsShown` via `PlayerEvent.SetHudVisible` and `PlayerStateHolder` with A–B repeat / skip-mark boundary guards) dropping steady-state playback polling from `200 ms` (`5 Hz`) to `1000 ms` (`1 Hz`) while the HUD is hidden.
- **Zero-alloc desktop video frame drawing (`playback-engine`):** `VideoFrames.Layout` pre-caches shared `range` and `matrix` uniform arrays, and `drawVideoFrame` eliminates per-frame `List`, `Pair`, and `FloatArray` allocations with `try/finally` Skia resource cleanup.
- **Shared bilingual typography helper (`playback-ui`):** added `KS_BILINGUAL_LINE_HEIGHT_RATIO` (`1.35f`), `TextStyle.withBilingualLineHeight(...)`, and `ksBilingualTypography(...)` enforcing `lineHeight >= fontSize * 1.35f` with `LineHeightStyle(Alignment.Proportional, Trim.None)` so Devanagari matras never clip (`DESIGN.md` §5).
- **Non-blocking desktop icon & runtime warnings (`typescript/tools/suite-check.mjs`):** added `icoHas256Frame`, `desktopIconWarnings` (`.icns > 250 KB`, `.ico < 15 KB` or missing a `256x256` frame), and `desktopRuntimeWarnings` (Compose Desktop modules omitting `mac-runtime.gradle.kts` / `class-sharing.gradle.kts`).
- **Git 3.0 SHA-256 OID readiness (`typescript/tools/git-oid.mjs`):** exported `GIT_OID_FULL` (`40|64` hex) and `GIT_OID_PREFIX` (`7..64` hex) and updated `release-files.mjs`, `test-round.mjs`, `check-release-proofs.mjs`, `record-device-round.mjs`, `pin-check.mjs`, `suite-check.mjs`, `suite-bump.mjs`, and `release-build.mjs` while keeping `mac-keychain.mjs` X.509 thumbprint matching at 40 hex.
- **Actionable `suite-check.mjs` messages & `LeaderboardCoup` skill warning:** audited failure messages so each states what failed plus the exact fix/replacement helper (`Tell -> Show -> Check -> Block`), and added non-blocking `skillFolderWarnings` detecting `node_modules/`, executable/script extensions, `allowed-tools` frontmatter, and coercive `ACTION REQUIRED` instructions inside skill folders.
- **Gradle graph-height & Git hotspot auditors:** added pure-stdlib `typescript/tools/ks-gradle-graph-check.mjs` (`no plugin -> plugin`, `no impl -> impl`, `no-cycle`, `maxGraphHeight <= 5`) and `typescript/tools/ks-hotspot-audit.mjs` (90-day top 3% churn hotspots + cross-module co-change coupling pairs).
- **Soft-knee Night mode, effects-over-passthrough policy & player HUD/inspector upgrades (`playback-engine`, `playback-ui`):** upgraded `Dynamics.Night` to soft-knee (`kneeDb = 6f`, `5:1`, `-32 dB`, `2 ms` attack, `280 ms` release, `+13 dB` makeup, sub-bass cut `-8/-6/-3.5/-1 dB`, `+5 dB` centre dialogue); added `PlayerEngine.setPreferEffectsOverPassthrough(Boolean)` so Android/Google TV can decode AC-3/E-AC-3/DTS to PCM instead of bypassing `EffectsAudioProcessor`; enabled Desktop Night mode (safe EQ curve); removed `.uppercase()` on Sound panel headings for Devanagari clarity; added direct HUD Sound pill & Speed chip, chapter tick marks, clickable total ↔ remaining/end-time toggle, and toggleable `Cmd+I`/`Ctrl+I` Playback Inspector.
- **Compact SHA-256 `release-files` status & frame-count ICO check (`typescript/tools`):** `formatReleaseFilesDescription` emits `t=<64> f=<64>` (`133` chars `<= 140`) for SHA-256 Git OIDs while keeping `tree=<40> files-sha256=<64>` (`123` chars) for SHA-1; `desktopIconWarnings` drops the raw `15 KB` floor and checks `ICONDIR.idCount >= 4` plus a `256x256` frame.

## [0.41.2] - 2026-12-31

### Fixed
- **Rust `curl-transport` feature declares `"http"` (`rust/Cargo.toml`, `rust/tests/dependencies.rs`, `.github/workflows/ci.yml`):** fixes compilation with `--no-default-features --features "signed-update,curl-transport"` (used by `ks-code`) and adds that CI matrix step.
- **`pin-check.mjs` & `suite-bump.mjs` workspace inheritance and `ks-file-index` lockstep:** resolves `workspace = true` / `.workspace = true` in member `Cargo.toml` files against the nearest ancestor `[workspace.dependencies]` table (erroring only when no ancestor pins it), recognizes `ks-file-index` and any crate whose `git` URL points to `ks-(?:core|utility)`, bumps them in lockstep (including multi-line `[...dependencies.<crate>]` tables), and passes all bumped crates to `cargo update -p ...`.
- **`suite-check.mjs` `MAC_IN_PLACE` recognizes `engine::install`:** matches `/\b(?:install|engine)::install(?:_\w+)?\s*\(/` so Rust apps calling `app_update::engine::install(...)` pass the Mac in-place update rule.
- **Rust `app_update::engine::check` sends `If-None-Match` when `UpToDate`:** sends the saved ETag when `known.is_none()` (still bypassing when `known` is invalid so a full `200` recovers it) and returns `CheckOutcome::UpToDate` preserving the ETag on `304 Not Modified`.
- **`mac-runtime.gradle.kts` & `class-sharing.gradle.kts` Compose 1.12.2 + configuration-cache fixes:** sets `createRuntimeImage.javaHome` inside `gradle.taskGraph.whenReady` (Compose 1.12.2 overwrites `configureEach` and `afterEvaluate`), removes script-object captures from `doFirst`/`doLast` (`task.logger.lifecycle(...)` in both scripts), so `org.gradle.configuration-cache=true` succeeds cleanly.
- **`release-build.mjs` FFmpeg cache enabled on macOS prod builds too:** widens the `prepareReleaseFfmpegCache` gate from `platform === "windows"` to `platform === "windows" || platform === "mac"` (defaulting `inputs.platform` to `platform` when omitted).
- **`suite-check.mjs` skips legacy script-only `test-suite/` folders:** guards `loadAndValidateSuite` on `test-suite/suite.json` so pre-Spec-19 script directories (such as `ks-jaiplayer`) do not hard-fail `own-check`.

## [0.41.1] - 2026-12-31

### Fixed
- **`suite-check.mjs` `mac` vs `macos` platform mapping (P0):** maps `test-suite/suite.json` device `"mac"` to `ks-suite.json` platform `"macos"` so Mac apps with `test-suite/` pass `own-check`.
- **`suite-bump.mjs` lockfiles, `.gitmodules`, PR reuse, and `bump-push.mjs` regex:** canonicalizes `.gitmodules` to `ks-core.git`, updates `package-lock.json` / `Cargo.lock`, commits on `feat/ks-utility` before running `suite-check.mjs`, reuses existing open PRs, and matches `chore: move ks-(?:core|utility) to ` in `bump-push.mjs`.
- **Moved Wave 1 JS tests into `typescript/test/*.test.ts`:** ensures `npm test` in CI executes them and keeps `typescript/tools/` free of test files.

## [0.41.0] - 2026-12-31

### Added
- **Shared file index (`rust/ks-file-index`, #64):** cross-platform fast file index with real disk watching, Unicode name folding, and reuse of hardware-accelerated `ks_utility::sha256`.
- **Hardware-accelerated SHA-256, `utility-pictures`, and Temurin 25 Mac runtime (#62):** chip SHA-256 commands (`sha256/chip.rs`), shared scaled picture reader (`utility-pictures`), and `kotlin/desktop/mac-runtime.gradle.kts`.
- **Multicore ZIP & large archives (#63):** parallel ZIP compression/decompression, free-disk-space check replacing the 20 GiB unpack wall, 80 MiB XZ peek limit, and cancel-safe spill cleanup (`KU-088`).
- **Release preflight & isolated FFmpeg cache (#61):** Mac `ANDROID_HOME` / non-Homebrew Java 17 check and prod-only SHA-verified FFmpeg release cache (`ffmpeg-cache.mjs`).
- **`release-build.mjs verify-dist` & `suite-bump.mjs`:** exact 40-char git tree verification for local `dist-<sha>` folders (`verifyDistForTree`, accepts same-tree PR merges), registry-driven `suite-bump.mjs`, and `ks-(?:core|utility)` support in `ks-utility-bump.yml`.
- **Companion installer helper (`rust/src/app_update/install.rs`):** `open_companion_installer` opens companion app installers without quitting/relaunching the host app and resolves `%SystemRoot%\System32\msiexec.exe` directly.
- **Rust Cargo feature gating:** added `app-update` and `http` features (`default = ["app-update", "http"]`); `ks-file-index` uses `default-features = false`.

### Fixed
- **False positives removed in `suite-check.mjs`:** `splitOpenConnectionWarnings` no longer flags non-updater media streaming files named `*download*`, and `customInstallerWarnings` requires a process-spawn token alongside `msiexec`.
- **`suite-check.mjs` now validates `test-suite/`:** enforces schema, script existence, and D80 core budgets automatically whenever `test-suite/` is present.
- **Gradle caching & configuration cache:** `@CacheableTask` on `CompilePdfHelperTask`, `org.gradle.configuration-cache=true` in `file-engine-android`, and lazy `providers.provider` JDK 25 lookup in `mac-runtime.gradle.kts`.
- **A Mac program that cannot start stops the release** (`KU-087`, `release-verify.mjs identity`): every program inside a Mac app that loads the app's own libraries (`@rpath`, `@loader_path`, `@executable_path`) must be signed so that macOS allows it, must have the execute bit, and may not look for a library of the computer that built it. Griha Hub 1.14.1 had this fault.

## [0.40.0] - 2026-12-29

- **Own-computer releases with two desktop apps (`release-build.mjs`, `own-release-publish.yml`, `specs/own-build.md`):** a `release-build.json` may list two or more `apps` (Griha Hub: Server and Client). One draft, one `SHA256SUMS`, one unlock of the signing key; each Windows package is installed and checked by itself, and the download count compares each app with its own earlier file. Plans with one app stay as they are.
- **Lost pictures on the desktop player (`playback-engine`):** `VlcPlayerEngine.create(..., collectStats = true)` and `lostPictures()` give the number of lost pictures, or `null` when unknown. Off unless an app asks.

## [0.39.0] - 2026-12-28

### Added

- **Compact desktop floating bar and controls — JaiPlayer look (PR #56, `playback-ui`, `playback-engine`, desktop only):** translucent floating bar (no live blur/veil), `More` menu with labeled host rows (`PlayerControlButton` inside `LocalInMoreMenu`), distinct diagonal-arrow Full screen icon (Fit/Fill keeps corner-marked square), hover-hold, idle cursor hide, single-click play/pause, top-right corner HUD hints, title drop shadow for bright frames, seek hover preview lifted above the compact bar, mouse-wheel volume on the volume button, subtitle/audio timing offsets (`±0.1 s`), chapters (list, ticks, prev/next), frame step forward/back, A–B repeat, verified disk snapshot (`takeSnapshot` + `lastSnapshotError()`), `--no-osd` in libVLC args, and fixed `TimingRow` button positions. Phone and TV stay unchanged; unsupported capabilities hide cleanly.
- **Shared Rust updater (`ks_utility::app_update::engine`):** adds the `UpdateNet` trait, `CheckOutcome` / `check(...)` (`If-None-Match` + `304`, rate-limit backoff, no stale fallback overwrite), `download(...)` with retries, `Range` `206`/`200`/`416` resume, verified-file reuse, Stop/Cancel, and `rolled_back()` reading both Mac `failed-update.json` and Windows `failed-install.json`, plus an optional zero-dependency `curl-transport` Cargo feature.
- **`suite-check` updater and release rules:** stops a Mac app whose update does not install itself (Kiran Beam 1.8.1 opened the image instead of replacing the app) and stops an updater that opens its own `openConnection()`. Adds warning-mode Section B/C rules detecting `api.github.com` / `releasesApiUrl`, split-file `openConnection()`, custom package installers or `msiexec` even alongside in-place install, Compose apps missing `SharedAppUpdates` or `OfflineUpdatesSection`, and unsigned release workflows.
- **Exact `--tag` rollback support in `bring-back.mjs` and `bring-back.yml`:** withdraws an exact release/platform tag with a `<!-- ks-withdrawn -->` body marker honored by `collect-apps.mjs` (`updates.json` and store builds), refuses to withdraw an older `latest` when a newer platform tag exists without `--tag`, and drops the obsolete Step 2 notice.
- **Permanent Android instrumented update suite (`androidDeviceTest`):** runs against an in-process `127.0.0.1` loopback server on Android 14, 16, and 17 emulators.

### Fixed

- **An update downloads even when one of GitHub's addresses is silent** (`KU-086`, Kotlin, Mac and Windows): `EveryAddress` tries every address with a single TCP connect on healthy hosts and respects `ProxySelector.getDefault()` / `java.net.useSystemProxies=true`; `HttpsUpdates` and `UpdateEngine` add retries with backoff, `Range` `206`/`200`/`416` resume, verified-file reuse, Stop/Cancel support, non-`IOException` resilience, and protection against overwriting a newer known update with an older fallback copy.
- **Mac and Windows swap/install failure messages reach the user:** `mac-swap.sh` calls `record_failure` on all failure paths and `DesktopInstaller` no longer permanently blocks healthy versions on non-startup swap failures (`app_still_running`, `move_old_failed`, `move_new_failed`); `windows-relaunch.ps1` writes BOM-free `failed-install.json` (with reason, exit code, timestamp, and version) and relaunches the previous app on cancel (`1602`) or failure; `UpdatePopup` and `UpdatesSection` show plain EN/HI explanations (including `QUARANTINE_REMAINS`, cancelled, and failed install copy).
- **Android background/foreground update resume:** `AndroidUpdateInstall` automatically tracks app lifecycle via `ActivityLifecycleCallbacks`, queues installs finished in the background, verifies cached APK existence and SHA-256 on foreground (re-downloading cleanly if Android evicted it), and auto-resumes after "Install unknown apps" permission is granted.
- **Android/TV release signing without breaking unmigrated apps (`kotlin-app-release.yml`):** desktop releases and `signed-updates: true` continue to require `KS_UPDATE_KEY` (hard fail before building and publishing), while Android-only and Google TV-only releases with `signed-updates: false` (default) now sign `SHA256SUMS.sig` automatically whenever `KS_UPDATE_KEY` is present and emit a clear warning if missing.
- **`tell-site.mjs` fails red on error:** returns exit code `1` with `::error` instead of `0`, and `continue-on-error: true` is removed from `Tell the site` in `kotlin-app-release.yml`, `own-release-publish.yml`, and `tauri-app-release-publish.yml`.
- **`affected-apps.mjs` reaches all 11 apps:** adds `ks-ludo` (`pachisi-ludo`) and `RUST_APPS = ["ks-code"]` (`karya-code`, notified on `rust/` changes), fixes `ks-expense-manager` slug from `dhan-book` to `dhan-khata`, and updates `UPDATE_UI_APPS`.

## [0.38.1] - 2026-12-27

### Fixed

- **`suite-check` accepts `com.ks:utility-sync`:** an app that pairs or syncs adds this module itself ([sync.md](specs/sync.md)), but the list of modules that apps may use did not name it, so the release check refused the first app that did (Kiran Beam 1.9.0).

## [0.38.0] - 2026-12-27

### Added

- **Mac and Windows packages on our own computers for Kotlin (Gradle) apps too:** `release-build.json` may set `submodules` (pinned Git submodules come along), `gradle.isolatedHome` (a Gradle home of its own, never `~/.gradle`) and `cargo.cleanOwn: false`, and may name a `.app` inside the build folder. Tauri and Cargo apps build as before ([own-build.md](specs/own-build.md)).
- **`mac.firstSigned`:** allows one named version to follow an older Mac app that had no certificate yet. It never replaces a real certificate, and only the named version pair passes.
- **`kotlin-app-release.yml` installs Rust's Android targets** when the app's own Gradle files name them.

### Changed

- **A lighter player while a film plays:** the time no longer redraws the whole player 4 to 5 times a second, only the seek bar and, once a second, the time labels. Buttons, open menus and the app's own parts stay untouched. The app's own parts (`PlayerSlots`) get `positionMs` = 0 in the state; the position is for the player's seek bar and labels only.
- **No app waits for a click at GitHub any more:** Kavach Vault and Sushma TV are in solo mode in `shared/app-settings.json`, like the other nine ([app-settings.md](specs/app-settings.md)).

## [0.37.0] - 2026-12-26

### Added

- **"Forgot PIN?" through the phone's own lock (`kotlin/utility-applock-android/`, `specs/applock-android.md`):** `PhoneLockRecovery`, `askPhoneLock` and `phoneLock` let an app give a new app lock to whoever confirms the phone's PIN, pattern, password, or a strong fingerprint or face. Android 11 and later. Switching it off counts as done once it is saved; a key that the Keystore did not destroy just then goes at the next unlock. Nothing changes for an app that does not call them.
- **A step of the app's own before a Mac update is swapped in (Spec 44):** Rust `install_before_swap` calls the app with the checked new app beside the running one, directly before the swap script starts. The other install functions do as before ([app-update.md](specs/app-update.md)).
- **Mac and Windows packages built on our own computers, for every desktop app (D111, D112):** `release-build.mjs` builds on the Mac and on the Windows PC at the same time, from a small `release-build.json` of the app, keeps compiled third-party crates on the PC, compiles extra programs beside the app, sends crates only once, signs only while the keychain is open, and hands the files to a draft release. A path in that file must be a plain one inside the repository, and the build folder on the PC is removed without ever following a link into the kept code. `rehearse` tries signing, the previous release, the updater and the steps after publishing without building or publishing. An app without the file is not affected ([own-build.md](specs/own-build.md)).
- **`own-release-publish.yml`** checks that draft, installs its Windows package on a clean Windows, signs the update list, publishes and tells the site. It addresses the draft by its number, stops when a tag has two drafts or is not on the checked commit, and compares the public release with the verified files and the signature. With `rehearsal: true` it tries all that needs no draft.
- **The steps after publishing are rehearsed:** a production rehearsal (Kotlin and Tauri) runs `release-verify.mjs published` and `baseline` with the new `--rehearse`, and `tell-site.mjs --check`, which asks whether the site may be told without starting anything there. Nothing is published.
- **One list of GitHub settings for all apps:** `shared/app-settings.json` holds the common values once and each app's differences with a reason. `app-settings.mjs` compares every app with it in plain words and only reads; `--app <repo> --apply` changes one app and prints the old values; it and `solo-mode-switch.mjs --apply` are refused in a workflow, to an AI coding tool, and without a terminal ([app-settings.md](specs/app-settings.md)).
- **`suite-check` looks at `ci-pass`:** a release stops when that job could be green although another job of `ci.yml` failed. An app without a `ci.yml` gets a notice.
- **No click comes back by accident in solo mode (Spec 12, 3a):** with `KS_RELEASE_MODE=solo`, `suite-check.mjs` refuses a workflow that names an environment with a required reviewer, calls a release workflow while `production` has one, or uses an approval action. Apps in any other mode see no change.

### Changed

- **A desktop update without a signature is refused:** `DesktopInstaller.install` (Kotlin) and `app_update::install` (Rust) no longer hand a release without `SHA256SUMS.sig` to the system; they refuse it (`Refusal.SIGNATURE`, `common.appUpdate.refused`). Android and Google TV are not affected, and `open` still checks nothing ([app-update.md](specs/app-update.md#signed-updates)).
- **"Tell the site" is a tool of its own (`tell-site.mjs`)** and no longer a script copied into two workflows. When the site was not told, or does not show the version, the run's summary has a heading that says so and the exact command to run by hand. The text about a scheduled run is gone: the website has no timed update since 2026-12-26. `bring-back.yml` says the same.

### Fixed

- **A stream opened over a playing one keeps its time limit** (`KU-085`, Mac and Windows player): when libVLC hung just then, the player stayed at "opening" or "playing" for ever instead of reporting a time-out.
- **"Tell the site" runs whenever the release is public** (`KU-083`), also when a check after publishing failed or the job is run again.
- **`release-verify.mjs published` needs no `--dir`** (`KU-084`); the other commands say by name that it is missing.
- **`release-verify.mjs` runs from `node_modules`:** Node reads no TypeScript there, so the updater is read from a copy outside.

## [0.36.0] - 2026-12-24

### Added

- **Shared release cycle, proofs, and test-round runner (Spec 12, Spec 19):** added `release-proofs.yml`, `check-release-proofs.mjs`, `record-device-round.mjs` (programmatic verified results only), `test-round.mjs` (D80 20 min / 30 min budgets, per-commit result folders, `state=failure` reporting, D86 cleanup of released results), `solo-mode-switch.mjs`, and `KS_RELEASE_MODE=solo` verification in `environment-check.mjs` (active tag ruleset covering every release tag pattern, deletion and update protection).
- **Bring-back workflow (Spec 12):** added `bring-back.yml` (`workflow_call`) and `bring-back.mjs` to roll back `latest` to an earlier lower-semver release (never rolling back a plain tag to a single-platform release).
- **Capacity retry for dropped hosted jobs (Spec 12 §3f):** added `retry-dropped.yml`, `retry-dropped-jobs.mjs`, and `shared/retry-dropped-caller.yml` to restart cancelled zero-step jobs up to 6 times only when the runner capacity annotation is present on a release tag.
- **Organization `KS_SITE_DISPATCH_TOKEN` and `updates.json` verification (D95):** switched site dispatch in both `kotlin-app-release.yml` and `tauri-app-release-publish.yml` (and `bring-back.yml`) to `KS_SITE_DISPATCH_TOKEN`, polling `updates.json` for up to 5 minutes (`::warning::` + summary + exit `0` on missing token, failed dispatch, or timeout).
- **Pre-built LGPL FFmpeg workflow and manifest (ARC-011 / D79):** added the pre-built LGPL FFmpeg build workflow, spec, `shared/ffmpeg-profiles.json`, `shared/ffmpeg-profile-flags.mjs`, and `--latest=false`.
- **`actionlint` and workflow guards:** removed `runner.temp` from job-level `env` and added `actionlint` to CI; updated `suite-check.mjs` to reject the legacy `ks-utility` repository name in workflow `uses:` and to check `pull_request_target` only inside `on:`.

### Fixed

- **Off-thread open-timeout watchdog in `VlcPlayerEngine`:** added a dedicated watchdog in `kotlin/playback-engine` (`VlcPlayerEngine.kt` + `VlcEngineLifecycleTest.kt`) so stalled opens time out reliably.
- **Runner cache isolation and install guards:** isolated release runner caches, removed self-hosted runner switches in `kotlin-app-release.yml`, and added pre-install / pre-launch guards in `release-verify.mjs`.
- **Single-platform `latest` release check:** updated `publishedProblems` in `release-verify.mjs` to accept a single-platform release as `latest` when a repository has no plain or other-platform releases.

### Notes

- Joined `origin/main` (`1d199c6`) and `origin/release` (`9e764c0c`) onto one line, keeping `ea89e47` (`FrameStats` idle wait) and all `main` playback, archive, and check updates intact. The Kotlin single-approval rewrite of `f726ea0` stays out (release workflows use `KS_RELEASE_MODE=solo` and the shared 3-job cycle).

## [0.35.0] - 2026-12-23

### Added

- **D78 hybrid release runner docs and toggle:** added `windows-runner` input, `pull_request` / `pull_request_target` guards, and `specs/self-hosted-runners.md` (later superseded in `v0.36.0` by isolated hosted runner defaults).

### Fixed

- **`FrameStats` idle wait (`playback-engine`):** `FrameStats.watch` returns early when disabled and uses 25 ms interrupt-aware polling (`FrameStats.kt`, `FrameStatsTest.kt`).
- **Platform-only `latest` check:** initial handling for platform-prefixed release tags when no published plain `v*` release exists.

## [0.34.3] - 2026-12-22

### Fixed

- **Close `PinnedProxy` before `libvlc_media_player_stop`:** in `VlcPlayerEngine` (`open`, `stop`, `release`), close localhost proxy client sockets before stopping libVLC so stopping an HLS stream on Windows never stalls libVLC's input thread.

## [0.34.2] - 2026-12-22

### Fixed

- **`suite-check.mjs` `.gitmodules` allowlist:** allow `kslabs-apps/ks-core` alongside legacy `kslabs-apps/ks-utility` so apps migrated to the `ks-core` submodule URL pass strict `suite-check`.

## [0.34.1] - 2026-12-22

### Changed

- **Repository renamed to `kslabs-apps/ks-core` (D77):** updated reusable workflows (`KS_UTILITY_REPO`) and `release-verify.mjs` to point to `kslabs-apps/ks-core`. Kept internal submodule paths, package/crate names, and Kotlin coordinates (`ks-utility`, `com.ks:utility`) unchanged for zero breakage.
- **Dual-URL compatibility:** `suite-check.mjs`, `pin-check.mjs`, and `capability-check.mjs` accept both `kslabs-apps/ks-core` and legacy `kslabs-apps/ks-utility` URLs while existing apps migrate.

## [0.34.0] - 2026-12-22

### Changed

- **Zero-403 updater (D73):** after a failed manifest, "Check for updates" asks the manifest's CDN copy (`raw.githubusercontent.com/kslabs-apps/kslabs-apps.github.io/main/site/updates.json`), no longer GitHub's Releases API, whose 60 requests an hour for each address ran out on shared networks. The site must commit `site/updates.json` for that address to answer.
- **Encrypted media range reading (D73):** extracted the Media3 encrypted data source's range logic into `EncryptedRangeReader` (`kotlin/playback-engine`) and tested it with real `KSENC1` files.

### Added

- **`ks-sync` Option A core & JNI bridge (D73):** `rust/ks-sync` reusing the reviewed Karya Code 1.3.0 Rust crypto (J-PAKE, pinned Ed25519 TLS 1.3, framed transport, coarse-grained C ABI/JNI) and `kotlin/utility-sync` (`KsSyncNative`, op log, schema, pairing rules).
- **A busy answer instead of HTTP 403 or 429:** "Update check is temporarily busy — try again in a few minutes" in English and Hindi (`common.appUpdate.checkBusy`), with a wait of 2 minutes doubled up to 1 hour, or `Retry-After`. Kotlin `UpdateAnswer.Busy`, `UpdateStep.Busy`, `AppUpdate.busyBackoffMs`; Rust `busy_backoff`, `is_rate_limited`, `parse_retry_after`, `still_busy`, `manifest::MANIFEST_FALLBACK_URL`; TypeScript `MANIFEST_FALLBACK_URL`, `busyBackoffMs`, `UpdateCheckBusy`, `isBusyError` and the section status `"busy"`. Tested against servers on 127.0.0.1.

### Fixed

- **Locked Rust dependencies:** `rust/Cargo.lock` is tracked in git so the Rust dependency guard validates locked versions (`libc 0.2.191`) cleanly.

## [0.33.2] - 2026-12-22

### Fixed

- **A Windows app opens again after its in-app update.** Kotlin and Rust now leave the same small hidden PowerShell process (`shared/app-update/windows-relaunch.ps1`): it waits for the app to end, runs the installer visibly, and starts the app again from the same path when the installer exits with 0 or 3010 (1602, cancelled, and any other code start nothing). Paths go in through `-EncodedCommand`, never pasted into a command line. Rust also waits for the app to end now, instead of starting the installer while it runs. New: Kotlin `DesktopInstaller.windowsRelaunchCommand`, `windowsRelaunchScript`, `powershellLiteral`, `powershellEncoded`; Rust `install::open_with`, `plan_with`, `windows_relaunch_command`, `windows_relaunch_script`, `powershell_literal`, `powershell_encoded`, `mark_from_internet`, `WINDOWS_RELAUNCH_SCRIPT` (`spawn_detached` moves to `install`, its path unchanged). Karya Code 1.1.0 to 1.2.0 on Windows 11 had to be started by hand.

## [0.33.1] - 2026-12-19

### Added

- **`signed-updates` in the Kotlin release workflow:** a release of Android files alone is signed too. Until now only a release with Mac or Windows files was, so the shared updater could install nothing from an Android app's own release.

### Fixed

- **A Rust app without Tauri gets the Mac certificate:** `shared/release-secrets.json` named it for Tauri apps only, so the first release of Karya Code would have stopped before signing.
- **The Updates section compiles in an app with the DOM types** (`KU-082`): the type check of Garuda Downloader and Agni Forge stopped in `updatesSection.ts`.

## [0.33.0] - 2026-12-19

### Added

- **One updater for every app (decision D67, `specs/app-update.md`):** the reader of the KS Labs manifest `updates.json` in Kotlin, Rust and TypeScript, with shared test cases; `UpdateEngine` (Kotlin), which asks, downloads and checks; and the new module `kotlin/utility-app-update-ui` with the Updates section, the pop-up, the offline section and the installers for Android, Google TV, macOS and Windows. `ks-utility/updates-section` is the same section for the Tauri apps.
- **Signed updates on every Android version:** Kotlin checks Ed25519 itself where the platform cannot.

### Changed

- **An automatic check rests 3 days after an answer and 1 day after a failure** (`CHECK_INTERVAL`, the new `FAILURE_BACKOFF`), and runs only when the app is opened.
- **On Windows the app has quit before its installer starts**, so no file is in use.
- The privacy note (`common.appUpdate.autoHint`) names the KS Labs site and 3 days.

### Removed

- `STARTUP_DELAY` and `RECHECK_EVERY` in Kotlin, Rust and TypeScript: there is no check while an app runs. An app that still uses them moves to the shared updater in the same pull request as this version.

## [0.32.2] - 2026-12-17

### Fixed

- **The video decoder of the Android apps loads on phones with 16 KB memory pages** (`KU-080`): its 64-bit libraries are aligned for them, and the build stops when they are not. JaiPlayer and Griha Hub use it.

## [0.32.1] - 2026-12-17

### Fixed

- **A release of a Tauri app with a Cargo workspace is no longer refused** (`KU-079`): ks-suite-check, started on the folder `.` as the release workflow does, did not find the lock file above a workspace member and called it missing.

## [0.32.0] - 2026-12-16

### Added

- **Built-in self-test helpers (decision D61, `typescript/tools/run-selftest.mjs`, `rust/` feature `ks-selftest`, `kotlin/utility-selftest/`, `specs/self-test.md`, `specs/self-test-kotlin.md`):** one result line for every app, a runner that enforces the app's required steps, a time limit and exit codes, a sandbox that nothing leaves, and a layout check. For DEV builds only: the Rust feature is off by default, and ks-suite-check refuses the Kotlin module in a production configuration.
- **The app lock for Android (decision D58, `kotlin/utility-applock-android/`, `specs/applock-android.md`):** PIN and pattern pads, key derivation and a verifier, a wait after wrong tries that neither a restart nor a clock change ends, the biometric key and prompt, and window protection. Texts, storage and keys stay in the app.
- **Release workflows (decisions D53, D61, D62):** a self-test gate (`self-test*`, `require-self-test`, also with `desktop-apps` via `"self-test": true`), off by default; the action `verify-installer`, with which a Tauri release needs one Mac job; the input `mac-runner`; the `renamed-from` input on `verify-installer`, `release-verify.mjs`, `kotlin-app-release.yml`, and `tauri-app-release-publish.yml` (plus comma-separated names in `desktop-apps`) so a renamed app passes the identity check against its previous release.
- **Commit identity check (decision D60, `typescript/tools/identity-check.mjs`):** CI refuses a new commit that is not the owner's or that credits an AI tool. GitHub's merge button is accepted as the committer, never as the author.
- **Clean exit of tray apps:** an app with `"tray": true` in its `ks-suite.json` is checked for staying up and then stopped on Windows, and asked to quit by its bundle id on macOS.

### Changed

- **No push or pull request starts a Mac job.** The macOS tests run on the developer's Mac before a tag, or by hand on GitHub. A release whose CI had no Mac job runs its macOS tests itself.
- **One branch, `main` (decision D53).** The shared workflows, tools and this repository's own checks need no `dev` branch any more.
  - A production rehearsal runs from `main`, on a commit of `main`. A manual run on any other branch is always a DEV build.
  - A DEV build may pin any commit on ks-utility's `main`. A release or production rehearsal needs the newest tag and takes every release tool from it.
  - A production run says so when the shared release workflow is not the newest tag's.
  - The automatic move to a new tag pushes the branch `feat/ks-utility` instead of `main`, and an issue gives the link that opens its pull request. A Tauri app's commit pin becomes the tag that holds it.
  - DEV build caches are written from `main` only. A push to `main` here is not tested again when the pull request passed on the same tree.
- **Apps call the shared workflows and actions at `@release`,** a branch that moves only together with a new tag (`scripts/cut-release.mjs`, a dry run by default). ks-suite-check refuses `@main` in a release; a DEV build may use `@main` or a full commit SHA. **Apps must change** every `@main` to `@release`.
- **Production secrets live only in the environment `production`** (`shared/release-secrets.json`). **Apps must change:** `secrets: inherit` in every release caller, and the environment on an own job that reads such a secret; a Tauri app also calls the new `tauri-app-release-approve.yml`.
  - A release is approved twice: once before it is built and signed, once before it is published.
  - A release or production rehearsal stops at its start when the environment `production` is missing, has no required reviewer, or allows more than `main` and the release tags.
  - Hands-free releases (D53) stay off. The check knows their conditions (the variable `KS_HANDS_FREE_RELEASE` and rules on `main` that nobody may bypass) and stops while it cannot read them all.
  - A missing production secret stops the run by name. A release with desktop files no longer goes out without its update signature.
  - ks-suite-check refuses a production secret outside the environment, and `pull_request_target`.
  - The job `publish` tells the site about a release. **Apps remove** their own `notify-site` job.
  - A new tag is announced to the apps from one job.
- The automatic move to a new ks-utility tag commits with the owner's identity.

### Fixed

- **A re-run of a Tauri app's draft job no longer finds every release file twice (`KU-078`):** it ignores the files its own earlier attempt uploaded.
- **Scrollable descendants no longer fail the self-test layout check (`kotlin/utility-selftest/`):** `LayoutAudit` skips `OUTSIDE_WINDOW` for descendants of a `scrollable` box so off-screen items inside a scrolling list are not flagged.

## [0.31.2] - 2026-12-16

### Fixed

- **Kotlin builds no longer fail when Maven Central limits a CI runner (`KU-077`, `kotlin/`):** the included builds ask Google's copy of Maven Central before Maven Central itself. Gradle ends a lookup at the first repository that answers 429 and goes on only after a 404, so the copy listed second was never asked, and the build stopped with "Plugin `org.jetbrains.kotlin.jvm` was not found". An app's own `settings.gradle.kts` should use the same order. A new tag is announced to one app a minute instead of all nine at once, and a move that still fails on a download prints what the repositories answered.

## [0.31.1] - 2026-12-16

### Fixed

- **The Rust crate builds on Windows again (`KU-076`, `rust/`):** `v0.31.0` used a Unix-only call in the app update code, so no Rust app could be built for Windows on it. CI now builds and tests the crate on Windows as well. Rust apps go from `v0.30.0` straight to this version; nothing changed for Kotlin and TypeScript.

## [0.31.0] - 2026-12-16

### Added

- **The playback device gate (`tools/playback-device-gate.sh`, `kotlin/playback-engine/sample-host/desktop/`, `kotlin/playback-ui/sample-host/`, `specs/playback-contract.md`, "Device gate before a tag"):** a scripted check, with the exit code as the verdict, before ks-utility is tagged and before a Windows app ships on it: on the Mac the real video layer in a real window (delayed HDR10 and SDR streams, rapid switches, `stop()` in the middle of the colour read; the layer records the colours of each item's first tagged picture with the new `jvl_tag_reset` and `jvl_first_tag`), on an Android phone the Media3 engine and the state holder (idle wake-ups, a call as the audio mode, the countdown, Picture-in-Picture, screen off), on a Google TV the idle wake-ups and the countdown while the host presses the remote's direction keys (`GateTvActivity`, `tools/playback-device-gate.sh tv`), and for Windows a Canvas script and its `run-ui-task` PowerShell script. The media is served through `adb reverse` and nothing is left on the phone.
- **A document read can be cancelled (`KU-073`, AST-049, `kotlin/file-engine/`):** `DocumentReadOptions(isCancelled = { ... })`. The function is asked before the read, on every bulk read of the document's bytes, between OOXML parts and worksheets, inside the SAX parse of the large parts, and every 256 Markdown lines; once it says true, `DocumentReader`, `FileEngine.readDocument`, `extractSearchableText` and `readEncryptedDocument` return `FileEngineError.Cancelled` (new). Source-compatible: the v0.30.0 constructors stay in the class file. Only `copy`'s JVM signature gains the new parameter, and no consumer is compiled ahead of time. An OOXML read cancelled through its archive token now returns `Cancelled` instead of `ArchiveFailure(ArchiveError.Cancelled)`. StreamFlix can pass the `() -> Boolean` its extraction timeout already has.
- **The macOS video layer's colours are locked and never carry over (`KU-071`, `KU-072`, `kotlin/playback-engine/`):** `jvl_prepare`, the tagging of a picture and the format callback change and copy the layer's colours (and the HDR mastering and light-level data) under one lock, so libVLC's video thread cannot read data the player thread is releasing; the engine runs every prepare, and its check of the pending read, under one lock; and an item opened after an HDR10 one starts with no colours in the output instead of the earlier item's, so its first picture never carries the earlier item's HDR metadata. A test builds the real `JaiVideoLayer.m` with clang and writes and reads its colours from six threads (without the lock it kills the JVM); `StreamOpenTest` covers the engine side.
- **The player wakes up only for a time that matters (`KU-058`, `KU-059`, AST-042, `kotlin/playback-ui/`, `kotlin/playback-engine/`):** the screen's state holder no longer refreshes every 250 ms for as long as it lives; it makes the state when the engine, the episodes, the marks or the viewer change something and sets one wake-up for the next whole second of the "next episode" countdown or the next progress report (0 timers in every idle state, 6 a minute while playing with a progress listener, 9 over a ten-second countdown; before: 240 a minute in every state). The countdown counts only the time between two updates that both ran it, so a pause or a long gap never adds to it when it resumes. The TV clock and "Ends at" are drawn again when their minute turns, not every second. The Media3 loop that watches for a phone call and reads the position runs only while playback is wanted, and the libVLC poll sleeps while paused, ended, stopped or empty (measured on the real libVLC: 48 to 50 state reads per 10 s in every state before, none when idle, paused or ended after), woken by a call or by libVLC's own events. Progress is kept and a call still pauses whatever the screen does. The counting harness (`WakeupHarnessTest`, `RealVlcHarnessTest`, `tools/playback-open-harness.sh`) and `specs/playback-contract.md`, "Wake-ups", record the numbers.
- **A desktop stream starts without waiting for its colours (`KU-060`, AST-047, `kotlin/playback-engine/`):** libVLC is asked to play at once and the stream's HDR/SDR colours are looked for beside it; the first picture's layout (on macOS, the video layer's format callback, through the new `NativeVideoOutput.installGated`, an addition with a default) waits for them, so the first picture still has the right colours. A new `open`, a `stop` or `release` cancels the old read and drops an open the libVLC thread had not begun; nothing is cached across items or kept. The stages of an open are timed from the call to the first drawn picture (`JAIPLAYER_PERF=1` prints `jaiplayer-open`). Measured on the real libVLC against a local server answering 150 ms late, the first picture comes sooner by the amounts in `specs/playback-contract.md`, "Desktop stream open".
- **Media limits, fuzz replay, colour and pixel aspect kept (`KU-063` to `KU-066`, `kotlin/media-core/`, `rust/src/media/`):** `MediaLimits` gains `maxNestingDepth` (64), `maxSampleCount` (20 000 000) and `maxTotalAllocationBytes` (256 MiB) in Kotlin and Rust (`max_nesting_depth`, `max_sample_count`, `max_total_allocation_bytes`), checked before the parsers allocate; `MediaProbe.probe` returns `LIMIT_EXCEEDED` for a stack or heap exhaustion, and the Rust reader returns `LimitExceeded` when the system refuses memory. Both stacks replay `kotlin/media-core/src/test/resources/fuzz-regressions/*.bin`. The Rust MP4 writer writes `colr` and `pasp`; MP4 to Matroska keeps VP9's `vpcC` (as CodecPrivate feature metadata and Colour) and Matroska to MP4 rebuilds it; Colour and a non-square pixel aspect cross both ways. `MediaLimits` constructors gain three parameters with defaults (Kotlin; `media-core.api` updated).
- **Clean-room media in Rust, feature `media` (`rust/src/media/`), phase 1 of the FFmpeg-free media engine:** standard library only, no crate. `media::probe` / `probe_file` / `probe_bytes` / `detect` describe MP4, MOV, M4A, Matroska and WebM files from their headers (the same answers as `media-core`, checked field by field on every fixture) and recognise and refuse the other containers; `media::merge` writes the video and audio tracks of separate downloads (MP4, MOV, M4A, Matroska, WebM, MPEG-TS; progressive or fragmented) into one fast-start MP4 or Matroska/WebM file without decoding (`MergeFormat::can_carry` tells in advance which codecs fit); `media::remux_ts_to_mp4` turns an MPEG transport stream (joined HLS segments) into MP4. Outputs are written beside the target and renamed over it. Five DASH and TS fixtures join the corpus; `kotlin/media-core/src/test/resources/probe-results/` holds the probe's answer per fixture, checked by both the Kotlin and the Rust tests. Written from free public specifications only (`rust/src/media/SOURCES.md`).
- **A no-UnRAR variant of the archive engine (AST-040, `kotlin/archive-engine/`):** the capability `com.ks:archive-engine-no-unrar` gives a consumer that needs no RAR the same classes in a jar without the native UnRAR library, built without compiling it; RAR then answers `NativeLibraryUnavailable`. `com.ks:archive-engine` is unchanged.
- **The base stays small, checked on the resolved graph (AST-038, `kotlin/utility/`):** `checkResolvedGraphs` (run by `check`) resolves the JVM runtime graph of `com.ks:utility` and of a consumer of each helper by its direct coordinates and fails on anything outside its allow-list (base: the four helper modules and Kotlin's standard library, no engine); a Java `baseOnlyFixture` source set compiles against the base API alone. No change for apps.
- **`BoundedZipReader` (`kotlin/archive-engine/`, KU-053):** read-only, bounded, in-memory access to a ZIP: `open` parses the central directory once (with an entry cap), `entries` can be checked first, and `read`/`readBytes` stream selected entries to a consumer or into memory with the checks of extraction (entry count, actual bytes per entry and in total, compression ratio, paths, symlinks, cancellation, CRC-32 and WinZip AES authentication), never writing a file and never returning part of a failed read. The shared ZIP contract for document readers and the coming file and archive module split (AST-039/040). The read-only ZIP primitives moved from `ZipReader` to the internal `zip/ZipEntries`; extraction is unchanged.
- **Ready-for-approval summary and build evidence in the Kotlin release workflow (AST-030, AST-043, `kotlin-app-release.yml`):** the job "Ready for approval" (`typescript/tools/approval-summary.mjs`) writes one page per run: candidate commit, ks-utility pin, each platform's result, every file's SHA-256, runner waits, build, retry and verification times, when each platform's first file was ready, and the one remaining action (also in `tauri-app-release-publish.yml`). Each build job records `evidence.json` (`typescript/tools/build-evidence.mjs`): bytes, SHA-256, archive entries, natives by ABI and renamed `.bin` natives, recorded libraries, the desktop app image's footprint and class path, Gradle's native tasks and outcomes, toolchain, variant and cache state. New input `forbidden-modules` fails a build that ships a forbidden module; `"installed"` budgets extend the size budgets.
- **Strict Gradle dependency verification (D44, D45):** every Gradle call runs with `org.gradle.dependency.verification=strict`; a release or production rehearsal stops without a committed, reviewed `gradle/verification-metadata.xml` with a SHA-256 for every artifact (`typescript/tools/verification-metadata.mjs check`; a DEV build warns). New DEV-only input `write-verification-metadata` writes the file on Linux, macOS and Windows and merges it into the artifact `dev-verification-metadata`. **Apps must commit the file before moving to the tag that ships this.**

### Changed

- **The file engine takes the archive engine without UnRAR (D47, AST-040 step 2, `kotlin/file-engine/`):** `com.ks:file-engine` depends on the capability `com.ks:archive-engine-no-unrar`, so its hosts (KS StreamFlix desktop, server, phone and TV) package no native UnRAR library (about 326 KB on Apple silicon). Through `FileEngine`, RAR is reported as not extractable and a RAR input returns `ArchiveError.NativeLibraryUnavailable`; ZIP, CBZ, 7z and TAR are unchanged. Only ZipExtractor takes the full `com.ks:archive-engine`; an app must not take both. `NoUnrarDependencyTest` checks the resolved runtime classpath.
- **The document path reads ZIPs only through the bounded reader (AST-039, `kotlin/file-engine/`):** `FileTypeDetector` tells DOCX/XLSX from other ZIPs with `BoundedZipReader` instead of `ArchiveEngine.list` behind `runBlocking`; the OOXML reader detects its container with `ArchiveDetector`. Same results; checked on the compiled classes.

### Fixed

- **macOS update rollback (`KU-074`, `KU-075`, AST-029 follow-up to `KU-067`, `shared/app-update/mac-swap.sh`, Kotlin and Rust):** while the swap script runs it alone deletes the previous app, and a rollback checks for a late confirmation and for the old app before it touches the new one, so it can no longer leave no app installed. `UpdateConfirm.confirmStartup()` / `confirm::confirm_startup()` only write the confirmation, off the calling thread, and never throw; `onStart()` / `on_start()` remove only leftovers older than an hour. A new app has about 10 s to appear (was 1.5 s) before it counts as dead. `failed-update.json` is written atomically. No API change.
- **A memory limit per platform for encrypted DOCX/XLSX (`KU-062`, AST-046 follow-up, `kotlin/file-engine/`):** `FileEngine.readEncryptedDocument` reads such a document whole in memory, now within `EncryptedDocumentLimits.defaultMaxInMemoryBytes`: 32 MiB on Android phones and Google TV, 100 MiB on desktop and server. The limit bounds the decrypted container (`SizeLimitExceeded`, before anything is buffered) and the decompressed parts (`ZipBomb`); the smaller of it and `DocumentReadOptions.maxBytes` applies. Text, Markdown and CSV are streamed and keep `maxBytes`. Added, additive: `EncryptedDocumentLimits` and an overload `readEncryptedDocument(path, key, fileNameHint, options, maxInMemoryBytes)`. An encrypted DOCX/XLSX over 100 MiB on desktop (32 MiB on Android) that read before now fails with a size error.
- **Plugin repositories (`KU-068`):** every `kotlin/**/settings.gradle.kts` asks Maven Central, then Google's mirror, then the Gradle Plugin Portal, which may no longer serve JetBrains' plugins (their Portal files differ in bytes from Central's and dependency verification refuses them).
- **The engines' Mac jobs (`KU-069`):** `archive-engine.yml` and `file-engine.yml` run macOS only for changes that can differ on a Mac (`.github/mac-needed.sh`), and their concurrency is per job, so a newer push no longer cancels a queued Mac job.
- **No Gradle home from a failed job (`KU-070`):** every `setup-gradle` turns read-only when the job did not succeed.
- **Release workflow:** the D45 transition switch `KS_REQUIRE_VERIFICATION_METADATA` (`"false"`: an app without `gradle/verification-metadata.xml` gets a warning, in production too; an app with it is verified strictly); the version job no longer checks out submodules, and each build job runs ks-suite-check with `--require-submodule`; `ci.yml`'s Kotlin build runs through `gradle-retry.mjs`; `verification-metadata.mjs markers` covers every `*gradle-plugin*` file and, with `--all`, every artifact.
- **Plugin markers and verification refusals (`KU-061`, D45):** `verification-metadata.mjs markers` records both Maven Central's and the Gradle Plugin Portal's SHA-256 for every plugin marker POM (they differ for kotlin.jvm, kotlin.multiplatform, kotlin.plugin.compose and compose), run by the DEV metadata job and its merge; `gradle-retry.mjs` never retries a dependency-verification refusal (it reads Gradle's verification report, since a refused plugin marker says only "was not found") and names the report.
- **ks-suite-check knows the archive engine's `archive-engine-no-unrar` capability (`KU-057`, `typescript/tools/capability-check.mjs`):** the capability rules reported `com.ks:archive-engine-no-unrar` as no module of ks-utility. A capability now selects a variant of its module: accepted in app and ks-utility build files, covered by its module in `"ks-utility-modules"`, a misspelt name still refused.
- **Encrypted DOCX/XLSX never touch disk (`KU-053`, AST-046, `kotlin/file-engine/`, `kotlin/archive-engine/`):** `FileEngine.readEncryptedDocument` decrypted in memory, but the OOXML reader then extracted the needed XML parts into a temporary directory and read them back. The parts are now read straight into memory, so no plaintext file is ever created, not even briefly. Same results and error types as before; a package whose part names repeat (forbidden by OPC) is now refused as `MalformedDocument` on every OS.
- **One bounded retry for a dependency-resolution failure (`KU-054`, AST-030):** every Gradle call of the Kotlin release workflow runs through `typescript/tools/gradle-retry.mjs`; only a failure `failure-class.mjs` classes as dependency resolution, on an unchanged candidate, is run once more; both logs are kept; a compile, test, signing or verification failure is never retried.
- **Release caches (`KU-055`, D44/D45):** a production build restores only `~/.gradle/caches/modules-2`, read-only, from a cache a DEV build of `main` writes (a tag cannot read `dev`'s), uses no Gradle build cache (`org.gradle.caching=false`) and saves nothing; the emulator image is no longer saved by a tag run; Gradle's DEV cache is written only when the build files or the ks-utility pin change. A push to `main` (when the caller lists it) is a DEV build of `main` that keeps the release cache.
- **The Android emulator check starts with the Android build done (`KU-056`, D45):** a job of its own (`verify-android`), needing only the Android build, boots the emulator while the files download; `verify-release` keeps the release-file checks; Publish compares the tested APKs' SHA-256 with `SHA256SUMS`. The version job checks out the ks-utility submodule and passes `--require-submodule` to ks-suite-check (AST-023).
- **The automatic ks-utility move pushes only a tree the tests passed on (`KU-047`, AST-024, `ks-utility-bump.yml`):** when `dev` moved while the tests ran, the workflow rebased its commit and pushed it untested. `typescript/tools/bump-push.mjs` now retests the rebased tree (up to three times if `dev` keeps moving) and pushes only that tree, does nothing when `dev` already has the same pin, and pushes nothing on a conflict or a failing retest. `typescript/tools/bump-test.sh` retries a download failure up to twice (30 s, 90 s) with Gradle stack traces on a repeat, deciding what a download failure is with the shared `typescript/tools/failure-class.mjs` (a compile error, failing test, signing or verification error, or a missing artifact is never retried). Tested against disposable repositories (`typescript/test/bumpPush.test.ts`).
- **A change selects the apps that take it through another module (`KU-048`, AST-026, `typescript/tools/affected-apps.mjs`):** an archive-engine-only change notified ZipExtractor alone, although file-engine includes archive-engine and StreamFlix builds on file-engine. The dependencies between the Kotlin modules are now read from their build files, so such a change selects exactly ZipExtractor and StreamFlix, and a new module that includes another is picked up without editing the tool.
- **The notification at a tag compares it with the right release and says when it is historical (`KU-049`, AST-028, `notify-apps.yml`, `typescript/tools/notify-plan.mjs`):** the previous release was "the highest tag that is not this one", so a retry for an old tag was compared with a newer release. A tag is now compared with the stable tag just below it (version order; the first tag tells every app), judged by its own build files, and a tag that is not the newest is dispatched with `client_payload[historical]=true` and the newest tag; the apps still move only to the newest tag.
- **ks-suite-check requires the pin declarations of each stack (`KU-050`, AST-023, `typescript/tools/pin-check.mjs`):** a missing declaration was not an error. A Kotlin app now needs the `.gitmodules` entry, a committed submodule link (not a folder of files) on the newest tag's commit and, where checked out, a checkout equal to it (`--require-submodule` also requires the checkout); a Tauri app needs a `package.json` pin, a `Cargo.toml` pin when Rust uses `ks_utility`, every manifest (the engine crates too) on the same newest tag, and `package-lock.json` and `Cargo.lock` present and resolving that tag's commit. Branch, path, version, untagged, older-tag and commit pins fail; a dev commit passes only in a DEV build given that commit, with its locks on it. Checked against every app's `dev` on v0.30.0: all pass.
- **Selective CI and notifications read one module graph with edge kinds (`KU-051`, AST-044, `typescript/tools/module-graph.mjs`, `ci-changes.mjs`):** `kotlin/media-core/` and `kotlin/file-engine-android/` no longer run the root build's tests (their own workflows do), unknown paths run everything and documents nothing, and `.github/ci-changes.sh` routes a change to its module and every module that needs it. Production, test and build-tool edges are told apart; app notification follows shipped edges only (playback-ui alone never selects ZipExtractor, archive-engine still reaches StreamFlix through file-engine). A test checks every standalone build's workflow watches its whole resolved dependency closure. `utility-json` no longer runs `utility-theme`'s tests (it does not use it).
- **ks-suite-check checks capabilities on the resolved graph (`KU-052`, AST-045, `typescript/tools/capability-check.mjs`):** ks-utility's modules each have a capability policy (`utility-lang` reaches no engine; `media-core`, `archive-engine` and `file-engine` stay free of Media3, libVLC, FFmpeg and UI toolkits; no test kit on a production edge; no app named; every `com.ks:` coordinate is a module). An app's `com.ks:` coordinates, written out or through `libs.ks.*` aliases, must be ks-utility modules, test kits only in tests, `file-engine-android` only in Android targets, and an optional `"ks-utility-modules"` list in `ks-suite-check.json` bounds what the app takes, with what those modules bring along. The ABI checks keep running. All nine apps' `dev` at v0.30.0 pass.

## [0.30.0] - 2026-12-14

### Added

- **Clean-room media core (`kotlin/media-core/`), phase 0 of the FFmpeg-free media engine:** new standalone Kotlin/JVM module `com.ks:media-core` (package `com.ks.utility.media`, Kotlin standard library only, public API check, workflow `media-core.yml`). `ByteSource` (memory, file, ranged with a block cache), an EBML reader and an ISO BMFF box reader, and `MediaProbe.probe` for MP4, MOV, M4A/M4B, 3GP, Matroska and WebM: container and brand, duration, size, title, tracks with codec, codec tag, language, name, default and forced flags, duration, bytes, bit rate, sample count, encryption, video size, display size, frame rate, bit depth, colour (also from the H.264/H.265 SPS), mastering display, light levels, Dolby Vision and an HDR summary, audio rate, channels and bit depth, and layout issues (tracks after clusters, chained SeekHeads, no Cues, moov at the end, fragmented, encrypted). Never throws: `ProbeResult.Failure` with a typed `MediaError` under `MediaLimits`. Matches the ffprobe baselines of the fixture corpus (`FixtureBaselineTest`). `SeekHeads`, `CuesSearch` and `TracksLayout` (KU-009, KU-042) now live here, with `MatroskaLayout.tracksLayout` for any byte source. Written from free public specifications only (`kotlin/media-core/SOURCES.md`).

### Fixed

- **ZIP Unix modes written correctly (`KU-043`, `kotlin/archive-engine/`):** the central directory carried `0x40755`/`0x80644` (octal digits written as hex), which the 32-bit field truncated, so macOS `unzip` extracted files as `---x---r--`. Now 040755 (`0x41ED`, plus the MS-DOS directory bit) for directories and 0100644 (`0x81A4`) for files, made-by host Unix.
- **7z "encrypt file names" now encrypts (`KU-044`, `kotlin/archive-engine/`):** `CreateEncryption.SevenZipAes256(encryptHeaders = true)` was ignored. The end header is now stored as an AES-256 encrypted encoded header (clean-room from the public 7z format description; random salt and IV, 2^19 SHA-256 rounds); listing without the password gives `PasswordRequired(headerEncrypted = true)`, with it `ArchiveListing.isHeaderEncrypted = true`. `encryptHeaders = false` keeps names visible. Tested with the engine's own reader and with macOS `bsdtar` (refuses to list). Not yet tried with 7-Zip itself.
- **7z entries carry Unix modes (`KU-045`, `kotlin/archive-engine/`):** directories were written without the x bit (`drw-r--r--`); entries now have the Unix-extension attribute with 040755 for directories and 0100644 for files.
- **RAR works in packaged macOS apps (`KU-046`, `kotlin/archive-engine/`):** Compose Desktop's macOS packaging ad-hoc re-signs every `*.dylib` and `*.jnilib` inside app jars, which changed the bundled UnRAR library's bytes, so the checksum failed and every RAR gave `NativeLibraryUnavailable` (KS ZipExtractor 1.0.0 on macOS; unit tests never package a jar). The library is now packaged as `natives/<os>-<arch>/libks_unrar.dylib.bin` (`.so.bin`, `.dll.bin` likewise) with a `.sha256` sidecar of those bytes; the loader verifies it strictly (a missing sidecar now also refuses), stages it into the per-user cache under its real name and loads it. Apps move their pin to get the fix.

### Changed

- **`playback-engine` reads Matroska SeekHeads through `media-core`:** its internal `SeekHeads`/`CuesSearch` copy and their tests are gone; `ChainedCues` (Android) uses `com.ks.utility.media.matroska` from `kotlin/media-core`, included with `includeBuild("../media-core")`. No API or behaviour change; hosts that include `playback-engine` get `media-core` through it.

## [0.29.0] - 2026-12-14

### Added

- **`ks-suite-check` artifact scan and clean-room rule:** opt-in (`"no-ffmpeg": true` in `ks-suite-check.json`, off by default) `suite-check.mjs <app dir> --artifacts <built files or folders>` fails on FFmpeg, libav or libVLC libraries, programs or strings inside built APK/AAB/jar/zip files (opened, nested) and extracted DMG/MSI folders. New `specs/clean-room.md` records the owner-approved rule for media work.
- **Phone rotation in the shared player screen (`kotlin/playback-ui/`):** opt-in `PlayerConfig.rotation` for a phone that turns: upright the picture stands on top in 16:9 with `PlayerSlots.details` below and Rotate and Full screen buttons; sideways it fills the screen with a Lock rotation and an Exit full screen button; Back from sideways goes back to upright when the viewer came from there. New `ScreenRotation` setting model (Follow the phone, Landscape for video, Keep upright), `PlayerRotation` policy (setting x phone orientation x lock x system auto-rotate to the requested orientation; the Rotate button works with auto-rotate off and is let go when the phone is turned to the asked orientation and away again), `deviceOrientationOf`, `PlayerEvent.Rotate` and `ToggleRotationLock`, and on Android `rememberPlayerRotation` (sensor, system switch, `requestedOrientation`). English and Hindi strings. Without the config nothing changes. See `specs/playback-ui.md`, "Phone rotation".
- **File engine (`kotlin/file-engine/`):** standalone plain Kotlin/JVM module (`com.ks:file-engine`, package `com.ks.utility.file`) with `FileTypeDetector` (`PDF`, `TXT`, `MD`, `CSV`, `DOCX`, `XLSX`, `DOC`, `XLS`, `IMAGE`, `AUDIO`, `VIDEO`, `ARCHIVE`, `UNKNOWN`), safe read-only parsers (`TXT`, `MD`, RFC-4180 `CSV`, clean-room OOXML `DOCX`/`XLSX` using `ArchiveEngine` + hardened SAX XML (no StAX, so Android can use it; KU-041) blocking DTD/XXE/macros/zip bombs with 200 MiB default cap), legacy OLE2 `DOC`/`XLS` `DocumentResult.UnsupportedLegacyFormat`, `extractSearchableText`, `FileEngineError`, seekable chunked `AES-256-GCM` store (`ChunkedAesGcm` `KSENC1` + `KeyWrapper`), unified `FileEngine` facade (archive delegation, atomic writes, symlink-loop-safe traversal), and `.github/workflows/file-engine.yml`.
- **PDF in the file engine (`kotlin/file-engine/`, `kotlin/file-engine-android/`):** `com.ks.utility.file.pdf` opens PDFs from a file or bytes under `PdfLimits` (200 MiB, 10,000 pages, 40 MP / 16,384 px renders, 30 s open and render timeouts), gives page count and sizes, and renders a page to PNG (`PdfEngine.thumbnail` for page 1) through each OS's own renderer, no PDF library: macOS CoreGraphics (a small C helper built at build time), Windows `Windows.Data.Pdf` (through Windows PowerShell), Android `android.graphics.pdf.PdfRenderer` (`AndroidPdfRenderer`, new module `com.ks:file-engine-android`); password-protected, malformed, zero-page and over-limit PDFs fail with `MalformedDocument`, `SizeLimitExceeded` or the new `FileEngineError.PdfFailure`.
- **Windows PDF renderer keeps one process per open document (`kotlin/file-engine/`):** `PdfEngine.desktop()` on Windows now starts one long-lived Windows PowerShell process when a document opens (never at app start) and speaks a length-prefixed protocol over stdin/stdout (open the PDF once, then page sizes and PNG renders), instead of a process per call; a request over its time limit kills the process (`TIMEOUT`, the next call reopens), `close()`, a JVM shutdown hook and a `Cleaner` end it, and a blocked PowerShell is `RENDERER_UNAVAILABLE`. On the owner's laptop the first thumbnail drops from about 6 s to about 0.6 s and further pages from about 5.3 s to about 11 ms (the old per-call exit crashed in the AMD graphics driver, `RENDER_FAILED`). No public API change; the macOS helper stays one process per call. Also documents the packaging exclude that keeps the macOS helper out of Android apps and records the owner's 2026-12-14 decisions (see `specs/file-engine.md`).
- **Encrypted store for offline downloads (`kotlin/file-engine/`, `kotlin/file-engine-android/`):** `EncryptedFileWriter` writes a download chunk by chunk into a `KSENC1` part file, resumes after a crash at the last whole chunk (`resumeOffset` for an HTTP `Range`), and finishes atomically; a resumed chunk whose bytes differ from the torn chunk on disk fails with the new `CryptoErrorReason.RESUME_MISMATCH` before anything is written, so a GCM nonce is never reused. `ChunkedAesGcm` gains `verify`, `openDecryptedInputStream` and `decryptToBytes(path)` (thumbnails, photos). Device keys per app and OS user: `MasterKeyWrapper` (AES-256-GCM key wrap with a context), `DeviceMasterKey` (macOS Keychain or Windows DPAPI through `OsSecretStore`; only a reference on disk), and `AndroidKeystoreKeyWrapper` (non-exportable Android Keystore key). JCA only, no new dependency. See `specs/encrypted-store.md`.
- **Playback engine encrypted media source (`kotlin/playback-engine/`):** added `EncryptedMediaSource`, `SeekableDataSource`, `SeekableDataSourceFactory`, `ChannelSeekableDataSource`, Android Media3 `SeekableEncryptedDataSource`, and Desktop libVLC `libvlc_media_new_callbacks` integration (`CallbackMediaSession`) so host apps can stream/seek encrypted media in memory with zero plaintext written to disk.

### Changed

- **Selective app notifications (`typescript/tools/affected-apps.mjs`, `.github/workflows/notify-apps.yml`):** added `FILE_APPS = ["ks-streamflix"]` and routed `kotlin/file-engine/` and `.github/workflows/file-engine.yml` to `FILE_APPS`; added `repoFullName`/`APP_REPOS` (`--repos-json`) mapping `ks-tv-launcher` to `kslabs-apps/sushma-tv` and all other apps to `kumasumit/<app>`, handling external-owner token permission failures gracefully.
- **CI, workflow & cache speedups (`.github/workflows/`):** aligned `file-engine.yml` UnRAR cache key (`archive-engine-unrar-...`) with `archive-engine.yml`; replaced `kotlin-app-release.yml` post-job Gradle dependency cache downloads with a `lookup-only: true` probe + `actions/cache/save` on miss only; switched `android`/`mac`/`windows`/`sizes` checkouts in `kotlin-app-release.yml` to `fetch-depth: 1` (`sparse-checkout: specs/` in `sizes`); taught `ci-passed` in `kotlin-app-release.yml` and `tauri-app-release-check.yml` to accept the latest non-docs commit's green CI run when only `specs/**`, `**/*.md`, or `docs/**` changed since; added pinned `Swatinem/rust-cache` to `ci.yml` (`rust` job) and `ks-utility-bump.yml` (`kind == 'tauri'`).
- **Size budgets (`typescript/tools/size-check.mjs`):** mapped `-windows-x64-setup.exe` NSIS installers to `windowsSetupExe` (and `infix:windowsSetupExe`).

### Fixed

- **Android: Matroska with Tracks after the clusters no longer hangs (`KU-042`, `kotlin/playback-engine/`, `kotlin/playback-ui/`):** a Matroska/WebM file whose Tracks element stands after its first Cluster (old Lavf58.29 muxes) never got a decoder and showed the audio-only placeholder for ever; the extractor wrapper (`ChainedCues.kt`) now looks at the file's first 64 KB and fails at once with `PlayerError.Unsupported` and the new `PlaybackState.unsupportedLayout = true` (no new `PlayerError` value, so no host breaks; the public API dump gains the field). `playback-ui` shows the new `error.unsupportedLayout` ("This file can't be played on this device.", with Hindi). Desktop is unaffected. Not built: playing such files, and a no-track timeout (see `specs/playback-contract.md`).
- **Desktop player title wrapping (`KU-040` / `JP-021`, `kotlin/playback-ui/`):** switched `DesktopControlsAt` top bar to weighted `Row` layout with `softWrap = false, maxLines = 1, overflow = TextOverflow.Ellipsis` and added single-line ellipsis bounds to `AudioOnly` (`PlayerScreen.kt`) so titles at `480x360` dp never wrap or overlap.
- **macOS `dev-loop.sh` install safety (`typescript/tools/dev-loop.sh`):** changed default `KS_APPLICATIONS` root from `/Applications` to `$HOME/Applications/aiDevTest`, enforced strict refusal of any `/Applications*` or `/System*` install target (including symlink resolution), and gated all `rm -rf` calls behind `safe_rm_rf` restricting deletions to non-empty paths inside `$HOME/Applications/aiDevTest` or `$HOME/`.

## [0.28.0] - 2026-12-14

### Added

- **Archive engine (`kotlin/archive-engine/`):** standalone plain Kotlin/JVM module (`com.ks:archive-engine`, package `com.ks.utility.archive`) supporting ZIP/ZIP64/ZipCrypto/WinZip-AES, `.7z` (including `.7z.001` split volumes), `.tar`/`.tar.gz`/`.tar.bz2`/`.tar.xz`, `.gz`/`.bz2`/`.xz`, `SecurityGuards`, `SmartExtractPlanner`, and `.github/workflows/archive-engine.yml` (Phase 1).
- **Archive engine UnRAR JNI bridge (Phase 2):** official RARLAB UnRAR `7.3.2` C++ library compiled per host OS (`macos-arm64`, `windows-x64`, `linux-x64`) with streaming `RAR_TEST` + `UCM_PROCESSDATA` callback isolation (zero C++ disk writes), RAR4/RAR5/solid/multi-volume/encrypted/`-hp` support, `UCM_LARGEDICT` guard, and `ArchiveError.NativeLibraryUnavailable`.
- **Hindi glossary (`lang/hindi-terms.json`, `specs/hindi-style.md`):** added 8 owner-approved terms (`Workflow`, `Autocomplete`, `Command block`, `Workspace`, `Broadcast`, `Preview`, `Composer`, `Branch (Git)`) and 4 archive-domain terms (`Archive`, `Extract`, `Compress`, `Overwrite`, owner-approved).

### Changed

- **Selective app notifications (`typescript/tools/affected-apps.mjs`):** registered `"ks-zipextractor"` in `KOTLIN_APPS`, added `ARCHIVE_APPS = ["ks-zipextractor"]`, and routed `kotlin/archive-engine/` and `.github/workflows/archive-engine.yml` to `ARCHIVE_APPS`.

### Fixed

- **Windows release verification (`typescript/tools/release-verify.mjs`):** wait for full process tree exit after `taskkill /PID ... /T /F` in `stopProcessTree` before uninstalling, and pass `/l*v` to `msiexec /x` in `uninstallWindows` with actionable log capture on failure.

## [0.27.0] - 2026-12-13

### Changed

- **Release & CI speedups:** merged Windows verification into the Kotlin `windows` job, reused packaged `ks-tools` across downstream release jobs, cached read-only PROD Gradle dependencies and the Android API 34 emulator system image, folded `baseline` into `publish` using `release-meta`, set `compression-level: 0` on Tauri `release-files`, and added path-aware selective `notify-apps.yml` via `typescript/tools/affected-apps.mjs`.
