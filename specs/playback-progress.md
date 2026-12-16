---
type: Plan
title: Playback engine progress
description: Where the playback engine stands in ks-utility, the open engine work taken over from KS JaiPlayer, and what comes next.
tags: [plan, progress, checkpoint, playback]
---

# Playback engine progress

Updated 2026-11-29. Taken over from KS JaiPlayer at its `dev` `6e51e15` (released state: `playback-v1.0.0`, `1f2fb25`; the only later engine change is the FFmpeg build's caching).

## State
- `kotlin/playback-engine` on ks-utility `dev`, untagged. 50 desktop tests pass with the bundled libVLC on the owner's Mac; the Android libraries, an R8 sample host and the public API check build.
- CI ([workflow](../.github/workflows/playback-engine.yml)) passed on Linux, macOS and Windows (run 46282533772).
- No app uses it yet. StreamFlix stays on `playback-v1.0.0` until its phase 1 release; both apps then switch through a DEV retest and the owner's approval. An engine bug found in StreamFlix's phase 1 test is fixed here, and StreamFlix switches early.
- Not checked after the move: any real device, Android playback (no instrumented tests; the FFmpeg decoder's JNI names are only compiled), and an app built on the engine.

## Open engine work
| Area | Open |
|---|---|
| Crash | The desktop tests crashed once in CI on macOS (SIGSEGV in `_platform_memmove`, run 46281973862, paravirtual GPU); the next run passed. Test and cause unknown; CI now prints the crash report. A frame-copy bug is not ruled out. On 2026-11-30 `stop()` was fixed to free the frame buffers only after libVLC has stopped, which may have been this; unproven |
| HDR, colour | macOS native layer never checked on an HDR (XDR) screen or with a real HDR film; an HDR10 4K test file looks more saturated than VLC on a non-XDR screen (mean RGB 118,83,189 against 112,83,161; shader path 97,80,139); files without colour metadata unchecked; desktop streams are read for HDR from MP4, Matroska, HLS `VIDEO-RANGE` and fMP4 initialisation segments (2026-11-30), not from MPEG-TS, and no real HDR stream has been judged on a screen; Windows has no HDR output (needs a DXGI HDR10 swap chain); TV HDR not judged by eye |
| Audio, Dolby | Real Google TV, Windows and passthrough unchecked; no DTS or TrueHD sound on Android (DTS: licence decision); presets' listening test pending |
| Picture | Green strip fixed on macOS; Windows shares the frame path, unchecked by hand. Picture-in-Picture window's buttons and resizing unchecked |
| Performance | 60 fps HDR on Mac once drew 56-59 of 60-61 frames; macOS software-decodes with subtitles; TV and Windows hardware decoding unvalidated; VLC uses less memory and CPU on desktop (frame copies); battery unmeasured |
| Streams | Subtitles, tracks, seek, speed and background playback not validated as a set; HTTP and HLS little tested; pinned HTTPS: Android subtitle links and a real device, libVLC on Windows, system proxy untried; DASH not rewritten, not played on Android |
| Stability | No stress run on recent builds; Windows never tested by hand |
| Windows stall | A remuxed HLS stream over the pinned proxy sometimes stays opening on `windows-2025` CI (about 3 of 8 runs, after a direct play at speed 1.5). Since 2026-11-30 it ends as `Network` with `timedOut` after 30 s; the cause is unknown and the stall itself is not fixed |

## Next
1. Find the CI crash.
2. macOS HDR output: needs an HDR display and a real HDR film (the owner's TV over HDMI).
3. When the apps switch: their DEV retest on Pixel, TV and Mac ([plan](https://github.com/kumasumit/ks-suite/blob/main/specs/plan-playback-library.md)).

## Names still to change
`JAIPLAYER_*` variables, `jaiplayer-*` log lines, the video layer's file name and comments naming KS JaiPlayer.
