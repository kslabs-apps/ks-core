# KS Utility (`ks-core` / `ks-utility`)

Shared generic utilities for every KS-Suite app (Kotlin/JVM, Rust, TypeScript, shared `lang/`, and reusable GitHub Actions workflows). Not an app; application-specific logic never goes here.
Read `specs/index.md` first, then open only the spec page you need.

## Where Things Are

- `kotlin/` — plain Kotlin/JVM modules (`utility-app-update`, `utility-lang`, `utility-theme`, `utility-selftest`, `utility-json`, `com.ks:utility` wrapper, `utility-sync`) plus standalone builds: `playback-engine/`, `archive-engine/`, `file-engine/`, `file-engine-android/`, `media-core/`, `utility-applock-android/`, `utility-app-update-ui/`.
- `rust/` — zero-dep crate `ks-utility` (feature `ks-selftest` for DEV self-test; `ed25519-dalek` behind `signed-update`). Separate crate `rust/ks-sync/` for J-PAKE/TLS sync (D73).
- `typescript/` — exported via root `package.json`; dev tools in `typescript/tools/` (`suite-check.mjs`, `lang.mjs`, `run-selftest.mjs`).
- `lang/` — shared EN/HI catalogue (`lang/common/`) and Hindi term list (`lang/hindi-terms.json`).
- `specs/` — OKF v0.2 specs, `rules.md`, `progress.md`, `issues.md` (`KU`), `log.md`, and `archive/`.

## Commands

Wrap heavy Gradle/Rust builds with `../scripts/quiet-build.sh` (16 GB RAM build lock):

- Rust: `cargo test --manifest-path rust/Cargo.toml`
- TypeScript: `npm test`
- Language check: `npm run check:lang`
- Playback engine: `(cd kotlin/playback-engine && ./gradlew apiCheck desktopTest assemble)`
- Archive engine: `(cd kotlin/archive-engine && ./gradlew apiCheck test assemble)`
- File engine: `(cd kotlin/file-engine && ./gradlew apiCheck test assemble)`
- Media core: `(cd kotlin/media-core && ./gradlew apiCheck test assemble)`
- Android file engine: `(cd kotlin/file-engine-android && ./gradlew assemble lint)`
- Android app lock: `(cd kotlin/utility-applock-android && ./gradlew assemble lint testDebugUnitTest assembleAndroidTest)`
- Kotlin from a host app: `./gradlew -p ks-utility/kotlin test`

## Rules Broken Most Often

Full policy lives in [`specs/rules.md`](specs/rules.md). Top 5:

1. **Author & zero AI attribution (D60):** Commit with the git name that is already set, with no Co-authored-by or AI attribution lines.
2. **Generic, drop-in, no breaking changes in place:** No app package names, screens, storage schemas, or feature flags. Add new functions rather than changing signatures of functions already in use.
3. **Standard-library only (named exceptions only):** No new third-party dependency without owner approval. No network or analytics except the approved playback engine and updater exceptions (`specs/dependencies.md`).
4. **Clean-room media code (`kotlin/media-core`):** Write only from free public specifications recorded in `SOURCES.md`; never open FFmpeg, libav, libVLC, or Media3 extractor source.
5. **Tags & release branch:** Merge to `main` by PR (D53: no `dev`). Never tag while tests fail, never move a pushed tag, and only cut tags with explicit owner approval (`scripts/cut-release.mjs` moves `release`).
6. **Testing & round limit (D80):** Every bug found in real use or testing gets a small, fast test that shows it, then the fix. The test stays in the suite for good. If it can't be automated, add a short check to the device round. A test round, and the whole suite, takes 20 minutes at most.

Never read generated files: `build/`, `.gradle/`, `target/`, `node_modules/`, `graphify-out/graph.json`.
