---
type: Specification
title: Self-test helpers
description: The suite's built-in self-test contract (variables, the one result line, required steps, exit codes) and the shared helpers here that carry it, the Node runner and the Rust feature `ks-selftest`.
tags: [testing, self-test, ci, rust, node]
---

# Self-test helpers

Every KS-Suite app can test itself: a DEV build started in self-test mode drives its own real UI and files against a temporary sandbox, then reports one result line. This page is the contract between the app and the runner, and the helpers in this repository that keep it the same in every app. It follows the owner-approved suite decision D61 (sections 1, 3 and 4). The flows, the fixtures and `selftest-required.json` stay in each app; nothing here knows any one app.

The parts: the runner `typescript/tools/run-selftest.mjs` (Node, standard library only), the Rust feature `ks-selftest` (`rust/src/selftest/`, standard library only), the shared test cases `shared/selftest/result-lines.tsv`, and the Kotlin helper `utility-selftest` (written and described separately; it follows the same contract).

## The contract

**Variables.** The runner sets them; the app reads them only in a DEV build.

| Variable | Meaning |
|---|---|
| `KS_SELFTEST=1` | self-test mode (an app may also read an older alias for a while, such as `KS_FORGE_SELFTEST`) |
| `KS_SELFTEST_OUT=<file>` | where the app writes the result line, besides stdout |
| `KS_SELFTEST_SHOTS=<dir>` | where failure screenshots go |
| `KS_SELFTEST_TIMEOUT=<seconds>` | the app's own time limit (the runner's default is 180; 240 for media and server apps) |

`--alias-env NAME` makes the runner set `NAME=1` and `NAME_OUT`, `NAME_SHOTS`, `NAME_TIMEOUT` as well.

**The result line.** Exactly one line, written to the result file (a temporary file, then a rename, so it is never half there) and to stdout:

```
KS_SELFTEST <app> <PASS|FAIL> platform=<os> version=<ver> dur=<ms>ms steps=[<id>,<id>,...] [failed=<id> reason="<text>"] [shot="<path>"]
```

- `app`: lowercase letters, digits and `-` (`ks-zipextractor`).
- `platform`: `macos`, `windows`, `linux` or `android` (Google TV is `android`).
- `version`: letters, digits and `. + -` (`1.2.3-dev+abc1234`). `dur` is whole milliseconds.
- `steps`: the ids of the steps that ran and passed, each once, in order; empty on an early failure. An id is a letter or digit, then letters, digits and `. _ : -`.
- `failed=<id> reason="<text>"` come together, only on a FAIL (and a FAIL may leave them out, for example after a timeout). A PASS has no `failed`, no `reason` and no `shot`.
- `reason` and `shot` are **JSON string literals**: `"` and `\` escaped, new lines, tabs and other control characters as `\n`, `\t`, `\u00XX`, and the line separators U+0085, U+2028 and U+2029 as `\uXXXX`. So any text, with spaces, brackets, `=`, quotes or Hindi, stays one line and reads back exactly. Everything else on the line is a plain word and is refused by the writer, never repaired. A writer cuts a reason at 1000 characters.
- Heartbeats go to stderr (logcat on Android), one per step: `KS_SELFTEST_PROGRESS <id>`. They are not result lines. The runner shows the last one when the app hangs.
- Screenshots only on failure. On PASS there is no PNG (check with the accessibility tree, the Compose semantics or a `uiautomator` dump). On FAIL or timeout the app saves one or two into `KS_SELFTEST_SHOTS` and names one in `shot=`.

**Required steps.** Each app commits `selftest-required.json`: a non-empty JSON array of unique step ids. A PASS that lacks any of them is a FAIL, so a skipped step cannot pass.

**Exit codes of the runner.**

| Code | Meaning |
|---|---|
| 0 | PASS, every required step reported, the program exited 0 |
| 1 | FAIL (a FAIL line; a PASS lacking a required step; a PASS with a screenshot; a nonzero or signal exit; no result, two result lines, a malformed line, the wrong app or platform; stdout and the result file disagreeing) |
| 2 | bad arguments or configuration (also an executable that does not exist or cannot be started) |
| 124 | hard timeout: the process tree the runner started is killed |

## The runner

```bash
node run-selftest.mjs <exe> --app <id> --required <selftest-required.json> \
    [--timeout s] [--shots dir] [--out file] [--alias-env NAME] [-- args...]
node run-selftest.mjs --result <file> --app <id> --required <selftest-required.json> [--platform p] [--shots dir]
```

- It starts `<exe>` with no input and the variables above, waits at most `--timeout` seconds (default 180) plus a 10 second grace (`--grace`), so an app that stops itself at its own limit has time to write its FAIL line. Then it kills **only the process tree it started**: the process group on macOS and Linux, `taskkill /pid <pid> /T /F` on Windows. Nothing is killed by name.
- The result is read from the result file; if the app wrote none, from stdout. When both have a line they must be the same. A result file left by an earlier run is removed before the start. With no `--out` and `--shots` the runner uses a temporary folder and removes it, except that a failure's screenshots are kept and their folder printed.
- A PASS that leaves a PNG is a failure. Only PNGs that are new since the start count, and the runner never deletes anything in a folder it was given.
- On a FAIL it prints the reasons, the result line, the screenshot path and the last 30 lines of the program's output; on a timeout also the last progress heartbeat.
- `--result <file>` checks a result file pulled from a device (Android and Google TV, from the DEV app's cache) with the same rules and starts nothing. The platform must be `android` unless `--platform` says otherwise.
- **macOS: no focus.** Pass the executable inside the bundle (`App.app/Contents/MacOS/<name>`), not the bundle (that is an error). The runner starts it as a plain child, never through `open`, so nothing is activated by the runner. The app itself must not take focus in self-test mode: it sets the accessory activation policy and orders its window back (decision D55). A program that detaches itself from the runner's process group (a daemon, a program that starts another through `open`) is outside what a timeout can kill.
- Node 23.6 or newer, standard library only. The step ids in `selftest-required.json` use the same characters as in the line.

The app calls it from its own `package.json` or CI script, with the path `ks-utility/typescript/tools/run-selftest.mjs`.

## The Rust helpers (feature `ks-selftest`)

```toml
# the app's Cargo.toml
ks-utility = { git = "https://github.com/kslabs-apps/ks-utility", tag = "vX.Y.Z" }   # no feature here

[features]
ks-selftest = ["ks-utility/ks-selftest"]   # turned on by the DEV build only: cargo build --features ks-selftest
```

**Why a feature of `ks-utility`, not a second crate:** the app keeps its one pin and one lock entry, and a production build that names no feature has nothing of it (the module is `#[cfg(feature = "ks-selftest")]`, the feature is off by default and adds no dependency), which `rust/tests/dependencies.rs` checks, and an app can check with `cargo tree -f "{p} [{f}]"`. The folder `rust/ks-selftest/` named in D61 is therefore `rust/src/selftest/`. Do not turn the feature on from the app's `[dependencies]` line, and build a workspace with an explicit package, so another member's `--features` cannot reach a production build.

What it gives (`ks_utility::selftest`):

- `Config::from_env(alias)`: `None` unless `KS_SELFTEST=1` (or the alias); then the result file, the screenshots folder and the time limit.
- `Sandbox`: `Sandbox::new(app_id)` makes one fresh folder `ks-selftest-<app>-<random>` in the temp folder (mode 0700). `resolve("a/b c")` gives the real path of a relative name and refuses anything that is not plain (`..`, absolute, `\`, `:`), a link or junction that leads out, a link that cannot be resolved, and the folder itself. `contains(path)` asks the same of an absolute path the app under test reports. `write`, `create_dir_all`, `exists` work through `resolve`. The folder is removed on drop (a panic too) and by `close()`, which returns an error if anything is left; both refuse to remove anything that is no longer the plain folder they made. Keep the value in a local, call `close()` before `process::exit`, and report a failed `close()` as a FAIL.
- `shell_form(path)`: `\\?\C:\a` becomes `C:\a` and `\\?\UNC\srv\share\d` becomes `\\srv\share\d`, for text shown to a person and for shell command lines (`Sandbox::root_shell()` is the sandbox's).
- `Report`: `Report::new(app, version)`, `step(id)` (records it and sends the heartbeat), `fail(id, reason)` (the first one is kept), `set_shot(path)`, `publish(out)` (atomic file, then stdout). A field the line cannot carry is an error and nothing is written; the runner then reports "no result". `ResultLine` is the same data for a caller that builds it by hand; `progress(id)` sends a heartbeat for a step that has started.

## Tests

- `typescript/test/runSelftest.test.ts`: every exit code, a missing step, a hang with a helper process of its own (and a bystander that must survive), a malformed or doubled line, the wrong app or platform, a nonzero exit after PASS, a PNG on PASS, reasons with spaces and brackets, the pulled-file mode.
- `shared/selftest/result-lines.tsv`: cases read by both suites (and by the Kotlin one): `build` rows (the writer must write exactly this line, the runner must read these fields back), `refuse` rows (the writer must refuse) and `invalid` rows (the runner must reject). Add a row here when the format gains a rule.
- Rust: `cargo test` and `cargo clippy --all-targets -- -D warnings`, with `--features ks-selftest` and without; `cargo check --target x86_64-pc-windows-gnu --features ks-selftest` (on a Mac without a Windows linker the Windows tests are checked, not run).
