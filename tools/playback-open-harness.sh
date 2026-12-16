#!/usr/bin/env bash
# The desktop stream-open and idle-polling measurements (AST-047, AST-042) on the real libVLC, no
# device: time from open() to the first picture over a local server with an injected delay, and
# libVLC calls per second in each state. Run it on a build and on its baseline, alternating, and
# keep the raw lines (specs/playback-contract.md, "Measuring").
# Usage: tools/playback-open-harness.sh <open|poll> <fixtures folder> <libVLC folder with lib/ and plugins/> <output file>
# The libVLC folder is what `bundleVlc` makes: build/vlc-resources/common/vlc in a desktop app or sample host.
# Env: KS_HARNESS_RUNS (5), KS_HARNESS_DELAYS_MS ("0,150"), KS_HARNESS_ONLY (part of a scenario name).
set -euo pipefail
mode="${1:?open|poll}"; fixtures="${2:?fixtures}"; vlc="${3:?libVLC folder}"; out="${4:?output file}"
cd "$(dirname "$0")/../kotlin/playback-engine"
KS_HARNESS="$mode" KS_FIXTURES="$fixtures" KS_REAL_VLC="$vlc" KS_HARNESS_OUT="$out" \
  ./gradlew -q --console=plain cleanDesktopTest desktopTest --no-build-cache --tests '*RealVlcHarnessTest*' >/dev/null
echo "wrote $out"
