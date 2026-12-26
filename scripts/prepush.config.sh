# ks-utility's own settings for scripts/prepush.sh: what ci.yml runs, for what a round touched.
# The standalone engine builds (own gradlew, outside kotlin/settings.gradle.kts) run as their
# workflows do (file-engine.yml, archive-engine.yml, media-core.yml, utility-crypto.yml); file-engine includes archive-engine.
KOTLIN_PATHS='^kotlin/(playback-ui|playback-engine)/|^kotlin/(utility(-[a-z]+)*|file-engine|file-engine-android|archive-engine|media-core)/|^kotlin/(settings|build)|^kotlin/gradle/|^lang/'
KOTLIN_CMDS=(
  "kotlin/playback-engine/gradlew -p kotlin -q --console=plain build checkKotlinAbi"
  "cd kotlin/playback-ui && ../playback-engine/gradlew -q --console=plain apiCheck check desktopTest assemble"
  "cd kotlin/utility-app-update-ui && ../playback-engine/gradlew -q --console=plain apiCheck check desktopTest assemble"
  "cd kotlin/file-engine && ./gradlew -q --console=plain apiCheck test assemble"
  "cd kotlin/file-engine-android && ./gradlew -q --console=plain assemble lint"
  "cd kotlin/utility-applock-android && ./gradlew -q --console=plain assemble lint testDebugUnitTest assembleAndroidTest"
  "cd kotlin/archive-engine && ./gradlew -q --console=plain apiCheck test assemble"
  "cd kotlin/utility-crypto && ./gradlew -q --console=plain checkKotlinAbi test assemble"
  "cd kotlin/media-core && ./gradlew -q --console=plain apiCheck test assemble"
)
TAURI_PATHS='^(rust/|kotlin/media-core/src/test/resources/)'
TAURI_CMDS=(
  "cargo test --manifest-path rust/Cargo.toml"
  "cargo test --manifest-path rust/Cargo.toml --features signed-update"
  "cargo clippy --manifest-path rust/Cargo.toml --features signed-update --all-targets -- -D warnings"
  "cargo test --manifest-path rust/Cargo.toml --features media"
  "cargo clippy --manifest-path rust/Cargo.toml --features media --all-targets -- -D warnings"
)
TS_PATHS='^(typescript/|lang/|package\.json$|\.github/|specs/hindi-style\.md$|tools/media-fixtures/|kotlin/media-core/src/test/resources/fixtures/)'
TS_CMDS=("npm test" "npm run check:lang" "npm run test:media-fixtures")
