# ks-utility

Common, generic utility functions for the KS-Suite apps. Part of KS-Suite; the suite-wide rules in the workspace `CLAUDE.md` apply. Every app takes this repository as a dependency; application-specific logic never goes here.

## Specs
- All specs for this project live in `specs/` in the repository root, as an Open Knowledge Format (OKF) v0.2 bundle. Never create spec files anywhere else. Start at `specs/index.md`.
- One topic per file. Every file except `index.md` and `log.md` starts with YAML frontmatter: `type` (required: `Specification`, `Policy`, `Plan`, `Playbook` or `Reference`), `title`, `description` (one sentence), `tags`.
- When a spec is added: list it in `specs/index.md` with its description. When a spec is added or changed: add a line under today's date (`# YYYY-MM-DD`, newest first) in `specs/log.md`.
- Link between specs with relative markdown links (`[Dependencies](dependencies.md)`), so they also work on GitHub.

## Layout
- `kotlin/playback-engine/`: the playback engine (`com.ks:playback-engine`, packages `com.ks.utility.playbackengine`; `ffmpeg/` is an internal part), a Gradle build of its own with sample hosts and a public API check (`specs/playback-module.md`). Used by `ks-jaiplayer` and `ks-streamflix`; every engine fix is made here.
- `kotlin/archive-engine/`: the archive engine (`com.ks:archive-engine`, packages `com.ks.utility.archive`), a standalone plain Kotlin/JVM Gradle build with a public API check (`specs/archive-engine.md`). Used by `ks-zipextractor` and future shared file tools; handles ZIP/ZIP64/ZipCrypto/WinZip-AES, 7z, TAR/TAR.GZ/TAR.BZ2/TAR.XZ, `.gz`/`.bz2`/`.xz`, security guards, and smart extraction planning.
- `kotlin/media-core/`: the clean-room media core (`com.ks:media-core`, package `com.ks.utility.media`), a standalone plain Kotlin/JVM Gradle build with a public API check and no dependency beyond the Kotlin standard library (`specs/plan-media-engine.md`, `specs/clean-room.md`). Byte sources, EBML and ISO BMFF readers, `MediaProbe` for MP4/MOV/M4A and Matroska/WebM, and the Matroska `SeekHeads`/`TracksLayout` helpers. Written only from free public specifications, recorded in its `SOURCES.md`; never open FFmpeg, libav, libVLC or Media3 extractor source for it.
- `kotlin/utility-crypto/`: the encryption parts (`com.ks:utility-crypto`, packages `com.ks.utility.crypto`, `com.ks.utility.file.crypto`, `com.ks.utility.applock`), a standalone plain Kotlin/JVM Gradle build (`specs/encryption-standard.md`): OS secure stores, device keys, key derivation, the desktop lock, the sealed record database. `file-engine` and `utility-applock-android` depend on it. Never change or remake its frozen samples.
- `kotlin/utility-applock-android/`: the app lock for Android (`com.ks:utility-applock-android`, package `com.ks.utility.applock`), an Android library with a Gradle build of its own (`specs/applock-android.md`): PIN and pattern pads, key derivation and verifier, the wait after wrong tries, the biometric prompt, window protection. Texts, storage and keys stay in the app.
- `kotlin/utility-app-update-ui/`: the shared updater's screens and platform parts (`com.ks:utility-app-update-ui`, package `com.ks.utility.appupdate.ui`), a Compose Multiplatform library (desktop and Android) with a Gradle build of its own (`specs/app-update.md`, "The shared updater"): the Updates section, the pop-up, the HTTPS requests and the installers.
- `kotlin/`: Gradle build of plain Kotlin/JVM libraries, one module per helper (`utility-app-update`, `utility-lang`, `utility-theme`, the dev-only `utility-selftest` for the built-in self-test, the internal `utility-json`) and the `com.ks:utility` wrapper over them (package `com.ks.utility`, no Android SDK; `specs/plan-modules.md`). Each module records its public API in `api/` (`updateKotlinAbi`). Kotlin version in `kotlin/gradle/libs.versions.toml`, kept in step with the apps.
- `kotlin/utility-sync/`: the ks-sync library (`com.ks:utility-sync`, package `com.ks.utility.sync`; [ks-sync](specs/sync.md), D73): ids, the op log and its SQLite schema, the PIN rules, the QR text, and the `KsSyncNative` JNI bridge over `rust/ks-sync/`. Not in the `com.ks:utility` wrapper.
- `rust/ks-sync/`: separate crate `ks-sync` (`rlib` + `cdylib`, Option A of [ks-sync](specs/sync.md), D73): J-PAKE over ristretto255, RFC 7250 raw Ed25519 TLS 1.3, length-prefixed framing, coarse-grained C ABI and hand-written JNI bridge (zero `jni` crate). Keeps `rust/Cargo.toml` zero-dependency.
- `typescript/`: TypeScript source, exported through the root `package.json`: all of it from `typescript/src/index.ts`, and a subpath per helper.
- `rust/`: crate `ks-utility`, no dependencies; its feature `ks-selftest` (off by default, a DEV build turns it on) is the Rust half of the built-in self-test, with `typescript/tools/run-selftest.mjs` and `shared/selftest/result-lines.tsv` (`specs/self-test.md`).
- `lang/`: shared English and Hindi catalogue (`lang/common/`) and the Hindi term list (`lang/hindi-terms.json`, kept equal to the table in `specs/hindi-style.md`). `typescript/tools/lang.mjs` is the language-file check and Android converter every app runs (`specs/usage.md`).
- Every KS-Suite app supports English and Hindi through this repository, and may ship more languages translated with its own tools, no outside service (`specs/languages.md`, `specs/translating.md`).
- This is not an app: no release workflow and no signing. Releases are version tags (`vMAJOR.MINOR.PATCH`, rules in `specs/usage.md`); the `0.0.0` in `package.json` and `rust/Cargo.toml` is a placeholder.

## Rules (non-negotiable)
- **Named exceptions to the standard-library-only rule** ([Dependencies](specs/dependencies.md)):
  - **The playback engine** (the owner, 2026-11-29), `kotlin/playback-engine` only: may use Media3, Compose Multiplatform, coroutines, JNA, FFmpeg, libVLC and the Android SDK, open the connections playback needs, and download pinned, hash-checked sources while building (`ffmpeg/` keeps its LGPL notices).
  - **The shared player screen** (`kotlin/playback-ui`, 2026-11-30) and **Ed25519 verification in Rust** (`ed25519-dalek` behind `signed-update`, 2026-12-04).
  - **The archive engine** (owner-approved plan, 2026-12-13), `kotlin/archive-engine` only: plain Kotlin/JVM (`kotlinx-coroutines-core`, `org.apache.commons:commons-compress`, `org.tukaani:xz`; [licences](specs/archive-licences.md)). Stays free of screens, app storage, network access, analytics, and anything only one app needs; an app that does not include it builds as before.
  - **The app lock for Android** (the owner, 2026-12-15, decision D58), `kotlin/utility-applock-android` only: the Android SDK, `androidx.biometric`, Jetpack Compose (UI, foundation, Material 3) and coroutines. No navigation, database, DataStore or background work in it.
  - **The shared updater's screens** (the owner, 2026-12-18, decision D67), `kotlin/utility-app-update-ui` only: Compose Multiplatform, coroutines, the Android SDK and `androidx.core`, and the one helper that opens connections: the update manifest, its copy on GitHub's CDN after a press of the button (D73; GitHub's API is no longer asked), and a download the person asked for.
  - A new dependency needs the owner's approval, and none of these exceptions applies to anything else.
- **Generic only.** A utility belongs here when it is reused across apps and knows nothing about any one of them. Application-specific logic or helpers stay in that app's repository.
- **Drop-in.** Each utility is self-contained: once an app has `ks-utility` as a dependency, a utility is used by importing it. No utility needs setup or configuration of its own.
- **No third-party dependencies.** A utility uses only its language's standard library. The Kotlin part is plain Kotlin/JVM with no Android SDK, so Android, TV and desktop apps can all use it.
- **No app knowledge.** No app package names, resources, screens, storage schemas or feature flags. Anything a utility needs from the app comes in as a parameter.
- **Build, test, then the owner's approval.** Every change is built and tested (Rust, TypeScript, Kotlin and the language check) on a `feat/*` or `fix/*` branch, then merged into `main` by pull request (D53: one branch, no `dev`). A tag is a production release: it is made only with the owner's explicit approval, on a commit of `main`. Never tag while a test fails. A new helper or behaviour change raises MINOR, a fix raises PATCH, and a pushed tag is never moved. The apps call the shared workflows at the branch `release`, which moves only with a tag, by `scripts/cut-release.mjs`. A change to a shared workflow is first tried in one app's DEV build, on a pilot branch that calls it at its commit (`specs/release-workflow.md`, "Which version an app calls").
- **Production secrets** are read only by a job in the environment `production`, and only in a production run. A new one goes into `shared/release-secrets.json` and the table in `specs/release-workflow.md`, "Secrets". See the suite's [release cycle](https://github.com/kumasumit/ks-suite/blob/main/specs/release-cycle.md).
- **Tag when needed** (owner, 2026-12-14: the once-a-day limit is removed). Changes collect on `main`; a tag releases them, after the owner approves it. Every tag starts a move in every app, so collect related changes into one tag where it costs no waiting, and avoid tagging while an app's release is running. See `specs/usage.md`, "Versioning".
- **Pinned by version tag.** Every app releases on a `ks-utility` version tag (a DEV build may pin any commit of `main`); a pushed tag is never moved or deleted (see "How apps depend on it"). A change here reaches an app only when that app moves its pin, so apps still build and ship alone.
- **No breaking changes in place.** Apps move their pins at different times: add a new function instead of changing the meaning or signature of one that is in use.
- **No network, no analytics.** Except for the playback engine and the updater's screens above, a utility never opens a connection or reports anything by itself, so it is safe for `ks-vault` and `ks-expense-manager`. The development tools in `typescript/tools/` are not shipped in any app; the translation editor among them listens on `127.0.0.1` only, behind a random token, and connects nowhere.
- **Tested here.** Each utility has unit tests in this repository, in the same commit.
- Before adding a utility, check that at least two apps need it, or that it is plainly generic. If it is only useful to one app, put it in that app.

## How apps depend on it
- Kotlin apps: git submodule at `ks-utility/` plus `includeBuild("ks-utility/kotlin")`. `ks-download-manager`: git dependencies in `package.json` and `src-tauri/Cargo.toml`. Details: `specs/usage.md`.
- Changing this is a cross-repo change: update the suite's `specs/cross-repo.md` and each app's `CLAUDE.md`.

## Commands
```bash
cargo test --manifest-path rust/Cargo.toml     # Rust
npm test                                       # TypeScript (Node's built-in test runner)
npm run check:lang                             # language files: shared catalogue and term list
(cd kotlin/playback-engine && ./gradlew apiCheck desktopTest assemble)  # the playback engine
(cd kotlin/archive-engine && ./gradlew apiCheck test assemble)          # the archive engine
(cd kotlin/file-engine && ./gradlew apiCheck test assemble)             # the file engine (PDF renders for real on macOS/Windows)
(cd kotlin/media-core && ./gradlew apiCheck test assemble)              # the clean-room media core (probe; stdlib only)
(cd kotlin/utility-crypto && ./gradlew checkKotlinAbi test assemble)    # the encryption parts and their frozen samples
(cd kotlin/file-engine-android && ./gradlew assemble lint)              # its Android PDF renderer (needs the Android SDK)
(cd kotlin/utility-applock-android && ./gradlew assemble lint testDebugUnitTest assembleAndroidTest)  # the Android app lock (needs the Android SDK)
./gradlew -p ks-utility/kotlin test            # Kotlin, from a Kotlin app that has this repo as a submodule
```

## Working efficiently (keep token use low)
- Search in a targeted way by default (`grep`, `find`, reading only the lines located); use graphify only where it is proven to save tokens (the `graphify` section at the end of this file). [graphify](https://github.com/Graphify-Labs/graphify) is a development tool only; it is never a dependency of the code and is never bundled or shipped.
- One-time setup on a new machine (owner): `uv tool install graphifyy` (the package name has two y's), then `/graphify .` in Claude Code. The setup in `.claude/` is committed; `graphify-out/` is generated and git-ignored.
- Read only the specs the task needs, and do not re-read a file that has not changed in this session.
- Never read generated files: `build/`, `.gradle/`, `target/`, `node_modules/`, `graphify-out/graph.json`.
- Keep command output short (show only failures), and keep summaries brief.

## graphify

This project has a knowledge graph at graphify-out/ with god nodes, community structure, and cross-file relationships.

Rules:
- When graphify-out/graph.json exists, run `graphify query "<question>"` before your first grep, search or source-file read for a codebase question, and put this rule in every subagent prompt that explores code. Read raw files only for lines the graph or an earlier read already located. Use `graphify path "<A>" "<B>"` for relationships and `graphify explain "<concept>"` for focused concepts. When the answer is under a Markdown heading, `graphify section "<heading>"` prints that section's text, so the .md need not be opened. These return a scoped subgraph, usually much smaller than GRAPH_REPORT
- If graphify-out/wiki/index.md exists, use it for broad navigation instead of raw source browsing.
- Read graphify-out/GRAPH_REPORT.md only for broad architecture review or when query/path/explain do not surface enough context.
- After modifying code, run `graphify update .` to keep the graph current (AST-only, no API cost).
- `graphify-out/` is generated and git-ignored: never commit it.
