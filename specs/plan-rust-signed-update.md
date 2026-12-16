---
type: Plan
title: Rust signed updates
description: port the Kotlin signed, in-place Mac update to ks-utility's Rust part and sign SHA256SUMS in the Tauri release workflow, so KS Download Manager and KS Forge update in place like the Kotlin apps.
tags: [app-update, signing, rust, tauri, plan]
---

# Rust signed updates

**Status:** Approved by the owner, 2026-12-04. Implemented on `dev`, untagged (2026-12-04). The dependency is already approved ([Dependencies](dependencies.md), "Ed25519 verification for signed updates"). Built on ks-utility's `dev`, untagged, and tried first in KS Download Manager's DEV build, then KS Forge's.

## Why
Kotlin Mac apps check the suite's Ed25519 signature on `SHA256SUMS` and replace themselves in place ([signed updates](app-update.md#signed-updates)). The Tauri apps still give the disk image to macOS, which brings up Gatekeeper's prompt. On 2026-12-04 that prompt's **Move to Trash** deleted an app. Same design, same keys, same files: no `tauri-plugin-updater`, no second key or format.

## Scope
1. **Rust `app_update::signature`** (feature `signed-update`), the counterpart of `UpdateSignature.kt`:
   - `SUMS_NAME`, `SIGNATURE_NAME`; `enum Check { Valid, Invalid }`. Rust has no `Unavailable` case, since the crate is always compiled in.
   - `check(sums: &[u8], signature: &str, public_keys: &[&str]) -> Check`: base64 (own decoder, which accepts only standard padded base64 with surrounding whitespace trimmed), the 44-byte SPKI with its fixed 12-byte header checked, `verify_strict`. A signature by any key passes.
   - `checksum(sums, name) -> Option<String>`: same rules as Kotlin (`sha256sum` lines, `\r` trimmed, two different digests for one name give `None`).
   - `SUITE_PUBLIC_KEYS`: the same two keys as `DesktopInstaller.SUITE_PUBLIC_KEYS`, and a test that the Rust and Kotlin lists are equal.
2. **Rust `app_update::install::install`** (feature `signed-update`), the counterpart of `DesktopInstaller.install` and `MacInstall.kt`:
   - `Trust { public_keys, bundle_id, current_version }`, with `Trust::suite(bundle_id, current_version)`.
   - The result is `Installation::Installing` or `Installation::Handed { how: Opened, why: Why }`, or an error `Refused(Refusal::{Signature, Checksum, WrongApp, NotNewer})`. `Why` has the same cases as Kotlin, minus `CannotCheck`.
   - **Running bundle** from `std::env::current_exe()`: `…/X.app/Contents/MacOS/<bin>` gives `X.app`. Anything else is `NotPackaged`. A path under `/AppTranslocation/` is `Translocated`, one under `/Volumes/` is `DiskImage`, and an app or parent folder that cannot be written is `NotWritable`. The DEV version (`is_dev_build`) gives `DevBuild`, Windows gives `NotMac`, and no `.sig` gives `NotSigned`.
   - **In place:** `hdiutil attach -nobrowse -readonly -mountrandom`, read `CFBundleIdentifier` and `CFBundleShortVersionString` with `PlistBuddy`, copy the new app beside the old one with `ditto`, then `xattr -dr com.apple.quarantine`. A detached script waits for the app's PID to exit, moves the old app aside, moves the new one in and opens it. If either move fails, it puts the old one back and opens it. It deletes the old copy once the new one has opened, and it detaches the image every time.
   - The Tauri app quits after its own clean-up when it gets `Installing`, as it does for `Opened::Mac` today. `open` stays as it is for the handed cases.
   - The command lines and the script are built by pure functions, tested without running them, as `plan` is today.
3. **TypeScript store** (`appUpdate.ts`): `install()` can resolve to `"installing"` or `"refused"`. `openedNote` maps them to `common.appUpdate.installing` and `common.appUpdate.refused`. The TypeScript catalogue gets those keys and the Gatekeeper tip (Done, then Open Anyway) on every Mac message, in English and Hindi, matching Kotlin (`43fd786`, `0ae75e9`).
4. **Tauri release workflow** (`tauri-app-release-publish.yml`): sign the verified `SHA256SUMS` with `update-sign.mjs` and attach `SHA256SUMS.sig`, with the same rules as `kotlin-app-release.yml` ([update signature](release-workflow.md#update-signature)). That means it signs after the approval only, holds no token in the step that holds the key, publishes unsigned with a warning when the secret is missing, stops on a key that is not the suite's, tries the key in a production rehearsal, and never signs in a DEV build. `update-public-keys` is the same input.
5. **Specs:** in [App updates](app-update.md), "Signed updates", change "Kotlin only; Rust … needs an approved Ed25519 dependency" to the Rust API above. Document the workflow change in [release workflow](release-workflow.md), and update [utilities](utilities.md), `log.md` and `issues.md` if anything is found on the way.

## Tests (all `cargo test --features signed-update`, plus the default build)
- Signature: one valid case per key. Invalid: one changed byte in the sums or the signature, a wrong key, a bad SPKI header, a 43- or 45-byte key, bad base64, and an empty signature. The fixtures are throwaway keys made by `update-sign.mjs keygen`. Also a fixed vector signed by Node, so Node's signing and the Rust check agree.
- Checksum: the same cases as `UpdateSignature` tests.
- Install decisions: every `Why` and `Refusal` from fake paths and plist values, the script text, and the quit order. The macOS-only integration test mounts a built disk image of a dummy `.app`, swaps it and reopens it (on the macOS runner, like `SignedUpdateTest`).
- Dependency guard: the `cargo tree` test from [Dependencies](dependencies.md).
- Workflow: the publishing script's tests, with throwaway keys and with the secret missing, as for Kotlin.

## Order and lanes
1. The owner approves this plan.
2. ks-utility builds it on `dev`, untagged, with all tests green.
3. Download Manager pins that `dev` commit, with callers at `@dev`, turns on `signed-update` and calls `install`. The owner sets `KS_UPDATE_KEY` in its `production` environment (from `ks-suite-private/scripts/make-update-keys.sh`). DEV build, then the owner's hand test. Download Manager's build also adds the theme choice ([plan-theme.md](plan-theme.md)); one pin covers both.
4. The same for Forge.
5. The owner approves ks-utility's release pull request, ks-utility is tagged, and each app moves to the tag and `@main` and releases.

This is updater, install, security and release-workflow code, so it **always takes the full lane**, never the fast lane. The first in-place update comes in the release after the one that ships this code. Windows keeps its installer.

## Not in scope
Windows in-place install, signing anywhere but CI, and protection against a takeover of the owner's GitHub account (as for Kotlin).
