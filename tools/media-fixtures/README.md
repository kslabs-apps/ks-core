# media-fixtures

The fixture corpus and baselines for the clean-room media engine ([plan](../../specs/plan-media-engine.md), phase 0; [clean-room rule](../../specs/clean-room.md); owner decision D42). Everything here is test tooling: nothing in this folder ships in an app.

- **Synthetic only.** Picture: lavfi `testsrc2` (colour bars, a moving counter). Sound: sine tones, a different frequency on every channel. Subtitles and chapters: text written in `lib/corpus.mjs`. No copyrighted media.
- **FFmpeg is a test oracle, on the dev Mac only.** `generate.mjs` runs `ffmpeg` to make the files and `ffprobe` to record what is in them. They are programs we run; their source is never read, and they are never linked, bundled or called by shipped code. **Never in a job that builds, signs or publishes an artifact** (see "PATH guard" below).
- **Two corpora from one catalogue** (`lib/corpus.mjs`):
  - **core** (tier `core`): about 30 files, about 400 KB, committed to `kotlin/media-core/src/test/resources/fixtures/`. Budget 1 MB (the generator and a test fail above it).
  - **extended** (tier `extended`): about 36 more files (MOV, ProRes, TS, AVI, 3GP, WAV, ALAC, DTS, 7.1, 10-bit, rotation, anamorphic, VFR, timestamp wrap, unknown-size Matroska, attachments and more), made locally into `tools/media-fixtures/out/` (git-ignored), about 3 MB.

## Commands

```bash
node tools/media-fixtures/generate.mjs --committed   # rebuild the committed core corpus (dev Mac)
node tools/media-fixtures/generate.mjs               # rebuild the whole corpus into tools/media-fixtures/out/
node tools/media-fixtures/generate.mjs --list        # the catalogue
node tools/media-fixtures/generate.mjs --only mp4-fragmented.mp4,webm-vp9-opus.webm [--out DIR] [--keep-going]
npm run test:media-fixtures                          # the corpus checks; the oracle part runs only where ffprobe exists
bash tools/media-fixtures/no-ffmpeg-on-path.sh       # the PATH guard
```

Regenerating is deterministic on the same FFmpeg version (one thread, bit-exact flags): the same command gives the same bytes. A new FFmpeg version may give different bytes; then regenerate and commit files and baselines together (a test checks that each baseline belongs to its file's hash).

## Layout of a corpus folder

```
fixtures/
  manifest.json                  every fixture: file, tier, category, kind, description, size, sha256, madeBy (the command), baseline
  mp4-h264-aac.mp4               the fixture
  mp4-h264-aac.mp4.baseline.json its baseline (schema below)
  ...
```

A Kotlin test reads `fixtures/manifest.json` from the test classpath (`src/test/resources/fixtures/`), then each `<file>.baseline.json` beside it. Set `KS_MEDIA_FIXTURES_DIR` (to `tools/media-fixtures/out`) to run the same tests over the extended corpus; the folder has the same layout.

## Baseline schema `ks-media-baseline/1`

One JSON object per fixture. Facts come from **ffprobe** (the oracle) unless marked **bytes**: those come from this tool's own tiny box and EBML walkers (`lib/structure.mjs`, written from ISO/IEC 14496-12 and RFC 8794/9559), because ffprobe does not print them. All times are integer **microseconds** (`...Us`), as ffprobe prints them (six decimals), so the baseline has no float noise. `null` means "ffprobe says unknown or absent", never "zero".

```jsonc
{
  "schema": "ks-media-baseline/1",
  "file": "mkv-h264-aac-multitrack.mkv",
  "kind": "valid",                  // "valid": compare exactly. "hostile": see below
  "size": 19446,                    // bytes
  "sha256": "…",                    // of the file, so a baseline can never belong to another file
  "oracle": { "tool": "ffprobe", "version": "9.0.2", "ok": true },   // ok=false: ffprobe refused the file
  "structure": {                    // bytes. Absent for files that are neither ISO BMFF nor Matroska
    // ISO BMFF:
    "topLevel": ["ftyp", "moov", "free", "mdat"],   // top-level box types in file order
    "fragmented": false,                            // a moof box, or mvex in moov
    "moovBeforeMdat": true,                         // false = "moov at the end"
    // Matroska / WebM:
    "docType": "matroska",                          // or "webm"
    "segmentChildren": ["SeekHead", "Void", "Info", "Tracks", "Chapters", "Tags", "Cluster", "Cues"],
                                                    // Segment child order; only the first Cluster is listed
    "clusterCount": 2,
    "tracksBeforeFirstCluster": true,               // false = the KU-042 layout
    "segmentSizeKnown": true,                       // false = live stream, unknown-size Segment
    "codecIds": [{ "trackNumber": 1, "codecId": "V_MPEG4/ISO/AVC" }]   // CodecID of each TrackEntry, in order
  },
  "container": {                    // null when oracle.ok is false
    "kind": "mp4",                  // mp4 | mov | 3gp | matroska | webm | ogg | flac | mp3 | adts | mpegts | wav | avi
    "ffprobeFormat": "mov,mp4,m4a,3gp,3g2,mj2",
    "brand": "isom",                // ISO BMFF major brand, else null
    "durationUs": 1023000,
    "startTimeUs": 0,
    "trackCount": 7                 // equals tracks.length
  },
  "tags": { "title": "…" },         // file-level metadata, only: title artist album album_artist genre date track disc comment composer description copyright
                                    // (keys lower-case; Ogg comments, which ffprobe puts on the stream, are copied up)
  "tracks": [                       // in ffprobe order = the order the container lists its tracks
    {
      "index": 0,
      "kind": "video",              // video | audio | subtitle | attachment | data
      "codec": "h264",              // ffprobe codec_name (h264 hevc av1 vp9 vp8 aac opus flac vorbis ac3 eac3 dts mp3 alac pcm_s16le
                                    // subrip ass webvtt mov_text …)
      "codecTag": "avc1",           // ISO BMFF / AVI sample-entry fourcc; null in Matroska and where ffprobe shows none
      "containerCodecId": "V_MPEG4/ISO/AVC",   // bytes: Matroska CodecID; null elsewhere
      "profile": "High", "level": 10,
      "durationUs": 1000000,        // the stream's, else its DURATION tag; null for live Matroska
      "startTimeUs": 0,
      "language": "eng",            // as stored (ISO 639-2, so "hin"); "und" is kept; null when absent
      "title": null,                // the track's title tag; null when absent. (MP4 handler names are not titles)
      "default": true, "forced": false, "hearingImpaired": false,
      "attachedPicture": false,     // cover art stored as a video stream
      "packetCount": 12, "keyframeCount": 2,   // every audio packet is a keyframe. null when ffprobe lists no packets
      "payloadBytes": 6549,         // sum of the packet sizes
      "firstTimestampUs": 0, "lastTimestampUs": 917000,   // smallest and largest pts (dts when no pts); AAC priming gives a negative first
      "video": {                    // kind video only
        "width": 128, "height": 96,
        "frameRate": "12/1",        // avg_frame_rate, reduced; compare as a number within 0.5 percent
        "pixelFormat": "yuv420p", "bitDepth": 8, "sampleAspectRatio": "1:1",
        "rotation": 0,              // degrees, as ffprobe's display matrix reports them
        "colour": { "primaries": null, "transfer": null, "matrix": null, "range": "tv" },
                                    // the container's signalling (stream level); null = unspecified
        "bitstreamColour": { … },   // the same four fields from the first decoded frame (VUI, OBU); null if not probed
        "hdr": {                    // container signalling and first frame, together
          "summary": "sdr",         // sdr | hlg | hdr10 | hdr10-plus | dolby-vision
          "pq": false, "hlg": false,
          "masteringDisplay": false, "contentLightLevel": false,
          "dolbyVision": false, "hdr10Plus": false,
          "maxContentLight": null, "maxAverageLight": null
        }
      },
      "audio":    { "sampleRate": 44100, "channels": 2, "channelLayout": "stereo", "bitDepth": null },   // kind audio only; bitDepth is the coded depth for lossless/PCM, else null
      "subtitle": { "format": "text" },                       // kind subtitle only: text | bitmap | other
      "attachment": { "fileName": "note.txt", "mimeType": "text/plain" }   // kind attachment only
    }
  ],
  "chapters": [{ "startUs": 0, "endUs": 350000, "title": "Intro" }]
}
```

### How the probe tests compare

| Field | Rule |
|---|---|
| `container.kind`, `brand`, `trackCount`, every track's `kind`, `codec`, `codecTag`, `containerCodecId`, `language`, `title`, flags, `width`, `height`, `sampleRate`, `channels`, `channelLayout`, `hdr.*`, `structure.*`, chapter titles | exact |
| `durationUs`, `startTimeUs`, chapter `startUs`/`endUs`, `firstTimestampUs`, `lastTimestampUs` | within 1 ms in Matroska (its own resolution), 50 ms for container durations (ffprobe takes the longest track), 1 microsecond for everything else; a test may widen this with a stated reason |
| `packetCount`, `keyframeCount`, `payloadBytes` | exact: they are what a demuxer must return |
| `frameRate` | as a number, within 0.5 percent (fragmented MP4 gives odd ratios) |
| `profile`, `level` | informative until the codec parsers exist |

**Hostile files** (`kind: "hostile"`): our own byte mutations of core fixtures (truncated, a box that claims 2 GB, an element larger than the file, Tracks after the first Cluster, a size-0 box, an empty file, random bytes, text named `.mp4`). `oracle.ok: false` means ffprobe refused the file, and our probe must return a typed `MediaError`. Otherwise ffprobe's answer is *a* best effort, not a requirement: the probe must never throw past its API, hang or allocate past its limits, and its tracks must be a subset of the baseline's (for example `mkv-tracks-after-cluster.mkv`: ffprobe lists no tracks, the plan says our engine must fail clearly, `PlaybackState.unsupportedLayout`).

## The core corpus

Run `node tools/media-fixtures/generate.mjs --list`, or read `fixtures/manifest.json` (`description` and `madeBy`, the exact ffmpeg command, per file). In short:

| Group | Files |
|---|---|
| MP4 | H.264+AAC with moov at the end and at the front; fragmented MP4; B-frames with an edit list; HEVC+AAC (hvc1); HEVC 10-bit HLG; mov_text subtitle track; M4A with tags (Hindi and Latin); M4B with three chapters |
| Matroska / WebM | H.264 with three audio (eng, hin, fra), three subtitle tracks (SRT, ASS with Devanagari, WebVTT; default and forced flags), three chapters, Devanagari title; VP9+Opus WebM; AV1+Opus WebM; HEVC+FLAC; HEVC and AV1 10-bit HDR10 with mastering display and MaxCLL/MaxFALL; audio-only AC-3 5.1 + E-AC-3 |
| Audio files | FLAC with tags; Ogg Vorbis; Ogg Opus; MP3 with ID3v2 |
| Hostile | see above |

**Not covered, on purpose:** Dolby Vision (FFmpeg cannot make a stream; needs a hand-built `dvcC`/`dvvC` record, to be added with the Dolby Vision parser), PGS and VobSub bitmap subtitles (no encoder), HLS playlists with segments (a folder, not a file), TrueHD and DTS-HD, HDR10+ dynamic metadata, DRM-encrypted tracks, Matroska with looping SeekHeads and other layouts that only our own writer can make (to be added as `media-core` grows its own muxer and mutation helpers). Add a fixture to `lib/corpus.mjs` when a parser phase needs one, then regenerate.

## PATH guard (CI)

`no-ffmpeg-on-path.sh` exits 1 if `ffmpeg`, `ffprobe`, `ffplay`, `vlc` or `cvlc` is on `PATH`. **CI jobs that build, sign or publish a DEV or production artifact must run it as their first step**, and no such job may install FFmpeg. The only allowed place is a separate test-only job (plan, section 6: `media-oracle`) that makes or compares fixtures and uploads nothing as a release artifact. It is not wired into a workflow yet: a GitHub runner image may already carry FFmpeg, so wire it where a job's PATH has been looked at, in the same change that adds the job. The artifact scan (`ks-suite-check`'s `no-ffmpeg`, [clean-room](../../specs/clean-room.md)) checks the other end: that no built file contains FFmpeg.

The tests here do not need FFmpeg except `oracle.test.mjs`, which skips itself when `ffprobe` is absent, so `npm run test:media-fixtures` is safe in any job.
