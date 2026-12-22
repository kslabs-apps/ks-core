---
type: Reference
title: Self-hosted release runners (D78)
description: How the D78 2-track hybrid runner toggle routes Kotlin release macOS and Windows jobs to tag-only self-hosted runners or hosted GitHub runners.
tags: [release, ci, runners, self-hosted, d78]
---

# Self-hosted release runners (D78)

KS-Suite Kotlin releases use a 2-track hybrid runner toggle controlled by the GitHub repository or organisation variable `KS_RELEASE_RUNNERS` (see [Shared release workflow](release-workflow.md)).

## How the toggle works

In `.github/workflows/kotlin-app-release.yml`, the `mac` and `windows` jobs switch runners based on `vars.KS_RELEASE_RUNNERS`:

| Job | When `vars.KS_RELEASE_RUNNERS == 'self-hosted'` | Default (unset or any other value) |
|---|---|---|
| `mac` | `["self-hosted", "macOS", "ARM64"]` | `inputs.mac-runner \|\| 'macos-15'` |
| `windows` | `["self-hosted", "Windows", "X64"]` | `inputs.windows-runner \|\| 'windows-2025'` |

- **`mac-runner`** input (string, default `"macos-15"`): fallback hosted or custom single-label runner for macOS (Apple silicon).
- **`windows-runner`** input (string, default `"windows-2025"`): fallback hosted or custom single-label runner for Windows (x64).

To fall back to GitHub-hosted runners immediately with zero code changes, unset `KS_RELEASE_RUNNERS` (or set it to anything other than `self-hosted`).

## Security rule: tag-only / non-PR execution

Both `mac` and `windows` jobs in `kotlin-app-release.yml` carry an explicit event guard in their `if:` condition:

```yaml
github.event_name != 'pull_request' && github.event_name != 'pull_request_target'
```

Never register a self-hosted runner on a public repository's PR path, and keep self-hosted runners restricted to trusted non-PR runs (release tags and owner-triggered dispatches).

## Runner setup requirements

- **macOS (`["self-hosted", "macOS", "ARM64"]`):**
  - Apple silicon (ARM64) Mac.
  - Xcode Command Line Tools installed.
  - `actions/setup-java` (Temurin JDK 17) and `actions/setup-node` (Node 24) compatible environment.
- **Windows (`["self-hosted", "Windows", "X64"]`):**
  - Windows x64 machine.
  - Temurin JDK 17 / WiX / `jpackage` support (matching `windows-2025`).
  - Clean workspace permissions so `verify start` can install, launch, and uninstall the MSI cleanly without colliding with an owner-installed production app.

## Other reusable release workflows

Inspected as part of D78:

- `.github/workflows/tauri-app-release-approve.yml`: Ubuntu-only (`runs-on: ubuntu-24.04`). No macOS or Windows jobs.
- `.github/workflows/tauri-app-release-check.yml`: Ubuntu-only (`runs-on: ubuntu-24.04`). No macOS or Windows jobs.
- `.github/workflows/tauri-app-release-publish.yml`: Runs `verify-mac` and `verify-windows` only when an app does not pass `verified` from its own build jobs. Both jobs are wired to `vars.KS_RELEASE_RUNNERS`, `inputs.mac-runner` / `inputs.windows-runner`, and the same non-PR `if:` guard as `kotlin-app-release.yml`.
