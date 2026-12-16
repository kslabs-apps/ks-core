---
type: Specification
title: Self-test helpers for Kotlin apps
description: The dev-only module com.ks:utility-selftest (result line, sandbox, layout audit, environment), its public API, the Android API level it keeps to, and how a Compose Desktop app and an androidTest suite use it.
tags: [self-test, kotlin, testing, layout, android]
---

# Self-test helpers for Kotlin apps

Part of the built-in self-test of D61 (the contract, the runner and the other stacks are in `self-test.md`). This file covers only `kotlin/utility-selftest`, `com.ks:utility-selftest`, package `com.ks.utility.selftest`. Plain Kotlin/JVM, the standard library only, no Compose and no Android SDK.

## Where it may go

- **Never in a production build.** It is not part of the `com.ks:utility` wrapper: the wrapper's `check` fails when its resolved `base` graph holds anything outside its list ([One module per helper](plan-modules.md)), and the capability check refuses any other ks-utility module that needs it.
- An app takes it only in a development configuration: `androidTestImplementation` (Android and Google TV), or on desktop a dependency and source folder that exist only in the DEV build. `ks-suite-check` refuses it in any other configuration (`implementation`, `api`, `debugImplementation`; allowed are `test*`, `androidTest*`, `*devImplementation`, and a block whose header names `dev`, such as `if (dev) { ... }` or `val devMain by getting { ... }`).
- App code never reads `KS_SELFTEST` itself; it asks [`SelfTestEnvironment`](#the-pieces). A production desktop build does not contain the module and ignores the variable.

## The pieces

| Class | What it does |
|---|---|
| `SelfTestEnvironment.read(env, alias, defaultTimeoutSeconds)` | The same rules as the Rust `Config`: `null` unless `KS_SELFTEST` is exactly `1`; then `out` (`KS_SELFTEST_OUT`), `shots` (`KS_SELFTEST_SHOTS`) and `timeoutMillis` (`KS_SELFTEST_TIMEOUT`, above 0 and at most 86400 seconds, fractions allowed; anything else is the default, 180 seconds, or the 240 a media or server app passes). An empty value is not set. `alias` (`KS_FORGE_SELFTEST`) is read where the main name is not set. The map is a parameter: `System.getenv()` by default, the instrumentation arguments on Android. |
| `SelfTestResult(appId, platform, version, heartbeat, stdout)` | `step(id)` records a passed step (each id once) and sends `KS_SELFTEST_PROGRESS <id>` to `heartbeat` (standard error by default; Android passes `Log.i`); `progress(id)` sends the heartbeat of a step that has only started. `pass(out)`, `fail(failedStep, reason, out, shot)` and `finish(passed, failedStep, reason, shot, out)` write the line, a temporary file renamed over `out` (created with its folders) and then `stdout`, and return it. `SelfTestResult.platform()` gives `macos`, `windows`, `linux` or `android` for this runtime. |
| `SelfTestSandbox` | `create(prefix, parent)` makes a random folder; `resolve(name)` returns a path inside it and throws `IllegalArgumentException` for `..`, an absolute name, or a link that leaves it (a dangling link too); `close()` deletes everything without following links and throws `IOException` when something stayed. |
| `LayoutAudit` | `audit(window, root, tolerance, minSize)` and `englishInHindi(texts, allowed)`, below. |

The line is exactly the one in [Self-test helpers](self-test.md) (`self-test.md` is the contract; this writer is tested against its shared cases, `shared/selftest/result-lines.tsv`, by `ResultLinesFixtureTest`, and the Gradle test declares the file as an input, so a changed case runs it again). In short: `KS_SELFTEST <app> <PASS|FAIL> platform=<os> version=<ver> dur=<ms>ms steps=[a,b] [failed=<id> reason="<json>"] [shot="<json>"]`. The app id (lowercase letters, digits, `-`), the platform (`macos`, `windows`, `linux`, `android`), the version, the step ids (a letter or digit, then letters, digits and `. _ : -`, each once) and `failed` are plain words: an invalid one is refused with `IllegalArgumentException`, never repaired, and a refused line writes nothing. `reason` and `shot` are JSON string literals (controls, DEL, the C1 controls, U+2028 and U+2029 escaped); a reason is cut at 1000 characters. `failed` and `reason` come together or not at all (a timeout FAIL has neither). A PASS has no `failed`, `reason` or `shot`, and needs at least one step (`IllegalStateException` otherwise). Steps listed are the ones that passed; the failed step is in `failed=` only.

### Layout audit

Plain rectangles, so it works for Compose Desktop (`onGloballyPositioned`), `ComposeTestRule` (`SemanticsNode.boundsInRoot`) and a `uiautomator dump` (`bounds="[l,t][r,b]"`). The app builds a tree of `Box(id, left, top, right, bottom, children)` and passes the window box and the root box. It reports, as `LayoutIssue(problem, id, detail)`:

- `OUTSIDE_WINDOW`, `OUTSIDE_PARENT`: a box beyond the window or its parent by more than the tolerance (1 px default). The descendants of a `scrollable` box are not checked against the window (or directly against the scrollable box itself); non-scrollable children inside it are still checked against their own parent.
- `EMPTY` (no width or height) and `SQUEEZED` (narrower or lower than `minSize`, 4 px default; the "one letter per line" case shows as a narrow text box).
- `OVERLAP`: two siblings overlapping by more than the tolerance in both directions, unless the parent is `layered`.

`englishInHindi(texts, allowed)` returns the texts that have a Latin letter and no Devanagari letter. Words in `allowed` (brand names, file types: `KS Vault`, `PDF`) are taken out first, whole words only, ignoring case. Run it on the visible texts with Hindi on (U1).

## Compose Desktop

The DEV build adds a source folder and the dependency; the production build adds a folder with the same entry point that does nothing and `KS_SELFTEST_ENABLED = false`, so `main()` is the same in both. In `desktop/mac/build.gradle.kts` (the existing `dev` flag):

```kotlin
val dev = providers.gradleProperty("ksVariant").orNull == "dev"
sourceSets.main { kotlin.srcDir(if (dev) "src/dev/kotlin" else "src/prod/kotlin") }
dependencies { if (dev) implementation("com.ks:utility-selftest") }
```

`src/prod/kotlin/SelfTestEntry.kt`:

```kotlin
const val KS_SELFTEST_ENABLED = false
fun selfTestRequested(): Boolean = false
```

`src/dev/kotlin/SelfTestEntry.kt` (the flows are the app's own; keep them out of the production code):

```kotlin
const val KS_SELFTEST_ENABLED = true
fun selfTestRequested(): Boolean = SelfTestEnvironment.read() != null

fun runSelfTest(version: String): Int {
    val env = SelfTestEnvironment.read() ?: return 2
    val result = try { SelfTestResult("ks-zipextractor", SelfTestResult.platform(), version) } catch (e: IllegalArgumentException) { System.err.println(e.message); return 2 }
    val out = env.out?.let(::File)
    return try {
        SelfTestSandbox.create().use { box ->
            openSyntheticZip(box); result.step("open.zip")
            // ... the app's flows, each ending in result.step("<id>")
            val issues = LayoutAudit.audit(windowBox(), rootBox())
            check(issues.isEmpty()) { issues.joinToString("; ") }; result.step("layout")
        }
        result.pass(out); 0
    } catch (e: Exception) {
        result.fail("unknown", e.message ?: e.toString(), out); 1   // name the real step in an app
    }
}
```

`main()`: `if (KS_SELFTEST_ENABLED && selfTestRequested()) exitProcess(runSelfTest(version))`. `close()` of the sandbox throws when the cleanup fails, which becomes a FAIL (exit code 1: a clean teardown is part of PASS). On macOS the window is shown behind other windows and never activated (D55); that part is the app's. The runner enforces `KS_SELFTEST_TIMEOUT` from outside; the app may use `env.timeoutMillis` for a watchdog of its own, which ends the run with a FAIL line (`fail(null, null, out)`, or the step it was in) a little before the runner's limit and its 10 second grace.

## androidTest (phone and Google TV)

```kotlin
dependencies { androidTestImplementation("com.ks:utility-selftest") }
```

The suite lives in the `*-androidTest.apk`, drives the real DEV app, and writes into the app under test's cache, from where the runner pulls the file (D61 section 1):

```kotlin
val ctx = InstrumentationRegistry.getInstrumentation().targetContext
val args = InstrumentationRegistry.getArguments()
val env = SelfTestEnvironment.read(args.keySet().associateWith { args.getString(it).orEmpty() })
val log = { line: String -> Log.i("KsSelfTest", line) }
val result = SelfTestResult("ks-vault", "android", BuildConfig.VERSION_NAME, heartbeat = log, stdout = log)
val out = File(ctx.cacheDir, "selftest/result.txt")
SelfTestSandbox.create(parent = ctx.cacheDir.toPath()).use { box -> /* flows */ }
// Compose bounds: node.boundsInRoot -> Box(id, l, t, r, b); uiautomator: AccessibilityNodeInfo.getBoundsInScreen
```

## Android API level

Every app of the suite that sets one has `minSdk` 26 (`androidMinSdk = "26"` in the version catalogues of `ks-beam`, `ks-jaiplayer`, `ks-streamflix` and `ks-vault`; `minSdk = 26` in `ks-tv-launcher` and `ks-expense-manager`). `java.nio.file` (`Files`, `Path`, `ATOMIC_MOVE`, `walkFileTree`, `toRealPath`, `NOFOLLOW_LINKS`) exists from API 26, and `Character.UnicodeScript` from API 24, so both are safe. The module avoids what comes later: no `Path.of`, `Files.readString` or `Files.writeString` (API 33), and no `kotlin.io.path`. It is compiled for Java 17 bytecode like the other modules (the Android Gradle plugin desugars it). Checked by reading the calls, not by Android lint or a device run here. An app with a lower `minSdk` must not take it.

## Tests

`kotlin/utility-selftest/src/test`: `ResultLinesFixtureTest` runs every `build` and `refuse` case of `shared/selftest/result-lines.tsv` (the writer writes exactly the line, to the file, stdout and the heartbeats, or refuses and writes nothing; the `invalid` cases are for readers); `SelfTestResultTest` the rest (atomic write, failed write, heartbeats, the PASS rule, the cut reason, the platform word); the environment (the cases of the Rust `Config`); the sandbox (names that leave, links that leave, dangling links, cleanup that never follows a link, a failed cleanup); and the layout audit. Public API in `kotlin/utility-selftest/api/` (`updateKotlinAbi`).
