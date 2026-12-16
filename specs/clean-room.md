---
type: Policy
title: Clean-room rule for media work
description: The rule every session follows when writing media code (containers, parsers, subtitles, decoders): own code from free public specifications or the OS's own codecs, never the source of FFmpeg, libav, libVLC or Media3's extractors, how sources are recorded, and what a reviewer checks.
tags: [media, clean-room, licences, review, policy]
---

# Clean-room rule for media work

Owner-approved 2026-12-14 (decision D42: strict clean-room, FFmpeg only as a test oracle). It applies to every session and subagent that writes or reviews code in `media-core`, `media-os`, the Rust `media` feature, and any later media module of ks-utility or an app. The plan is [FFmpeg-free media engine](plan-media-engine.md), section 0; this file is the rule itself.

## What the code may come from
1. **Free public specifications**, read as documents (list in the plan, section 0: Matroska RFC 9559/8794, ISO base media file format, Apple QuickTime File Format, ITU-T H.222.0, HLS RFC 8216, FLAC RFC 9639, Opus RFC 6716/7845, Xiph Vorbis and Ogg RFC 3533, AV1 and VP9 bitstream specifications, ATSC A/52, ETSI TS 102 114, WebVTT, public SubRip and ASS descriptions). Nothing is bought without the owner's approval.
2. **The operating system's own codecs and frameworks** (Android MediaCodec, AudioToolbox, VideoToolbox, ImageIO, Media Foundation, WIC), called through our own thin bridge.
3. **Our own bytes**: files we generate ourselves from synthetic signals (fixtures), and what we observe in them.

## Never
- Open, search, quote or paraphrase the source code of FFmpeg, libav\*, libVLC, GStreamer, mpv, libopus, libvpx, dav1d, libass, or Media3's extractors and native decoder extensions: not on GitHub, in code search, blame, mailing-list patches, blog posts or answers that reproduce it.
- Copy a table (window, Huffman, quantiser, scale-factor) from anywhere but the specification's own table.
- Link, bundle, or call those libraries from code we ship, or ship an FFmpeg or libVLC binary, library or sidecar in a module that has left them behind.

## FFmpeg as a test oracle only
FFmpeg, ffprobe and VLC may run **as programs**, never as code we read or link, in two places:
- on the owner's dev Mac, to learn what a file contains, to make fixtures from our synthetic signals, and to compare our output (packet lists, decoded PCM, frame checksums) with theirs;
- in a test-only CI job, which installs the program in the job, writes nothing it makes into an artifact, and is not part of any release workflow.

Their user documentation (option and format lists) may be read.

## Codecs
- **Patented codecs** (H.264, HEVC, AAC, AC-3, E-AC-3, DTS): decoded only by the operating system's decoders. We parse their containers and headers (parameter sets, slice headers, frame headers) from the free specifications, and we write no decoder for them. Plan phases 3 and 4 name AC-3, E-AC-3 and DTS decoders of our own; they are held until the owner decides again (D42).
- **Royalty-free codecs** (VP9, AV1, Opus, FLAC, Vorbis): we may write our own decoders, from the specification only.

## How a session records its sources
Each media module has a `SOURCES.md` at its root: a table of **file or component, document and version, sections or table numbers, date, session**. Every source file also starts with a `spec:` header naming document, version and section (`// spec: RFC 9559 §5.1.4 (Cluster)`; constant tables carry the specification's table number). A component with no row or no header is not merged.

Other rules for the session:
- A session that has read source of one of those projects in its context does not write the component it read about. It records that in `specs/progress.md`, and another session writes it.
- Subagent prompts for media work include the "Never" list above verbatim, like the graphify rule.
- Honest limit: models such as Claude were trained on public code, so resemblance cannot be ruled out by a rule alone. The mitigations are spec-first structure, spec-traced tables, `SOURCES.md` and the review below. No automated similarity scan is run, because running one means handling the source.

## What a reviewer checks
For each new media component, before the owner's DEV build gate:
1. Every file has a `spec:` header and a `SOURCES.md` row; the document is on the free list (or the owner approved it).
2. The code follows the specification's own structure and names (its boxes, elements, syntax tables), not another implementation's.
3. Every constant table traces to a specification table; no unexplained constants.
4. No patented-codec decoder; no FFmpeg, libav or libVLC call, string or file in shipped code.
5. Tests use our own fixtures; FFmpeg appears only in the oracle test job, never in the main build.
6. Nothing copied from a session's context of third-party source (the session said so in `specs/progress.md` if it had read any).

## The artifact scan
An app that has left FFmpeg and libVLC behind switches on `"no-ffmpeg": true` in its `ks-suite-check.json`; the release then scans every built file and fails on any FFmpeg, libav or libVLC library, program or text. See [ks-suite-check](suite-check.md#the-artifact-scan).
