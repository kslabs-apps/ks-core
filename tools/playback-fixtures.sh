#!/usr/bin/env bash
# Makes the media the playback harness (RealVlcHarnessTest) plays: SDR and HDR10 files, and HLS
# in MPEG-TS and fMP4, with silent audio. Needs ffmpeg with libx264 and libx265 (the dev Mac).
# Usage: tools/playback-fixtures.sh <output folder>
set -euo pipefail
out="${1:?usage: playback-fixtures.sh <output folder>}"
mkdir -p "$out/hls-sdr" "$out/hls-hdr"
cd "$out"
q=(-hide_banner -loglevel error -y)
ffmpeg "${q[@]}" -f lavfi -i testsrc2=size=854x480:rate=24 -f lavfi -i anullsrc=r=48000:cl=stereo -f lavfi -i anullsrc=r=44100:cl=mono -t 60 \
  -map 0:v -map 1:a -map 2:a -c:v libx264 -preset veryfast -pix_fmt yuv420p -g 48 -c:a aac -b:a 64k \
  -metadata:s:a:0 language=eng -metadata:s:a:1 language=hin -movflags +faststart sdr-faststart.mp4
ffmpeg "${q[@]}" -f lavfi -i testsrc2=size=640x360:rate=24 -f lavfi -i anullsrc=r=48000:cl=stereo -t 5 \
  -c:v libx264 -preset veryfast -pix_fmt yuv420p -g 24 -c:a aac -b:a 48k -movflags +faststart short.mp4   # the device gate's countdown
ffmpeg "${q[@]}" -i sdr-faststart.mp4 -c copy sdr-moovend.mp4   # the index at the end
ffmpeg "${q[@]}" -f lavfi -i testsrc2=size=854x480:rate=24 -f lavfi -i anullsrc=r=48000:cl=stereo -t 30 \
  -c:v libx265 -preset veryfast -pix_fmt yuv420p10le \
  -x265-params "colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1):max-cll=1000,400:log-level=error:keyint=48" \
  -c:a aac -b:a 64k hdr10-raw.mkv
# The container itself must say PQ and BT.2020 (the Matroska colour element, the MP4 colr box).
tags=(-color_primaries bt2020 -color_trc smpte2084 -colorspace bt2020nc)
ffmpeg "${q[@]}" -i hdr10-raw.mkv -c copy "${tags[@]}" hdr10.mkv
ffmpeg "${q[@]}" -i hdr10.mkv -c copy "${tags[@]}" -tag:v hvc1 -movflags +faststart hdr10.mp4
rm -f hdr10-raw.mkv
ffmpeg "${q[@]}" -i sdr-faststart.mp4 -t 30 -map 0:v -map 0:a:0 -c copy -f hls -hls_time 4 -hls_list_size 0 \
  -hls_segment_filename 'hls-sdr/seg%d.ts' hls-sdr/index.m3u8
ffmpeg "${q[@]}" -i hdr10.mp4 -c copy -f hls -hls_time 4 -hls_list_size 0 -hls_segment_type fmp4 \
  -hls_fmp4_init_filename init.mp4 -hls_segment_filename 'hls-hdr/seg%d.m4s' hls-hdr/index.m3u8
echo "fixtures in $out"
