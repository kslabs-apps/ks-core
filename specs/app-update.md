---
type: Specification
title: App updates
description: How every KS-Suite app finds a newer version of itself on GitHub, shows it in an "App updates" section, and installs it on each platform, with the shared helpers in Kotlin, Rust and TypeScript.
tags: [update, github, release, checksum, settings, android, macos, windows, chrome-extension]
---

# App updates

Every KS-Suite app tells the user when a newer version of itself is out and, where the platform allows, downloads and installs it. The behaviour below is the same in every app; the helpers in this repository hold the decisions, and the app does the request, the download and the hand-over to the system. Reference implementation: `ks-download-manager` (`src-tauri/src/appupdate.rs`, its `specs/ui.md` "App updates").

## Shared behaviour

### When it checks
- **On demand:** when the user presses **Check for updates**.
- **Automatically**, while **Check for updates automatically** is on (on by default): 10 s after start-up, then again every hour while the app runs, each time only if the check is due (`isCheckDue` / `check_due`): the build has a real version, and no check ran in the last 24 hours. A last check in the future (clock set back) counts as due. Android and TV apps also ask when they come back to the foreground.
- The app saves the time of the last check that got a response from GitHub (in its own settings, any format). A request that failed for lack of network is not recorded, so the next start or hour tries again.
- **Never by itself for a build from source** (`0.0.0`, `DEV_VERSION`). The button still works there and reports what it finds.
- A failed automatic check is only logged; the user sees errors only from the button.

### What it sends
- One request: `GET https://api.github.com/repos/<owner>/<repo>/releases/latest` (`latestReleaseApiUrl`), unauthenticated, with only the headers from `requestHeaders`: `Accept: application/vnd.github+json`, `X-GitHub-Api-Version: 2022-11-28`, and `User-Agent: <repo name>` (GitHub requires one; a browser sets its own). No token, cookie, device or user identifier, and nothing about the app's data.
- Read at most 1 MiB of the response (`MAX_RESPONSE_BYTES`). A non-200 answer (including 404 for "no release yet" and 403/429 rate limits) is an error for the button and silence for the automatic check.
- KS Utility itself never opens a connection ([Rules](rules.md)): the app makes the request with its own HTTP client and passes the body to `evaluate`.
- **Privacy note the app must show**, next to the switch: "Once a day, the app asks GitHub whether a newer version is out. Nothing else is sent." (`common.appUpdate.autoHint`). An app whose privacy promise is "no network unless the user asks" names this request as its one exception in its own spec and first-run text. An app whose rules forbid all network access (`ks-vault`, `ks-expense-manager`: no `INTERNET` permission) has no check at all: its App updates section shows the version and **Get the new version** (`common.appUpdate.getButton`), which opens `releasePageUrl` in the user's browser, so the browser makes the request, not the app.

### Versions
- A version is `vMAJOR.MINOR.PATCH`: one to four numeric parts, optional leading `v`, nothing else (`1.2.3-beta` is not a version; such a tag is ignored). Parts compare as numbers, a missing part counts as zero (`1.0` equals `1.0.0`).
- An update is offered only when the release's tag is strictly higher than the running version. The running version comes from the build (`-PversionName`, the Tauri/Cargo version), which comes from the git tag ([versioning](https://github.com/kumasumit/ks-suite/blob/main/specs/versioning-signing.md)).
- `releases/latest` never returns drafts or pre-releases, so a beta is offered only to whoever installs it by hand.

### Platform tags
An app whose platforms have their own versions (from `v0.10.0`; the suite's [versioning](https://github.com/kumasumit/ks-suite/blob/main/specs/versioning-signing.md)) tags each platform's release `<platform>-vMAJOR.MINOR.PATCH`: `android-`, `google-tv-`, `mac-` (both macOS builds), `windows-` or, from `v0.11.0`, `chrome-` for a Chrome extension (`UpdatePlatform.tagPrefix`, `tag_prefix`, `tagPrefix`; `google-tv-` in Rust and TypeScript from `v0.11.0`). A plain `vMAJOR.MINOR.PATCH` is still a release of every platform.
- Such an app asks `GET https://api.github.com/repos/<owner>/<repo>/releases?per_page=30` (`releasesApiUrl`) instead of `releases/latest`, which may be another platform's release, with the same headers and the same 1 MiB limit, and passes the body to `evaluateReleases`.
- `parseReleases` takes, of the releases on that page, the highest version whose tag is this platform's own or a plain one, skipping drafts and pre-releases. Another platform's tag is never offered (`tagVersion` returns null for it).
- "Get the new version" opens that release's page (`releasePageUrl(tag)`, `release_page_url`, `releaseTagPageUrl`), not `releases/latest`.
- A platform release is not marked latest ([release workflow](release-workflow.md)), so `releases/latest` stays the last release of every platform. **Bridge release:** copies installed before the switch read only `releases/latest`, so the app ships one plain `vX.Y.Z` release whose builds read the release list, before its first platform tag. Each platform's first own version is higher than that bridge version.

### Which file
Assets are matched by file name, case-insensitive, following the same rules as the suite's landing page:

| Platform | Made for it (preferred) | Universal (fallback) |
|---|---|---|
| macOS Apple silicon | `.dmg` containing `aarch64`, `arm64` or `apple-silicon` | `.dmg` with no architecture in its name |
| macOS Intel (no new builds) | `.dmg` containing `x64`, `x86_64`, `amd64` or `intel` | the same |
| Windows x64 | `.msi`, or `.exe` with `setup` or `install` in its name or starting with the repository name, containing `x64`, `x86_64`, `amd64` or `intel`; never one naming `arm64`/`aarch64` | the same without an architecture |
| Android | an `.apk` whose name is not a TV build (`.aab` ignored) | — |
| Google TV | the TV build, an `.apk` named `…-google-tv.apk` (also `googletv`, `android-tv`, `-tv.`) | any other `.apk` (an app with one APK for phone and TV, or a TV-only app) |

KS-Suite macOS releases are Apple silicon only (from `v0.21.0`). An Intel Mac is never offered an Apple silicon file: `parse_releases` leaves out releases without a file for it, and `evaluate` and `evaluate_releases` answer "up to date". An app that calls `parse_release` and picks the file itself gets no file, and shows no installer. A copy built on an older ks-utility shows "newer version, no installer" for such a release.

**A repository with two desktop apps** ([release workflow](release-workflow.md#two-desktop-apps-from-one-tag)) puts a word after the version in one app's file names (`…-v1.2.0-server-macos-arm64.dmg`). Each such app narrows the release to its own files before choosing (`release.forDesktopApp("server")`, `""` for the app without a word) and passes the result to `pickAsset` and `decide`; otherwise it would take the larger file, whichever app's it is. A release without its file gives "no installer".

Of two matches of the same kind, the larger wins (a universal APK over a split one). An app with other names uses `Release.find(predicate)` instead of `pickAsset` and passes the result to `decide`.

### Which files are trusted
An asset is used only when all hold; anything else is dropped before matching:
- its URL starts with `https://github.com/<owner>/<repo>/releases/download/` (this app's own releases) and has no `..`;
- its name is a single file name (no `/`, `\`, control character, or leading `.`);
- GitHub lists a `digest` of the form `sha256:<64 hex digits>`, and a size above zero.

After downloading, the app computes the SHA-256 of the file (`Sha256` / `sha256_file` / `sha256Hex`) and compares it with the asset's (`sha256Matches`). On a mismatch it deletes the file, opens nothing, and says so (`common.appUpdate.damaged`). Downloads go to the app's own data or cache folder, in a subfolder emptied before each download.

## The "App updates" section
Every app's settings has an **App updates** section, as in `ks-download-manager`:

1. "This is version X." (`common.appUpdate.current`), or for `0.0.0` "This copy was built from source…" (`common.appUpdate.dev`).
2. The switch **Check for updates automatically** (`common.appUpdate.auto`) with the privacy note under it (`common.appUpdate.autoHint`).
3. The **Check for updates** button (`common.appUpdate.checkButton`) and a status line beside it: "Checking…", "You have the newest version (X).", "Version X is available.", "Version X has no installer for this system yet." or the error.
4. When an update is found: **Download and install (size)** (`common.appUpdate.installButton`, size formatted with `formatBytes`), then the downloading line and the platform's "opened" text. Where the app cannot install itself (Chrome extension), **Get the new version** (`common.appUpdate.getButton`) opens `releasePageUrl` instead.

The app may also show a bar or notice outside settings when the automatic check finds an update ("Version X is available." with the install button and **Later**, `common.appUpdate.later`); **Later** hides it for that version only.

All texts are in the shared catalogue under `common.appUpdate.*` (English and Hindi, [Hindi style guide](hindi-style.md)); an app adds only what is its own.

## How each platform installs
A Kotlin Mac app installs a [signed update](#signed-updates) itself. Everywhere else the install step is the user's own: the app only hands the verified file to the system. No updater framework and no new dependency.

- **Desktop helper** (from `v0.15.0`): `DesktopInstaller(appName, beforeQuit).open(file)` (Kotlin, `com.ks.utility.appupdate`) and `app_update::install::open(file, app_name)` (Rust) do the two steps below, so an app does not write them itself. Kotlin quits by itself; Rust returns `Opened::Mac` or `Opened::Windows`, and the Tauri app quits (`app.exit`) after its own clean-up: at once on Windows, after `MAC_QUIT_AFTER` on macOS. In the TypeScript store, the app's `install()` then resolves to `"macos-closes"` (from `v0.17.0`) for `Opened::Mac`, so `openedNote` gives `openedMacCloses`; `MAC_QUIT_AFTER_MS` is the delay. `"macos"` keeps giving `openedMac` for an app that does not quit. Another system or file is an error (`common.appUpdate.openFailed`). `open` installs nothing silently.
- **macOS** (an unsigned release, or where [signed updates](#signed-updates) cannot replace the app): quarantine the `.dmg` as a browser download would (`com.apple.quarantine`, so Gatekeeper checks it) and open it. Then show `common.appUpdate.openedMacCloses` ("The disk image is open. {app} now closes: drag it into Applications, choose Replace, then open it again.", `{app}` the app's name), and after 6 seconds save and quit, because Finder cannot replace an app that is running. `common.appUpdate.openedMac` (no quitting) stays for an app that has not moved to the helper yet. Every macOS update message (these two and the in-place `common.appUpdate.installing`, which only Mac uses) also tells the user how to get past Gatekeeper's prompt (Done, then Open Anyway in Privacy & Security), because Move to Trash deletes the app; in place it should not prompt (the quarantine mark is removed), but builds are ad-hoc signed, so the tip is shown on every Mac update to be safe (owner, 2026-12-04, after losing JaiPlayer 1.15.0 twice that way).
- **Windows:** mark the installer with the internet zone (`Zone.Identifier`, zone 3, so SmartScreen checks it), start it (`msiexec /i` for an `.msi`), then save and quit at once so it can be replaced (`common.appUpdate.openedWindows`).
- **Android (phone and TV):** download the APK with the app's own HTTP client into its cache folder, verify the SHA-256, then hand it to the system installer: `PackageInstaller` session, or an `ACTION_VIEW`/`ACTION_INSTALL_PACKAGE` intent with a `content://` URI from a `FileProvider` and `FLAG_GRANT_READ_URI_PERMISSION` (`common.appUpdate.openedAndroid`). This needs:
  - `android.permission.REQUEST_INSTALL_PACKAGES` in the manifest;
  - from Android 8, the user's "install unknown apps" permission for this app: if `packageManager.canRequestPackageInstalls()` is false, show `common.appUpdate.allowInstall` with **Open system settings** (`common.appUpdate.allowInstallButton`), which opens `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES` with `package:<the app's id>`; when the user comes back, try again;
  - the APK signed with the same key as the installed app (the suite's release signing), or Android refuses the update.
  An app distributed through a store that forbids self-updates leaves the install button out there and shows **Get the new version** instead. This Android glue lives in each app (it needs the Android SDK, which this repository does not use).
- **Chrome extension:** an extension loaded unpacked cannot update itself and never checks the network on its own. It shows "Version X is available." with **Get the new version**, which opens `releasePageUrl`, and `common.appUpdate.extensionHint`. Where a desktop app pairs with the extension, the app's check supplies the version (as in `ks-download-manager`); otherwise the extension compares with `isNewerVersion` against a version it was given, and makes no request of its own.

## Signed updates
Mac apps install their own updates (the owner, 2026-11-30; the suite's [versioning and signing](https://github.com/kumasumit/ks-suite/blob/main/specs/versioning-signing.md), "Mac in-app updates"): one click, and the app closes, is replaced and opens again, without Gatekeeper's check, which stays for the first, manual install. Because of that the app checks our own signature: the release workflow signs `SHA256SUMS` with the suite's update key (Ed25519) and attaches `SHA256SUMS.sig` ([release workflow](release-workflow.md#update-signature)). Kotlin, and Rust for the Tauri apps (Download Manager, Forge) from the Rust API below (the owner approved the Ed25519 dependency on 2026-12-04; [plan](plan-rust-signed-update.md); on `dev`, untagged).

The app downloads three assets of the release, each checked against GitHub's digest as usual: the `.dmg` (keeping its name), `SHA256SUMS` and `SHA256SUMS.sig` (`release.find { it == UpdateSignature.SUMS_NAME }`, `SIGNATURE_NAME`). Then, off the interface's thread:

```kotlin
val trust = DesktopInstaller.Trust("com.ks.app", currentVersion) // the suite's keys
when (val result = DesktopInstaller("KS App", beforeQuit = ::save).install(dmg, sumsBytes, signatureTextOrNull, trust)) {
    DesktopInstaller.Installation.Installing -> // show common.appUpdate.installing; the app quits in 1.5 s
    is DesktopInstaller.Installation.Handed -> // show openedMacCloses or openedWindows, by result.how
}
// catch DesktopInstaller.RefusedException: common.appUpdate.refused; other errors: openFailed
```

- **Refused** (nothing is opened or changed): the signature is by neither key; the file's SHA-256 is not the one signed for its name; on a Mac, the app in the image has another bundle ID, or its `CFBundleShortVersionString` is not higher than the running app's (an old signed release cannot be played again).
- **In place** (Mac): the image is mounted out of sight, the new app is copied beside the running one (`ditto`), its quarantine mark is removed (a failed removal, or any mark left when checked with `xattr -lr`, hands the update to the system instead, reason `QUARANTINE_REMAINS`; KU-038), and after the app has quit a script moves the old app aside, moves the new one in and opens it; if either fails, the old app is put back and opened. The old copy is kept until the new app has shown that it started, and put back if it did not ([keeping the previous app](#keeping-the-previous-app)).
- **Handed to the system** instead, as `open` does, with Gatekeeper's check (`Installation.Handed.why`): no signature (releases made before signing), a runtime without Ed25519, a DEV build, a program not run from an app bundle, the app on a read-only disk image or translocated, the app or its folder not writable, and **Windows** after the checks (it shows its installer).
- **Keys:** the suite's two public keys, the one in use and a spare, are in `DesktopInstaller.SUITE_PUBLIC_KEYS`, so a lost or leaked key can be replaced without every user installing by hand; a signature by either is accepted.
- **The app's part:** the JDK module `jdk.crypto.ec` in `nativeDistributions { modules(…) }` (JDK 17: without it nothing can be checked and every update is handed to the system); the secret `KS_UPDATE_KEY` in the environment `production` of its repository, and `secrets: inherit` in its release caller ([secrets](release-workflow.md#secrets)). A version already installed cannot install itself until it carries this code: the first signed version arrives by the drag install.
- **What the signature protects:** corrupted or swapped files and leaked tokens, not a takeover of the owner's GitHub account (the owner chose signing in CI).
- **Android and Google TV** are unchanged: the system installer asks. **Windows** still shows its installer; installing there without it was not built or tried.

### Keeping the previous app
`open -n` reports success even when the new app dies at once, so the old app was lost in that case (Astra AST-029: found by running the swap in disposable bundles; 27 cases per stack, no user data lost, `KU-067`). The swap script, one file for Kotlin and Rust (`shared/app-update/mac-swap.sh`, embedded in both), now keeps the old app as `.X.app.previous` until one of these verdicts, polled every half second:

| Verdict | When | Then |
|---|---|---|
| `confirmed` | the app wrote `confirmed <nonce>` to the state file (`.X.app.update-state`, beside the app) | the old app is deleted |
| `grace` | no `started` mark within 15 s and the program is still running (an app that does not use the helper) | the old app is deleted |
| `dead` | the program never appeared in 20 polls (about 10 s: macOS can take seconds to check and start a freshly copied app), or, once it was seen or wrote `started`, it is gone for 5 polls in a row (`KU-075`) | rollback |
| `timeout` | the app wrote `started` but not `confirmed` within 60 s | the new app is stopped, rollback |

**One deleter, and never no app** (`KU-074`): while the script runs, only it deletes `.X.app.previous`; the app's helper writes marks and never removes what a live script may need. A rollback first looks for `confirmed` once more (then the update stands) and for the old app (without one the new app stays, running, and nothing is recorded). It then moves the new app aside and the old one in by renaming, and puts the new app back when the old one cannot be moved in, so `.previous` is kept and an app stays at the path; if that fails too, both copies are kept. `failed-update.json` is written beside itself and renamed. A leftover `.previous` that cannot be removed before the swap stops the update instead of being written into.

A rollback writes `~/Library/Application Support/<bundle id>/failed-update.json` (`{version, sha256, at}`), stops the new app if it runs, puts the old app back and opens it. Opening that fails is a rollback too; a failed move of the new app into place is not recorded (nothing was wrong with the file). The installer refuses a file whose sha256 is recorded there (`Refusal.PREVIOUSLY_FAILED`, Rust `Refusal::PreviouslyFailed`) unless called with `retryFailed` (Kotlin `install(..., retryFailed = true)`, Rust `install_retrying(..., true)`); a rebuild has another sha256 and is not refused. The script runs in a process group of its own (Kotlin starts it through `/bin/sh -c 'trap "" HUP; set -m; ... &'`, Rust uses `process_group(0)`) and ignores hang-up.

**The app's part** (two calls, so the verdict is not left to liveness alone): `UpdateConfirm.onStart()` (Rust `confirm::on_start()`) as early as the process can, which marks the update as started and removes what an update whose script died left behind (a `.update` put there more than an hour ago; a `.previous` confirmed more than an hour ago, older than an hour with no state file, or unconfirmed for a day; an unreadable state file older than an hour); and `UpdateConfirm.confirmStartup()` (`confirm::confirm_startup()`) when the first window has been drawn (any screen counts, a sign-in included), which marks it confirmed, so the script removes `.previous`. `confirmStartup()` is safe on the UI thread: it reads the state file and `Info.plist`, never throws, starts no program there and writes the mark on a thread of its own (an app that exits within that instant may go unconfirmed). Both do nothing unless the running app has the version the pending update brings. An app that calls neither is judged by the 15 s grace. `UpdateConfirm.failedUpdate(bundleId)` / `clearFailedUpdate` (Rust `confirm::failed_update`, `clear_failed_update`) read and forget the record, so the app can say that an update was undone. Apps adopt this when they next move to the ks-utility version that carries it.

**Tests** (macOS only; `KU-067`): `shared/app-update/test/cases.tsv` lists 45 cases (success with and without the helper, failed moves and opens, a new app that exits or crashes at once, never confirms, dies after starting or within the grace, confirms late, first appears after 3 s, never appears, confirms as the rollback begins, an old app that is missing or cannot be moved back, a failure record that cannot be written, leftovers of an earlier run, and SIGKILL and SIGTERM at nine steps of the script); the Kotlin `SwapMatrixTest` and the Rust `swap_matrix` test run each case in a temporary HOME and Applications folder, through shims for `mv`, `rm`, `sleep`, `open` and `pgrep` that inject the faults and refuse any path outside the case, and check the app at its path, the old app, `failed-update.json`, the leftovers and the hashes of the person's data (unchanged in every case). `a3` and `c3` use the real `/usr/bin/open` in both stacks and run only with `KS_TEST_REAL_OPEN=1` (the fake app is background-only: no Dock icon, no focus). `UpdateConfirmTest` and the Rust `confirm` tests cover the helper, its clean-up with an injected clock and the failed-update record.

### Rust (the Tauri apps)
With the Cargo feature `signed-update` (off by default; it brings `ed25519-dalek`, verification only, see [Dependencies](dependencies.md#ed25519-verification-for-signed-updates-rust)). The same rules, keys and files as Kotlin:

- `app_update::signature`: `SUMS_NAME`, `SIGNATURE_NAME`, `SUITE_PUBLIC_KEYS` (equal to `DesktopInstaller.SUITE_PUBLIC_KEYS`, a test keeps them so), `check(sums, signature, public_keys) -> Check::{Valid, Invalid}` (own base64 decoder and SPKI header check, `verify_strict`; there is no `Unavailable`) and `checksum(sums, name)`.
- `app_update::install`: `Trust::suite(bundle_id, current_version)` (or a `Trust` with keys of its own), `install(file, app_name, sums, signature, &trust) -> Result<Installation, InstallError>`. `Installation::Installing` (show `common.appUpdate.installing`; the app does its clean-up and quits after `INSTALL_QUIT_AFTER`, 1.5 s, with Tauri's `app.exit`), `Installation::Handed { how: Opened, why: Why }` (as `open`; `Why` is Kotlin's without `CannotCheck`) or `InstallError::Refused(Refusal::{Signature, Checksum, WrongApp, NotNewer, PreviouslyFailed})` (show `common.appUpdate.refused`) and `InstallError::Io` (`installFailed`). The running bundle is `…/X.app/Contents/MacOS/<bin>` from `std::env::current_exe()`; the mount is `hdiutil attach -nobrowse -readonly -noautoopen -mountpoint <own temporary folder>` (the mount point is ours, so no output has to be parsed).
- The command lines and the swap script are pure functions (`attach_command`, `ditto_command`, `swap_command`, `SWAP_SCRIPT`, …), tested without running them; a macOS-only test mounts a built disk image of a dummy app, swaps it in and puts the old one back when opening fails.
- TypeScript: `install()` of the update driver can resolve to `"installing"` (`INSTALL_QUIT_AFTER_MS`) or `"refused"` (phase `failed`, so it can be tried again); `openedNote` gives their keys.

Checked 2026-12-01 on the Mac (Apple silicon, JDK 17): a packaged `jpackage` app with the modules `java.base,jdk.crypto.ec` installed a signed disk image of its next version, quit, and opened as that version, leaving no mounted image, spare copy or script. Not checked: an app's own build, `/Applications`, and an app run by another user.

## API
Same names in each language, written in its own style. None of them opens a connection.

| Purpose | Kotlin (`com.ks.utility.appupdate`) | Rust (`ks_utility::app_update`, `ks_utility::sha256`) | TypeScript (`ks-utility`) |
|---|---|---|---|
| Constants | `AppUpdate.DEV_VERSION`, `CHECK_INTERVAL_MS`, `STARTUP_DELAY_MS`, `RECHECK_EVERY_MS`, `MAX_RESPONSE_BYTES` | `DEV_VERSION`, `CHECK_INTERVAL`, `STARTUP_DELAY`, `RECHECK_EVERY`, `MAX_RESPONSE_BYTES` | `DEV_VERSION`, `CHECK_INTERVAL_MS`, `STARTUP_DELAY_MS`, `RECHECK_EVERY_MS`, `MAX_RESPONSE_BYTES` |
| Versions | `AppUpdate.parseVersion`, `isNewer`, `isDevVersion` | `parse_version`, `is_newer`, `is_dev_version` | `parseVersion`, `isNewerVersion`, `isDevVersion` |
| Daily schedule | `AppUpdate.isCheckDue(enabled, current, lastCheckMs?, nowMs)` | `check_due(enabled, current, Option<SystemTime>, SystemTime)` | `isCheckDue(enabled, current, lastCheckMs \| null, nowMs)` |
| Repository and request | `GitHubRepo.parse("owner/name")`, `.latestReleaseApiUrl`, `.latestReleasePageUrl`, `.downloadPrefix`, `.requestHeaders` | `Repo::parse`, `.latest_release_api_url()`, `.latest_release_page_url()`, `.download_prefix()`, `.request_headers()` | `parseRepo`, `latestReleaseApiUrl`, `releasePageUrl`, `downloadPrefix`, `requestHeaders` |
| Platform | `UpdatePlatform` (`MACOS_ARM64`, `MACOS_X64`, `WINDOWS_X64`, `ANDROID`, `GOOGLE_TV`, from `v0.11.0` `CHROME`), `.current()`, `.detect(...)`; an Android app running on a TV passes `GOOGLE_TV` itself (never detected), so a phone never installs a TV build and a TV never a phone build. A Chrome extension passes `CHROME` (never detected): it has no installer file, so `pickAsset` finds none and only the tag matters | `Platform` (from `v0.11.0` also `GoogleTv`, `Chrome`, never detected), `Platform::current()` | `Platform` (`"macos-arm64"`, …, from `v0.11.0` also `"google-tv"`, `"chrome"`); the app supplies it |
| Read the response | `AppUpdate.parseRelease(json, repo)` → `Release(version, assets, tag)` | `parse_release(json, &repo)` → `Release` | `parseRelease(textOrObject, repo)` → `Release` (`tag` added) |
| Downloaded files (KU-037, `dev`) | `AppUpdate.removeInstalledDownloads(dir, current)`: at every start, deletes `…-vX.Y.Z…` files in the app's update folder of version `current` or older; newer, unversioned files and anything in an untagged build stay. Each app calls it where it owns the folder | `app_update::remove_installed_downloads(dir, current)`, same rules (Download Manager's own copy, DM-007, moves to it) | none |
| DEV builds (from `v0.19.0`) | `AppUpdate.isDevBuild(version)`: `0.0.0` or `X.Y.Z-dev+<commit>`, never offered a release | `is_dev_build` | `isDevBuild` |
| Platform tags (from `v0.10.0`) | `UpdatePlatform.tagPrefix`, `AppUpdate.tagVersion(tag, platform)`, `GitHubRepo.releasesApiUrl`, `.releasePageUrl(tag)`, `AppUpdate.parseReleases(json, repo, platform)`, `evaluateReleases(json, repo, current, platform)` | `Platform::tag_prefix()`, `tag_version`, `Repo::releases_api_url()`, `.release_page_url(tag)`, `parse_releases` → `TaggedRelease { release, tag }`, `evaluate_releases` | `tagPrefix`, `tagVersion`, `releasesApiUrl`, `releaseTagPageUrl`, `parseReleases`, `evaluateReleases` |
| Choose the file | `AppUpdate.pickAsset`, `Release.find`; from `v0.22.0` `Release.forDesktopApp` | `pick_asset`, `Release::find` | `pickAsset`; from `v0.22.0` `forDesktopApp` |
| Decide | `AppUpdate.evaluate` / `decide` → `UpdateOutcome` (`UpToDate`, `Available`, `NoInstaller`); null = unreadable | `evaluate` / `decide` → `Outcome`; `None` = unreadable | `evaluateRelease` / `decide` → `Outcome` (`result`: `upToDate`, `available`, `noInstaller`); null = unreadable |
| Checksum | `Sha256.hex(bytes \| stream \| file)`, `Sha256.matches` | `Sha256`, `sha256_hex`, `sha256_reader`, `sha256_file`, `sha256_matches` | `sha256Hex` (Web Crypto), `sha256Matches` |
| Section state | — (Compose apps hold it in their view model) | — | `createUpdateStore(driver, appName)`: `getState`, `subscribe` (fits `useSyncExternalStore`), `setCurrent`, `setAvailable`, `checkNow`, `installNow`, `dismiss`, `showBanner`; notes are `{ key, params }` for the app's translator; `openedNote` |

The Rust and Kotlin parts read the JSON with a small private reader, since they have no dependencies. In a Tauri app the Rust side checks, downloads and opens, and the TypeScript store drives the interface through the app's commands (`UpdateDriver.check`, `install`).
