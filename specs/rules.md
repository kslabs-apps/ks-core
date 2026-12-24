---
type: Policy
title: Rules
description: What may go into KS Utility and the rules every utility must keep.
tags: [rules, scope, policy]
---

# Rules (non-negotiable)

Moved from `CLAUDE.md` (Spec 10 Part A) so every rule lives in one place without duplicating text in every prompt.

- **Named exceptions to the standard-library-only rule** ([Dependencies](dependencies.md)):
  - **The playback engine** (the owner, 2026-11-29), `kotlin/playback-engine` only: may use Media3, Compose Multiplatform, coroutines, JNA, FFmpeg, libVLC and the Android SDK, open the connections playback needs, and download pinned, hash-checked sources while building (`ffmpeg/` keeps its LGPL notices).
  - **The shared player screen** (`kotlin/playback-ui`, 2026-11-30) and **Ed25519 verification in Rust** (`ed25519-dalek` behind `signed-update`, 2026-12-04).
  - **The archive engine** (owner-approved plan, 2026-12-13), `kotlin/archive-engine` only: plain Kotlin/JVM (`kotlinx-coroutines-core`, `org.apache.commons:commons-compress`, `org.tukaani:xz`; [licences](archive-licences.md)). Stays free of screens, app storage, network access, analytics, and anything only one app needs; an app that does not include it builds as before.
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

## Specs bundle conventions
- All specs live in `specs/` in the repository root as an OKF v0.2 bundle. Start at `specs/index.md`.
- One topic per file. Every file except `index.md` starts with YAML frontmatter: `type` (required: `Specification`, `Policy`, `Plan`, `Playbook`, `Log` or `Reference`), `title`, `description`, `tags`.
- When a spec is added: list it in `specs/index.md`. When added or changed: add a line under today's date (`# YYYY-MM-DD`, newest first) in `specs/log.md`.
- Link between specs with relative markdown links (`[Dependencies](dependencies.md)`).

## How apps depend on it
- Kotlin apps: git submodule at `ks-utility/` plus `includeBuild("ks-utility/kotlin")`. `ks-download-manager`: git dependencies in `package.json` and `src-tauri/Cargo.toml`. Details: [usage.md](usage.md).
- Changing this is a cross-repo change: update the suite's `specs/cross-repo.md` and each app's `CLAUDE.md`/`AGENTS.md`.
- This is not an app: no release workflow and no signing. Releases are version tags (`vMAJOR.MINOR.PATCH`); the `0.0.0` in `package.json` and `rust/Cargo.toml` is a placeholder.

## Working efficiently
- Search in a targeted way (`grep`, `find`, reading only located lines).
- Read only the specs the task needs, and do not re-read unchanged files in the same session.
- Never read generated files: `build/`, `.gradle/`, `target/`, `node_modules/`, `graphify-out/graph.json`.
- Keep command output short (show only failures), and keep summaries brief.
