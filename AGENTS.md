# ks-core (`ks-utility`)

Shared, generic utility library for all KS-Suite apps. Application-specific logic never goes here.

## Layout
- `kotlin/`: plain Kotlin/JVM modules (`utility-app-update`, `utility-lang`, `utility-theme`, dev-only `utility-selftest`, internal `utility-json`) + `com.ks:utility` (`com.ks.utility`, `api/` ABI checks).
- `kotlin/playback-engine/`: `com.ks:playback-engine` (`com.ks.utility.playbackengine`; Media3/CMP/FFmpeg/libVLC, `specs/playback-module.md`).
- `kotlin/archive-engine/`: `com.ks:archive-engine` (`com.ks.utility.archive`; ZIP/7z/TAR/gz/bz2/xz, `specs/archive-engine.md`).
- `kotlin/media-core/`: `com.ks:media-core` (`com.ks.utility.media`; clean-room probe, stdlib only, `specs/plan-media-engine.md`).
- `kotlin/utility-applock-android/`: `com.ks:utility-applock-android` (`com.ks.utility.applock`; Android PIN/pattern/biometric lock, `specs/applock-android.md`).
- `kotlin/utility-app-update-ui/`: `com.ks:utility-app-update-ui` (`com.ks.utility.appupdate.ui`; CMP updater UI & installers, `specs/app-update.md`).
- `kotlin/utility-sync/`: `com.ks:utility-sync` (`com.ks.utility.sync`) + `rust/ks-sync/` (J-PAKE, Ed25519 TLS 1.3, JNI).
- `rust/`: `ks-utility` crate (zero deps; `ks-selftest` DEV-only, `signed-update` uses `ed25519-dalek`).
- `typescript/`: exported via root `package.json`; tools in `typescript/tools/` (`lang.mjs`, `run-selftest.mjs`, `suite-check.mjs`).
- `lang/`: shared EN/HI catalogue (`lang/common/`) + `lang/hindi-terms.json` (`specs/hindi-style.md`).

## Rules (non-negotiable)
- **Generic & drop-in:** zero app package names, resources, screens, storage schemas, or feature flags.
- **Stdlib-only by default** (`specs/dependencies.md`). Named exceptions: `playback-engine`, `playback-ui`, `signed-update` (`ed25519-dalek`), `archive-engine`, `utility-applock-android`, `utility-app-update-ui`. New deps require owner approval.
- **No network, no analytics** (except `playback-engine` and `utility-app-update-ui`).
- **No breaking changes in place:** add new functions; apps pin version tags (`vMAJOR.MINOR.PATCH`). Never move/delete a pushed tag.
- **Tests in same commit** for every new utility (Rust, TS, Kotlin, lang check).
- **Branches & releases:** PR → `main` (D53). Tags require owner approval on green `main`; `release` branch moves via `scripts/cut-release.mjs`.
- **Production secrets:** only in `production` env jobs (`shared/release-secrets.json`).
- **Specs:** OKF v0.2 in `specs/` only (`specs/index.md`, `specs/log.md` `# YYYY-MM-DD`).

## Commands (wrap heavy builds with `../scripts/quiet-build.sh`)
```bash
cargo test --manifest-path rust/Cargo.toml
npm test && npm run check:lang
(cd kotlin/playback-engine && ./gradlew apiCheck desktopTest assemble)
(cd kotlin/archive-engine && ./gradlew apiCheck test assemble)
(cd kotlin/media-core && ./gradlew apiCheck test assemble)
(cd kotlin/utility-applock-android && ./gradlew assemble lint testDebugUnitTest)
./gradlew -p ks-utility/kotlin test   # from a consumer app
```
Use `graphify query` when `graphify-out/graph.json` exists; never read `build/`, `.gradle/`, `target/`, `node_modules/`, `graphify-out/graph.json`.
