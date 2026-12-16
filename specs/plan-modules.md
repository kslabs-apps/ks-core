---
type: Plan
title: One module per helper
description: "Approved plan, implemented for v0.22.0: split ks-utility's Kotlin helpers into one module each, add per-helper exports in TypeScript, so apps take only what they use."
tags: [plan, modules, layout, size]
---

# One module per helper

**Status:** approved by the owner, 2026-11-29 (gate 1). Implemented on `dev` on 2026-11-30, for `v0.22.0`: the owner moved it into that release ("add these two in the same release"), which replaces the [Timing](#timing) below. Not yet tried in an app's DEV build. Made by Claude Opus 5.5 · medium effort, 2026-11-29, in the KS-Suite orchestrator session.

Goal: each helper is its own module (or export); an app declares only what it uses, and a heavy helper can never reach an app that does not ask for it.

## Today

| Helper | Kotlin | Rust | TypeScript | Used by |
|---|---|---|---|---|
| Updater | `com.ks.utility.appupdate`, inside `com.ks:utility` (`kotlin/`) | `app_update` | `appUpdate.ts` | every app (suite rule) |
| Languages | `com.ks.utility.lang`, inside `com.ks:utility`; uses the updater's `internal` JSON reader (`com.ks.utility.appupdate.Json`) | — (`message` sends codes the interface translates) | `lang` | every app (suite rule) |
| Formatting | — | — | `format.ts` | some |
| Download and file helpers | — | `atomic`, `backoff`, `content_disposition`, `content_range`, `file_name`, `http_date`, `media_type`, `message`, `ranges`, `sha256`, `token_bucket` | — | the Tauri apps (Download Manager, Forge) |
| Playback engine | `com.ks:playback-engine`, its own build, `kotlin/playback-engine` | — | — | JaiPlayer, Streamflix |

[Dependencies](dependencies.md): every helper uses only the standard library, except the playback engine.

## What it saves, honestly

- **Nearly nothing today.** Every app must ship the updater and languages; they have no libraries; R8 (Android), the Rust compiler and JavaScript bundlers already drop code an app does not call. The only heavy helper, the playback engine, is already separate.
- **The gain is for later:** a future helper that needs more (a larger standard-library area, or an approved exception like the engine) stays out of apps that don't use it, and an app's build compiles and tests only what it takes.

## Decisions

| # | Decision |
|---|---|
| M1 | **Kotlin, standard-library helpers:** `kotlin/` becomes a multi-module build with one module per helper, all in group `com.ks` with a `utility-` prefix so they can't clash with an app's own module names: `utility-app-update` (`com.ks:utility-app-update`) and `utility-lang` (`com.ks:utility-lang`). Future helpers get their own module the same way. |
| M2 | **Shared internals module:** the JSON reader that `lang` uses from the updater moves to `utility-json` (`com.ks:utility-json`, package `com.ks.utility.json`). Both helpers depend on it. Its API is marked with an opt-in annotation (`@KsUtilityInternal`), so apps don't use it by accident. Neither helper depends on the other. |
| M3 | **Wrapper kept:** `com.ks:utility` stays, as an empty module that exposes `utility-app-update` and `utility-lang` (`api(...)`). Every app keeps building unchanged: same `includeBuild("ks-utility/kotlin")`, same dependency line. |
| M4 | **Heavy helpers are separate builds,** like `kotlin/playback-engine`: their own `settings.gradle.kts`, included by an app only when it uses them (`includeBuild("ks-utility/kotlin/playback-engine")`). An app that doesn't include it never configures Android, Compose or native build plugins, so its build stays fast and its plugin versions are not constrained. The engine keeps its coordinates, `com.ks:playback-engine`: no rename. |
| M5 | **TypeScript:** subpath exports per helper (`ks-utility/app-update`, `ks-utility/lang`, `ks-utility/format`), `"sideEffects": false`, and the root `.` export kept. |
| M6 | **Rust: no change.** Its 12 modules already split it, the crate has no dependencies, and code an app doesn't call isn't compiled in. Cargo features are added only if a helper ever needs a dependency (which [Dependencies](dependencies.md) currently forbids). |
| M7 | **No module depends on an app,** and a helper module depends on another only through declared build dependencies (today only `utility-json`). |

## Layout after the change

```text
ks-utility/
  kotlin/
    settings.gradle.kts      includes :utility-json, :utility-app-update, :utility-lang, :utility
    utility-json/            com.ks:utility-json (internal, opt-in)
    utility-app-update/      com.ks:utility-app-update
    utility-lang/            com.ks:utility-lang
    utility/                 com.ks:utility (wrapper: api utility-app-update, utility-lang)
    playback-engine/         separate build: com.ks:playback-engine (+ internal ffmpeg, sample-host)
  rust/                      unchanged (12 modules)
  typescript/src/            one folder or file per helper, exported by subpath
  lang/                      the shared en/hi catalogue, unchanged
  package.json               subpath exports added
```

## Rules

- One module (Kotlin) or subpath (TypeScript) per helper; new helpers start that way.
- Standard-library helpers live in `kotlin/` as modules; a helper with an approved dependency gets its own build next to it, never a module of `kotlin/`.
- Each module has its own tests and a binary-compatibility check (Kotlin's validator), so an accidental API change fails CI.
- CI path filters: a change builds and tests only the modules and builds it touches, plus the wrapper.
- `ks-suite-check` checks that an app depends only on published ks-utility modules (wrapper, named modules, or separate builds), that the updater and languages are present, and that no app depends on another app.

## Versions

One ks-utility tag for all modules, as today. This change is a **MINOR** (new modules and exports, nothing removed): the wrapper and the root TypeScript export keep every current app building, and the API is unchanged.

## Migration

1. Inside ks-utility on `dev`: move `appupdate` and `lang` sources into their modules with `git mv` (history kept). Move the JSON reader to `utility-json` and make it public behind `@KsUtilityInternal`, in a commit of its own. Then add the wrapper, the subpath exports, the API checks and the path filters. Package names stay `com.ks.utility.appupdate` and `com.ks.utility.lang`, so app code changes nothing.
2. Try it: one app in the active group pins the `dev` commit in a DEV build, unchanged, to prove the wrapper works.
3. After the owner approves ks-utility's release pull request: tag, and the bump moves every app as usual.
4. Apps switch from the wrapper to named modules only when they are next worked on; nothing forces it. The wrapper is removed only by a later decision, once no app uses it.

**Rollback:** until the tag, nothing in any app changes; after it, the wrapper means no app has to change back.

## Timing

After the playback-engine switch and Streamflix phase 1's release, in a later ks-utility release. It must not delay either.

## Costs and risks

| Cost or risk | Mitigation |
|---|---|
| A layout change inside ks-utility | `git mv` keeps history; packages and API unchanged |
| An app breaks on the new layout | The wrapper keeps the old coordinates; a DEV build proves it before the tag |
| Little size saving now | Stated plainly above; the rule protects future size |
| More build files to look after | Three small modules and a wrapper; new helpers follow the same template |

## For the owner to approve

The decisions M1 to M7, the rules, and the timing.

## Base and optional exports (AST-038, 2026-12-14)

The rule of this plan, checked on Gradle's resolved graphs (REV-20261214-05, AST-038):
- **Base:** `com.ks:utility` is the standard-library helpers only (`utility-app-update`, `utility-lang`, `utility-theme`, and `utility-json` through them) and stays compatible. An engine (archive, file, PDF, media, playback, UI) is never added to it; each stays a separate build an app includes only when it uses it (M4).
- **Direct coordinates:** an app may depend on one helper alone (`com.ks:utility-lang`, ...) and gets only what that helper needs.
- **Checked:** `kotlin/utility`'s `checkResolvedGraphs` (part of `check`, so of `./gradlew -p kotlin build` in CI and pre-push) resolves the JVM runtime graph of the base and of a consumer of each helper and fails on anything outside its allow-list; the graphs are written to `kotlin/utility/build/reports/resolved-graphs/`. Today: base 6 components (the four helper modules, `kotlin-stdlib`, `annotations`), lang-only 4, app-update-only 4, theme-only 3. The source set `baseOnlyFixture` is Java code calling each base helper, compiled against exactly the API an app sees through `com.ks:utility`. ks-suite-check's capability rule (AST-045, `KU-052`) reads the build files; this check reads what Gradle actually resolves.
- **Rust and TypeScript:** unchanged and already guarded: `rust/Cargo.toml` keeps `default = []` (`rust/tests/dependencies.rs` fails if the default build gains any dependency or `signed-update` gains a crate), and every TypeScript helper has its own subpath in `package.json` (`typescript/test/exports.test.ts`).

## As built

- The root project is named `ks-utility-kotlin`, so it does not clash with the `:utility` module's coordinates.
- The API check is the one built into Kotlin's Gradle plugin (`abiValidation`; `checkKotlinAbi`, `updateKotlinAbi`, files in each module's `api/`), so apps load no further plugin.
- `.github/workflows/ci.yml` tests what a change touches (`.github/ci-changes.sh`, whose rules are `typescript/tools/ci-changes.mjs`). The dependencies between modules are read from their build files by `typescript/tools/module-graph.mjs`, by edge kind: production (`implementation`/`api` of `project(":x")` or `com.ks:x`, or an `includeBuild` nobody uses otherwise), test (a test configuration or source set, and everything in a `sample-host` folder) and build-tool (`classpath`, an `includeBuild` inside `pluginManagement`). A change runs its own tests and those of every module that needs it by any kind; the standalone builds (playback-engine, playback-ui, media-core, archive-engine, file-engine, file-engine-android) run their own workflows, whose path filters a test keeps equal to the resolved graph (`typescript/test/ciChanges.test.ts`). Documents and scripts run nothing; a path nobody named runs everything (AST-044, `KU-051`).

## Version history

- 2026-11-29, Claude Opus 5.5 · medium: first draft.
- 2026-11-29, Claude Opus 5.5 · medium: corrected from ks-utility's check: Rust's real modules, the `lang` → updater JSON dependency (now `utility-json`), `com.ks` coordinates with a `utility-` prefix, and the engine keeping `com.ks:playback-engine`.
- 2026-11-29: approved by the owner ("Approve all three", relayed by the KS-Suite orchestrator session); status recorded in the ks-utility session.
- 2026-11-30: implemented in the ks-utility session; timing changed by the owner.
- 2026-12-14, Claude Opus 5.5 · high: "Base and optional exports" (AST-038): resolved-graph check and base-only fixture in `kotlin/utility`.
