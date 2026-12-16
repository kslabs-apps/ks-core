#!/usr/bin/env bash
# PATH guard (D42 Q4, specs/plan-media-engine.md section 6): a job that builds, signs or publishes
# a DEV or production artifact must not find FFmpeg, ffprobe or VLC on PATH, so shipped code can
# never find one by accident and an artifact provably contains none.
# Run as the first step of every release and DEV-build job; exit 1 if any is found.
# The one allowed place for them is a separate test-only job (`media-oracle`) that only makes or
# compares fixtures and uploads nothing it makes as a release artifact.
set -u
found=0
for tool in ffmpeg ffprobe ffplay vlc cvlc; do
  if path="$(command -v "$tool" 2>/dev/null)"; then
    echo "no-ffmpeg-on-path: $tool found at $path" >&2
    found=1
  fi
done
if [ "$found" = 1 ]; then
  echo "no-ffmpeg-on-path: FFmpeg and VLC are test oracles on the dev Mac only; remove them from this job's PATH." >&2
  exit 1
fi
echo "no-ffmpeg-on-path: ok (no ffmpeg, ffprobe, ffplay, vlc or cvlc on PATH)"
