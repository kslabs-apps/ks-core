---
type: Reference
title: How apps depend on KS Utility
description: The dependency mechanism for each kind of app, the version-tag rules, and the steps to move an app to a newer tag.
tags: [dependency, submodule, gradle, npm, cargo, versioning]
status: draft
---

# How apps depend on KS Utility

Every app pins one version tag of this repository (`vMAJOR.MINOR.PATCH`). Lock files and submodule entries record the exact commit behind the tag, so builds are reproducible. Nothing is published to a registry yet (see [Versioning](#versioning)).

| App | Mechanism | Declared in |
|---|---|---|
| Kotlin apps (`ks-tv-launcher`, `ks-jaiplayer`, `ks-streamflix`, `ks-vault`, `ks-expense-manager`) | This repository as a git submodule at `ks-utility/`, included as a Gradle build | `.gitmodules`; `includeBuild("ks-utility/kotlin")` in `settings.gradle.kts`; `ks-utility = { module = "com.ks:utility" }` in `gradle/libs.versions.toml` |
| `ks-download-manager` (interface) | npm git dependency | `"ks-utility": "git+https://github.com/kslabs-apps/ks-utility.git#<tag>"` in `package.json` |
| `ks-download-manager` (engine) | Cargo git dependency | `ks-utility = { git = "https://github.com/kslabs-apps/ks-utility", tag = "<tag>" }` in `src-tauri/Cargo.toml` and `src-tauri/engine/Cargo.toml` |

## Kotlin apps

- Clone with `git clone --recurse-submodules`, or run `git submodule update --init` in an existing clone. CI checks out with `submodules: true`.
- `kotlin/` is a plain Kotlin/JVM Gradle build with group `com.ks` and one module per helper ([One module per helper](plan-modules.md)). Because the app includes it with `includeBuild`, Gradle builds it from source and substitutes it for the coordinates below; the dependencies have no version.
- From `v0.22.0` an app depends on `com.ks:utility` (every helper, as before) or only on the modules it uses:

  | Module | Holds |
  |---|---|
  | `com.ks:utility` | No code: exposes the two below |
  | `com.ks:utility-app-update` | The updater, `com.ks.utility.appupdate` |
  | `com.ks:utility-app-update-ui` | The updater's screens, requests and installers for Compose apps, `com.ks.utility.appupdate.ui`; a build of its own, with `includeBuild("ks-utility/kotlin/utility-app-update-ui")` ([spec](app-update.md#the-shared-updater)); from `v0.33.0` |
  | `com.ks:utility-lang` | Languages, `com.ks.utility.lang` |
  | `com.ks:utility-theme` | The System, Light and Dark mode, `com.ks.utility.theme` (on `dev`, untagged) |
  | `com.ks:utility-selftest` | The dev-only self-test helpers, `com.ks.utility.selftest`; not in `com.ks:utility`, only a test, `androidTest` or dev configuration may take it ([spec](self-test-kotlin.md); on `dev`, untagged) |
  | `com.ks:utility-crypto` | The OS secure stores, device keys, key derivation, the desktop lock and the sealed record database; a build of its own, with `includeBuild("ks-utility/kotlin/utility-crypto")` ([spec](encryption-standard.md); untagged) |
  | `com.ks:utility-json` | Internal to the helpers; apps don't name it |
- The Kotlin version in `kotlin/gradle/libs.versions.toml` is kept in step with the apps.
- `kotlin/settings.gradle.kts` resolves plugins and dependencies from Maven Central, the Gradle plugin portal and, from `v0.18.3`, Google's mirror of Maven Central (`maven-central.storage-download.googleapis.com/maven2/`), a second source for GitHub runners that Central intermittently does not answer (HTTP 429). The mirror is listed before Central everywhere: Gradle ends a lookup at the first repository that fails, and goes on to the next only after a 404 (`KU-077`). An app's own settings may add the same mirror; they cannot change an included build's plugin repositories.
- To move to a newer tag: `git -C ks-utility fetch --tags && git -C ks-utility checkout <tag>`, then commit the changed `ks-utility` entry in the app (it records the tag's commit).
- The release workflow (`kotlin-app-release.yml`, on `dev` 2026-12-14): a production build needs the app's reviewed `gradle/verification-metadata.xml` (D45; make it with a DEV build and `write-verification-metadata: true`), restores only verified, read-only dependency downloads from `main`'s cache and reuses no compiled output; every Gradle call has one bounded retry for a download failure; every run ends with a ready-for-approval summary and per-file build evidence (`forbidden-modules`, `"installed"` budgets). A ks-utility move that adds a dependency updates the app's verification file in the same commit. See [Release workflow](release-workflow.md), "Dependency verification (D45)".

## The local check before a push
`scripts/prepush.sh` (on `dev`, untagged; the suite's [dev loop](https://github.com/kumasumit/ks-suite/blob/main/specs/dev-loop.md), "Closing the waiting gaps") runs here what CI runs, for the platforms a round touched, so a push only confirms on clean machines. An app copies it to its own `scripts/prepush.sh` (a new template version is a plain copy again) and keeps its settings in `scripts/prepush.config.sh`.

- `scripts/prepush.sh` checks what changed since the upstream branch (or `origin/main`), `--all` everything, `--list` shows what would run, `<ref>` changes the base. It exits non-zero on any failure and prints the failed commands. A session pushes only when it passes, says so in the round's report, and pushes **once** per round with all the round's commits.
- Defaults: **Kotlin** (`./gradlew test lint`, the language-file check), **Tauri** (`cargo test`, `cargo clippy -D warnings`, `npm test` for the UI, `npm run build:extension:dev` and `:prod`), **TypeScript** (`npm test`). Each area has `*_PATHS` (which changed files touch it) and `*_CMDS` (what runs); the config file overrides them and may define `prepush_extra`.
- ks-utility's own `scripts/prepush.config.sh` is the example: the Gradle build and API check, `cargo test` with and without `signed-update`, clippy, `npm test` and the language check.
- Waits on GitHub are background watchers with a time limit (`gh run watch <id> --interval 60 --exit-status`), never idle.

## ks-download-manager

- npm reads the `package.json` in this repository's root, which exports TypeScript source: everything from `ks-utility`, or from `v0.22.0` one helper from `ks-utility/app-update`, `ks-utility/lang` or `ks-utility/format`. The app's bundler compiles it.
- Cargo finds the `ks-utility` crate in `rust/` by its package name.
- To move to a newer tag: change the tag in `package.json` and both `Cargo.toml` files, run `npm install` and `cargo check`, check that both lock files name the tag's commit, and commit both lock files.

## Language files

Every suite app supports English and Hindi, and may ship more languages ([Languages](languages.md)), and checks its language files ([format](translation-format.md#check)) with one command, from this repository:

```bash
node <ks-utility>/typescript/tools/lang.mjs check <dir>... [--chrome <_locales dir>]...
node <ks-utility>/typescript/tools/lang.mjs android <dir>... --out <res dir> [--name lang_strings] [--pseudo]
node <ks-utility>/typescript/tools/lang.mjs compose <dir>... --out <res dir> [--name lang_strings] [--pseudo]
node <ks-utility>/typescript/tools/lang.mjs status <dir>...
node <ks-utility>/typescript/tools/lang.mjs translate <dir>... [--lang <code>]... [--memory <dir>]... [--port <n>]
node <ks-utility>/typescript/tools/lang.mjs export-xliff <dir> --lang <code> --out <file> [--all]
node <ks-utility>/typescript/tools/lang.mjs import-xliff <file> --lang <code> --into <dir>
```

- Each `<dir>` holds one file per language: `en.json` and `hi.json` always, and any others (`fr.json`, `pt-BR.json`; from `v0.8.0`). `android` and `compose` write one `values-…` folder per language. `status`, `translate`, `export-xliff`, `import-xliff` and `--pseudo` are the [translation tools](translating.md) (from `v0.9.0`). The shared catalogue (`lang/common`) is always included. Exit code 0 when everything passes, 1 with one line per problem, 2 for a usage mistake.
- It needs Node 23.6 or later and nothing installed. `lang.mjs` is plain JavaScript: Node does not strip TypeScript types from files inside `node_modules`, so it copies the TypeScript tool (`lang.ts`) and `typescript/src/lang/` to a new temporary folder, runs it there and removes the folder (fixed in `v0.2.1`; with `v0.2.0` the command fails inside `node_modules`). `<ks-utility>` is `node_modules/ks-utility` in a TypeScript app and the `ks-utility/` submodule in a Kotlin app.
- **TypeScript app:** add it to the app's tests, for example `"test:lang": "node node_modules/ks-utility/typescript/tools/lang.mjs check src/locales --chrome extension/_locales"`. Import the shared catalogue as `ks-utility/lang/common/en.json` and `ks-utility/lang/common/hi.json` and pass it to `createTranslator` before the app's own files.
- **Kotlin app:** keep the language files in the app (for example `app/src/main/lang/`), and register two Gradle tasks: one running `check`, hooked into `check`; one running `android --out app/src/main/res`, hooked before `preBuild`. For example:

  ```kotlin
  val langTool = rootProject.file("ks-utility/typescript/tools/lang.mjs")
  val checkLanguageFiles by tasks.registering(Exec::class) {
      commandLine("node", langTool, "check", file("src/main/lang"))
  }
  val languageResources by tasks.registering(Exec::class) {
      commandLine("node", langTool, "android", file("src/main/lang"), "--out", file("src/main/res"))
  }
  tasks.named("check") { dependsOn(checkLanguageFiles) }
  tasks.named("preBuild") { dependsOn(languageResources) }
  ```

  The generated `values/lang_strings.xml` and `values-hi/lang_strings.xml` are build output: git-ignore them.
- **Compose Multiplatform app:** the same, with `compose` instead of `android`, written to a build folder that `compose.resources { customDirectory(...) }` reads. `android` output in a Compose app shows the escapes ("You\'re offline"); `compose` exists from `v0.5.0` ([format](translation-format.md#compose-multiplatform)).

## Versioning
- Tags are `vMAJOR.MINOR.PATCH`. While in `0.x`: a new helper or a behaviour change raises MINOR; a fix raises PATCH.
- A tag is never moved or deleted once pushed. A mistake gets a new tag.
- Every app moves to the newest ks-utility tag before each of its releases, in its own commit, never mixed with other changes (the suite's [release cycle](https://github.com/kumasumit/ks-suite/blob/main/specs/release-cycle.md), step 1).
- **A tag needs the owner's approval** (from 2026-11-27): a ks-utility tag is a production release, like an app's, so it is made only when the owner says so.
- **One branch, `main`** (D53, from `v0.32.0`): work happens on short `feat/*` and `fix/*` branches, merged by pull request; there is no `dev`. Between two tags an app may pin any commit of `main` in a DEV build; a release needs the newest tag. The apps call the shared workflows at the branch `release`, which moves only with a tag: [which version an app calls](release-workflow.md#which-version-an-app-calls).
- **Tag when needed** (owner, 2026-12-14; the once-a-day limit of 2026-11-27 is removed). Changes collect on `main`, and a tag on the tip of `main` releases them, with `release` moved to it (`scripts/cut-release.mjs`, [cutting a release](release-workflow.md#cutting-a-ks-utility-release)). Each tag starts a move in every app, and an app release takes about 1.5 hours, so a tag while an app's release is running restarts it (six tags on 2026-11-27 restarted KS StreamFlix's v1.4.0 five times): avoid tagging during a running release, and collect related changes into one tag where that costs no waiting. The suite check stays strict: an app's pin must be the newest tag.
- **Future step, not now:** publishing to public registries (crates.io, npm, Maven Central) is deferred until the helpers are stable.

| Tag | Commit | What it holds |
|---|---|---|
| `v0.1.0` | `4118c1e` | The first generic helpers moved from `ks-download-manager` (HTTP dates, backoff, ranges, file names, atomic writes, formatting) |
| `v0.2.0` | `58ccb47` | English and Hindi for every app: translation format, shared catalogue, translator, language rule, language-file check and Android conversion, Hindi style guide and term list; Rust message codes, token bucket, media-type extensions; locale-aware formatting |
| `v0.2.1` | the commit the tag names (each app's lock files record it) | Fix: the language-file command runs from `node_modules` (`typescript/tools/lang.mjs`) |
| `v0.3.0` | the commit the tag names | App updates ([spec](app-update.md)): Kotlin, Rust and TypeScript helpers, SHA-256, `createUpdateStore`, shared texts `common.appUpdate.*`; first Kotlin code |
| `v0.4.0` | the commit the tag names | The shared release workflow for the Kotlin apps ([spec](release-workflow.md)). Do not use: it names a signed APK `-UNSIGNED`, so the publish check stops every release |
| `v0.4.1` | the commit the tag names | Fix: signed APK and AAB keep their release names; call `kotlin-app-release.yml@v0.4.1` |
| `v0.4.2` | the commit the tag names | Docs: verify release attestations with `--signer-workflow`; the workflow is unchanged from `v0.4.1` |
| `v0.26.0` | `ed7c2cd`, tagged 2026-12-06 with the owner's approval of release PR #5 ("Approve PR #5"), after JaiPlayer, Download Manager and StreamFlix, pinned to it, passed every device test; GitHub release with `SHA256SUMS` | `removeInstalledDownloads` (KU-037, Kotlin and Rust), the quarantine check on the signed install (KU-038), the desktop player controls stacking below 720 dp (KU-039) |
| `v0.25.0` | `3318c4f`, tagged 2026-12-05 with the owner's approval of release PR #4 (a second tag that day, the owner's exception: "If the KS release once per day rule is being blocked … add this exception for this rule for today"); the first ks-utility GitHub release, with notes and a `SHA256SUMS` of the source archive | `diskutil image attach` for the signed install with an `hdiutil` fallback (KU-036), `scripts/prepush.sh`, the `tauri-dev-cache` action, `ci-passed`, `paths-ignore` for docs-only pushes, the Hindi theme terms approved |
| `v0.24.0` | `35e267f`, tagged 2026-12-05 with the owner's approval ("Approve both", about 08:25 IST, with Download Manager 0.6.0), on the exact commit Download Manager tested, while `dev` was ahead ([one approval sitting](https://github.com/kumasumit/ks-suite/blob/main/specs/release-cycle.md#one-approval-sitting)) | Signed, in-place Mac updates in Rust (feature `signed-update`, `ed25519-dalek`), the TypeScript `"installing"` and `"refused"` results, signing in `tauri-app-release-publish.yml`, theme mode (Kotlin `utility-theme`, TypeScript `theme`, Rust `theme`, `common.theme.*`). Not in it: KU-036 (`diskutil`), `prepush.sh`, the Tauri DEV caches, the Hindi term approvals |
| `v0.23.1` | `954810d`, tagged 2026-12-04 with the owner's approval after his check of both apps' DEV builds on the Google TV and the Pixel (a second tag that day, the owner's exception: "tag it once it passes on TV and pixel") | Over v0.23.0: a loading state instead of a black picture after Home or while the media opens (`PlaybackState.pictureReady`, Play only once a frame is drawn, never shown over a playing picture); the silent-frame attempts are not in it |
| `v0.23.0` | `d4a6b00`, tagged 2026-12-04 with the owner's approval ("GO, tag v0.23.0", relayed by the orchestrator session); the apps did not release on it | Phase 2 of the shared player: songs, the Fit/Fill button, a phone call pauses playback, media Play and Pause keys, MKV files with chained SeekHeads seek, subtitles above the controls and unscaled in Fill, controls clear of system bars, MediaTek 4K VP9 rows covered, Mac in-app update with our own signature, seek and pause logging |
| `v0.22.0` | `d937932`, tagged 2026-11-30 with the owner's approval of that commit (the day's second tag, a one-off exception) | The shared player screen (`kotlin/playback-ui`); release workflow: AABs only with `build-aab`, DEV builds upload before testing, `gradle-properties` for DEV builds only, an optional TMDB key, two desktop apps from one release, clean download counts; engine: desktop chapters and track languages, HDR information, a stream timeout; one module per helper; the local DEV loop and size budgets |
| `v0.21.0` | `da1b867`, tagged 2026-11-30 with the owner's approval of that commit | The playback engine (`kotlin/playback-engine`); faster DEV builds; macOS builds Apple silicon only (an Intel Mac now sees no newer version); Windows releases labelled Beta, with install, start and uninstall evidence; `known-limits`; the release checks read a Tauri app's dmg, and a Tauri DEV build on a dev pin uses dev's tools |
| `v0.20.0` | the commit the tag names | Releases are drafted, verified on those exact files and published only after the owner's approval ([draft, verify, publish](release-workflow.md#draft-verify-publish)), with a [production rehearsal](release-workflow.md#production-rehearsal); a release never gets the DEV version and fails when a file reports it; ks-suite-check also checks production IDs, an msi's `upgradeUuid` and `ksDevVersion`; a DEV build may pin ks-utility's `dev`; the TypeScript and Rust updaters never give a phone the TV APK; approved Hindi audio terms and term descriptions |
| `v0.19.0` | the commit the tag names | The owner's release rule in the shared workflows: DEV builds (manual run: `-PksVariant=dev`, `X.Y.Z-dev+<commit>`, files `<app>-dev-…`, kept 14 days, Android signed only with `DEV_KEYSTORE_*`), the `production` environment for the owner's approval, `SHA256SUMS` and the ks-utility version and signing in every release's notes; `isDevBuild`; patient Gradle network settings; at most one tag a day ([release workflow](release-workflow.md#dev-builds-approval-and-production)) |
| `v0.18.4` | the commit the tag names | `ks-utility-bump.yml`: when `dev` moved during the tests, the pin commit goes on top of the new `dev` and is pushed again (up to three times); a Tauri app's lock files are staged only when changed ([release workflow](release-workflow.md#moving-to-the-newest-ks-utility)) |
| `v0.18.3` | the commit the tag names | `kotlin/settings.gradle.kts`: Google's mirror of Maven Central as a second source for plugins and dependencies ([Kotlin apps](#kotlin-apps)) |
| `v0.18.2` | the commit the tag names | `ks-utility-bump.yml`: when the tests pass but the commit or push fails, the issue says so ([release workflow](release-workflow.md#moving-to-the-newest-ks-utility)) |
| `v0.18.1` | the commit the tag names | `ks-utility-bump.yml`: Gradle's cache (read-only), one retry when the tests fail on a download, and an issue that names a download failure as such ([release workflow](release-workflow.md#moving-to-the-newest-ks-utility)) |
| `v0.18.0` | the commit the tag names | Apps call the shared workflows at `@main`, always the newest release: ks-suite-check requires it (`@dev` only in a rehearsal); `ks-utility-bump.yml` moves only the pin again, without `KS_WORKFLOWS_TOKEN`, which also fixes its failed push (a `.yaml` pathspec with no file) ([release workflow](release-workflow.md#which-version-an-app-calls)) |
| `v0.17.0` | the commit the tag names | TypeScript update store: `Opened` `"macos-closes"` gives `common.appUpdate.openedMacCloses`, and `MAC_QUIT_AFTER_MS` ([app updates](app-update.md#how-each-platform-installs)) |
| `v0.16.0` | the commit the tag names | ks-suite-check: an app's calls of ks-utility's shared workflows must be at the newest tag ([ks-suite-check](suite-check.md)); `ks-utility-bump.yml` moves them too with the optional secret `KS_WORKFLOWS_TOKEN` ([release workflow](release-workflow.md#moving-to-the-newest-ks-utility)) |
| `v0.15.0` | the commit the tag names | `DesktopInstaller` (Kotlin) and `app_update::install` (Rust): open a desktop update and quit so it can be replaced, with `common.appUpdate.openedMacCloses` ([app updates](app-update.md#how-each-platform-installs)); [ks-suite-check](suite-check.md) in both release workflows; `ks-utility-bump.yml` and `notify-apps.yml` move every app to the newest tag ([release workflow](release-workflow.md#moving-to-the-newest-ks-utility)) |
| `v0.14.0` | the commit the tag names | Shared release workflows for the Tauri apps: `tauri-app-release-check.yml` (tag, version, changelog, on main) and `tauri-app-release-publish.yml` (attest and publish exactly the named files) ([release workflow](release-workflow.md#tauri-apps)) |
| `v0.13.2` | the commit the tag names | Currency करेंसी and Default (setting) डिफ़ॉल्ट approved by the owner ([Hindi style guide](hindi-style.md)). No code change |
| `v0.13.1` | the commit the tag names | 2 Hindi terms from KS Expense Manager for owner review ([Hindi style guide](hindi-style.md)). No code change |
| `v0.13.0` | the commit the tag names | KS TV Launcher's 15 Hindi terms approved by the owner; अनपिन करें is avoided, so an app's language check fails on it once it moves its pin ([Hindi style guide](hindi-style.md)). No code change |
| `v0.12.1` | the commit the tag names | पैनल is no longer avoided: Panel पैनल (approved), Pane stays हिस्सा ([Hindi style guide](hindi-style.md)). No code change |
| `v0.12.0` | the commit the tag names | 44 Hindi terms approved by the owner, with new words to avoid: रकम, ट्रांसपोर्ट, शॉपिंग, सेहत, टाइटल, पैनल, बाँटें; an app's language check fails on them once it moves its pin ([Hindi style guide](hindi-style.md)). No code change |
| `v0.11.2` | the commit the tag names | 15 Hindi terms from KS TV Launcher for owner review ([Hindi style guide](hindi-style.md)). No code change |
| `v0.11.1` | the commit the tag names | 5 Hindi terms from KS Expense Manager for owner review ([Hindi style guide](hindi-style.md)). No code change |
| `v0.11.0` | the commit the tag names | Platforms `google-tv` (Rust `GoogleTv`, TypeScript `"google-tv"`: the TV build, else any APK) and `chrome` (all three languages: tag prefix `chrome-`, no installer file) ([app updates](app-update.md#platform-tags)) |
| `v0.10.1` | the commit the tag names | Hindi terms from KS Vault and KS Forge for owner review ([Hindi style guide](hindi-style.md)); the suite does not use platform tags for now ([app updates](app-update.md#platform-tags)). No code change |
| `v0.10.0` | the commit the tag names | Platform tags: `<platform>-vX.Y.Z` (android, google-tv, mac, windows) builds and releases one platform in the release workflow (`platform` input for rehearsals), platform releases are not marked latest, and the app-update helpers read the release list for the newest release with this platform's file ([app updates](app-update.md), [release workflow](release-workflow.md)). Also the Hindi terms from KS Expense Manager, for owner review |
| `v0.9.0` | the commit the tag names | Own translation tools, no outside service ([translation tools](translating.md)): the translation editor (`translate`), quality checks, translation memory, glossaries per language, `_context.json` notes and length limits, `_state.json` outdated and approved texts, XLIFF export and import, `--pseudo` (`en-XA`), `status`. Removes the Crowdin commands and functions of `v0.8.0` |
| `v0.8.0` | the commit the tag names | More languages: one file per language code (English and Hindi required, others partial, fallback through the region to English), the check for every language, one Android/Compose `values-…` folder per language, `crowdin-export` / `crowdin-import` (for Crowdin), Kotlin `LanguageRules` for 28 languages. `crowdin-export` / `crowdin-import` are removed in `v0.9.0`, which has its own translation tools instead |
| `v0.7.0` | the commit the tag names | Google Play: the shared release workflow's `play-build-type` input builds each AAB from that build type (no in-app updater), while the APKs stay the GitHub build; `mac-intel` adds an Intel dmg (`-macos-x64.dmg`) ([release workflow](release-workflow.md)) |
| `v0.6.0` | the commit the tag names | Google TV: `UpdatePlatform.GOOGLE_TV` picks `…-google-tv.apk` and `ANDROID` never picks it ([app updates](app-update.md)); the shared release workflow's `tv-module` input builds and publishes that separate TV APK and AAB ([release workflow](release-workflow.md)) |
| `v0.5.0` | the commit the tag names | `lang.mjs compose`: string resources escaped for Compose Multiplatform ([format](translation-format.md#compose-multiplatform)); Kotlin look-up `com.ks.utility.lang.Translator` (layers, English fallback, placeholders, en/hi plurals, Indian grouping) |

A change to this contract is a cross-repo change: update the suite's `specs/cross-repo.md` and the `CLAUDE.md` of every app in the same cycle.
