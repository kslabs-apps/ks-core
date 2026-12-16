---
type: Specification
title: Playback engine
description: The playback engine of KS-Suite, the ks-utility module kotlin/playback-engine - what it covers, its API, how an app adds it, and what the host app takes on.
tags: [playback, api, module, android, desktop]
---

# Playback engine

`kotlin/playback-engine` plays media for the apps that take it (KS JaiPlayer, KS StreamFlix). It is a Gradle build of its own, apart from the helpers in `kotlin/`: an app that does not include it builds nothing of it. Targets: Android (phone and Google TV) and desktop (macOS, Windows). Coordinates: `com.ks:playback-engine`, packages `com.ks.utility.playbackengine`; the FFmpeg AC-3/E-AC-3 decoder (`ffmpeg/`) is an internal part. It ships in ks-utility's `v` tags, from the first release after both apps pass a DEV retest on it ([plan](https://github.com/kumasumit/ks-suite/blob/main/specs/plan-playback-library.md)). Its history comes from `ks-jaiplayer` (`6e51e15`); the earlier tag `playback-v1.0.0` there stays for old releases.

Every engine fix is made here: time to first frame, seek, buffering, decoding, the picture, HDR, Dolby and audio output, subtitles and audio tracks, memory, stability, pinned HTTPS and the loopback proxy. Screens, controls, settings storage, picture-in-picture policy and everything only one app needs stay in the app.

## API

| | |
|---|---|
| Create | Android: `ExoPlayerEngine(context)`. Desktop: `VlcPlayerEngine.create(locations, extraArgs, hardwareDecoding, videoOutput)` |
| Open | `open(MediaRef(uri, title, serverPins, headers), startPositionMs = 0)`: a `file:` URI (also `content:` on Android) or an `http`/`https` URL, started at once; pins as in the [playback contract](playback-contract.md) |
| Capabilities | `capabilities()`: containers, codecs, HDR output and whether pins work ([contract](playback-contract.md#capability-report)) |
| Control | `play`, `pause`, `seekTo`, `setSpeed` (0.25–4, `playbackSpeeds`), `setVolume`, `setMuted`, `stop`, `release` |
| Tracks | `selectAudioTrack`, `selectSubtitleTrack(id or null)`, `addSubtitle(uri)` (a file or an http(s) URL) |
| Audio presets | `setAudioEffects(video, music)` with `AudioSettings(...).chain(MediaKind)`; what the engine can apply: `audioSupport` ([Audio effects](playback-audio-effects.md)) |
| State | `state: StateFlow<PlaybackState>`: `status` (`Idle`, `Opening`, `Playing`, `Paused`, `Ended`, `Error`), `positionMs`, `durationMs`, `buffering`, `error`, `timedOut`, `unsupportedLayout` (Android), `audioOutput` (Android), `chapters` (desktop; empty on Android), `audioNotice`, `audioPassthrough`, tracks, `speed`, `volume`, `muted`, `hasVideo` |
| Picture | `VideoSurface(engine, modifier, fill)`, a Compose composable the host places in its own screen |
| Media session (Android) | `ExoPlayerEngine.player`, the Media3 player underneath |

Calls return at once and an engine never throws for media it cannot play: it reports `Error`.

**Limits (open):**
- **HLS** plays on Android and Google TV (`media3-exoplayer-hls`, recognised by the `.m3u8` ending;
  checked with a local server on a Pixel 11 and the phone and Google TV emulators). **DASH does not play on
  Android** (it would need `media3-exoplayer-dash`).
- Desktop plays http(s), HLS included (checked with a local server). A stream decodes in software,
  its HDR colours are read from MP4, Matroska and HLS (`VIDEO-RANGE`, fMP4) and otherwise
  guessed from the picture's size (MPEG-TS), and a stream that has not started after 30 s is
  reported as `Error` (`Network`, `timedOut`).
- Custom request headers only with pinned servers (else signed URLs), and no playlist: the host opens the next item.
- Desktop plays pinned media through the module's loopback proxy ([contract](playback-contract.md#desktop-pinned-streams)); a packaged host with its own Java runtime adds the `jdk.crypto.ec` module.

## Adding it to an app

1. The app already has the `ks-utility/` submodule; pin it to a commit or tag that holds the engine.
2. In `settings.gradle.kts`: `includeBuild("ks-utility/kotlin/playback-engine")` (beside `ks-utility/kotlin`).
3. `implementation("com.ks:playback-engine")`. Use the Kotlin, Compose Multiplatform and Android Gradle plugin versions of the engine's `gradle/libs.versions.toml`.  The app declares a Kotlin Gradle plugin of that version in its root build (`apply false` is enough), or the Android plugin compiles with its own older Kotlin and cannot read the engine.
4. Android: set `ndkVersion` to that catalogue's `androidNdk` (to strip the native library); the build needs that NDK and CMake, and downloads FFmpeg's source into `ks-utility/kotlin/playback-engine/build/ffmpeg-download`. The included build finds the SDK by `ANDROID_HOME` (or its own `local.properties`, which is not read from the app's). The host declares the `INTERNET` permission, and `usesCleartextTraffic` if it plays plain http.
5. Desktop: the app must carry libVLC 3.x with its LGPL plugins and pass its folder to `VlcPlayerEngine.create`: `apply(from = rootProject.file("ks-utility/kotlin/playback-engine/bundled-vlc.gradle.kts"))` builds that copy ([Bundled libVLC](https://github.com/kslabs-apps/jaiplayer/blob/dev/specs/plan-bundled-vlc-and-plugins.md)). macOS options as in KS JaiPlayer's `desktop/mac` `Main.kt` (`MAC_VLC_ARGS`, `MAC_HARDWARE_DECODING`). For the macOS video layer, build `native/JaiVideoLayer.m` into the app's resources, pass `MacVideoLayer.load()` as `videoOutput`, set the system property `compose.interop.blending=true` before the window opens, and keep the app's background clear where the video is. Without it the surface draws the frames itself.

`sample-host/` is the smallest host of each kind, and `sample-host/included/` one that takes the engine with `includeBuild` as an app does; CI builds them. An app moving from `playback-v1.0.0` renames its imports (`com.ks.jaiplayer` → `com.ks.utility.playbackengine`), drops the `ks-jaiplayer` submodule and its `includeBuild`, and applies the libVLC script and builds the video layer from the engine's folder.

## Building and testing here

```bash
cd kotlin/playback-engine
./gradlew apiCheck desktopTest assemble          # API unchanged, unit tests, both libraries
./gradlew :sample-host:desktop:run -Pmedia=<file> # bundles libVLC and plays (macOS, Windows)
```

The libVLC tests run with `JAIPLAYER_TEST_VLC=<folder with lib/ and plugins/>` and `JAIPLAYER_TEST_MEDIA=<video with two audio tracks, 60 s or more>` (`JAIPLAYER_TEST_HLS=<folder with index.m3u8>`), and skip themselves without them. CI (`.github/workflows/playback-engine.yml`) runs only when the engine changes. `./gradlew apiCheck` compares the desktop (and common) public API with `api/`; the Android-only API is not covered by that check.

Names kept from KS JaiPlayer so that nothing changes behaviour in the move, to be renamed later as changes of their own: the `JAIPLAYER_*` variables, `jaiplayer-*` log lines and the video layer's file name.

## What the host app inherits

- **Licences** ([Third-party licences](playback-licences.md)): on Android, FFmpeg's AC-3 and E-AC-3 decoders
  (LGPL 2.1: ship the licence text and offer the source and build script; Dolby patent notes apply);
  on desktop, libVLC and its plugins (LGPL 2.1) and JNA (Apache 2.0 or LGPL). Media3, Compose and
  kotlinx are Apache 2.0. The engine's own code is MIT; `ffmpeg/` carries its LGPL notices.
- **Added size:** Android: a minimal R8 host app is 2.53 MB (2.47 MB before HLS), of which the FFmpeg libraries are
  0.65 MB (arm64) and 0.52 MB (32-bit ARM) and the code about 0.63 MB compressed. Desktop: the
  module's jar 0.2 MB, JNA 1.9 MB, the Compose and coroutines jars if the host lacks them (about
  21 MB in all for a host with none), the bundled libVLC about 50 MB on disk on macOS, and the video
  layer 60 KB.
