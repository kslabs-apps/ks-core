---
type: Specification
title: Playback contract
description: What a host app may rely on from the playback module - version, transport security, error codes and the capability report.
tags: [playback, api, security, contract]
---

# Playback contract

Version 1, for the [playback engine](playback-module.md) (whose API table is part of it). From the
StreamFlix architecture review's hand-off to JaiPlayer (2026-11-29). A host depends only on what the
two specs list.

## Versions

Tags `playback-vMAJOR.MINOR.PATCH`, on the commit of a production release; they build and publish
nothing by themselves. MAJOR: a breaking change to anything these two specs list (a removed or
changed call, field, error code meaning or security rule, or a new `PlayerError` value, since hosts
match them all). MINOR: an addition that breaks no host. PATCH: a
fix. `playback-v1.0.0` is made only with a stable production release and the owner's approval; until
then a host pins a commit of `main`, in DEV builds only.

## Pinned streams

`MediaRef(uri, title, serverPins, headers)`: `serverPins` is the set of server keys the host accepts, each a
`ServerPin` - the SHA-256 of the certificate's public key (SubjectPublicKeyInfo), as 64 hex digits
(colons and capitals allowed). The host decides which keys; the module enforces them.

With pins set:

- Every request for the media is made over TLS to a server holding a pinned key: the first one,
  byte ranges, HLS playlists, every segment and key, subtitle links and every redirect.
- A wrong key is refused during the TLS handshake, before the request is sent: error `Untrusted`.
- Plain `http`, including a redirect to it, is refused: `Untrusted`.
- The pin replaces the certificate authority, host name and expiry checks, so a self-signed
  certificate on a bare address works. Rotating a key is the host's job: pass the old and new pins.
- `headers` (an authorization header, say) go with every one of those requests. They are refused
  without pins, so they never travel to an unchecked server; with several pins, every pinned server
  gets them. `MediaRef.toString()` leaves their values out.
- Local files the host hands over (subtitle files) are read as usual.
- Verification cannot be switched off.

| Engine | Pinned streams (`capabilities().pinnedStreams`) |
|---|---|
| Android, Google TV | Yes |
| macOS, Windows | Yes, through the module's [loopback proxy](#desktop-pinned-streams) |

Without pins, https is checked by the platform's own certificate rules, as before, and no custom
headers can be set: use signed links.

## Errors

`PlaybackState.error` with `status == Error`:

| Code | Meaning | A host may |
|---|---|---|
| `EngineMissing` | Desktop: libVLC cannot be loaded | ask for a reinstall |
| `Network` | The server cannot be reached, or the connection failed | retry |
| `Unauthorized` | The server answered 401 or 403 | renew the link or sign in again |
| `Untrusted` | The server's key or certificate is not accepted, or pins cannot be enforced | pair again; never retry unpinned |
| `Decoder` | Android: a decoder failed or the format exceeds the device | ask the server for a transcode |
| `Unsupported` | The container or codec cannot be played | ask the server for a transcode |
| `Unsupported` + `unsupportedLayout` | Android: a Matroska/WebM file whose Tracks stand after its first Cluster (old Lavf58.29 muxes), which Media3 cannot play | say "This file can't be played on this device." (`error.unsupportedLayout` in `playback-ui`'s language files, English and Hindi); a transcode or a remux (`ffmpeg -c copy`) fixes it |
| `CannotOpen` | Any other failure to open (a missing file or page) | show the message |
| `Playback` | Any other failure after playback began | retry from the position |

On desktop libVLC does not say why a stream failed, so after a failed stream the engine asks the
server once for its first byte and reports `Network`, `Unauthorized`, `Untrusted`, `Unsupported`
(the server answers but libVLC cannot play it) or `CannotOpen`. For a pinned stream the proxy knows
why its latest request failed and that code is reported; with no failed request, `Unsupported`
before the picture started and `Playback` after. Desktop never reports `Decoder`.
On desktop a stream that has not started playing 30 seconds after `open` (and is not paused) is
given up: `Network` with `PlaybackState.timedOut`, so a host may say it took too long and retry.
libVLC can otherwise stay opening for ever with no error. Local files have no limit, and Android's
engine sets none of its own (`timedOut` stays false there).

An audio failure alone is not an error: see `audioNotice`.

## Tracks after the clusters (KU-042)

Media3's Matroska extractor reads Clusters as they come and drops the samples of any track it has not
heard of, so a file whose Tracks element stands after its first Cluster (found through a second
SeekHead; old Lavf58.29 muxes) never gets a decoder and never raises an error: the host would show the
audio-only placeholder for ever. On Android the engine looks at the first 64 KB of a Matroska file as
the extractor opens it (the same peek that finds chained SeekHeads, so any `file:`, `content:` or
http(s) source that can be read from its start; nothing more is read) and walks only the top-level
elements up to the first Cluster. A Cluster with no Tracks before it ends playback at once with
`PlayerError.Unsupported` and `PlaybackState.unsupportedLayout = true`, as `timedOut` refines `Network`;
no new `PlayerError` value, so no host breaks. A start that does not reach a Cluster inside those
64 KB (a long Void or attachments first) claims nothing and plays as before. Desktop is not affected
(libVLC plays such files). Playing them instead (the Tracks bytes served before the first Cluster by a
`DataSource` wrapper) was not built: every position after that point shifts by the Tracks' size, and
Cues, SeekHead and the Segment's declared size all use file positions, so seeks and the end of the
segment would be wrong, and the real Tracks element would be met again at the end of the file. A
host that wants these files played remuxes them (`ffmpeg -c copy`) or asks its server for a transcode.
No timeout watchdog for "no track after N seconds" was added: Android's engine sets no timeouts of its
own (slow networks), and the "data flowing but no track" state could not be told from a slow start
without a device to measure on; the layout check covers the known defect.

## Seeking

On Android and Google TV, a Matroska file whose first SeekHead names only a second, chained
SeekHead, which names the Cues (mkvmerge writes such files), can be sought: the engine reads that
SeekHead before Media3 reads the file and hands it the Cues' position. Media3 1.11.1 and
1.12.0-rc01 read the first SeekHead only and call such a file unseekable; upstream pull requests
for this were open on 2026-12-01 (androidx/media 3588 among them). The wrapper
(`ChainedCues.kt`) goes when a Media3 release does it. Up to four chained SeekHeads are followed,
nothing outside the file is read, and files of unknown length, or whose first SeekHead names the
Cues, are read as before. The SeekHead and Cues reading itself (`SeekHeads`, `CuesSearch`,
`TracksLayout`) lives in the clean-room `kotlin/media-core` since 2026-12-14, with its tests and the
test file `src/test/resources/matroska/chained-seekheads.mkv` (made by
`kotlin/playback-engine/tools/chain-seekheads.mjs`); checked 2026-12-01 on the API 36 phone emulator: the old build went
back to the start on a seek, the new one seeks and resumes at a saved position.

`PlaybackState.seekable` is false once the engine knows the media allows no seeking (a stream
without ranges, a file without an index); it is true until that is known, and `durationMs` may
still be known. `canSeek` needs both a length and `seekable`. `seekTo` on such media does nothing
(Media3 would start the file again) and raises `refusedSeeks`, which counts the seeks of this
media that were not carried out: also one Media3 moved more than 10 s from where it was asked, and
on desktop one after which playback went on from where it was (checked once libVLC has had its time
and is not waiting for data).

## Pausing by itself

On Android the engine takes the audio focus and pauses when headphones or a speaker go away.
A phone call (ringing, cellular or internet: any audio mode but normal) **pauses** playback and
nothing starts during one: no quieter sound, and no going on by itself when the call ends (the
owner, 2026-12-01). A passing loss without a call (the notification shade) stays Media3's: it
goes on by itself. Why playback stopped is written to the system log under `playback-engine`
(Media3's reason codes, nothing of the media), and every seek (where it was, where it was asked to go) and every position jump with its reason, in milliseconds only.

## Capability report

`PlayerEngine.capabilities()` returns `PlaybackCapabilities`:

| Field | Content |
|---|---|
| `containers` | `mp4`, `mkv`, `webm`, `ts`, ... and `hls` |
| `video` | per codec (`h264`, `hevc`, `vp9`, `av1`, ...): largest width and height (0: no fixed limit), whether HDR profiles decode, hardware or software |
| `audio` | per codec (`aac`, `ac3`, `eac3`, `dts`, `truehd`, ...): decoded here (platform or the app's decoder) and/or passed through to the current output |
| `hdrOutput` | `Platform` (the system shows or tone-maps it) or `ToneMapped` (the app converts to SDR) |
| `pinnedStreams` | whether `serverPins` can be enforced |

Android reads the device's decoders and audio output when called, so passthrough follows what is
connected. Desktop reports the bundled libVLC's software decoders.

## Wake-ups (AST-042)

Nothing in the player wakes up by itself while it has nothing to watch (owner-approved review
REV-20261214-05, 2026-12-14). A clock runs only for a time that matters:

- **Screen state (`PlayerStateHolder`).** The state is made again when the engine, the episode list,
  the marks, the outside subtitles or the viewer change something. It sets one wake-up, for the
  next whole second of the "next episode" countdown (while a video plays or has ended and the card
  counts) or for the next progress report (every 10 s while playing with a known length). Paused,
  ended without a countdown, failed, waiting for the resume answer, a live stream, no media: no
  timer at all. The countdown counts only the time between two updates that both ran it, so a
  pause, a seek away from the credits or a long gap never adds to it when it starts again. Progress
  is kept whatever the screen does (background, Picture-in-Picture, a TV focus move): the holder
  does not depend on the screen being seen. The old fixed 250 ms refresh is gone.
- **Clock text (`rememberNow`).** The TV clock and "Ends at" are drawn again when their minute
  turns, not every second.
- **Media3 engine.** The 250 ms loop that watches for a phone call and reads the position runs only
  while playback is wanted (`playWhenReady` with the player buffering or ready); otherwise it
  sleeps until a player event. A call still pauses playback within 250 ms while it is wanted.
- **libVLC engine.** The 200 ms poll sleeps while libVLC is paused, ended, stopped or empty, no seek
  is settling, no stream is opening and nothing was called or reported for 3 s; the player's
  own events (playing, paused, stopped, ended, error, tracks added, removed, selected) and every
  call to the engine wake it. The track lists, chapters and languages are still read about once a
  second while it plays: a measurement on the real libVLC put one such read at about 0.03 ms
  (0.025 to 0.07 ms of work per second of playing), too little to be worth a change of behaviour.

Measured on a Pixel 11 (API 37, debuggable sample host, 20 s windows, medians of 3 alternating runs
of the build before and after, context switches of the whole process and of its main thread): the main
thread, which ran the state holder's 250 ms refresh and the engine's loop, went from 102, 104 and 156
switches (idle with no media, paused, ended) to 81, 80 and 106, against 78 to 83 with no engine at all;
the process total is dominated by the debug build's own threads (about 280 with no engine) and by
Media3's playback thread (about 90 in every state, before and after: not a timer of the engine). The
countdown, on the real clock, was 12.7 s from the first card to the next item with steps of up to 1.8 s
before (the gate's limits are 8.5 to 11.5 s and 0.65 to 1.4 s: it failed) and passed in all three runs
after. Setting the audio mode as a call does paused playback within 22 to 48 ms in 7 of 8 runs (Media3's
audio focus; the same before and after) and once after 1.4 s; the engine's own check is the fallback for
a call it is not told of.

Checked by `WakeupTest` (a fake clock: idle states, live streams, pause and resume, the ended
countdown, seeking back, resume questions, subtitles, track changes, background, TV input),
`WakeupHarnessTest` (the counting harness, below) and, on the real libVLC, `RealVlcHarnessTest`.

## Desktop stream open (AST-047)

The desktop engine starts a stream at once and looks for its colours (HDR or SDR) beside it. The
first picture's layout is made in libVLC's format callback, which waits there for the read's answer
(the same 2 s budget as before, counted from the start of playback), so the first picture has the
right colours and playback no longer waits for them first. The macOS video layer waits in its own
format callback too (`NativeVideoOutput.installGated`, an addition; an output that does not
implement it keeps the old order: colours first, then playback).

- The output's colours are changed under one lock in the engine and one in the macOS layer, and an open starts the output with no colours before its own arrive, so an HDR10 item's metadata never tags the next item's first picture (`KU-071`, `KU-072`).
- One open at a time: a new `open`, a `stop` or `release` cancels the earlier colour read (its
  connection is closed) at once, and an open that the libVLC thread had not yet begun is dropped, so
  nothing the old item found can reach the new one and nothing plays twice.
- The read belongs to its open: nothing is cached across items and nothing is written down, so a
  temporary link is never kept. The initial bytes the read fetched are not reused by libVLC (it reads
  through its own access module, and through the pinned proxy for pinned media); the read costs a
  few small requests beside playback.
- `JAIPLAYER_PERF=1` prints one `jaiplayer-open` line per open with the milliseconds from the
  `open()` call to each stage: `OnPlayerThread`, `ColourKnown`, `PlayCalled`, `FirstFrameDecoded`,
  `FirstFramePresented` (the surface drew a picture, or, with the macOS layer, it showed one).
  `mediaStarted` is no proof of a picture and is not used.

Measured 2026-12-14 on the Mac with the real libVLC 3.0.24, a local server that delays every answer
and `tools/playback-open-harness.sh open` (time from `open()` to the first picture; 5 runs in each of
3 alternating rounds of the build and its baseline, 15 each, median shown; raw lines in the private
review). No first picture had wrong colours, before or after:

| scenario | per-request delay | before median ms | after median ms | change | paired runs | wrong-colour first frames before/after |
|---|---:|---:|---:|---:|---:|---:|
| hls-fmp4-hdr10 | 0 ms | 32 | 18 | -14 ms (-44%) | 15 | 0 / 0 |
| hls-fmp4-hdr10 | 150 ms | 960 | 636 | -324 ms (-34%) | 15 | 0 / 0 |
| hls-ts-sdr | 0 ms | 58 | 64 | +6 ms (+10%) | 15 | 0 / 0 |
| hls-ts-sdr | 150 ms | 668 | 498 | -170 ms (-25%) | 15 | 0 / 0 |
| mkv-hdr10 | 0 ms | 23 | 29 | +6 ms (+26%) | 15 | 0 / 0 |
| mkv-hdr10 | 150 ms | 635 | 629 | -6 ms (-1%) | 15 | 0 / 0 |
| mp4-faststart-sdr | 0 ms | 20 | 26 | +6 ms (+30%) | 15 | 0 / 0 |
| mp4-faststart-sdr | 150 ms | 1208 | 320 | -888 ms (-74%) | 15 | 0 / 0 |
| mp4-hdr10 | 0 ms | 17 | 20 | +3 ms (+18%) | 15 | 0 / 0 |
| mp4-hdr10 | 150 ms | 1061 | 900 | -161 ms (-15%) | 15 | 0 / 0 |
| mp4-moovend-sdr | 0 ms | 31 | 29 | -2 ms (-6%) | 15 | 0 / 0 |
| mp4-moovend-sdr | 150 ms | 792 | 498 | -294 ms (-37%) | 15 | 0 / 0 |

With no delay the open is libVLC's own start (about 20 to 60 ms) and the change is within noise.
With a slow server the first picture comes sooner by the part of the colour read that libVLC's own
start overlaps. Where the read is the longer of the two (an MKV or an MP4 whose colours take two
requests) the picture still waits for it in the format callback, because it must not show a first
picture with the wrong colours, so those gain little or nothing. The old order also showed a second
mode (about 1.2 s against 0.5 s for the same file) that the new order does not.

## Device gate before a tag

Scripted, no hand clicks: `tools/playback-device-gate.sh mac|android|windows <fixtures> <libVLC folder or adb serial> <out>`
(fixtures from `tools/playback-fixtures.sh`); the exit code is the verdict, every step prints a `GATE PASS`,
`GATE FAIL` or `GATE BLOCKED` line and the logs are kept in `<out>`. Each run compares the DEV build on the
new ks-utility commit with the same host on its previous pin where a number is compared.

**Mandatory before ks-utility is tagged**

- **macOS, real window (`MacVideoLayer.installGated`).** `sample-host/desktop` `GateKt` (`./gradlew
  :sample-host:desktop:runGate`, script `gate/macos.script`): the real `libjaivideolayer.dylib` (built from
  `native/JaiVideoLayer.m` with clang) in a Compose window, a local server that delays every answer, and the
  layer's own record of the colours its first tagged picture of each item carried (`jvl_first_tag`, reset by
  every format callback). Steps: delayed HDR10, SDR, rapid switches (stream to file, file to stream, HDR file
  to a slow SDR stream), `stop()` in the middle of the colour read, then a next open. Pass: each item's first
  picture has its own colours (PQ only on the HDR10 items, no HDR data on an SDR picture), the item last opened
  is the one playing, no picture after `stop()`, no crash.
- **Android, real phone (`ExoPlayerEngine` and the state holder).** `sample-host` of playback-ui (`GateService`,
  `GateActivity`), started by the script with `am`, media served by this computer through `adb reverse` (no
  test file on the phone), the package uninstalled at the end, the adb server never restarted, the PIN never
  typed (a locked phone is `BLOCKED`; only Picture-in-Picture needs the screen unlocked). Phases: `idle`
  (context switches of every thread of the process from `/proc/self/task` in a window with no engine, no
  media, playing, paused, ended), `call` (a call cannot be placed: the audio mode is set as a call does,
  `MODE_RINGTONE`, `MODE_IN_COMMUNICATION`, `MODE_IN_CALL`; pause time, no start during the call, no resume
  after it; `MODE_IN_CALL` needs a privileged app and is reported `BLOCKED`; on an emulator `adb emu gsm
  call` repeats it with the real telephony stack), `countdown` (the "next episode" countdown on the real
  clock: 10 down to 1 a second apart, the next item after 10 s, and a pause that stops the count and is not
  counted), `pip` (Picture-in-Picture, progress every 10 s and playback going on), `background` (screen off
  from the host with `KEYCODE_SLEEP`, progress every 10 s and playback going on). A run leaves the phone
  locked after `background`.
- **Google TV (same engine and screen).** `tools/playback-device-gate.sh tv <fixtures> <adb serial> <out>`
  (`<tv-address>:5555` style serial; the TV is shared, so the host takes the TV only in its assigned slot):
  the `idle` phase as on the phone, and `tvcountdown` (`GateTvActivity`: the real `PlayerScreen` in the TV form
  over the Media3 engine, the countdown on the real clock). The host first checks with `dumpsys window`
  that this app has the focus and sends `input keyevent DPAD_*` (right, down, left, up) every 0.6 s only while it
  has; a lost focus stops the keys (`BLOCKED`). Pass: 10 down to 1 a second apart, the next item after 10 s, and
  the activity received at least five direction keys (counted in `dispatchKeyEvent`): moving the focus does
  not restart or stop the count. Only the sample-host package is installed and it is uninstalled at the end.

**Before a Windows app ships on the tag**

- **Windows laptop, Canvas path.** Nothing is installed on the laptop and no development tool (no Java): the
  harness (`sample-host/desktop`, `GateKt`, script `gate/windows.script`, the same steps without the native
  layer, judged by the colours of the layout of the first drawn picture) is packaged by CI on a Windows runner as a `jpackage`
  app-image that carries its own Java runtime (DEV identity, `KSPlaybackGate`, never an installer of a PROD
  identity), and run with `node scripts/win-test.mjs run-ui-task
  kotlin/playback-engine/sample-host/desktop/gate/windows-gate.ps1 'C:\ks-windows-test\playback\status.txt' 600 --
  -App ... -Fixtures ... -Vlc ... -Script ...` (status contract; files only under
  `C:\ks-windows-test\playback`; the libVLC folder is the bundled one). The script and the harness are written
  and the script runs on the Mac with `JAIPLAYER_VIDEO_LAYER=0` (the same Canvas path); the app-image
  build in CI and the run on the laptop are not done.

## Measuring (no device)

`tools/playback-fixtures.sh <folder>` makes the test media (SDR and HDR10, index at the start or the
end, HLS in MPEG-TS and fMP4). `tools/playback-open-harness.sh open|poll <fixtures> <libVLC folder> <out>`
runs `RealVlcHarnessTest` on this computer against a local server that delays every answer:
`open` times `open()` to the first picture and checks that picture's colours; `poll` counts libVLC
calls per second in each state. Run on a build and on its baseline, alternating, and keep the raw
lines. The results of 2026-12-14 are in the 2026-12-14 REV-20261214-05 block of the private review.
Device runs (Pixel, Google TV, Mac, Windows) use the same media with `JAIPLAYER_PERF=1`.

## Checked

2026-11-29, a minimal host app with R8 on the API 36 phone emulator, against local https servers
with self-signed keys: the right key plays MP4 (with a seek by byte range) and HLS (playlist and
segments); another key gives `Untrusted` with **no request reaching the server**; so does plain
http, and a redirect to a server with another key (nothing reached it); 403 gives `Unauthorized`,
a self-signed server without pins `Untrusted`, no server `Network`, a missing file `CannotOpen`.
With a server that demands an authorization header: HLS and MP4 play with it on every request (no
request refused), and without it `Unauthorized`.
Media3 asks a refused address up to four times before reporting.

Desktop, 2026-11-29, local https servers with self-signed keys: unit tests of the TLS checks and of
the proxy (local address only, right key, wrong key with no request sent, ranges, HLS rewriting,
redirects, the secret enforced, closing); with the bundled libVLC on the Mac, a pinned MKV that needs
an authorization header plays and seeks forward and back, HLS plays, and another key gives
`Untrusted` with no request reaching the server. CI runs the unit tests on macOS and Windows; the
libVLC tests need a media file and run only on the Mac.

Not checked: subtitle links under pins on Android, a real device, libVLC playback of pinned media
on Windows.

## Desktop pinned streams

libVLC 3 cannot be told to trust one key: its TLS options are a directory of trusted certificates
(`gnutls-dir-trust`) and the system's trust (`gnutls-system-trust`, and Secure Transport on macOS);
none takes a key hash, each still checks the host name, and a certificate accepted that way is not a
pin. Its media callbacks carry one stream, so they cannot fetch HLS segments. The module therefore
runs a loopback proxy (owner's approval, 2026-11-29; `net/PinnedProxy.kt`), and the desktop engine
gives libVLC an address on it instead of the server's:

- It listens on `127.0.0.1` only, on a random port.
- Every address starts with a random 128-bit secret made for that one piece of media. A request
  without it is answered 403 and nothing is fetched. Only `GET` and `HEAD`, and only addresses the
  engine or a fetched playlist registered, are served: it cannot be asked for another server.
- It connects to the server with the same pin check as everywhere else and adds the host's headers.
  libVLC never gets the server's address or the headers.
- Byte ranges pass through, so seeking works. HLS playlists are rewritten so that segments, keys and
  other renditions come back through it. http(s) subtitle links go through it too.
- It writes no log, and the engine runs libVLC quietly.
- It ends, with its connections, when other media opens, on `stop()` and on `release()`.

Limits: another program that can read this process's memory, or a diagnostic libVLC log
(`JAIPLAYER_VLC_LOG`, which needs a replaced libVLC), would see the local address, which works only
while that media is open. A computer set to send even `127.0.0.1` through a system HTTP proxy was
not tried. Redirects are followed by the proxy, each to a pinned https server only. A DASH manifest
is not rewritten.

## Size a desktop host adds

On macOS: the bundled libVLC 50 MB on disk (measured 2026-11-29), the module's jar 0.2 MB, JNA
1.9 MB, the video layer 60 KB, and about 21 MB of Compose and coroutine jars for a host that has
none ([Playback module](playback-module.md#what-the-host-app-inherits)). Android: a minimal host app
with R8 is 2.5 MB.
