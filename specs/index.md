---
okf_version: "0.2"
---

# Product specifications

* [Overview](overview.md) - What KS Utility is for, who uses it and how it is laid out.
* [Translation file format](translation-format.md) - The one format for interface text in every KS-Suite app (keys, placeholders, plural forms, any number of languages), how it is looked up in TypeScript and Kotlin, checked, converted for Android, Compose Multiplatform and XLIFF, and how Rust sends message codes.
* [App updates](app-update.md) - How every KS-Suite app finds a newer version of itself on GitHub, shows it in an "Updates" section and a pop-up, and installs it on each platform, with the shared helpers in Kotlin, Rust and TypeScript.
* [Shared release workflow](release-workflow.md) - The GitHub Actions release workflows the KS-Suite apps call, one for the Kotlin apps (Android, Google TV, macOS, Windows) and a check and a publish for the Tauri apps, with their inputs, file names, signing checks and publishing rules.
* [Releases built on our own computers](own-build.md) - The shared tool that builds an app's Mac and Windows packages on the owner's Mac and Windows PC, the release-build.json each app gives it, what it checks, and what it keeps between builds.
* [Self-hosted release runners](self-hosted-runners.md) - The D78 2-track hybrid runner toggle (`KS_RELEASE_RUNNERS`), tag-only non-PR guards, labels, fallback inputs, and host prerequisites for self-hosted macOS and Windows release runners.
* [Clean-room rule for media work](clean-room.md) - The rule every session follows when writing media code: own code from free public specifications or the OS's own codecs, never the source of FFmpeg, libav, libVLC or Media3's extractors, how sources are recorded, and what a reviewer checks.
* [GitHub settings of the apps](app-settings.md) - The one list of the GitHub settings every KS-Suite app should have, the command that compares each app with it and says what differs, and how one app is changed to it.
* [ks-suite-check](suite-check.md) - The conformance check every KS-Suite app's release runs before anything is built, so the suite rules that code can check (platform folders, no hardcoded versions, no tracking SDKs, no default icons, language files, ks-utility's updater, the newest ks-utility pin) stop a release that breaks them.
* [Self-test helpers](self-test.md) - The suite's built-in self-test contract (variables, the one result line, required steps, exit codes) and the Node runner and Rust feature that carry it.
* [Self-test helpers for Kotlin apps](self-test-kotlin.md) - The dev-only module `com.ks:utility-selftest`: result line, sandbox, layout audit and environment, for Compose Desktop and androidTest.
* [App lock for Android](applock-android.md) - The module `com.ks:utility-applock-android`: PIN and pattern pads, key derivation, restart-safe lockout, biometric prompt and window protection, with its threat model and storage contract.
* [Issues](issues.md) - Every issue found in ks-utility since 2026-11-30, with its ID, the commit that fixed it and the regression test that keeps it fixed.

# Playback engine

* [Playback engine](playback-module.md) - The ks-utility module kotlin/playback-engine: what it covers, its API, how an app adds it, and what the host app takes on.
* [Playback contract](playback-contract.md) - What a host app may rely on from the playback engine: version, transport security, error codes and the capability report.
* [Audio effects](playback-audio-effects.md) - The engine's audio presets, bass and dialogue controls and custom equalizer, their limits and tests.
* [Playback engine licences](playback-licences.md) - The licence of every library the engine and its hosts use, and what a release must keep for FFmpeg and libVLC.
* [Playback engine progress](playback-progress.md) - The engine's state in ks-utility, the open work taken over from KS JaiPlayer, and what comes next.
* [Desktop engine benchmark](playback-benchmark.md) - The measured comparison of libVLC and libmpv on macOS, and the decision to stay on libVLC.

# Archive engine

* [Archive engine](archive-engine.md) - The ks-utility module kotlin/archive-engine: formats, public API, security guards, smart extraction planning, and how apps include it.
* [Archive engine licences](archive-licences.md) - The licence of every library used or planned in kotlin/archive-engine and their transitive dependencies.

# File engine

* [File engine](file-engine.md) - The ks-utility module kotlin/file-engine: type detection, safe read-only document parsing (TXT, MD, CSV, DOCX, XLSX), PDF through each OS's own renderer (with kotlin/file-engine-android), legacy DOC/XLS rejection, seekable chunked AES-256-GCM store, and archive delegation.
* [Encryption standard](encryption-standard.md) - The rules every KS app follows for its keys and sealed data, what they do not protect against, the shared module `com.ks:utility-crypto`, its frozen samples, and how an app moves over to it.
* [Encrypted store](encrypted-store.md) - The generic part of protected offline downloads: per-OS device keys, the chunked AES-256-GCM file format, the resumable writer, in-memory readers and players, the threat model and the honest limit.
* [ks-sync](sync.md) - Pairing and offline-first sync between a person's own devices with zero cloud (D73): the design, the threat model, the zero-duplicate layer, and the dependencies waiting for the owner's approval.

# Reference

* [Progress](progress.md) - The checkpoint of ks-utility's work, where a new session starts.
* [Utilities](utilities.md) - The utilities KS Utility provides in each language, and what each one is for.
* [How apps depend on KS Utility](usage.md) - The dependency mechanism for each kind of app, and the steps to move an app to a newer commit.
* [Media fixtures](media-fixtures.md) - The synthetic fixture corpus and ffprobe baselines the clean-room media engine is tested against, how they are made, where FFmpeg may run, and the guard that keeps it out of build jobs.

# Plans

* [Shared player screen](playback-ui.md) - What ks-utility's playback-ui module gives an app: the player screen, episode controls, its small public API, its test kit and what is not done yet.
* [FFmpeg-free media engine](plan-media-engine.md) - Draft plan to drop FFmpeg and libVLC from every KS-Suite app with a clean-room media engine (own containers, parsers, subtitles and small audio decoders, each OS's own codecs), controlled by file-engine, with the codec gaps and how each is covered.
* [One module per helper](plan-modules.md) - Approved plan, implemented for v0.22.0: split ks-utility's Kotlin helpers into one module each, add per-helper exports in TypeScript, so apps take only what they use.

# Policies

* [Rules](rules.md) - What may go into KS Utility and the rules every utility must keep.
* [Dependencies](dependencies.md) - Utilities use only the standard library, with named exceptions (the playback engine, the shared player screen, the archive engine, the file engine built on it with PDF through the OS renderers, and Ed25519 verification for signed updates in Rust).
* [Rust signed updates](plan-rust-signed-update.md) - Approved plan: port the Kotlin signed, in-place Mac update to the Rust part and sign SHA256SUMS in the Tauri release workflow.
* [Theme mode](plan-theme.md) - Approved plan: a shared System, Light and Dark theme choice (Kotlin, TypeScript, Rust) with its text in the shared catalogue.
* [Languages](languages.md) - Every KS-Suite app supports English and Hindi through KS Utility, may add more languages with KS Utility's own translation tools, and chooses among them by one rule.
* [Hindi style guide](hindi-style.md) - How every KS-Suite app writes Hindi interface text, with the term list and the alternatives that are not used.

# Playbooks

* [Translation tools](translating.md) - How the KS-Suite apps get more languages with KS Utility's own tools, run on this computer with no outside service: the translation editor, plural forms per language, quality checks, translation memory, glossaries, translators' notes, outdated and approved texts, XLIFF and pseudo-localisation.
