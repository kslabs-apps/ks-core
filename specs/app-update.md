---
type: Specification
title: App updates
description: How every KS-Suite app finds a newer version of itself on GitHub, shows it in an "Updates" section and a pop-up, and installs it on each platform, with the shared helpers in Kotlin, Rust and TypeScript.
tags: [update, github, release, checksum, settings, android, macos, windows, chrome-extension]
---

# App updates

Every KS-Suite app tells the user when a newer version of itself is out and, where the platform allows, downloads and installs it. The behaviour below is the same in every app; the helpers in this repository hold the decisions, and the app does the request, the download and the hand-over to the system. Reference implementation: `ks-download-manager` (`src-tauri/src/appupdate.rs`, its `specs/ui.md` "App updates").

## Shared behaviour

### When it checks
Decision D67 (2026-12-18), from `v0.33.0`:
- **On demand:** when the user presses **Check for updates**. This ignores both timers below.
- **Automatically**, only while **Check for updates automatically** is on. It is **off by default**: until then the app makes no update request at all. With it on, the app asks once when it is opened, if a check is due: the build has a real version, the last check that got an answer (`200` or `304`) is 3 days old, and the last attempt of any kind is 1 day old (`isCheckDue` with `lastSuccess` and `lastAttempt`, Rust `check_due_after`, TypeScript `isCheckDueAfter`). A time in the future (clock set back) counts as past. At most one request per start; no timer while the app runs, no retry.
- The numbers are in `shared/update-timing.json`; a test in each language fails when its constants differ.
- **Never by itself for a build from source** (`0.0.0`, `DEV_VERSION`) or a DEV build.
- A failed automatic check is silent; the user sees errors only from the button.

### What it asks
1. `GET https://kslabs-apps.github.io/updates.json` ([the manifest](#the-manifest)), with `If-None-Match` and the saved ETag. `304` means nothing changed: the saved entry answers.
2. **Only after a press of the button**, when that fails: one request to the same manifest through GitHub's CDN, `GET https://raw.githubusercontent.com/kslabs-apps/kslabs-apps.github.io/main/site/updates.json` (Kotlin `UpdateManifest.FALLBACK_URL`, Rust `manifest::MANIFEST_FALLBACK_URL`, TypeScript `MANIFEST_FALLBACK_URL`; D73, from the next minor version after `v0.33.1`). It never gets the primary's ETag, and its own is not kept. Until then this step was GitHub's Releases API (`releasesApiUrl`), whose 60 requests an hour for each address ran out on shared office and mobile networks; no updater asks `api.github.com` any more. `releasesApiUrl` and `parseReleases` stay for apps that call them.
   - **The site's part:** `updates.json` is generated when the site is published and is git-ignored, so the raw address answers `404` until the site's Pages workflow commits `site/updates.json` to `main` whenever it changes (a `contents: write` step with `[skip ci]`, after the comparison and before the deploy). A `404` there is an ordinary "Couldn't check".

**A server that is busy** (D73). `403` and `429` are GitHub's rate limits (`isRateLimited`, `is_rate_limited`). They are never shown as a number: the screens say `common.appUpdate.checkBusy`, "Update check is temporarily busy — try again in a few minutes" ("अपडेट की जांच अभी व्यस्त है — कुछ मिनट बाद फिर से कोशिश करें").
- When both requests of a press fail and either was a rate limit, the answer is busy (`UpdateAnswer.Busy`, `UpdateStep.Busy`; TypeScript `UpdateCheckBusy` and the section's status `"busy"`). One server busy and the other answering is an answer.
- Then no request is made, by the button or the automatic check, for 2 minutes, doubled for each busy answer in a row (4, 8, 16, 32) up to 1 hour, or the server's `Retry-After` in seconds when that is longer, at most 1 hour (`busyBackoffMs`, `busy_backoff`, `parse_retry_after`). A press in that time gives the busy answer again at once. Any answer ends the wait. A wait longer than an hour (the clock was set back) is over (`still_busy`).
- The engine keeps `update.busyUntil` and `update.busyCount` in the app's store. The numbers and cases are in `shared/update-timing.json` (`busyBackoffFirstMs`, `busyBackoffMaxMs`, `busyCases`).
- The TypeScript store shows `checkBusy` for any check error that names HTTP 403 or 429 (`isBusyError`), whatever the app's own `errorNote` says, so a Tauri app that passes on Rust's "HTTP 403" still shows no number.
- **Tests** run only against `127.0.0.1`: Kotlin `LoopbackUpdatesTest` (the real `HttpsUpdates` and `UpdateEngine` against a local server: `200`, `304`, the CDN copy after a failed manifest, `403` and `429` with `Retry-After`) and `UpdateEngineTest`; TypeScript `appUpdateBusy.test.ts` (the same answers from a local `node:http` server); Rust `a_rate_limit_is_busy_with_a_rising_wait` and the shared cases.

No token, cookie, device or user identifier, and nothing about the app's data. `utility-app-update`, the Rust crate and the TypeScript package never open a connection ([Rules](rules.md)); the app's HTTP client does, or `utility-app-update-ui` for a Compose app.
- **Privacy note the app must show**, next to the switch: `common.appUpdate.autoHint`. An app whose privacy promise is "no network unless the user asks" names this request in its own spec and first-run text.
- **An app that never goes online** (Kavach Vault, Dhan Khata: no `INTERNET` permission) has no check: its section shows the version, and **Check for updates** opens its place on the KS Labs site in the user's browser.
- **A Google Play build** has no Updates section; Play updates it.

### The manifest
`updates.json` is generated by the suite's site from the same release data as its landing page. It is not signed: at worst a changed manifest announces a version whose install then fails, because every file is checked against the release's signed list.
- `apps.<app>.<part>.<platform>` is `{version, tag, asset, sha256}`. The part is `app`, or a program's name in an app with two (`client`, `server`). Platforms: `android`, `google-tv`, `macos`, `windows`; no `chrome`.
- `summary` (1 to 5 plain lines, at most 400 characters) and `notesUrl` stand at the app, or in the platform's entry when the platforms have different versions; the entry is read first.
- Readers: Kotlin `UpdateManifest`, Rust `app_update::manifest`, TypeScript `appUpdate.ts`. All three pass `shared/app-update/manifest-cases.json`.
- A body over 64 KB, an unreadable one, or a tag or file name that is not one safe path segment, or a tag that is not this version for this platform, is "Couldn't check". The client builds every download address itself from the repository, the tag and the file name.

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

## The Updates section and the pop-up
The same on every platform, in English and Hindi (`common.appUpdate.*`). Settings has **Updates**:

1. "Version X" (`version`), and after a Mac update that was put back, "Version X could not start, so the previous version was kept." (`rolledBack`) until it is dismissed.
2. The switch **Check for updates automatically** (`auto`), off by default, with the privacy note (`autoHint`).
3. **Check for updates** (`checkButton`) and its answer: "Checking…", "Up to date", "Couldn't check", or "Update available (vX)". The last stays until the update is installed and opens the pop-up.

**The pop-up:** "Version X is available", the summary as plain text (never HTML), **Release notes** (opens the release's page; not on a TV), **Not now** and **Install**.
- The focus starts on **Not now**, so a stray press of a remote never installs.
- After an automatic check it comes once, right after the start, and never during playback, a game or a running task: then it waits for the next start. After a press of the button it always comes.
- **Not now** is quiet until the next automatic check, and ends a download in progress. There is no "Skip this version".
- **Install** downloads `SHA256SUMS`, `SHA256SUMS.sig` and the file, checks the signature, then the file's SHA-256 against the signed list, and only then installs. Any failure installs nothing and says why.

### The shared updater
**Compose apps** (Android, Google TV, macOS, Windows) take all of it from `com.ks:utility-app-update-ui` (`includeBuild("ks-utility/kotlin/utility-app-update-ui")`):

```kotlin
val updates = SharedAppUpdates(
    UpdateEngine(GitHubRepo.parse("kslabs-apps/demo")!!, app = "demo", platform = platform, currentVersion = version, store = store, http = HttpsUpdates()),
    DesktopUpdateInstall("com.ks.demo", version, File(cacheDir, "update"), DesktopInstaller("Demo", beforeQuit = ::save)), // or AndroidUpdateInstall(context)
    isBusy = { playing },
)
updates.onAppOpened()          // the first screen is drawn; on Android at each new opening, not after a rotation
updates.onForeground()         // Android, onResume: goes on after "Install unknown apps"
UpdatesSection(updates)        // in Settings
UpdatePopup(updates, "Demo")   // at the root of the app
```

- `UpdateStore` is the app's preferences: `update.automatic`, `update.lastSuccess`, `update.lastAttempt`, `update.etag`, `update.found`, `update.showAtStart`. The switch of an earlier updater (`update.auto`) is not read, so every app starts off.
- One `SharedAppUpdates` per process. On Android it keeps no activity; each one calls `AndroidUpdateInstall.attach(this)` in `onCreate`.
- **Mac apps** also call `UpdateConfirm.onStart()` and `confirmStartup()` ([keeping the previous app](#keeping-the-previous-app)).
- **Android:** the permissions and the `FileProvider` are in the app's own manifest, and not in its Google Play build.
- **The release caller** of an app with this updater on Android or Google TV sets `signed-updates: true` ([update signature](release-workflow.md#update-signature)): the updater installs nothing from a release without `SHA256SUMS.sig`, and a release of Android files alone has none by default.
- An app that never goes online uses `OfflineUpdatesSection(version, onOpenStore)` and nothing else.
- `UpdateTags` names the controls for an app's tests.

**Tauri apps** use the Rust functions and, for the screens, `ks-utility/updates-section` (TypeScript).

## How each platform installs
A Kotlin Mac app installs a [signed update](#signed-updates) itself. Everywhere else the install step is the user's own: the app only hands the verified file to the system. No updater framework and no new dependency.

- **Desktop helper** (from `v0.15.0`): `DesktopInstaller(appName, beforeQuit).open(file)` (Kotlin, `com.ks.utility.appupdate`) and `app_update::install::open(file, app_name)` (Rust) do the two steps below, so an app does not write them itself. Kotlin quits by itself; Rust returns `Opened::Mac` or `Opened::Windows`, and the Tauri app quits (`app.exit`) after its own clean-up: at once on Windows, after `MAC_QUIT_AFTER` on macOS. In the TypeScript store, the app's `install()` then resolves to `"macos-closes"` (from `v0.17.0`) for `Opened::Mac`, so `openedNote` gives `openedMacCloses`; `MAC_QUIT_AFTER_MS` is the delay. `"macos"` keeps giving `openedMac` for an app that does not quit. Another system or file is an error (`common.appUpdate.openFailed`). `open` installs nothing silently.
- **macOS** (an unsigned release, or where [signed updates](#signed-updates) cannot replace the app): quarantine the `.dmg` as a browser download would (`com.apple.quarantine`, so Gatekeeper checks it) and open it. Then show `common.appUpdate.openedMacCloses` ("The disk image is open. {app} now closes: drag it into Applications, choose Replace, then open it again.", `{app}` the app's name), and after 6 seconds save and quit, because Finder cannot replace an app that is running. `common.appUpdate.openedMac` (no quitting) stays for an app that has not moved to the helper yet. Every macOS update message (these two and the in-place `common.appUpdate.installing`, which only Mac uses) also tells the user how to get past Gatekeeper's prompt (Done, then Open Anyway in Privacy & Security), because Move to Trash deletes the app; in place it should not prompt (the quarantine mark is removed), but builds are ad-hoc signed, so the tip is shown on every Mac update to be safe (owner, 2026-12-04, after losing JaiPlayer 1.15.0 twice that way).
- **Windows:** mark the installer with the internet zone (`Zone.Identifier`, zone 3, so SmartScreen checks it), start a small hidden, detached PowerShell process, and quit at once (`common.appUpdate.openedWindows`). That process (one script for Kotlin and Rust, `shared/app-update/windows-relaunch.ps1`):
  1. waits for the app's process to end (at most 60 s), so no file is in use;
  2. runs the installer visibly and waits for it (`msiexec /i "<file>"` for an `.msi`, the `.exe` itself otherwise; its own window, nothing silent);
  3. if it exits with 0 or 3010 (a restart is needed later), starts the app again from the path it was running from (an MSI upgrade keeps the folder). Any other code, 1602 (cancelled) among them, starts nothing.

  The paths (the installer, the app, with spaces or apostrophes) are never pasted into a command line: three lines (`$AppPid`, `$Installer`, `$App`, each path a single-quoted PowerShell string with every kind of single quote doubled) go before the script, and the whole is passed as `-EncodedCommand` (base64 of UTF-16LE). Kotlin: `DesktopInstaller.windowsRelaunchCommand(installer, pid, app)`; the app is jpackage's `jpackage.app-path`, else the process's own program unless that is a bare `java`. Rust: `app_update::install::windows_relaunch_command(installer, app, pid)`, with `open_with(file, app_name, exe, pid)` (and `open`, from `std::env::current_exe()` and `std::process::id()`); `spawn_detached` starts it with no console window, in a process group of its own and, where the app's job allows, out of that job. From `v0.33.2`; before it the Kotlin helper waited and started the installer but did not reopen the app, and Rust started the installer while the app was still running (an MSI upgrade succeeded, but the app stayed closed).
- **Android (phone and TV):** download the APK with the app's own HTTP client into its cache folder, verify the SHA-256, then hand it to the system installer: `PackageInstaller` session, or an `ACTION_VIEW`/`ACTION_INSTALL_PACKAGE` intent with a `content://` URI from a `FileProvider` and `FLAG_GRANT_READ_URI_PERMISSION` (`common.appUpdate.openedAndroid`). This needs:
  - `android.permission.REQUEST_INSTALL_PACKAGES` in the manifest;
  - from Android 8, the user's "install unknown apps" permission for this app: if `packageManager.canRequestPackageInstalls()` is false, show `common.appUpdate.allowInstall` with **Open system settings** (`common.appUpdate.allowInstallButton`), which opens `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES` with `package:<the app's id>`; when the user comes back, try again;
  - the APK signed with the same key as the installed app (the suite's release signing), or Android refuses the update.
  An app distributed through a store that forbids self-updates leaves the install button out there and shows **Get the new version** instead. `AndroidUpdateInstall` does all of this.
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
- **Unsigned releases are refused** (from the next release after `v0.35.0`, both `DesktopInstaller.install` and Rust `app_update::install`): a desktop release with no `SHA256SUMS.sig` is refused with `Refusal.SIGNATURE` / `Refusal::Signature` and never handed to the system (`common.appUpdate.refused`). Verified across `kslabs-apps` before enforcing: 8 of 8 desktop-bearing / signed-update apps (`agni-forge`, `garuda-downloader`, `griha-hub`, `jaiplayer`, `karya-code`, `kiran-beam`, `pachisi-ludo`, `potli-zip`) ship `SHA256SUMS.sig` on their newest published release; `dhan-khata` and `kavach-vault` are Android-only with no desktop releases and are unaffected by the desktop installer check. (`Why.NOT_SIGNED` / `Why::NotSigned` stays in the enum for source/API compatibility.)
- **Handed to the system** instead, as `open` does, with Gatekeeper's check (`Installation.Handed.why`): a runtime without Ed25519 (Kotlin `Why.CANNOT_CHECK`), a DEV build, a program not run from an app bundle, the app on a read-only disk image or translocated, the app or its folder not writable, and **Windows** after the checks (it shows its installer, then the app opens again as above; Rust starts it through `Context.start` with `Context.exe` and `Context.pid`).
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

**A step of the app's own before the swap** (Rust only, `install_before_swap`; off in every other install function): it is called with the new app as it lies beside the running one, once, directly before the swap script starts. By then the release's signature, the checksum, the bundle id, the version and the quarantine mark have been checked. It is not called when the update is refused or handed to the system, so never on Windows and never by a DEV build. It cannot stop the update, which waits until it returns: it has to limit its own time. ks-utility does not verify Apple's code signature of the app; an app that starts something from the new one, or trusts it with something, does that itself.

A rollback writes `~/Library/Application Support/<bundle id>/failed-update.json` (`{version, sha256, at}`), stops the new app if it runs, puts the old app back and opens it. Opening that fails is a rollback too; a failed move of the new app into place is not recorded (nothing was wrong with the file). The installer refuses a file whose sha256 is recorded there (`Refusal.PREVIOUSLY_FAILED`, Rust `Refusal::PreviouslyFailed`) unless called with `retryFailed` (Kotlin `install(..., retryFailed = true)`, Rust `install_retrying(..., true)`); a rebuild has another sha256 and is not refused. The script runs in a process group of its own (Kotlin starts it through `/bin/sh -c 'trap "" HUP; set -m; ... &'`, Rust uses `process_group(0)`) and ignores hang-up.

**The app's part** (two calls, so the verdict is not left to liveness alone): `UpdateConfirm.onStart()` (Rust `confirm::on_start()`) as early as the process can, which marks the update as started and removes what an update whose script died left behind (a `.update` put there more than an hour ago; a `.previous` confirmed more than an hour ago, older than an hour with no state file, or unconfirmed for a day; an unreadable state file older than an hour); and `UpdateConfirm.confirmStartup()` (`confirm::confirm_startup()`) when the first window has been drawn (any screen counts, a sign-in included), which marks it confirmed, so the script removes `.previous`. `confirmStartup()` is safe on the UI thread: it reads the state file and `Info.plist`, never throws, starts no program there and writes the mark on a thread of its own (an app that exits within that instant may go unconfirmed). Both do nothing unless the running app has the version the pending update brings. An app that calls neither is judged by the 15 s grace. `UpdateConfirm.failedUpdate(bundleId)` / `clearFailedUpdate` (Rust `confirm::failed_update`, `clear_failed_update`) read and forget the record, so the app can say that an update was undone. Apps adopt this when they next move to the ks-utility version that carries it.

**Tests** (macOS only; `KU-067`): `shared/app-update/test/cases.tsv` lists 45 cases (success with and without the helper, failed moves and opens, a new app that exits or crashes at once, never confirms, dies after starting or within the grace, confirms late, first appears after 3 s, never appears, confirms as the rollback begins, an old app that is missing or cannot be moved back, a failure record that cannot be written, leftovers of an earlier run, and SIGKILL and SIGTERM at nine steps of the script); the Kotlin `SwapMatrixTest` and the Rust `swap_matrix` test run each case in a temporary HOME and Applications folder, through shims for `mv`, `rm`, `sleep`, `open` and `pgrep` that inject the faults and refuse any path outside the case, and check the app at its path, the old app, `failed-update.json`, the leftovers and the hashes of the person's data (unchanged in every case). `a3` and `c3` use the real `/usr/bin/open` in both stacks and run only with `KS_TEST_REAL_OPEN=1` (the fake app is background-only: no Dock icon, no focus). `UpdateConfirmTest` and the Rust `confirm` tests cover the helper, its clean-up with an injected clock and the failed-update record.

### Rust (the Tauri apps)
With the Cargo feature `signed-update` (off by default; it brings `ed25519-dalek`, verification only, see [Dependencies](dependencies.md#ed25519-verification-for-signed-updates-rust)). The same rules, keys and files as Kotlin:

- `app_update::signature`: `SUMS_NAME`, `SIGNATURE_NAME`, `SUITE_PUBLIC_KEYS` (equal to `DesktopInstaller.SUITE_PUBLIC_KEYS`, a test keeps them so), `check(sums, signature, public_keys) -> Check::{Valid, Invalid}` (own base64 decoder and SPKI header check, `verify_strict`; there is no `Unavailable`) and `checksum(sums, name)`.
- `app_update::install`: `Trust::suite(bundle_id, current_version)` (or a `Trust` with keys of its own), `install(file, app_name, sums, signature, &trust) -> Result<Installation, InstallError>`. `Installation::Installing` (show `common.appUpdate.installing`; the app does its clean-up and quits after `INSTALL_QUIT_AFTER`, 1.5 s, with Tauri's `app.exit`), `Installation::Handed { how: Opened, why: Why }` (as `open`; `Why` is Kotlin's without `CannotCheck`, and `NotSigned` is kept only for source compatibility) or `InstallError::Refused(Refusal::{Signature, Checksum, WrongApp, NotNewer, PreviouslyFailed})` (show `common.appUpdate.refused`; a missing signature returns `Refusal::Signature`) and `InstallError::Io` (`installFailed`). The running bundle is `…/X.app/Contents/MacOS/<bin>` from `std::env::current_exe()`; the mount is `hdiutil attach -nobrowse -readonly -noautoopen -mountpoint <own temporary folder>` (the mount point is ours, so no output has to be parsed).
- The command lines and the swap script are pure functions (`attach_command`, `ditto_command`, `swap_command`, `SWAP_SCRIPT`, …), tested without running them; a macOS-only test mounts a built disk image of a dummy app, swaps it in and puts the old one back when opening fails.
- TypeScript: `install()` of the update driver can resolve to `"installing"` (`INSTALL_QUIT_AFTER_MS`) or `"refused"` (phase `failed`, so it can be tried again); `openedNote` gives their keys.

Checked 2026-12-01 on the Mac (Apple silicon, JDK 17): a packaged `jpackage` app with the modules `java.base,jdk.crypto.ec` installed a signed disk image of its next version, quit, and opened as that version, leaving no mounted image, spare copy or script. Not checked: an app's own build, `/Applications`, and an app run by another user.

## API
Same names in each language, written in its own style. None of them opens a connection.

| Purpose | Kotlin (`com.ks.utility.appupdate`) | Rust (`ks_utility::app_update`, `ks_utility::sha256`) | TypeScript (`ks-utility`) |
|---|---|---|---|
| Constants | `AppUpdate.DEV_VERSION`, `CHECK_INTERVAL_MS`, `FAILURE_BACKOFF_MS`, `MAX_RESPONSE_BYTES` | `DEV_VERSION`, `CHECK_INTERVAL`, `FAILURE_BACKOFF`, `MAX_RESPONSE_BYTES` | `DEV_VERSION`, `CHECK_INTERVAL_MS`, `FAILURE_BACKOFF_MS`, `MAX_RESPONSE_BYTES` |
| Versions | `AppUpdate.parseVersion`, `isNewer`, `isDevVersion` | `parse_version`, `is_newer`, `is_dev_version` | `parseVersion`, `isNewerVersion`, `isDevVersion` |
| Schedule | `AppUpdate.isCheckDue(enabled, current, lastSuccess?, lastAttempt?, now)`; with one time, it counts as both | `check_due_after(…)`; `check_due` with one time | `isCheckDueAfter(…)`; `isCheckDue` with one time |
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
