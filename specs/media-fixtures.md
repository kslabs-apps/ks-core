---
type: Reference
title: Media fixtures
description: The synthetic fixture corpus and ffprobe baselines the clean-room media engine is tested against, how they are made, where FFmpeg may run, and the guard that keeps it out of build jobs.
tags: [media, fixtures, testing, ffprobe, oracle, clean-room]
---

# Media fixtures

Phase 0 of the [FFmpeg-free media engine](plan-media-engine.md) (section 6, "Tests"). The tool, the baseline schema and the catalogue are in `tools/media-fixtures/` (its `README.md` is the reference for the schema); this file records the rules.

## What there is
- **Core corpus**, committed to `kotlin/media-core/src/test/resources/fixtures/`: about 30 files and 0.4 MB (budget 1 MB, checked by the generator and a test). MP4 (moov at the end and at the front, fragmented, B-frames with an edit list, HEVC, HLG), Matroska and WebM (H.264, HEVC, AV1, VP9; AAC, Opus, FLAC, AC-3, E-AC-3; three audio and three subtitle tracks with languages and flags; chapters; HDR10 with mastering display and MaxCLL), M4A and M4B, FLAC, Ogg Vorbis, Ogg Opus, MP3 with tags, and hostile files (truncated, lying sizes, Tracks after the first Cluster, empty, random, text named `.mp4`).
- **Extended corpus**, made locally into the git-ignored `tools/media-fixtures/out/`: about 36 more files (MOV, ProRes, TS with a timestamp wrap, AVI, 3GP, WAV, ALAC, DTS, 7.1, 10-bit, rotation, anamorphic, VFR, unknown-size Matroska, attachments, cover art).
- **A `baseline.json` per fixture** (`ks-media-baseline/1`): container, tracks, codec ids, durations, packet counts and sizes, languages, flags, chapters, tags and HDR flags, from ffprobe, plus box and element structure read from the bytes. The probe tests of `media-core` compare against it.

## Rules
- **Synthetic only.** Test patterns and tones we generate; no copyrighted media.
- **FFmpeg as a test oracle only** (D42, Q4). `generate.mjs` runs `ffmpeg` and `ffprobe` as programs on the dev Mac; `oracle.test.mjs` runs `ffprobe` and skips itself where it is absent. No normal test needs FFmpeg. FFmpeg's source is never read ([clean-room rule](clean-room.md)).
- **FFmpeg never in a build.** Jobs that build, sign or publish an artifact run `tools/media-fixtures/no-ffmpeg-on-path.sh` first and fail if `ffmpeg`, `ffprobe`, `ffplay`, `vlc` or `cvlc` is on `PATH`. A separate test-only `media-oracle` job may have them. The script is not wired into a workflow yet: a runner image may already carry FFmpeg, so it is wired, with a look at that job's `PATH`, in the change that adds the job.
- **Regenerate, then commit files and baselines together.** The output is deterministic on one FFmpeg version; each baseline records the file's SHA-256, and a test fails when they differ.
- **A fixed bug adds its fixture.** A parser or engine fix that needs a file adds it to `tools/media-fixtures/lib/corpus.mjs` (core tier only if it stays tiny), with its regression test marked `// issue: KU-0xx` ([issue tracking](issues.md)).

## Commands
```bash
node tools/media-fixtures/generate.mjs --committed   # core corpus (dev Mac)
node tools/media-fixtures/generate.mjs               # whole corpus into tools/media-fixtures/out/
npm run test:media-fixtures                          # corpus checks; the oracle part needs ffprobe
```

## Not covered yet
Dolby Vision, PGS and VobSub, HLS segment folders, TrueHD and DTS-HD, HDR10+ dynamic metadata, DRM, and layouts only our own muxer can write. Each is added with the parser that needs it.
