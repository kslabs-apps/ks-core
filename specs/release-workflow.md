---
type: Specification
title: Shared release workflow
description: The GitHub Actions release workflows the KS-Suite apps call, one for the Kotlin apps (Android, Google TV, macOS, Windows) and a check and a publish for the Tauri apps, with their inputs, file names, signing checks and publishing rules.
tags: [release, ci, github-actions, android, google-tv, macos, windows, chrome-extension, tauri, signing]
---

# Shared release workflow

The five Kotlin apps (`ks-tv-launcher`, `ks-jaiplayer`, `ks-streamflix`, `ks-vault`, `ks-expense-manager`) release through one reusable workflow in this repository, `.github/workflows/kotlin-app-release.yml`. Each app keeps only a short `.github/workflows/release.yml` that calls it at `@release` ([which version an app calls](#which-version-an-app-calls)) and names its platforms. A fix to the release process is made once, here, and reaches every app's next release.

The two Tauri apps (`ks-download-manager`, `ks-forge`) build differently from the Kotlin apps and from each other (bundled programs, Developer ID signing, the Chrome extension, self-tests), so their build jobs stay in their own `release.yml`. What is the same in both, the checks before the build and the attesting and publishing after it, is in two reusable workflows here ([Tauri apps](#tauri-apps)). Their release files follow the same names, so the [app-update](app-update.md) rules hold for them too.

## How an app calls it

```yaml
# .github/workflows/release.yml in the app
name: Release
on:
  push:
    tags: ["v*.*.*"]   # with platform tags also: ["v*.*.*", "*-v*.*.*"]
  workflow_dispatch:
    inputs:
      version:
        description: "Version to rehearse, X.Y.Z. Builds everything, releases nothing."
        required: true
        type: string
permissions:
  contents: read
jobs:
  release:
    uses: kslabs-apps/ks-utility/.github/workflows/kotlin-app-release.yml@release
    permissions:           # only the draft, publish and discard jobs use the write permissions
      contents: write
      id-token: write
      attestations: write
    with:
      version: ${{ inputs.version }}
      app-name: ks-jaiplayer
      display-name: KS JaiPlayer
      android-module: ":mobile:android"   # empty: no Android
      tv-module: ":tv:google-tv"          # only an app with a real TV version; empty: no TV APK
      build-aab: false                    # true: an AAB beside each APK, for a Play listing
      play-build-type: "play"             # with build-aab: the AAB is the Google Play build; empty: release
      mac-module: ":desktop:mac"          # empty: no macOS
      windows-module: ":desktop:windows"  # empty: no Windows
      test-tasks: ":shared:desktopTest"
    secrets: inherit       # the environment "production" of this app's repository; see "Secrets"
```

| Input | Meaning | Default |
|---|---|---|
| `version` | Rehearsal only: the version to build (`X.Y.Z`); pass the manual run's input. A tag run ignores it | none |
| `platform` | Rehearsal only (from `v0.10.0`): which platform to build, `all`, `android`, `google-tv`, `mac` or `windows`, as that platform's tag would. A tag run takes it from the tag | `all` |
| `app-name` | Repository name, the prefix of every file name | required |
| `display-name` | The app's name, used for the release title | required |
| `platforms` | From `v0.22.0`, DEV builds only: several platforms at once, e.g. `mac android`, instead of `platform`; a release and a production rehearsal refuse it or ignore it (a tag decides) | none |
| `android-module` | Gradle path of the phone app module; a TV-only app (`ks-tv-launcher`) builds its TV app here | none |
| `mac-intel` | Retired in `v0.21.0` ([Apple silicon only](#macos-apple-silicon-only)): `true` fails the run. Declared only so a caller passing `false` still works, until no app passes it | false |
| `build-aab` | From `v0.22.0`: also build, sign, verify and release an Android App Bundle beside each APK ([Android App Bundles](#android-app-bundles)) | `false` |
| `play-build-type` | With `build-aab`: build type the AABs come from, for Google Play: no in-app updater and no `REQUEST_INSTALL_PACKAGES`, which Play forbids. The APKs stay the release build, with the updater, for GitHub | none (the AAB is the release build) |
| `tv-module` | Gradle path of a separate Google TV app module, for an app with a real TV version (a `tv/google-tv` application module); signed with the same keystore | none |
| `android-file-name` | APK/AAB name without extension, for an app whose installed copies look for a fixed name (`ks-tv-launcher`: `app-release`) | `<app>-v<version>` |
| `mac-module` | Gradle path of the Compose Desktop module packaged for macOS | none |
| `windows-module` | Gradle path of the Compose Desktop module packaged for Windows | none |
| `desktop-apps` | From `v0.22.0`: two or more desktop apps from one tag, instead of `mac-module` and `windows-module` ([Two desktop apps from one tag](#two-desktop-apps-from-one-tag)) | none |
| `gradle-properties` | From `v0.22.0`, DEV builds only: Gradle properties for every Gradle call ([Gradle properties](#gradle-properties)) | none |
| `test-tasks` | Gradle tasks that test the Android build: before it in a release, after its files are uploaded in a DEV build | `testDebugUnitTest` |
| `desktop-test-tasks` | Gradle tasks that test on macOS and Windows: before packaging in a release, after the files are uploaded in a DEV build | none |
| `size-budgets` | From `v0.22.0`: the app's size budget file ([Size budgets](#size-budgets)) | none |
| `self-test`, `self-test-app`, `self-test-required`, `self-test-timeout`, `self-test-android-tasks`, `self-test-tv-tasks` | The DEV build must pass its built-in self-test before anything is drafted ([Self-test gate](#self-test-gate)) | none (off) |
| `mac-runner` | The runner label of the one macOS job ([macOS runners](#macos-runners)) | `macos-15` |
| `node` | Set up Node, which the language-file tools need | `true` |
| `require-main` | A tag release must point at a commit on `main` ([release cycle](https://github.com/kumasumit/ks-suite/blob/main/specs/release-cycle.md)) | `true` |

Secrets: [Secrets](#secrets), passed with `secrets: inherit`.

## What it does

1. **Version.** A tag `vMAJOR.MINOR.PATCH` (no suffix) on `main`, or from `v0.10.0` a platform tag `<platform>-vMAJOR.MINOR.PATCH` (`android`, `google-tv`, `mac`, `windows`; [platform tags](app-update.md)), gives `versionName` and `versionCode = MAJOR×10000 + MINOR×100 + PATCH` (MINOR and PATCH below 100); both are passed to every Gradle build as `-PversionName` and `-PversionCode`. A manual run is the **rehearsal** of the [release cycle](https://github.com/kumasumit/ks-suite/blob/main/specs/release-cycle.md): it builds the version given as input exactly as a tag would, and never attests, drafts or publishes.
2. **Android and Google TV** (Ubuntu). A production build waits for the first approval and stops at once, by name, if a signing secret is missing. The keystore is decoded into the runner's temporary folder and opened once to check the password and alias. Tests, then `assembleRelease` (with `build-aab`, the bundle task too) for the phone module and, if set, the TV module; a DEV build [tests after its upload](#faster-dev-builds). The signing check embedded in the workflow proves each APK (and AAB) is signed by the keystore's certificate, or, for a manual run without secrets, that they carry no signature and are named `-UNSIGNED`. The keystore is deleted when the job ends.
3. **macOS** (`macos-15`, Apple silicon): `packageReleaseDmg`. Not yet signed with a Developer ID or notarised: the first open needs System Settings › Privacy & Security › Open Anyway.
4. **Windows** (`windows-2025`, x64): `packageReleaseMsi`. Not yet Authenticode-signed: SmartScreen asks once (More info › Run anyway).
5. **Draft, verify, publish** (from `v0.20.0`, [details](#draft-verify-publish)). Only when every platform the app names built, and for a tag only with a verified signed APK. The draft job receives exactly the expected files, gives each a build-provenance attestation (`gh attestation verify <file> -R kslabs-apps/<slug> --signer-workflow kslabs-apps/ks-utility/.github/workflows/kotlin-app-release.yml`; the signer is this shared workflow, not the app's own `release.yml`) and creates a draft release with generated notes, titled "<display name> X.Y.Z" (a platform tag builds and expects only that platform's files and is titled "<display name> for macOS X.Y.Z", Android, Google TV, Windows). After the verification and the owner's approval it is published; a plain tag's release is marked latest, a platform tag's is not.

Every action is pinned to a full commit SHA with its version in a comment, runner images are named versions, and only GitHub's own actions are used, as the release cycle requires.

## File names

| Platform | File |
|---|---|
| Android | `<app>-v<version>.apk` (`ks-tv-launcher`, TV-only, keeps `app-release.apk`, which its installed copies look for) |
| Google TV (`tv-module`) | `<app>-v<version>-google-tv.apk` |
| macOS | `<app>-v<version>-macos-arm64.dmg` |
| Windows | `<app>-v<version>-windows-x64.msi` |

With `build-aab`, each APK has an `.aab` of the same name beside it.

These match the asset rules of [App updates](app-update.md), so an app finds its own update file, and GitHub lists a SHA-256 digest for each.

With `desktop-apps`, each app's `.dmg` and `.msi` carry its `file-infix` after the version: `<app>-v<version>-server-macos-arm64.dmg`, `<app>-v<version>-server-windows-x64.msi`; the app whose infix is empty has the names above. DEV files alike (`<app>-dev-<version>-dev+<commit>-server-…`).

## Android App Bundles
From `v0.22.0` (the owner, 2026-11-30: no app is listed on Google Play yet), an AAB is built only with `build-aab: true`. Left at `false`, no bundle task runs, nothing signs, verifies or uploads an AAB, and a release and its `SHA256SUMS` hold none. The APKs are built, signed and verified as before. An app keeps its Gradle bundle setup and `play-build-type`, so setting `build-aab: true` brings the AABs back, signed with the same key and checked as below.

## Two desktop apps from one tag
From `v0.22.0`. A repository that ships two desktop programs (`ks-streamflix`: its server and its client) lists them in `desktop-apps`, and gives no `mac-module` or `windows-module`:

```yaml
    with:
      desktop-apps: |
        [
          {"name": "KS StreamFlix Server", "file-infix": "server", "mac-module": ":desktop:mac", "windows-module": ":desktop:windows",
           "bundle-id": "com.ks.streamflix", "former": true, "renamed-from": "KS StreamFlix"},
          {"name": "KS StreamFlix", "mac-module": ":desktop:mac:client", "windows-module": ":desktop:windows:client",
           "bundle-id": "com.ks.streamflix.client"}
        ]
```

| Field | Meaning |
|---|---|
| `name` | The production product name: the `.app` folder and the MSI's product name. A DEV build has `<name> DEV` |
| `file-infix` | The word after the version in this app's file names; empty (or left out) for one app. It names no platform, chip or DEV build |
| `mac-module`, `windows-module` | The Gradle modules packaged; at least one |
| `bundle-id` | The production macOS bundle ID (required with `mac-module`); a DEV build has `.dev` after it |
| `former` | `true` for the one app that was released before the repository had several |
| `renamed-from` | Former app only: prior production product name(s) (single or comma-separated), so the rename passes the identity check. Its bundle ID and UpgradeCode still never change |
| `own-files-since` | Former app only: the tag of the first published release whose installed copies take only their own file |
| `self-test` | `true` when this app has a built-in self-test (`self-test` gate) |
| `self-test-app` | Optional app id of the `KS_SELFTEST` result line for this app (default: `self-test-app` or `app-name`) |
| `self-test-required` | Optional required-steps file for this app (default: `self-test-required`) |

- **Build.** One Gradle run per system packages every app; each msi's version is read from its own app image. Each app needs its own bundle ID, UpgradeCode, name and icons in its build files, and DEV ones.
- **Release.** The draft must hold each app's files and no other; `SHA256SUMS` and the attestations cover each. The notes name each app's files, and a beta system's label appears once per app. `beta-platforms` is still one list for the repository.
- **Verification**, each app by itself: its previous release is the newest one with its own file (the new app's first release has none; a release made before there were several apps holds the former app's files only); the updater, given only that app's files ([App updates](app-update.md), `forDesktopApp`), must pick its file; name and bundle ID must be the listed ones; each file is installed, started and, on Windows, uninstalled.
- **Older copies.** Copies of the former app installed before its updater took only its own file take the largest installer of a release. The verification therefore requires the former app's file to be the one they pick, until `own-files-since` names a published release; after that it only notes it.
- Not checked: an app's own updater code, and the two apps installed at the same time.

A caller may build one app by default and several only on request, from the same `release.yml`: an empty `desktop-apps` counts as not given. A GitHub expression `a && '' || b` always gives `b`, so write the condition for the side that has a value:

```yaml
      mac-module: ${{ inputs.trains != 'A' && ':desktop:mac' || '' }}
      windows-module: ${{ inputs.trains != 'A' && ':desktop:windows' || '' }}
      desktop-apps: ${{ inputs.trains == 'A' && '[{...}, {...}]' || '' }}
      gradle-properties: ${{ inputs.trains == 'A' && 'streamflix.trains=A' || '' }}
```

## Beta platforms and known limits

Suite rule: a platform is released as **Beta** until the owner has tested the app by hand on real hardware ([KS-Suite release cycle](https://github.com/kumasumit/ks-suite/blob/dev/specs/release-cycle.md), "Windows releases as beta"). The owner still approves each release.

- **`beta-platforms`** (Kotlin: `android google-tv mac windows`; Tauri: `mac windows chrome`), space-separated, default `windows`. Each named platform gets one line in the release notes, "**Windows: Beta**, accepted on automated checks (build, tests, install, start, uninstall), not yet tried by hand on real hardware". With `desktop-apps` there is one line per app. An unknown name stops the run.
- **Leaving Windows out** (`beta-platforms: ""`, or a list without `windows`) is accepted only when the app's `specs/progress.md` records the owner's hands-on pass on a real Windows PC; `ks-suite-check` checks this.
- **`known-limits`** (Kotlin workflow, from `v0.21.0`): one limit per line, placed under "Known limits" in the release notes. A line starting `windows: `, `mac: `, `android: ` or `google-tv: ` appears only in a release that includes that platform, with the prefix removed. StreamFlix, for example, lists software-only video conversion and no Quick Sync on Windows.
- The landing page shows the same Beta label as the release notes.

## Tauri: release tools on a DEV pin

From `v0.21.0`. The Tauri release checks (`release-version.mjs`, `release-verify.mjs`) read the version from the app inside the `.dmg` (`Contents/Info.plist` of the `.app`), not a `Contents/app` path. A Tauri DEV build whose `ks-utility` pin is a commit instead of a tag runs the tools from `ks-utility`'s `main`, so a tools fix can be tried in a DEV build before it is tagged. A production release always runs the tools of the pinned tag.

## Gradle properties
From `v0.22.0`, for DEV builds only. `gradle-properties` holds `name=value` words, separated by spaces or line breaks; each becomes `-Pname=value` on every Gradle call (tests and builds, every system). A release and a production rehearsal refuse a value that is not empty, so no flag reaches production this way. A value holds letters, digits and `_ . , : + / -`.

- Refused: `versionName`, `versionCode`, `ksVariant`, `ksDevVersion` (the workflow sets them); names starting `org.gradle.`, `systemProp.`, `android.`, `compose.` or `signing.`; names that look like a secret. The values are printed in the log and a notice.
- With any property, a DEV build runs its tests itself: the app's CI built without them.
- A caller that sets it from a dispatch input gives an empty value on a tag push, which has none.

## Build secrets
From `v0.22.0`. An optional secret an app's build reads from the environment:

| Secret | Variable the build reads |
|---|---|
| `TMDB_API_KEY` | `TMDB_API_KEY` (`ks-streamflix`, which ships its own TMDB key) |

It reaches the workflow with `secrets: inherit`.

- Set only in the steps that build the APKs, AABs, dmgs and msis, and only for a tag push or a manual run: never in tests, verification or a pull request. The workflow never prints it.
- A build that holds it runs with `--no-build-cache --no-configuration-cache`, so no cache that a later run or a pull request reads holds it. Such a DEV build is slower.
- The app declares the variable as an input of the task that uses it (`providers.environmentVariable("TMDB_API_KEY")`), so an earlier test run without it does not leave the task up to date; it writes it into nothing but the app itself.
- A key the app ships can be read out of the installer by anyone who has it.

## Tauri apps
From `v0.14.0`. An app's `release.yml` calls `tauri-app-release-check.yml` first, then, side by side, `tauri-app-release-approve.yml` and its own build jobs, each uploading its release files as artifacts, then calls `tauri-app-release-publish.yml`:

```yaml
on:
  push:
    tags: ["v*", "mac-v*", "windows-v*"]
  workflow_dispatch:
    inputs:
      version: { description: "Version to rehearse, X.Y.Z", required: true, type: string }
      platform: { required: true, default: all, type: choice, options: [all, mac, windows] }

permissions: {}

jobs:
  version:
    permissions: { contents: read }
    uses: kslabs-apps/ks-utility/.github/workflows/tauri-app-release-check.yml@release
    with:
      version: ${{ inputs.version }}
      platform: ${{ inputs.platform }}
      platforms: "mac windows"
      set-version: node scripts/set-version.mjs "$KS_TAG"

  approve:        # the first approval of a production run; passes at once in a DEV build
    needs: version
    permissions: { contents: read }
    uses: kslabs-apps/ks-utility/.github/workflows/tauri-app-release-approve.yml@release
    with:
      variant: ${{ needs.version.outputs.variant }}
      platform: ${{ needs.version.outputs.platform }}
    secrets: inherit

  mac:            # reads a signing secret: waits for the environment itself, beside approve
    needs: version
    if: needs.version.outputs.platform == 'all' || needs.version.outputs.platform == 'mac'
    environment: ${{ needs.version.outputs.rehearsal != 'true' && 'production' || '' }}
    # ... uploads its .dmg as an artifact

  windows:        # reads no production secret: waits for approve
    needs: [version, approve]
    if: ${{ !cancelled() && needs.approve.result == 'success' && needs.version.outputs.platform != 'mac' }}
    # ...

  publish:
    needs: [version, approve, mac, windows]
    if: ${{ !cancelled() && !contains(needs.*.result, 'failure') && !contains(needs.*.result, 'cancelled') }}
    permissions: { contents: write, id-token: write, attestations: write }
    uses: kslabs-apps/ks-utility/.github/workflows/tauri-app-release-publish.yml@release
    secrets: inherit
    with:
      tag: ${{ needs.version.outputs.tag }}
      version: ${{ needs.version.outputs.version }}
      platform: ${{ needs.version.outputs.platform }}
      rehearsal: ${{ needs.version.outputs.rehearsal }}
      files: >-
        ${{ needs.version.outputs.platform != 'windows' && format('ks-forge-v{0}-macos-arm64.dmg', needs.version.outputs.version) || '' }}
        ${{ needs.version.outputs.platform != 'mac' && format('ks-forge-v{0}-windows-x64-setup.exe', needs.version.outputs.version) || '' }}
      title: KS Forge ${{ needs.version.outputs.heading }}
      notes: node scripts/release-notes.mjs "$KS_TAG" > notes.md
      ks-utility: ${{ needs.version.outputs.ks-utility }}
      signing: |
        macOS: not signed with an Apple Developer ID
        Windows: not code-signed
```

**Check** (`tauri-app-release-check.yml`):

| Input | Meaning | Default |
|---|---|---|
| `version`, `platform` | Rehearsal only: the version and platform to rehearse (a manual run passes its inputs). A tag run takes them from the tag | `""`, `all` |
| `platforms` | The prefixes the app's tags may have: `mac`, `windows`, `chrome` ([platform tags](app-update.md#platform-tags)) | `mac windows` |
| `changelog` | Must have a line `## [<heading>] - YYYY-MM-DD`; empty: not checked | `CHANGELOG.md` |
| `set-version` | The app's own version command, run with `KS_TAG` set; empty: none | `""` |
| `require-main` | A tag must point at a commit on `main` | `true` |

A tag is `vX.Y.Z` (every platform) or `<platform>-vX.Y.Z`; it must be higher than every earlier plain tag and every earlier tag of its platform (another platform's tags do not count; for a plain tag every tag counts). Outputs: `tag`, `version`, `platform` (`all`, `mac`, `windows`, `chrome`), `heading` (`1.2.0`, `macOS 1.2.0`, `Windows 1.2.0`, `Chrome 1.2.0`) and `rehearsal`.

**Publish** (`tauri-app-release-publish.yml`), with the check's outputs and:

| Input | Meaning |
|---|---|
| `files` | The release files, space-separated; each must be in exactly one artifact of the run, and nothing else is released |
| `title` | The release title |
| `notes` | A command that writes `notes.md`, run in the app's checkout with `KS_TAG`, `KS_VERSION`, `KS_PLATFORM` set and every artifact of the run in `artifacts/` (e.g. the signing mode a build recorded) |
| `ks-utility` | From `v0.19.0`: the check's `ks-utility` output, the ks-utility version the app is built on, recorded in the notes |
| `signing` | From `v0.19.0`: one line per platform on how it is signed, added to the notes (default: macOS and Windows not code-signed) |
| `verified` | What the app's build jobs verified themselves ([One job per system in a Tauri release](#one-job-per-system-in-a-tauri-release)); empty: this workflow verifies every installer on its own runners |
| `require-self-test` | `true`: nothing is drafted unless `verified` shows the DEV build's self-test passed on every desktop system in `files` ([Self-test gate](#self-test-gate)). Default `false` |
| `mac-runner` | The runner label of `verify-mac` (for an app without `verified`) and of `publish` when `mac-sign` runs. Default `macos-15` |
| `mac-sign` | Optional shell command run in the app's checkout inside the single `environment: production` job `publish` to sign macOS `.app`/`.dmg` (and optional extension archives) after verifying unsigned artifacts. When set for `all`/`mac`, `publish` runs on `mac-runner` (default `macos-15`) and signs, removes any signing keychain (`scripts/mac/remove-keychain.sh` if present), recomputes `SHA256SUMS`, attests newly signed files, uploads with `--clobber`, and re-verifies the draft before signing `SHA256SUMS.sig` and publishing — **1 approval click total**. Empty: legacy path on `ubuntu-24.04` |
| `unsigned-digests` | Optional newline-, semicolon-, or space-separated `<sha256> <filename>` entries verified inside `publish` against downloaded unsigned artifacts before `mac-sign` runs |
| `mac-sign-mode` | Optional signing mode hint (`ks-cert`, `apple`, or empty), passed as `KS_MAC_SIGN_MODE` to `mac-sign`; when non-empty, `publish` fails fast if that mode's secrets are missing |

From `v0.20.0` it releases in the steps of [Draft, verify, publish](#draft-verify-publish). The notes command runs before the draft is created, and the checkout it runs in gets no other change. A rehearsal attests, drafts and publishes nothing and keeps the files and notes as artifacts. Verify a file with `gh attestation verify <file> -R kslabs-apps/<slug> --signer-workflow kslabs-apps/ks-utility/.github/workflows/tauri-app-release-publish.yml`. The caller grants the publish job `contents: write`, `id-token: write` and `attestations: write`, and passes `secrets: inherit`.

### One job per system in a Tauri release
From `v0.32.0` (D62). Before, a Tauri release asked for two Mac runners: one to build the dmg, one (`verify-mac`) to download the draft's dmg and check it. Now the app's own `mac` job runs the same checks on the file it has just built, with the composite action `verify-installer`, and hands the result on; the publish workflow then starts no Mac job and proves on Linux that the draft holds the same bytes. The `windows` job does the same.

| Check | Before | Now |
|---|---|---|
| Version and identity against the previous release | `verify-mac` | the action, in the app's `mac` job |
| Install from the dmg and start, in a step with no token | `verify-mac` | the action |
| The checked file is the released file | `verify-mac` read the release's own files | the action gives the SHA-256; the draft job stops before attesting if `SHA256SUMS` differs, or if one installer of that system was not checked; `verify-release` compares the draft's digests with `SHA256SUMS`, and `publish` does it again |

The action fails the job on a problem; with `variant: dev` the version, identity and start checks only report, as before, and a release refuses such a result. It needs Node 24 or newer in the job. An app that has not changed keeps `verify-mac` and `verify-windows` exactly as they were. When both Tauri apps pass `verified`, those two jobs and the job "macOS runner" are deleted from the publish workflow.

What **ks-forge** changes in `release.yml`:

```yaml
  mac:
    runs-on: ${{ vars.KS_MAC_RUNNER || 'macos-15' }}
    outputs:
      verified: ${{ steps.verify.outputs.verified }}
    steps:
      # "Tests": ci-passed-mac instead of ci-passed, since CI no longer runs on a Mac:
      #   if: needs.version.outputs.variant != 'dev' || needs.version.outputs.ci-passed-mac != 'true'
      # ... unchanged, up to and including actions/upload-artifact; then, as the last step:
      - name: Verify the disk image
        id: verify
        uses: kslabs-apps/ks-utility/.github/actions/verify-installer@release
        with:
          file: release/${{ env.KSF_DMG }}
          tag: ${{ needs.version.outputs.tag }}
          version: ${{ needs.version.outputs.version }}
          variant: ${{ needs.version.outputs.variant }}
          # renamed-from: KS Download Manager   # comma-separated prior product name(s), if renamed

  windows:
    outputs:
      verified: ${{ steps.verify.outputs.verified }}
    steps:
      # ... the same last step, with `file: release/${{ env.KSF_SETUP }}`

  publish:
    with:
      verified: ${{ needs.mac.outputs.verified }}${{ needs.windows.outputs.verified }}
```

**ks-download-manager** makes the same change with its own names: the job is `check` instead of `version`, and the files are `shared/release/${{ env.KSDM_DMG }}` and `shared/release/${{ env.KSDM_SETUP }}` (a `uses:` step starts at the repository's root, whatever the job's `working-directory` is). Its `mac` job keeps its output `signing`. All four "as CI" steps of that job take `ci-passed-mac`.

`verified` is made of `<sha256> <file>;`, `self-test <system>;` and `report-only <file>;`, so the two outputs are simply joined.

## Self-test gate
From `v0.32.0` (D61). Off until an app asks for it. A release can require that the **DEV build of the same commit**, installed on each system, passes its built-in self-test (`KS_SELFTEST PASS` with every step of the app's `selftest-required.json`), judged by `typescript/tools/run-selftest.mjs` ([self-test helpers](self-test.md)). A production build holds no self-test, so the release's own files get the install, start and uninstall check, and with the gate on also a **clean exit**: the app must end by itself within 20 seconds when asked to (macOS: SIGTERM; Windows: its windows are closed, and the exit code must be 0).

**Kotlin**, in the app's caller:

```yaml
    with:
      self-test: mac windows          # any of: android google-tv mac windows
      # self-test-app: ks-beam        # the id in the result line; default app-name
      # self-test-required: selftest-required.json
      # self-test-timeout: "240"      # media apps and servers; default 180
      # self-test-android-tasks: ":mobile:android:connectedDevDebugAndroidTest -Pks.selftest=true"
      # self-test-tv-tasks: ":tv:google-tv:connectedDevDebugAndroidTest -Pks.selftest=true"
```

- **macOS and Windows:** in the same `mac` and `windows` job, after the release's files are uploaded and checked, so no second runner is needed. A release compiles the DEV variant of the commit there (`-PksVariant=dev`), installs it, runs the self-test and uninstalls it. A DEV build tests the installer it has just made.
- **Android and Google TV:** the job `self-test-android`, beside the builds, runs the given Gradle tasks on a headless emulator (phone: API 34; TV: the Google TV image of API 36) and reads the result line from the log.
- A failure fails the job, in a DEV build too, and nothing is drafted. The artifact `self-test-<platform>` then holds the log and the app's screenshots for 14 days. On a pass no picture is kept.
- The steps that start an app hold no token.
- A platform that is built but not named gets a warning. An unknown name, a missing `selftest-required.json` or missing Gradle tasks stop the run at its start.
- With `desktop-apps`, mark each desktop app that has a self-test with `"self-test": true` (and, where it differs from the workflow inputs, `"self-test-app"` and `"self-test-required"`). Only the marked apps' DEV installers are built and tested.
- An app that stays in the notification area when its window is closed says so with `"tray": true` in its `ks-suite.json`. On Windows it must then stay up 5 seconds more and is stopped; on macOS it is asked to quit by its bundle id, then by SIGTERM if it has not ended after 5 seconds. The released program has no test switch for this.

**Tauri:** the gate is part of `verify-installer`. The app builds its DEV installer too and adds:

```yaml
      - name: Verify the disk image
        id: verify
        uses: kslabs-apps/ks-utility/.github/actions/verify-installer@release
        with:
          # ... as above, and:
          self-test-app: ks-forge
          self-test-file: release-dev/${{ env.KSF_DEV_DMG }}   # leave out in a DEV build
          # self-test-required: selftest-required.json
          # self-test-alias-env: KS_FORGE_SELFTEST             # while the app still reads the old name
```

The DEV installer is made after the release's, in the same job, with `--config src-tauri/tauri.dev.conf.json` and the app's self-test Cargo feature, in a folder that is not uploaded. `publish` gets `require-self-test: ${{ needs.version.outputs.variant == 'prod' }}`.

## DEV builds, approval and production
From `v0.19.0`, following the suite's [release cycle](https://github.com/kumasumit/ks-suite/blob/main/specs/release-cycle.md) ("DEV, test, approval, production"):

- **The DEV build is the manual run** (the suite's release cycle, "DEV and PROD side by side"), on `main` or on any feature branch. It builds the app's DEV variant and never tags, attests or publishes anything:
  - **Kotlin:** every Gradle build gets `-PksVariant=dev` and `-PksDevVersion=X.Y.Z-dev+<commit>`. A release gets `-PksVariant=prod` and, from `v0.20.0`, no `ksDevVersion` at all (before, releases got it too, and an app that read it reported a DEV version and stopped checking for updates). Android's `versionName` is that DEV version; macOS and Windows keep `X.Y.Z`, which jpackage needs, so a desktop app reports `ksDevVersion` itself. The app's build reads `ksVariant` for its DEV IDs (an `applicationId` suffix `.dev`, its own bundle ID and MSI UpgradeCode), so DEV and production install side by side.
  - **Tauri:** the check gives `variant` (`dev` or `prod`) and `dev-version` (empty for a release, from `v0.20.0`); the app's build jobs build the DEV variant with them (for example `tauri build --config tauri.dev.conf.json`).
  - **Files:** `<app>-dev-<X.Y.Z>-dev+<commit>-<platform>.<ext>` (`-android.apk`, `-google-tv.apk`, `-macos-arm64.dmg`, `-windows-x64.msi`), in artifacts named `dev-…`, kept 14 days for the owner's test by hand.
  - **Android signing:** with a separate DEV key from the secrets `DEV_KEYSTORE_BASE64`, `DEV_KEYSTORE_PASSWORD`, `DEV_KEY_ALIAS` and `DEV_KEY_PASSWORD` (passed by the caller like the production ones), never the production `ks-release` key; without them the DEV build fails and says which are missing. A release never falls back to the DEV key. The signature is verified as for a release.
  - **Trying ks-utility before its tag:** an app can pin any commit on ks-utility's `main`: a Kotlin app its submodule, a Tauri app `ks-utility.git#<commit>` in `package.json` and `rev = "<commit>"` in `Cargo.toml`, and run its DEV build, so unreleased ks-utility work is tested in the app before the tag. [ks-suite-check](suite-check.md) accepts that pin in a DEV build only; before the app's next release it moves to the new tag. A change to a shared workflow is tried from its feature branch ([which version an app calls](#which-version-an-app-calls)).
  - **Updates:** a DEV build never offers production files: its version is not a release version, so the automatic check never runs and a check by hand never offers an update ([app updates](app-update.md)); `isDevBuild` names the rule for an app that hides its update section.
- **The owner's approval gates production once, after builds and tests pass.** For Kotlin apps (`kotlin-app-release.yml`), every build, test, self-test, and size check runs without any production signing secret (Android builds unsigned release APKs/AABs and emits SHA-256 digests). Only after all of them pass does the single post-build `publish` job enter the environment `production` (Settings, Environments, with the owner as required reviewer), verify every required key (`KEYSTORE_*`, `KS_UPDATE_KEY`), verify exact SHA-256 digests against the build-job outputs, sign Android artifacts with `apksigner`/`jarsigner`, delete the keystore (`if: always()`), verify signatures and version, compute `SHA256SUMS`, attest, sign `SHA256SUMS.sig`, draft, verify, and publish (or delete a production-rehearsal draft). Without a required reviewer on `production` (when [hands-free release](#secrets) is off), or if `production` is open to other branches, the run stops at once. No workflow changes a repository's settings. A DEV build never enters the environment. For Tauri callers, see [Secrets](#secrets) for the single post-build approval migration note.
- **Every production release** attaches `SHA256SUMS` (the SHA-256 of every release file) and its notes say: "Built on ks-utility vX.Y.Z (commit)", taken from the submodule's commit or the Tauri app's git tag; each platform's signing (Android: signed with the suite's key and verified, which blocks a release that fails; macOS and Windows: not signed unless the app says otherwise); and that every file has a build-provenance attestation.
- Kept as before: the Android signature check, attestations, "the tag is on main", and [ks-suite-check](suite-check.md). No paid signing.

## The built version
From `v0.20.0`, what is published must report the tag's version.

- **Kotlin:** after collecting its files, every build job runs `typescript/tools/release-version.mjs` (from the ks-utility ref [ks-suite-check](suite-check.md) comes from), before anything is published. A release fails on a file that reports no version, a version containing `-dev`, or a version other than the tag's:

  | File | Read |
  |---|---|
  | `.apk` | `versionName` (aapt2) |
  | `.aab` | `versionName` in the bundle's manifest |
  | `.dmg` | `CFBundleShortVersionString`, then the app inside |
  | `.msi` | `ProductVersion`, then the app image (`build/compose/binaries/main-release/app`). From `v0.23.0` the build runs `createReleaseDistributable` with `packageReleaseMsi`; before, an app whose msi did not make the image failed its release here, and must make `packageReleaseMsi` depend on it. A DEV build fails when there is none |

  In a desktop app, every `-D…version=` property in the launcher configuration (`*.cfg`) must be the tag's version, and `X.Y.Z-dev+` may be written nowhere in its jars or configuration files (a version compiled in). The installers' own numbers of a `0.x` app are `1.0.0`, which jpackage needs. A DEV build prints what its files report. From `v0.23.0` it **fails on the same check as a release**, allowing only for its own DEV version (the workflow names it in `KS_DEV_VERSION`; as a version a file reports, in a DEV file name and written inside the app): a file that cannot be read, reports no version or another one, or an msi with no app image fails the DEV build, so a release meets no check for the first time. A DEV build of an app pinned at an older ks-utility, whose tool does not read the variable, still only reports. The downstream checks of [Draft, verify, publish](#draft-verify-publish) still only report in a DEV build.
- **Tauri:** the publish workflow fails a release with a file name containing `-dev` or a `-vX.Y.Z` other than the tag's; the files are read inside by the verification below.

## Secrets
From `v0.32.0`. Automated workers push feature branches, and a branch can carry any workflow. So every production signing secret (`KEYSTORE_*`, `KS_UPDATE_KEY`, `KS_MAC_CERT_*`, `APPLE_*`) is a secret of the environment `production` and of nothing else: never of the repository or the organization, where any branch could read it. The environment has the owner as required reviewer and allows only the branch `main` and the tags `v*`, `android-v*`, `google-tv-v*`, `mac-v*`, `windows-v*` and `chrome-v*`. `KS_SITE_DISPATCH_TOKEN` is a `kslabs-apps` organisation secret for public repositories (scoped to `kslabs-apps/kslabs-apps.github.io` only). There is no `publish` environment. The list for scripts is [`shared/release-secrets.json`](../shared/release-secrets.json); a test holds it, this table and the workflows together.

| Secret | App kinds | Needed | Environment | Read by the job |
|---|---|---|---|---|
| `KEYSTORE_BASE64` | kotlin | required | `production` | `publish` of `kotlin-app-release.yml` (post-build, after approval) |
| `KEYSTORE_PASSWORD` | kotlin | required | `production` | `publish` of `kotlin-app-release.yml` (post-build, after approval) |
| `KEY_ALIAS` | kotlin | required | `production` | `publish` of `kotlin-app-release.yml` (post-build, after approval) |
| `KEY_PASSWORD` | kotlin | required | `production` | `publish` of `kotlin-app-release.yml` (post-build, after approval) |
| `KS_UPDATE_KEY` | kotlin, tauri, rust-native | when the app has a macOS or Windows release, or an updater on Android (`signed-updates`); it is required then, and the release stops without it | `production` | Kotlin: `publish` of `kotlin-app-release.yml`. Tauri: `publish` of `tauri-app-release-publish.yml` |
| `KS_MAC_CERT_P12_BASE64` | tauri, rust-native | when the app signs its Mac app with the suite's own certificate | `production` | `publish` of `tauri-app-release-publish.yml` (via `mac-sign`, single post-build approval), or the app's own Mac build job (legacy callers) |
| `KS_MAC_CERT_PASSWORD` | tauri, rust-native | when the app signs its Mac app with the suite's own certificate | `production` | `publish` of `tauri-app-release-publish.yml` (via `mac-sign`, single post-build approval), or the app's own Mac build job (legacy callers) |
| `APPLE_CERTIFICATE` | tauri | when the app is signed with an Apple Developer ID (all six APPLE_ secrets, or none) | `production` | `publish` of `tauri-app-release-publish.yml` (via `mac-sign`, single post-build approval), or the app's own Mac build job (legacy callers) |
| `APPLE_CERTIFICATE_PASSWORD` | tauri | when the app is signed with an Apple Developer ID (all six APPLE_ secrets, or none) | `production` | `publish` of `tauri-app-release-publish.yml` (via `mac-sign`, single post-build approval), or the app's own Mac build job (legacy callers) |
| `APPLE_SIGNING_IDENTITY` | tauri | when the app is signed with an Apple Developer ID (all six APPLE_ secrets, or none) | `production` | `publish` of `tauri-app-release-publish.yml` (via `mac-sign`, single post-build approval), or the app's own Mac build job (legacy callers) |
| `APPLE_ID` | tauri | when the app is signed with an Apple Developer ID (all six APPLE_ secrets, or none) | `production` | `publish` of `tauri-app-release-publish.yml` (via `mac-sign`, single post-build approval), or the app's own Mac build job (legacy callers) |
| `APPLE_PASSWORD` | tauri | when the app is signed with an Apple Developer ID (all six APPLE_ secrets, or none) | `production` | `publish` of `tauri-app-release-publish.yml` (via `mac-sign`, single post-build approval), or the app's own Mac build job (legacy callers) |
| `APPLE_TEAM_ID` | tauri | when the app is signed with an Apple Developer ID (all six APPLE_ secrets, or none) | `production` | `publish` of `tauri-app-release-publish.yml` (via `mac-sign`, single post-build approval), or the app's own Mac build job (legacy callers) |
| `KS_APPS_DISPATCH_TOKEN` | ks-utility, kotlin, tauri, rust-native | when hands-free tagging is on, or the site should refresh at once after a release | `production` | In ks-utility: `notify` of `notify-apps.yml`, so the apps move to a new tag at once and not on their daily run. In an app: `push-tags` of `merge-to-prod.yml` (KS-Suite's template) |
| `KS_SITE_DISPATCH_TOKEN` | kotlin, tauri, rust-native | when the site should refresh at once after a release | `organization` (public repositories) | In an app: `publish` of `kotlin-app-release.yml` and of `tauri-app-release-publish.yml`, to tell the site (`Contents: Read and write` on `kslabs-apps/kslabs-apps.github.io` only) |
| `DEV_KEYSTORE_BASE64` | kotlin | required | none (the repository) | `android` (a DEV build). In a production rehearsal also `android`, `draft`, `verify-release` and `verify-android`, for the key that encrypts the files between them |
| `DEV_KEYSTORE_PASSWORD` | kotlin | required | none (the repository) | `android` (a DEV build) |
| `DEV_KEY_ALIAS` | kotlin | required | none (the repository) | `android` (a DEV build) |
| `DEV_KEY_PASSWORD` | kotlin | required | none (the repository) | `android` (a DEV build) |
| `TMDB_API_KEY` | kotlin | when the app's build reads it | none (the repository) | `android`, `mac` and `windows` |

- **The site is told by `publish`** (from `v0.32.0`), as its last step and only for a release: `repository_dispatch` `app-released` with the app's `repo` and the `tag`, to the repository in `KS_SITE_REPO` at the top of both workflows, using the dedicated `KS_SITE_DISPATCH_TOKEN` (organisation secret for public repositories; fine-grained PAT with `Contents: Read and write` scoped to `kslabs-apps/kslabs-apps.github.io` only). A missing token emits a visible `::warning::` and appends a warning to `$GITHUB_STEP_SUMMARY`, and a failed call is a notice; neither fails the release, and the site's schedule finds the release later. Note that GitHub's CDN serves Pages assets (such as `updates.json`) with `max-age=600` (10 minutes), so after the site rebuilds, clients may see the previous cached copy for up to 10 minutes. An app needs no job of its own for it, and so no further approval.
- **The caller passes `secrets: inherit`,** and names no production secret. GitHub lets only a job inside the called workflow declare the environment, not the job that calls; the environment is the one of the caller's repository, and its secret reaches the called job only when the caller passes secrets on. `inherit` works because the apps and ks-utility are in one organization.
- **Only a production run enters the environment.** A job that a DEV build also runs has `environment: ${{ <production run> && 'production' || '' }}`; with the empty name it waits for no approval and sees no production secret.
- **A missing secret stops a production run by name,** before anything is drafted, signed, or published (Kotlin: at the start of `publish`, checking `KEYSTORE_*` and `KS_UPDATE_KEY`; Tauri: at the start of `publish`, checking `KS_UPDATE_KEY`). It is never replaced by a DEV key or left out.
- **Single post-build approval for Kotlin and Tauri/Rust-native apps (zero extra `publish` environment):**
  - **Kotlin (`kotlin-app-release.yml`):** already has **1** `environment: production` job (`publish`) and zero pre-build `approve` job. Build, test, self-test, and size checks run without production signing secrets.
  - **Tauri / Rust-native (`tauri-app-release-publish.yml`):** `tauri-app-release-approve.yml` keeps `environment: production` (with a `::notice::` migration message) for backward compatibility with callers that still invoke it. To switch to **1 post-build approval click**, drop the call to `tauri-app-release-approve.yml`, build unsigned with no `environment: production` on build jobs, and pass `mac-sign` (plus optional `unsigned-digests` and `mac-sign-mode`) to `tauri-app-release-publish.yml`. Inside `publish` (`environment: production`, on `mac-runner` or `macos-15` for `all`/`mac`), the workflow checks `unsigned-digests`, runs `mac-sign` in the app's checkout (`working-directory: app`, with `KS_RELEASE_DIR` and `KS_FILES_DIR` pointing at the downloaded release files and with no `GH_TOKEN` or `KS_UPDATE_KEY`), cleans up `scripts/mac/remove-keychain.sh` (`if: always()`), recomputes `SHA256SUMS`, attests newly signed files, uploads with `--clobber`, re-verifies the draft, signs `SHA256SUMS.sig` with `KS_UPDATE_KEY`, publishes, verifies the published API, records the download baseline, and notifies the site.
  - **No extra `publish` environment is needed** — every signing secret (`KEYSTORE_*`, `KS_UPDATE_KEY`, `KS_MAC_CERT_*`, `APPLE_*`) remains solely in `environment: production`.
  - **Rollout note:** callers pinning `@release` do not receive these changes until `origin/release` advances (requires separate owner approval).

```yaml
  # Tauri / Rust-native caller example (1 post-build approval click):
  mac:
    needs: version
    if: needs.version.outputs.platform == 'all' || needs.version.outputs.platform == 'mac'
    # No environment: production here — builds unsigned and emits its SHA-256 digest.
    outputs:
      sha256: ${{ steps.digest.outputs.sha256 }}
    # ... uploads unsigned .dmg as an artifact

  publish:
    needs: [version, mac, windows]
    if: ${{ !cancelled() && !contains(needs.*.result, 'failure') && !contains(needs.*.result, 'cancelled') }}
    permissions: { contents: write, id-token: write, attestations: write }
    uses: kslabs-apps/ks-core/.github/workflows/tauri-app-release-publish.yml@release
    secrets: inherit
    with:
      tag: ${{ needs.version.outputs.tag }}
      version: ${{ needs.version.outputs.version }}
      platform: ${{ needs.version.outputs.platform }}
      rehearsal: ${{ needs.version.outputs.rehearsal }}
      files: ...
      title: ...
      notes: ...
      mac-sign: sh scripts/mac/sign-release.sh "$KS_FILES_DIR"
      mac-sign-mode: ks-cert # or "apple", or ""
      unsigned-digests: ${{ needs.mac.outputs.sha256 }}
```
- **Nothing is handed on.** Build jobs emit only SHA-256 digests of their outputs; `publish` verifies the downloaded bytes match those digests exactly before signing or publishing.
- **An unprotected environment stops every production run,** a release and a rehearsal, Kotlin and Tauri, before anything waits for an approval or reads a secret (`typescript/tools/environment-check.mjs`, in the first job). `production` must exist, have a required reviewer, and be limited to chosen branches and tags, each of them one of `main` and the release tag patterns above; "all branches" and "protected branches only" both fail, and so do rules that cannot be read. The error says what is wrong. `scripts/sync-prod-secrets.sh` of KS-Suite repairs it. The check reads with the job's own token; on a public repository anyone may read these rules. Not yet run on GitHub with a workflow's token.
- **A hands-free release (D53) is off.** A production run may pass without a required reviewer only when both hold; with a reviewer nothing here is read.
  - The app repository's variable `KS_HANDS_FREE_RELEASE` is exactly `true`. A called workflow reads the variables of the caller's repository through `vars`, so the caller passes nothing. GitHub gives an organization's variable of the same name the same way, so never set it there.
  - GitHub's rulesets for `main` require a pull request and at least one status check, each in a ruleset that nobody may bypass. Classic branch protection does not count: the job's token cannot read it.
  - The run then says that it has no manual approval because `main` is the gate. If `main` is open or its rules cannot be read, it stops and says which. The environment's branches and tags are checked in every case.
  - **What it means:** without a reviewer, whoever can merge to `main` can release and can use the signing keys. The environment also lets in the release tags, so whoever can push such a tag can do the same: before this is switched on, a tag ruleset must limit who may create them. The check does not look at tag rulesets.
  - **Not usable yet:** GitHub shows who may bypass a ruleset only to a token that may change it, and a workflow's own token never may. So with the job's token the check stops and says that the list cannot be read.
- [ks-suite-check](suite-check.md) refuses a production secret in a job without the environment, and `pull_request_target`.
- **Moving an app:** set the secrets in the environment, then delete the repository's secrets of the same names. Until they are deleted, any branch can still read them.

## Draft, verify, publish
From `v0.20.0` (the owner's decision, 2026-11-29: a release must never need a pre-release mark again). Every production release goes through these jobs; none rebuilds a file.

| Job | Does | May write |
|---|---|---|
| builds | The files, from the tagged commit. From `v0.23.0` the Kotlin `mac` job, and on `dev` (2026-12-13) the Kotlin `windows` job, also run their platform checks below on the installer they built ([macOS and Windows runners](#macos-runners)) | no |
| `draft` | Exactly the expected files, `SHA256SUMS`, build-provenance attestations, a **draft** release (a draft of an earlier run is replaced; a published release stops the run). Uploads `release-files` (`compression-level: 0`) and a tiny metadata-only `release-meta` artifact (`SHA256SUMS`, `release.json`, `releases.json`). The draft is **never downloaded**: the files as built are verified, and GitHub's digest of every draft file must be theirs | the release |
| `verify-release` (Tauri: also `verify-mac`, `verify-windows`, for an app [without `verified`](#one-job-per-system-in-a-tauri-release)) | The release-file checks below (files and `SHA256SUMS`, attestations, the updater), by `typescript/tools/release-verify.mjs` | no |
| `verify-android` (Kotlin, on `dev` 2026-12-14) | Android identity and signing against the previous release, and an install and start on an API 34 emulator, from the Android job's own artifact: it starts when the Android build is done, not after the slowest desktop build, and the emulator boots while the files download (D45). It records the SHA-256 of every file it tested; `publish` stops if one is not in `SHA256SUMS`. Its emulator image is cached, read everywhere and written only by a DEV build on `main` | no |
| `ready` (Kotlin, on `dev` 2026-12-14) | The [ready-for-approval summary](#ready-for-approval), for every run; `publish` waits for it (whatever its result) | no |
| `publish` | Environment `production` (the owner's approval). Downloads only `release-meta` (never the installers). The draft must still hold exactly the verified files; for a release with desktop files or `signed-updates` `SHA256SUMS.sig` is signed with `KS_UPDATE_KEY` and attached ([update signature](#update-signature)); it is published (a plain tag as the latest release, a platform tag not); then the releases API must show it published, not a draft or pre-release, and the latest if the tag is plain; immediately afterwards it runs `verify baseline` to attach `download-baseline.json` ([download counts](#download-counts)) | the release |
| `discard` | A failed or cancelled draft or verification deletes the draft. The tag stays | the release |

The checks, each against the previous release (the newest published, non-pre-release one below this version with a file of the same kind and platform):

| Check | Fails when |
|---|---|
| Files | A file does not match `SHA256SUMS`, or the draft does not hold exactly these files |
| Attestation | A file has no attestation by this workflow for the tag's commit |
| Updater | This ks-utility's updater, or the one of the ks-utility version the previous release records, does not offer the release to the previous version, or picks another file; or the version counts as a DEV build or would never check |
| Version | A file's version is not the tag's ([the built version](#the-built-version); an `.exe`'s version resource, an extension's manifest) |
| Identity | An ID that does not start with `com.ks.` or ends in `.dev` or `.debug`; a name with "DEV" or "debug"; an ID, name, signing certificate or MSI UpgradeCode other than the previous release's; an Android `versionCode` not above it |
| Android signing | An APK or AAB not signed, or not with the release key of the build |
| Install and start | The file does not install (an APK: over the previous release's APK, on an API 34 emulator), the system reports another version, or the app is not running 20 seconds after starting |

Limits:
- The updater is run as its TypeScript form, which picks files as the Kotlin and Rust forms do (before `v0.20.0` the TypeScript and Rust forms could give a phone the TV APK; the check leaves TV builds out for a phone when it runs such an old one); an app's own code around it is not run. A previous release whose notes record no ks-utility version is checked with this updater only.
- An `.exe` and a Chrome extension carry no application ID, and an extension is not installed. An AAB is not installed; its name is the APK's.
- A desktop app's version is read from its installed files and the system, not asked from the running program. On Windows the app's own version inside the app is checked in the build, from the app image the msi is packed from.
- An APK with no native library for the emulator is not installed (a notice).
- The step that starts an app has no token, and no verify job may write anything.
- A rejected approval leaves the draft. After a failed verification, re-run **all** jobs (the draft is gone), or fix and tag the next version.

### Download counts
From `v0.22.0` (the owner, 2026-11-30; the suite's [download counts](https://github.com/kumasumit/ks-suite/blob/main/specs/download-counts.md)) the workflows add as little as possible to GitHub's download counters.

- No job downloads a file of the release being made, so its counters start at 0.
- A **DEV build** downloads no published file: it does not fetch the previous release, which has another identity anyway.
- A release and a production rehearsal still download the previous release's files, for the identity and install-over checks (a caller grants no permission to read an earlier run's artifacts).
- The final step of `publish` (folded in from the former `baseline` job on `dev`, 2026-12-13) attaches `download-baseline.json` from `release-meta` alone: `files` is each file's count right after publishing, which the report takes off; `earlier` lists the earlier releases' files this run downloaded (`release`, `file`, `count`). A run again keeps the first record. `SHA256SUMS` does not list it: it is made after publishing.
- A production rehearsal publishes nothing, so its downloads of the previous release are recorded nowhere.

### Production rehearsal
A manual run that tries the draft and verify path before a real release. Given `production-commit` (a full SHA of a commit on `main`) and a version, it builds the **production** variant of that commit, signed with the production key, attests the files, creates a draft, runs the full verification (every problem fails), and deletes the draft whether it passed or not. It never publishes, makes no tag and changes no branch. It is started on `main` only: a run from a feature branch, a tag or another event with `production-commit` stops before anything uses a secret.

- Give a version above the latest release, or the updater and `versionCode` checks fail as they would for a real release.
- The draft is named `ks-rehearsal-<run id>`, never a release tag, and its title and notes say not to publish it. It names no target commit (GitHub shows the default branch): GitHub refuses a workflow token a release on a commit whose workflow files differ from the default branch's. The checks read it as `vX.Y.Z` (a platform rehearsal as `<platform>-vX.Y.Z`).
- **Approval first.** Before anything is built or signed with a production key, the run waits in the environment `production` for the owner's approval; an unprotected environment stops the run before that. The environment allows `main` besides the release tags for it ([Secrets](#secrets)).
- **No production-signed file is kept as an artifact.** The signed files stay in the draft, which is deleted at the end. Between jobs every APK and AAB is encrypted (`typescript/tools/release-seal.mjs`, AES-256-GCM, a key made from the repository's `DEV_KEYSTORE_BASE64` and the run's id), so an artifact holds only ciphertext, for one day. Before `v0.32.0` the key was made from the production keystore; that would need the environment, and an approval, in three more jobs. What changes: whoever may push a branch to the repository could write a workflow that opens a rehearsal's signed files. They get a signed build of a commit on `main`, never the key. The unsigned or ad hoc macOS and Windows files are ordinary artifacts, also kept one day.
- **Tauri:** a production rehearsal builds without any production signing secret (no Apple Developer ID): the shared workflow does not upload the app's files, so it cannot seal them. The app's signing job is therefore in the environment only for a release (`rehearsal != 'true'`).
- **Attestation:** kept only because the verification needs it: the attestation check of the verify job cannot run without one, and the rehearsal is where it is tried before a release. It is a permanent public record of the files' hashes. It names the branch the run was started from, so it never satisfies a release's check, which requires the release tag. If `production-commit` is not that branch's head, it records the head, not the commit built.

A Kotlin app adds to its caller:

```yaml
on:
  workflow_dispatch:
    inputs:
      production-commit: { description: "Production rehearsal: full commit SHA (empty: DEV build)", required: false, type: string }
jobs:
  release:
    with:
      production-commit: ${{ inputs.production-commit }}
```

A Tauri app passes the same input to the check, checks out its `production-commit` output in its build jobs, builds and names the production variant whenever `variant` is `prod` (also when `rehearsal` is `true`), and passes `production-commit` to the publish workflow.

A DEV build (a manual run without `production-commit`) runs the same verify jobs on its own files; every problem is a warning, so a DEV build's expected differences (its ID, name and version) show there. Nothing is attested, drafted or published. Publishing itself first runs on a real tag.

## Update signature
For [signed updates](app-update.md#signed-updates). The secret `KS_UPDATE_KEY` (Ed25519, PKCS#8 PEM, unencrypted) is a secret of the app repository's environment `production`, and the caller passes `secrets: inherit` ([Secrets](#secrets)).

- `publish`, after the approval and after the draft is checked unchanged, signs the verified `SHA256SUMS` (`typescript/tools/update-sign.mjs`) when the release has desktop files or the caller sets `signed-updates: true`, attaches `SHA256SUMS.sig` to the draft and publishes. It is the one file publishing adds.
- From `v0.32.0` a release never goes out unsigned: without the secret a run with desktop files or `signed-updates` stops right after the first approval, and `publish` checks again.
- A key that does not belong to the suite's public keys (or to `update-public-keys`, only for an app with keys of its own) stops the run before anything is published: the apps would refuse that release.
- Every production run tries the key the same way on a stand-in file, right after the first approval.
- The step that holds the key holds no token. The key is never printed or written to a file. A DEV build never reads it.

**Keys** (owner, 2026-12-01): made by the owner with `ks-suite-private/scripts/make-update-keys.sh`, which set `KS_UPDATE_KEY` in the `production` environment of ks-streamflix and ks-jaiplayer and keeps both private keys encrypted on the owner's Mac (to be copied to an offline backup). A new Mac app repository needs the secret set the same way. The keys exist; the owner has nothing to make.

**Formats.** The private key: unencrypted PKCS#8 PEM, as `openssl genpkey -algorithm ed25519` writes it. A public key: base64 of its X.509 `SubjectPublicKeyInfo` DER (44 bytes), as `openssl pkey -pubout -outform DER | base64` prints it. An app passes nothing for the suite's keys (`DesktopInstaller.Trust(bundleId, currentVersion)`); one with keys of its own passes them as such strings (`Trust(listOf(current, spare), bundleId, currentVersion)`) and the same two, separated by a space, as the workflow's `update-public-keys`. For a rotation, `update-sign.mjs keygen <new file>` makes a key in the same two forms. To use the spare: set it as the secret; installed apps accept it.

**Tauri apps** (from the `dev` commit of 2026-12-04, untagged): `tauri-app-release-publish.yml` signs the same way, with the same rules: its `publish` job signs after the approval and attaches `SHA256SUMS.sig` for a release with mac or windows files (not a Chrome extension), the key's step holds no token, `update-public-keys` and the secret `KS_UPDATE_KEY` come from the caller (`secrets: inherit`), and without the secret nothing is published. `tauri-app-release-approve.yml` tries the key on a stand-in file right after the first approval; a DEV build and the draft never read the key. The owner sets `KS_UPDATE_KEY` in each Tauri app's `production` environment (`make-update-keys.sh`).

Tested with throwaway keys and with the secret missing (the publishing step's script, run in the tests, for both workflows). Not yet run on GitHub: whether the environment's secret reaches the shared workflow's job (GitHub documents that it does when the caller passes the secret); the first production rehearsal or release shows it.

## Faster Tauri DEV builds
On `dev`, untagged (the owner, 2026-12-05; the suite's [dev loop](https://github.com/kumasumit/ks-suite/blob/main/specs/dev-loop.md), "Closing the waiting gaps"). Target: a Tauri DEV build within 5 minutes with warm caches. Like the Kotlin workflow's shortcuts, only a DEV build uses them; a release and a production rehearsal build from clean sources and test again.

| What | DEV build | Release, production rehearsal |
|---|---|---|
| `ci-tested`: tests the app's CI passed for the same commit | `tauri-app-release-check.yml` takes the input `ci-workflow` (e.g. `ci.yml`) and gives the output `ci-passed` (`true` when a successful push or manual run of it exists for this commit); the app's build jobs skip the tests that CI runs in full on the same system when `ci-passed == 'true'`. Any doubt means `false`: the DEV build tests. From `v0.32.0`: the output `ci-passed-mac` is `true` only when a macOS job of that CI run passed too; the app's `mac` job reads that one, because CI runs no Mac on a push any more (the Kotlin workflow does this by itself). | `ci-passed` is always `false` |
| Cargo registry and target folder (`Swatinem/rust-cache`) | Kept by the composite action `kslabs-apps/ks-utility/.github/actions/tauri-dev-cache@release` (pass `variant: ${{ needs.check.outputs.variant }}`), saved by runs on `main` | No cache |
| WiX tools for the `.msi` (Windows) | The same action keeps Tauri's download folder | No cache |

An app calls the action in each build job after checkout and its Rust toolchain; its build jobs start the DEV build right after the push, in parallel with CI, and a docs-only push starts neither (see below).

**Docs-only pushes.** A push that changes only `specs/**`, `**/*.md` or `docs/**` starts nothing: ks-utility's `ci.yml` has `paths-ignore` for it, and an app puts the same list on its CI workflow and on the push trigger of any DEV-build workflow (`on: push: branches: [main]` with `paths-ignore: ["specs/**", "**/*.md", "docs/**"]`). Tag runs (a release) have no `paths-ignore`, so a release never skips. Pull requests are not filtered, so a required check is never left waiting.

## Faster DEV builds
From `v0.21.0`. A DEV build is made to be quick; no check, signing step or verification is left out. These shortcuts leave a release and a production rehearsal as they are.

| What | DEV build | Release, production rehearsal |
|---|---|---|
| Gradle's cache (`setup-gradle`) | Read by every DEV build; written by a run on `main` only when the build files, `gradle/verification-metadata.xml` or the ks-utility pin changed (a marker cache per job and inputs, on `dev` 2026-12-14): writing it for every commit cost 16 to 38 s at the end of each job and most of the cache quota | `setup-gradle` cache disabled, `org.gradle.caching=false` for every Gradle call and `--no-build-cache` on the build tasks: no compiled output is reused (D45). Only `~/.gradle/caches/modules-2` (downloaded files, no Gradle distribution, no transforms) is restored, read-only, and checked by [dependency verification](#dependency-verification-d45) |
| `ks-utility` release tools (`ks-tools`) | Packaged once in `version` (Kotlin) or `draft` (Tauri) and reused as a tiny artifact across all downstream jobs (from `dev`, 2026-12-13) | The same |
| `native-cache-paths`, `native-cache-env` | Restored; saved by runs on `main`, keyed on the system, chip and `native-cache-files` | Not used |
| Tests the app's CI passed for the same commit | Left out, for the builds in `ci-tested` | Always run |
| Build and release-file artifacts | Not compressed again (`compression-level: 0`) | The same |
| Order, from `v0.22.0` | Build, check, **upload**, then the tests, in each of the three build jobs (macOS from `v0.23.0` and Windows from `dev`, 2026-12-13: installer checks run right after upload, before DEV tests) | Tests, then the build (macOS and Windows verify before `draft`) |
| Order of an AAB (`build-aab`), from `v0.22.0` | After the APKs are uploaded, in an artifact `dev-android-aab` | Built with the APKs |

**Files before tests** (from `v0.22.0`; the owner, 2026-11-30). A DEV build's files can be downloaded as soon as their job has uploaded them, while its tests still run. A red test fails the job and the run, and no draft job runs, so the files of a run count as tested only once the run is green. The keystore is deleted before the Android tests.

Inputs of `kotlin-app-release.yml`:

| Input | Meaning |
|---|---|
| `ci-workflow` | The app's CI workflow file, e.g. `ci.yml`. The version job asks GitHub for a successful run of it (a push or a manual run) for the commit. No answer, or none yet: the DEV build tests |
| `ci-tested` | `android`, `mac`, `windows`, space-separated: only a build whose test tasks that CI runs **in full on the same system** |
| `native-cache-paths` | Folders to keep, one per line: only what the app's build checks against a pinned hash before using, such as a download folder |
| `native-cache-env` | The name of a variable (ending `_CACHE` or `_CACHE_DIR`) the app's build reads: in a DEV build it holds a folder kept between runs. For a build that keeps its own compiled output there (FFmpeg), checked or keyed by the app; a release finds the variable unset and builds from source |
| `native-cache-files` | The files that pin those sources, one glob per line. The cache is also keyed on the system and chip, not on the runner image's toolchain |

What an app does:

- **Cancel a superseded DEV build.** Only the caller can: replace its `concurrency` with the one below. A newer manual run for the same branch and platform cancels the older one; tags and production rehearsals are never cancelled.

  ```yaml
  concurrency:
    group: release-${{ github.ref }}-${{ inputs.platform || 'all' }}-${{ inputs.production-commit && 'rehearsal' || 'dev' }}
    cancel-in-progress: ${{ github.event_name == 'workflow_dispatch' && !inputs.production-commit }}
  ```

- **Make native builds cacheable.** A task that builds from pinned source (FFmpeg, libVLC) is only skipped when Gradle's build cache can restore it: declare every input, **including the system and chip** and the source's hash (otherwise one Mac's build could be restored on the other), declare the outputs, and add `outputs.cacheIf { true }`.
- **Dispatch after CI** when `ci-tested` is set, to gain from it.

The Tauri apps build in their own jobs: the same `concurrency` applies, and each build job may use ks-utility's cache action after its checkout and toolchain, before building:

```yaml
      - uses: kslabs-apps/ks-utility/.github/actions/tauri-dev-cache@release
        with:
          variant: ${{ needs.check.outputs.variant }}
          workspaces: "desktop/windows/src-tauri -> target"
```

It keeps Cargo's registry and build output (`Swatinem/rust-cache`) and, on Windows, the tools the Tauri bundler downloads (WiX, NSIS). A release and a production rehearsal get no cache. As with the workflows, a feature branch of ks-utility after the `@` is for a DEV build only.

## Dependency verification (D45)
On `dev`, 2026-12-14 (the owner's D44 and D45). Every Gradle call of the Kotlin workflow runs with `org.gradle.dependency.verification=strict` (in the runner's Gradle user home, which wins over the app's own `gradle.properties`), so a downloaded or restored dependency whose SHA-256 is not the one in the app's `gradle/verification-metadata.xml` fails the build. The root build's file also covers `includeBuild("ks-utility/kotlin")` and `buildSrc`.

- **The file is required for production.** The `version` job runs `typescript/tools/verification-metadata.mjs check`: the file must exist and be committed, verify metadata (POM and module files too), give a SHA-256 or SHA-512 for every artifact, and trust nothing without a checksum except sources and javadoc. A release or production rehearsal stops on any problem; a DEV build shows them as warnings. A missing `distributionSha256Sum` in `gradle-wrapper.properties` is a notice.
- **Making the file.** A DEV build with `write-verification-metadata: true` runs every Gradle call with `--write-verification-metadata sha256` and an empty Gradle cache (the docs' advice, so parent POMs are written too), and runs the tests even when CI passed, on Linux, macOS and Windows; the job "Dependency verification metadata" merges the three files (`verification-metadata.mjs merge`, which stops if two systems give one artifact different checksums) into the artifact `dev-verification-metadata`. Plugin marker POMs (`<id>.gradle.plugin-<version>.pom`) are published with different bytes on Maven Central and the Gradle Plugin Portal; Gradle records only the one it fetched, so the job fetches each marker from both and records the other's SHA-256 as `<also-trust>` (`verification-metadata.mjs markers`, KU-061; an app's existing file can be fixed the same way: `node ks-utility/typescript/tools/verification-metadata.mjs markers gradle/verification-metadata.xml`, then review). The app's writer reviews the diff and commits it; a ks-utility move that adds a dependency needs the same. A release refuses the input.
- **The transition switch.** Gradle verifies strictly whenever the app has the file. While `KS_REQUIRE_VERIFICATION_METADATA` (the workflow's top-level `env`) is `"false"`, an app without the file gets a warning, in production too; set it to `"true"`, in its own commit, once KS StreamFlix (AST-051) and KS ZipExtractor (AST-057) have committed theirs. Only then does a missing file fail a production build.
- **Plugin files from two sources.** Maven Central and the Gradle Plugin Portal serve some plugin files with different bytes (KU-061, KU-068). ks-utility's own builds ask Central, then Google's mirror, and never take JetBrains' plugins from the Portal; an app should order its `pluginManagement` repositories the same way. `verification-metadata.mjs markers <file> [--all]` records both sources' SHA-256 (the plugin files by default, every artifact with `--all`; JaiPlayer's file: 30 plugin files in 11 s, all 1272 in about 2 minutes, the same 7 differing).

## Dependency cache for releases
A tag run can read only its own caches and the default branch's (`main`), never a feature branch's. A feature branch's DEV build reads `main`'s caches and writes none. So the production restore (`ks-gradle-modules-v1-<os>-<arch>-<hash of the build files and the verification file>`, falling back to the newest entry of the system) is written only by a **DEV build of `main`**: a manual run on `main`, or a push to `main` when the app's `release.yml` lists `push: branches: [main]` (the workflow then builds `main` as a DEV build under the newest release's version). It saves only `~/.gradle/caches/modules-2`, only when its key is new, and never from a tag, a pull request or a production run. Strict verification checks every restored file it uses, so a changed file fails the build instead of being used.

## Saving Gradle's cache
Every `setup-gradle` here has `cache-read-only: ${{ … || job.status != 'success' }}`: its post step evaluates the input again, so a failed job saves no Gradle home (KU-070).

## The engines' macOS jobs
From `v0.32.0` (D62): no push and no pull request starts a Mac, and nothing waits for one. The macOS jobs of `ci.yml` (Rust), `archive-engine.yml`, `file-engine.yml` and `playback-engine.yml` run only by hand (`gh workflow run <file> --ref main`), for example before a tag whose changes touch native code, the Mac updater or a system path. Linux, Windows and Android run for every pull request, and on `main` as [below](#this-repositorys-checks). A run by hand has its own concurrency group, so a push never cancels a Mac job that is queued or running (KU-069).

## One retry for a download failure
On `dev`, 2026-12-14 (AST-030; v1.16.2's Android job failed resolving `org.jetbrains.kotlin.jvm` 2.4.21 and needed a manual rerun). Every Gradle call goes through `$RUNNER_TEMP/ks-gradle`, which runs `typescript/tools/gradle-retry.mjs`: when a step fails, `typescript/tools/failure-class.mjs` reads its log, and only a dependency-resolution failure (a repository not answering, and no compile error, failing test, assertion, signing or verification error, 404 or 401) on the same candidate (same `HEAD`, same tracked files) gets **one** more run, after 20 s, for Gradle with `--stacktrace --refresh-dependencies` (the plain "Plugin ... was not found" hides its cause, and a lookup Gradle cached as failed, or a cache restored from another run, is asked again; every file is still verified). A refusal by dependency verification is never retried: it is recognised in the log or by the report Gradle writes under `build/reports/dependency-verification/` (a refused plugin marker shows only "Plugin ... was not found"), and the report is copied next to the logs and named in an error (KU-061). Both logs are kept (scrubbed of secret-looking values) in the job's `evidence-<job>` artifact with `attempts.jsonl`; a second failure fails the step. Tested with fixture logs (`typescript/test/gradleRetry.test.ts`).

## Ready for approval
On `dev`, 2026-12-14 (AST-030). The job "Ready for approval" (`typescript/tools/approval-summary.mjs`) writes one page into the run summary and the artifact `ready-for-approval`: the candidate commit and version, the ks-utility pin, each platform's result, the SHA-256 of every file, the longest runner wait, each build's time, when each platform's first installable file was uploaded, the verification steps' times, when all checks were done, every retry with its cause, and the one remaining action (fix what failed; or approve `production` for Publish; or accept the DEV build). It reads the run's jobs from the API when the token may; without, it says so. Publish adds how long the approval took.

The Tauri publish workflow (`tauri-app-release-publish.yml`) has the same job, after `verify-release`, `verify-mac` and `verify-windows`; it finds the app's own build jobs (`windows`, `mac`) by name. It needs a ks-utility with `approval-summary.mjs` in the release tools; with an older one it only says so.

## Build evidence
On `dev`, 2026-12-14 (AST-043). After each build job's upload, `typescript/tools/build-evidence.mjs` records, in the run summary and the job's `evidence-<job>` artifact (`evidence.json`): every file's bytes and SHA-256; for an APK or AAB its entries, dex files, native libraries by ABI, renamed `.bin` natives, the libraries it records (`META-INF/*.version`) and largest entries; for a desktop app image (what jpackage packs) the installed footprint, runtime size, every jar on the class path, native libraries on disk and inside jars (`.bin` too); the toolchain (JDK, Gradle, Kotlin and AGP versions, runner image), variant and cache state; and from the Gradle logs every native task with its outcome and Gradle's task totals. What is not found is recorded as zero.

- `forbidden-modules` (one glob per line, e.g. `*ffmpeg*`): a match in any jar name, recorded library or entry path fails the job, DEV or release.
- `"installed": {"macosArm64App": <bytes>, "windowsApp": <bytes>}` in the size budgets file (with `"<infix>:"` for several desktop apps): a DEV build fails more than 5% over, a release reports. Missing evidence (a file that cannot be read) fails a DEV build and is reported in a release.

## Size budgets
From `v0.22.0` (the suite's [size, start-up and CPU budgets](https://github.com/kumasumit/ks-suite/blob/main/specs/performance-budgets.md), P2). With `size-budgets: specs/budgets.json`, the job "Size budgets" compares each release file with the app's recorded figure:

```json
{ "budgets": { "androidApk": 3258900, "googleTvApk": 3262997, "macosArm64Dmg": 83481235, "windowsMsi": 82351670 } }
```

With several desktop apps, the file infix goes before the key (`"server:macosArm64Dmg"`). A DEV build fails when a file is more than 5% over its figure; the fix is a smaller file, or a commit that says why and updates the figure. A release and a production rehearsal only report it. A file with no figure is named, never failed. Without the input nothing is checked: an app turns it on once its budgets are confirmed. Only APKs, dmgs and msis are judged, in the Kotlin workflow. A production rehearsal's signed APKs are encrypted as artifacts, so it measures the desktop files only.

## Desktop shrinking and start-up
From `v0.22.0`, shared parts of the suite's [size, start-up and CPU budgets](https://github.com/kumasumit/ks-suite/blob/main/specs/performance-budgets.md) for Compose Desktop apps. An app takes each one itself, in DEV and production alike, and measures before and after.

| File | What an app does with it |
|---|---|
| `kotlin/desktop/proguard-desktop.pro` | `buildTypes.release.proguard { isEnabled.set(true); obfuscate.set(false); configurationFiles.from(rootProject.file("ks-utility/kotlin/desktop/proguard-desktop.pro")) }`, with its own rules in its own file |
| `kotlin/desktop/class-sharing.gradle.kts` | `apply(from = rootProject.file("ks-utility/kotlin/desktop/class-sharing.gradle.kts"))` in each desktop module: writes the runtime's class-data-sharing archive, so the app starts faster and the installer is larger |

- Measured on a small Compose app on the owner's Mac (2026-11-30, JDK 17): start to exit 222 ms with the archive, 238 ms without (median of 11); the archive is 11.8 MB before compression. A real app's gain and installer size are to be measured; take it only where the gain is worth the size.
- Tried on macOS only; Windows has not run it.
- The Java modules (`modules(...)`) differ per app and stay in its build file. The libVLC plugin list is the playback engine's (`VlcPluginPolicy`); cutting it further waits for the measurements and tests with each app's formats.

## Measuring
From `v0.22.0`: `typescript/tools/measure.sh` prints, as JSON, an app's cold start (`cold-start`) and CPU use (`cpu`) on an Android device or Google TV, a Mac process's CPU use (`mac-cpu`) and file sizes (`size`). Time to the first window or frame on the desktop is the app's own to measure (it needs the app's marks).

## The local DEV loop
From `v0.22.0`: `typescript/tools/dev-loop.sh`, the inner loop of the suite's [Fast DEV loop](https://github.com/kumasumit/ks-suite/blob/main/specs/dev-loop.md), made from KS JaiPlayer's script. It tests what changed, builds the DEV variant on the Mac and installs it on the Mac, phone and Google TV; `--ci` installs a CI DEV build after checking `SHA256SUMS`. An app adds two files:

```bash
#!/usr/bin/env bash
# scripts/dev-loop.sh
exec "$(dirname "$0")/../ks-utility/typescript/tools/dev-loop.sh" "$@"
```

and `scripts/dev-loop.conf` with what is its own (the variables are listed at the top of the tool). It only installs DEV IDs, never uninstalls, and reads the DEV signing key from `~/.ks/` without printing it. A Tauri app's local build is not covered: its tasks are Gradle's.

## macOS runners
From `v0.23.0` (the owner, 2026-11-30: that evening about 12 Mac jobs waited for about 2 hosted runners, and releases competed with their own tests). A release must not need more Mac runners than it has to.

- **One macOS job and one Windows job per Kotlin release.** The `mac` job (from `v0.23.0`) and the `windows` job (on `dev`, 2026-12-13) each build their installer and then run the previous-release, version-and-identity, and install-and-start checks on it, before the `draft` job takes the file; a failed check fails the job, so nothing is drafted. There is no separate `verify-mac` or `verify-windows` job. The app starts in a step without a token or a secret; a DEV build only reports, after its files are uploaded. The checked file is the built installer; `verify-release` still checks the draft's `SHA256SUMS`, attestations and updater for every file.
- **One macOS job per Tauri release too** (from `v0.32.0`, D62), once the app's `mac` job calls [`verify-installer`](#one-job-per-system-in-a-tauri-release). Until then it keeps `verify-mac`.
- **Another Mac runner in one line.** Both release workflows take `mac-runner` (default `macos-15`). An app passes `mac-runner: ${{ vars.KS_MAC_RUNNER }}`: with the repository or organisation variable unset it stays `macos-15`, and setting the variable (a self-hosted Mac's label, a larger runner) moves the job without a commit. Only one label can be given. A self-hosted Mac must be Apple silicon with Xcode's command line tools, and must not be open to pull requests of a public repository.
- **The wait is reported.** GitHub cancels a job that no hosted runner has taken after about 15 minutes, leaving only the annotation "The job was not acquired by Runner of type hosted even after multiple attempts" (seen four times on 2026-11-30, each about 15 minutes after queuing). This is not `timeout-minutes`, which counts from a job's start, nor `concurrency`; no workflow setting lengthens it. So a job named "macOS runner" fails with an error saying that nothing ran and what to re-run (Kotlin: the failed jobs; Tauri: all jobs, since the draft is deleted). A Kotlin `mac` job that does start writes how long after the version job its runner came, as a warning from 5 minutes.
- <a id="this-repositorys-checks"></a>**This repository's checks** (`ci.yml` and the engines' workflows) run for pull requests, for pushes to `main` and by hand, never for a tag. A push to `main` is not tested again when the same workflow passed in the pull request on the same tree (`.github/tree-passed.sh`): the pull request's head must have the pushed commit's tree, and `main`'s tip before the push must be an ancestor of that head, so GitHub tested that tree and no other. Every doubt runs the checks, and so does a change of a build file (`*.gradle.kts`, `libs.versions.toml`, `Cargo.toml`, `Cargo.lock` and the like), because only `main` writes the caches. The commit identity check always runs. A newer push to the same ref cancels the older run. Their Mac jobs [run only by hand](#the-engines-macos-jobs).

What each app does in its own workflows:

- CI on pull requests and on `push` only for `main` (`branches: [main]`), so a tag and a feature branch's push start no second run; every CI workflow with `concurrency: {group: <workflow>-${{ github.ref }}, cancel-in-progress: true}`; a second phase of CI only on `main`.
- No Mac job in CI on a push or a pull request: `if: github.event_name == 'workflow_dispatch'` on each, and no gate that needs its result. The release's one Mac job runs the Mac tests, unless a CI run by hand passed them for the same commit.
- No other Mac job at release time: a pin move (`ks-utility-bump.yml` with a macOS `runs-on`) starts at every ks-utility tag, so it runs on Linux unless its tests need a Mac.

## macOS: Apple silicon only
From `v0.21.0`, the owner's rule for every KS-Suite app, DEV builds and releases (2026-11-29: Intel is removed from both).

- Both workflows build and verify macOS on `macos-15` (arm64) only. `mac-intel: true` fails the Kotlin run before anything is built; the Tauri publish step refuses an Intel or universal dmg, and the release verification refuses one in a draft.
- [ks-suite-check](suite-check.md) fails an app whose workflows or package scripts still build or ask for an Intel or universal macOS file.
- An Intel Mac is never offered an Apple silicon file: it sees no newer version ([App updates](app-update.md)). Earlier releases keep their Intel files.

## Which version an app calls
From `v0.32.0` (D53), an app calls every shared workflow and action at **`@release`** (`kslabs-apps/ks-utility/.github/workflows/<name>.yml@release`). `release` is a protected branch that only fast-forwards, and only together with a new `v*` tag ([cutting a release](#cutting-a-ks-utility-release)), so it is always the newest tag. From `v0.18.0` to `v0.31.2` this was `@main`; on trunk `main` holds merged work that has no tag yet. A `@vX.Y.Z` in every app would have to be moved by a token that may change workflows, which could also add one that reads the signing secrets; `@release` needs none.

| Ref | Where | [ks-suite-check](suite-check.md) |
|---|---|---|
| `@release` | Every workflow of an app, `ks-utility-bump.yml` included | accepted |
| `@main`, or a full commit SHA (of a feature branch, too) | An app's pilot branch, in a DEV build, to try a change before its tag | accepted with `--rehearsal` (a DEV build) only; refused in a pull request's check, a release and a production rehearsal |
| anything else | | refused |

- **One ref for everything.** The shared actions find their tools in their own checkout, at the ref the app called (`GITHUB_ACTION_PATH`). The shared workflows call no other workflow of this repository by name and ref. A workflow finds its own commit in `job.workflow_sha`: the pin move takes its tools from it, and a DEV build that calls a release workflow at another commit than the newest tag's takes the release tools from that commit.
- **Production takes the newest tag's tools,** never an untagged one. With `@release` that is the workflow's own commit. Should the two ever differ, the run says so in a warning and its summary before the first approval.
- **What a DEV build may pin:** any commit on ks-utility's `main` (checked against `main`, so never an unmerged one), in the submodule or as `#<sha>` and `rev = "<sha>"`. With the workflows at `@release`, the tools then come from the tip of `main`. A release needs the newest tag ([moving to the newest ks-utility](#moving-to-the-newest-ks-utility)).
- **The production half of a change** (signing, draft, verify) cannot be rehearsed in an app before the tag, because a production rehearsal runs from the app's `main` at `@release`. After a tag that changes it, run one app's production rehearsal before the first release.
- **The first time:** `release` is made by the tag `v0.32.0`. Until then no app can call `@release`: an app's pilot branch calls `@main` or a commit, and goes to `@release` before its pull request is merged.

### Cutting a ks-utility release
`scripts/cut-release.mjs`, on `main`, after the owner approved it:

```sh
node scripts/cut-release.mjs v0.32.0          # checks, and says what it would push
node scripts/cut-release.mjs v0.32.0 --push   # tags, and pushes the tag and release in one atomic push
```

It refuses unless the checked-out commit is the tip of `main` on GitHub; every workflow's newest run on that commit is green and `ci.yml` is among them (a push of documents only starts none: run it by hand); `CHANGELOG.md` there has the line `## [X.Y.Z] - YYYY-MM-DD`; the tag is new and higher than every other; and `release` is an ancestor of the commit. The rules that protect `release` must let the owner push to it.

## Moving to the newest ks-utility
From `v0.15.0`. Every app uses ks-utility's newest tag. `ks-utility-bump.yml` moves it there by itself; an app's own `.github/workflows/ks-utility-bump.yml` calls it:

```yaml
name: Move to the newest ks-utility
on:
  repository_dispatch:
    types: [ks-utility-released]
  schedule:
    - cron: "17 4 * * *"   # daily, in case a notice was missed
  workflow_dispatch:

permissions: {}

jobs:
  bump:
    permissions: { contents: write, issues: write }
    uses: kslabs-apps/ks-utility/.github/workflows/ks-utility-bump.yml@release
    with:
      kind: kotlin                       # or tauri
      java: true
      test: ./gradlew testDebugUnitTest   # the app's own tests
```

| Input | Meaning | Default |
|---|---|---|
| `kind` | `kotlin` (the `ks-utility` submodule) or `tauri` (the git tag in every `package.json` and `Cargo.toml` that names ks-utility, and their lock files) | — |
| `test` | The app's tests, run from the root after the move | — |
| `runs-on` | The runner (`macos-15` for Rust tests that need macOS) | `ubuntu-24.04` |
| `java` | Set up JDK 17 | `false` |
| `node-version` | Node; empty: none | `24` |
| `linux-packages` | apt packages the tests need | `""` |

It checks out `main`, moves the pin to the newest tag and runs the tests. It moves only the pin: the app calls the shared workflows at `@release`, which needs no move. It never moves a pin backwards: a submodule already ahead of the newest tag (an app using ks-utility's `main` between two tags) stays where it is; a Tauri app's commit pin becomes the tag once the tag holds that commit. Gradle's cache is restored read-only for the Kotlin apps. Every Gradle job of the release workflow and the move first writes patient network settings to the runner's `gradle.properties` (2-minute connection and read timeouts, 6 retries from a 2 s backoff): after one network error Gradle stops asking that repository for the rest of the build, so a lost request made the Kotlin plugin "not found" in Maven Central, the plugin portal and the mirror at once. A test failure that is a download (Maven Central, the Gradle plugin portal, npm or crates.io not answering: "could not resolve plugin artifact", "Could not GET", a timeout or a 429/5xx) is retried up to twice, after 30 s and 90 s; from the second run Gradle prints stack traces, so the cause behind the bare "could not resolve plugin artifact" is in the log. What counts as a download is decided in one place, `typescript/tools/failure-class.mjs`, shared with the release workflows: a compile error, a failing test, an assertion, a signing or verification error, or an artifact that plainly does not exist (404) is never retried, even when the log also mentions a timeout. If the downloads fail on every run, the issue it opens says the downloads failed, not the tests, so the move is simply run again. (The cache stays read-only because the release builds read the same scope. ks-zipextractor run 49313746892 failed twice with `org.jetbrains.kotlin.jvm 2.4.21` not resolved, with no cause in the plain Gradle message; the repositories and the Kotlin version in the app's and ks-utility's settings are correct, as the DEV build on the same pin resolved it. The stack traces of a repeat will show the cause.) Only a tree the tests passed on is pushed (AST-024, `KU-047`; `typescript/tools/bump-push.mjs`): when `main` moved while the tests ran (the app's own work), the move puts its one commit, which changes only the pin and its lock files, on top of the new `main`, runs the tests again on that rebased tree, and pushes only that tree; if `main` moves again meanwhile, it repeats, up to three retests, then gives up with nothing pushed. It does nothing when `main` already has the same pin, and fails when `main` moved the pin elsewhere (a conflict) or the rebased tree fails the tests; the issue it opens says which. Lock files the retest rewrote are part of the pushed commit. When the tests passed but the commit or push failed, the issue says that instead.

**A pull request, never a push to `main`** (from `v0.32.0`, D53). The commit `chore: move ks-utility to vX.Y.Z`, as the owner (Kumar Sumit, D60), goes to the branch `feat/ks-utility`, the same one for every move, for a pull request into `main`. A newer tag, or a `main` that moved, replaces the commit, so the branch is always one tested commit on `main`'s tip. A branch on which someone added a commit of their own is never overwritten. A move that already waits is not tested again every day. The app's tests run without any token in their checkout or environment.

The run is scheduled, so it waits for no approval and has no secret: only GitHub's own token. A pull request opened with that token would start no checks, and its squash would name a bot as the author. So the branch is pushed and an issue gives the link with which the owner opens the pull request in one click; the checks then run. An update of a pull request that is already open starts no checks: close and reopen it.

The owner merges the pull request. Delete merged branches automatically (the repository setting), so that an old one is not in the way.

The apps are told one after the other, a minute apart (`KU-077`): moves that start together share Maven Central's rate limit and queue for the same macOS runners. When ks-utility pushes a tag, `notify-apps.yml` runs `typescript/tools/affected-apps.mjs` against the changed files since the previous tag (on `dev`, 2026-12-13) and sends `ks-utility-released` only to the affected apps (e.g., playback-only changes notify `ks-jaiplayer` and `ks-streamflix`; Kotlin-only changes notify Kotlin apps; Rust/TS/Tauri changes notify Tauri apps; docs-only changes notify none; shared `lang/`, tools, or unknown paths notify all), with the owner's secret `KS_APPS_DISPATCH_TOKEN` (a fine-grained token for the app repositories with "Contents: read and write", which `repository_dispatch` requires), a secret of this repository's environment `production`: one job tells all the apps, so it waits for one approval. The apps of a standalone module include the ones that take it through another module (AST-026, `KU-048`): the dependencies between the modules are read from their build files (`includeBuild("../x")` in `settings.gradle.kts`, `"com.ks:x"` in `build.gradle.kts`), so an archive-engine-only change notifies `ks-zipextractor` and also `ks-streamflix`, whose file-engine includes it, and a media-core change notifies the playback apps; only which app includes which module (`MODULE_APPS`) is written down. The edges are read by kind (`typescript/tools/module-graph.mjs`, AST-044, `KU-051`): a change reaches an app through production and build-tool edges; a module another needs only for its tests, or that only a `sample-host` uses, carries nothing to the apps. A change to a module no app includes, to the shared toolchain or to anything unnamed notifies every Kotlin app (or every app), never fewer. The tag, the release it is compared with and the apps come from `typescript/tools/notify-plan.mjs` (AST-028, `KU-049`): stable `vMAJOR.MINOR.PATCH` tags only, in version order; a tag is compared with the highest stable tag below it (not "the highest tag that is not this one", which for a retry of an old tag was a newer release); the first tag tells every app; the build files of that tag decide the transitive consumers. A tag that is not the newest is announced as `historical` (`client_payload[historical]=true`, with `client_payload[newest]`): the apps are chosen by that old release's own changes, and the apps still move to the newest tag, because `ks-utility-bump.yml` asks for it and never takes a tag from the payload. Manual `workflow_dispatch` supports `all: true` to force notifying every app; an empty tag means the newest. Without the secret nothing is sent, and the daily run moves the apps.

## Commit identity
From `v0.32.0` (D60, D53). `typescript/tools/identity-check.mjs <base>..<head>` fails when a new commit has an author or committer other than Kumar Sumit, or an AI attribution line. `ci.yml` runs it for the commits of a push or pull request only, never for older history. GitHub's merge button commits as `GitHub <noreply@github.com>`: that exact committer is allowed, the author must still be Kumar Sumit.

## When a repository moves
The owner plans to move the repositories to an organisation. From `v0.32.0`: the release workflows, `ks-utility-bump.yml` and the tools name ks-utility's owner once each, in `KS_UTILITY_REPO` at the top of the workflow; the attestation check asks GitHub which repository the workflow runs from; `notify-apps.yml` tells the apps of the owner ks-utility itself is under; [ks-suite-check](suite-check.md) applies its rules to the old and the new owner. Left to edit on the day:

- here: `KS_UTILITY_REPO` in `kotlin-app-release.yml`, `tauri-app-release-check.yml`, `tauri-app-release-publish.yml` and `ks-utility-bump.yml`, and the site's `KS_SITE_REPO` in the two that publish; the fallback names in `release-verify.mjs` and `affected-apps.mjs`, and its `APP_OWNERS`;
- in each app: every `uses: kslabs-apps/ks-utility/...@release`, the submodule's address or the git addresses in `package.json`, `Cargo.toml` and their lock files, and the app's own repository name in its updater;
- installed apps keep asking the old address for updates, so a moved app's old address must keep leading to the new one: never make a new repository with the old name.

## Later
- Developer ID signing and notarisation for macOS, Authenticode for Windows, once the owner has the certificates.
