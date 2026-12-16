// The fixture catalogue: every file the generator makes, and how.
// Synthetic only: lavfi test patterns (testsrc2) and sine tones, text we write here. No
// copyrighted media. FFmpeg runs as a program on the dev Mac (D42 Q4); it is never used in a
// build or release job and nothing it makes ships in an app.
//
//   tier "core"      committed to kotlin/media-core/src/test/resources/fixtures/ (tiny)
//   tier "extended"  made locally into tools/media-fixtures/out/ (git-ignored)
//   kind "hostile"   mutated by our own code from a core fixture (generate.mjs applies `derive`)
import { moveTracksAfterFirstCluster, mkvSegment } from './structure.mjs'

// ---- Sources ----
const video = (size = '128x96', rate = 12, dur = 1) => ['-f', 'lavfi', '-i', `testsrc2=size=${size}:rate=${rate}:duration=${dur}`]
/** Stereo: f on the left, 1.5 f on the right, so swapped channels show in a test. */
const sine = (f = 440, rate = 44100, dur = 1) => ['-f', 'lavfi', '-i',
  `sine=frequency=${f}:sample_rate=${rate}:duration=${dur}[l];sine=frequency=${f * 1.5}:sample_rate=${rate}:duration=${dur}[r];[l][r]join=inputs=2:channel_layout=stereo`]
const mono = (f = 440, rate = 44100, dur = 1) => ['-f', 'lavfi', '-i', `sine=frequency=${f}:sample_rate=${rate}:duration=${dur}`]
const LAYOUT_CHANNELS = { mono: 1, stereo: 2, '5.1': 6, '7.1': 8 }
/** One sine per channel, a different frequency on each, so a wrong channel order is audible in a test. */
const tones = (layout, rate = 48000, dur = 1) => {
  const n = LAYOUT_CHANNELS[layout]
  const parts = Array.from({ length: n }, (_, i) => `sine=frequency=${220 * (i + 1)}:sample_rate=${rate}:duration=${dur}[c${i}]`)
  const join = Array.from({ length: n }, (_, i) => `[c${i}]`).join('') + `join=inputs=${n}:channel_layout=${layout}`
  return ['-f', 'lavfi', '-i', parts.join(';') + ';' + join]
}

// ---- Encoders (small, deterministic enough: one thread, a keyframe every 6 frames) ----
const H264 = ['-c:v', 'libx264', '-preset', 'veryfast', '-crf', '34', '-pix_fmt', 'yuv420p', '-g', '6', '-bf', '0', '-threads', '1']
const H264_B = ['-c:v', 'libx264', '-preset', 'veryfast', '-crf', '34', '-pix_fmt', 'yuv420p', '-g', '6', '-bf', '2', '-profile:v', 'main', '-threads', '1']
const x265 = (extra = '') => `keyint=6:min-keyint=6:log-level=error:pools=1:frame-threads=1${extra}`
const HEVC = ['-c:v', 'libx265', '-preset', 'ultrafast', '-crf', '36', '-pix_fmt', 'yuv420p', '-x265-params', x265()]
const AV1 = ['-c:v', 'libsvtav1', '-crf', '50', '-preset', '12', '-g', '6', '-pix_fmt', 'yuv420p']
const VP9 = ['-c:v', 'libvpx-vp9', '-crf', '48', '-b:v', '0', '-g', '6', '-deadline', 'realtime', '-cpu-used', '8', '-threads', '1']
const VP8 = ['-c:v', 'libvpx', '-crf', '30', '-b:v', '300k', '-g', '6', '-deadline', 'realtime', '-cpu-used', '8', '-threads', '1']
const AAC = ['-c:a', 'aac', '-b:a', '24k']
const OPUS = ['-c:a', 'libopus', '-b:a', '24k']
const FLAC = ['-c:a', 'flac', '-compression_level', '5']
const AC3 = ['-c:a', 'ac3', '-b:a', '96k']
const EAC3 = ['-c:a', 'eac3', '-b:a', '96k']
const meta = (stream, key, value) => [`-metadata:s:${stream}`, `${key}=${value}`]
const lang = (stream, code) => meta(stream, 'language', code)

// ---- Text we write (aux files) ----
const SRT_EN = '1\n00:00:00,100 --> 00:00:00,500\nHello, KS fixture.\n\n2\n00:00:00,600 --> 00:00:00,950\nSecond line\nwith two rows.\n'
const SRT_HI = '1\n00:00:00,100 --> 00:00:00,500\nनमस्ते, यह एक परीक्षण है।\n\n2\n00:00:00,600 --> 00:00:00,950\nदूसरी पंक्ति\n'
const VTT_FR = 'WEBVTT\n\n00:00.100 --> 00:00.500\nBonjour, fixture.\n\n00:00.600 --> 00:00.950 line:90% align:center\nDeuxième <i>ligne</i>\n'
const ASS_HI = `[Script Info]
ScriptType: v4.00+
PlayResX: 128
PlayResY: 96

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,Arial,12,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,4,4,4,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:00.10,0:00:00.50,Default,,0,0,0,,{\\i1}नमस्ते{\\i0} दुनिया
Dialogue: 0,0:00:00.60,0:00:00.95,Default,,0,0,0,,दूसरी\\Nपंक्ति
`
const chapters = (items, title) => {
  let s = ';FFMETADATA1\n'
  if (title) s += `title=${title}\n`
  for (const [start, end, name] of items) s += `[CHAPTER]\nTIMEBASE=1/1000\nSTART=${start}\nEND=${end}\ntitle=${name}\n`
  return s
}
const CH3 = chapters([[0, 350, 'Intro'], [350, 700, 'परिचय'], [700, 1000, 'Outro']], 'KS multitrack fixture – बहु-ट्रैक')
const CH3_PLAIN = chapters([[0, 400, 'One'], [400, 700, 'Two'], [700, 1000, 'Three']], 'Chaptered')

const MASTER = 'G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1)'
const HDR10_X265 = x265(`:hdr10=1:hdr10-opt=0:repeat-headers=1:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:range=limited:master-display=${MASTER}:max-cll=1000,400`)
const HLG_X265 = x265(':repeat-headers=1:colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc:range=limited')
// Container-level HDR10 signalling (Matroska Colour/MasteringMetadata, MP4 colr/mdcv/clli) is added by a second,
// stream-copy pass: -mastering_display and -content_light are input options.
const HDR10_REMUX = { remux: ['-mastering_display', MASTER, '-content_light', '1000,400'], remuxOut: colour2() }
function colour2() { return ['-color_primaries', 'bt2020', '-color_trc', 'smpte2084', '-colorspace', 'bt2020nc', '-color_range', 'tv'] }
const colour = (prim, trc, space) => ['-color_primaries', prim, '-color_trc', trc, '-colorspace', space, '-color_range', 'tv']

const f = (name, tier, category, description, args, extra = {}) => ({ name, tier, category, description, args, ...extra })
const hostile = (name, from, description, derive) => ({ name, tier: 'core', kind: 'hostile', category: 'hostile', description, from, derive })

// ---- The catalogue ----
export const FIXTURES = [
  // ===== MP4 / MOV (ISO base media file format) =====
  f('mp4-h264-aac.mp4', 'core', 'mp4', 'H.264 + AAC stereo; default muxing, so moov stands AFTER mdat', [
    ...video(), ...sine(440), ...H264, ...AAC, ...lang('a:0', 'eng')]),
  f('mp4-h264-aac-faststart.mp4', 'core', 'mp4', 'Same streams with moov BEFORE mdat (+faststart)', [
    ...video(), ...sine(440), ...H264, ...AAC, ...lang('a:0', 'eng'), '-movflags', '+faststart']),
  f('mp4-fragmented.mp4', 'core', 'mp4', 'Fragmented MP4 (empty moov, moof per keyframe), H.264 + AAC', [
    ...video(), ...sine(440), ...H264, ...AAC, ...lang('a:0', 'eng'), '-movflags', 'frag_keyframe+empty_moov+default_base_moof']),
  f('mp4-h264-bframes-editlist.mp4', 'core', 'mp4', 'H.264 main with B-frames: composition offsets and an edit list', [
    ...video(), ...sine(440), ...H264_B, ...AAC, '-movflags', '+faststart']),
  f('mp4-hevc-aac.mp4', 'core', 'mp4', 'HEVC (hvc1) + AAC', [
    ...video(), ...sine(440), ...HEVC, '-tag:v', 'hvc1', ...AAC, '-movflags', '+faststart']),
  f('mp4-hevc-hlg.mp4', 'core', 'hdr', 'HEVC 10-bit with HLG (ARIB STD-B67) and BT.2020', [
    ...video(), ...HEVC.slice(0, 8), '-pix_fmt', 'yuv420p10le', '-x265-params', HLG_X265, ...colour('bt2020', 'arib-std-b67', 'bt2020nc'), '-tag:v', 'hvc1', '-an', '-movflags', '+faststart']),
  f('mp4-mov-text-subtitle.mp4', 'core', 'mp4', 'H.264 + AAC + a mov_text (tx3g) subtitle track with a language', [
    ...video(), ...sine(440), '-f', 'srt', '-i', 'en.srt', '-map', '0', '-map', '1', '-map', '2', ...H264, ...AAC, '-c:s', 'mov_text', ...lang('s:0', 'eng')],
    { aux: { 'en.srt': SRT_EN } }),
  f('m4a-aac-tags.m4a', 'core', 'audio', 'AAC-only M4A with title, artist, album, genre, date, track tags (Hindi and Latin text)', [
    ...sine(440, 44100), ...AAC, '-metadata', 'title=सुबह का गाना (Morning)', '-metadata', 'artist=KS Test Artist', '-metadata', 'album=Fixtures', '-metadata', 'genre=Synthetic', '-metadata', 'date=2026', '-metadata', 'track=3/10', '-movflags', '+faststart', '-f', 'ipod']),
  f('m4b-chapters.m4b', 'core', 'audio', 'AAC audiobook-style file with three chapters (one Hindi title)', [
    ...sine(330, 44100, 1), '-i', 'ch.ffmeta', '-map', '0:a', ...AAC, '-map_metadata', '1', '-map_chapters', '1', '-f', 'ipod'],
    { aux: { 'ch.ffmeta': CH3_PLAIN }, keepMetadata: true }),

  // ===== Matroska / WebM =====
  f('mkv-h264-aac-multitrack.mkv', 'core', 'mkv', 'H.264, three audio tracks (eng AAC default, hin AAC mono, fra Opus), three subtitle tracks (eng SRT default, hin ASS, fra WebVTT forced), three chapters, Devanagari title', [
    ...video(), ...sine(440, 44100), ...sine(550, 44100), ...sine(660, 48000), '-f', 'srt', '-i', 'en.srt', '-i', 'hi.ass', '-f', 'webvtt', '-i', 'fr.vtt', '-i', 'ch.ffmeta',
    '-map', '0:v', '-map', '1:a', '-map', '2:a', '-map', '3:a', '-map', '4:s', '-map', '5:s', '-map', '6:s',
    ...H264, '-c:a:0', 'aac', '-b:a:0', '24k', '-c:a:1', 'aac', '-ac:a:1', '1', '-b:a:1', '16k', '-c:a:2', 'libopus', '-b:a:2', '24k',
    '-c:s:0', 'srt', '-c:s:1', 'ass', '-c:s:2', 'webvtt',
    ...lang('a:0', 'eng'), ...lang('a:1', 'hin'), ...lang('a:2', 'fra'), ...lang('s:0', 'eng'), ...lang('s:1', 'hin'), ...lang('s:2', 'fra'),
    ...meta('a:0', 'title', 'English stereo'), ...meta('a:1', 'title', 'हिन्दी'), ...meta('s:2', 'title', 'Français (forcé)'),
    '-disposition:a:0', 'default', '-disposition:a:1', '0', '-disposition:a:2', '0', '-disposition:s:0', 'default', '-disposition:s:1', '0', '-disposition:s:2', 'forced',
    '-map_metadata', '7', '-map_chapters', '7'],
    { aux: { 'en.srt': SRT_EN, 'hi.ass': ASS_HI, 'fr.vtt': VTT_FR, 'ch.ffmeta': CH3 }, keepMetadata: true }),
  f('webm-vp9-opus.webm', 'core', 'webm', 'VP9 + Opus (WebM)', [
    ...video(), ...tones('stereo', 48000), ...VP9, ...OPUS, ...lang('a:0', 'eng')]),
  f('webm-av1-opus.webm', 'core', 'webm', 'AV1 + Opus (WebM)', [
    ...video(), ...tones('stereo', 48000), ...AV1, ...OPUS]),
  f('mkv-hevc-flac.mkv', 'core', 'mkv', 'HEVC + FLAC 16-bit stereo', [
    ...video(), ...sine(440, 44100), ...HEVC, ...FLAC, ...lang('a:0', 'eng')]),
  f('mkv-hevc-hdr10.mkv', 'core', 'hdr', 'HEVC 10-bit, PQ (SMPTE ST 2084), BT.2020, mastering display and MaxCLL/MaxFALL', [
    ...video(), ...HEVC.slice(0, 8), '-pix_fmt', 'yuv420p10le', '-x265-params', HDR10_X265, ...colour('bt2020', 'smpte2084', 'bt2020nc'), '-an'], HDR10_REMUX),
  f('mkv-av1-hdr10.mkv', 'core', 'hdr', 'AV1 10-bit, PQ, BT.2020, mastering display and content light level', [
    ...video(), '-c:v', 'libsvtav1', '-crf', '50', '-preset', '12', '-g', '6', '-pix_fmt', 'yuv420p10le',
    '-svtav1-params', 'color-primaries=9:transfer-characteristics=16:matrix-coefficients=9:color-range=0:mastering-display=G(0.265,0.690)B(0.150,0.060)R(0.680,0.320)WP(0.3127,0.3290)L(1000,0.0001):content-light=1000,400',
    ...colour('bt2020', 'smpte2084', 'bt2020nc'), '-an'], HDR10_REMUX),
  f('mka-ac3-eac3.mka', 'core', 'audio', 'Audio-only Matroska: AC-3 5.1 and E-AC-3 stereo, a different tone on every channel', [
    ...tones('5.1'), ...tones('stereo'), '-map', '0:a', '-map', '1:a', '-c:a:0', 'ac3', '-b:a:0', '192k', '-c:a:1', 'eac3', '-b:a:1', '96k', ...lang('a:0', 'eng'), ...lang('a:1', 'eng')]),

  // ===== Audio files =====
  f('flac-stereo-tags.flac', 'core', 'audio', 'FLAC 16-bit stereo with Vorbis comments', [
    ...sine(440, 44100), ...FLAC, '-metadata', 'title=Tone 440', '-metadata', 'artist=KS Test Artist', '-metadata', 'album=Fixtures', '-metadata', 'date=2026']),
  f('ogg-vorbis.ogg', 'core', 'audio', 'Vorbis in Ogg (FFmpeg native encoder, experimental), with title tag', [
    ...sine(440, 44100), '-c:a', 'vorbis', '-strict', '-2', '-ac', '2', '-b:a', '64k', '-metadata', 'title=Vorbis tone']),
  f('opus-ogg.opus', 'core', 'audio', 'Opus in Ogg (.opus) with title tag', [
    ...sine(440, 48000), ...OPUS, '-metadata', 'title=Opus tone']),
  f('mp3-id3.mp3', 'core', 'audio', 'MP3 with ID3v2 tags (title, artist, album, track)', [
    ...sine(440, 44100), '-c:a', 'libmp3lame', '-b:a', '32k', '-ac', '1', '-metadata', 'title=MP3 tone', '-metadata', 'artist=KS Test Artist', '-metadata', 'album=Fixtures', '-metadata', 'track=1', '-id3v2_version', '3']),

  // ===== Separate video and audio, as a downloader fetches them (the Rust merge, plan phase 1) =====
  f('dash-h264-video.mp4', 'core', 'dash', 'Video-only fragmented MP4 (H.264), as DASH sites serve it', [
    ...video(), ...H264, '-an', '-movflags', 'frag_keyframe+empty_moov+default_base_moof']),
  f('dash-aac-audio.m4a', 'core', 'dash', 'Audio-only fragmented MP4 (AAC), as DASH sites serve it', [
    ...sine(440, 44100), ...AAC, '-vn', '-movflags', 'frag_keyframe+empty_moov+default_base_moof', '-frag_duration', '250000', '-f', 'mp4']),
  f('dash-vp9-video.webm', 'core', 'dash', 'Video-only WebM (VP9)', [...video(), ...VP9, '-an']),
  f('dash-opus-audio.webm', 'core', 'dash', 'Audio-only WebM (Opus)', [...tones('stereo', 48000), ...OPUS, '-vn', '-f', 'webm']),
  f('ts-h264-aac.ts', 'core', 'ts', 'MPEG transport stream: H.264 + AAC (ADTS), as HLS segments carry them', [
    ...video(), ...sine(440), ...H264, ...AAC, '-f', 'mpegts']),
  // ===== Hostile (our own byte mutations of the core files) =====
  hostile('truncated-mp4-60pct.mp4', 'mp4-h264-aac.mp4', 'Default-muxed MP4 cut at 60 percent: moov (at the end) is missing', (b) => b.subarray(0, Math.floor(b.length * 0.6))),
  hostile('truncated-mp4-faststart-60pct.mp4', 'mp4-h264-aac-faststart.mp4', 'Faststart MP4 cut at 60 percent: headers are there, the sample data is cut', (b) => b.subarray(0, Math.floor(b.length * 0.6))),
  hostile('truncated-mkv-mid-cluster.mkv', 'mkv-h264-aac-multitrack.mkv', 'Matroska cut in the middle of the file, mid-Cluster', (b) => b.subarray(0, Math.floor(b.length * 0.5))),
  hostile('mkv-tracks-after-cluster.mkv', 'mkv-h264-aac-multitrack.mkv', 'Matroska with the Tracks element after the first Cluster (the KU-042 layout); SeekHead now points to the wrong place', (b) => moveTracksAfterFirstCluster(b)),
  hostile('mp4-moov-size-lies.mp4', 'mp4-h264-aac-faststart.mp4', 'The moov box header claims 0x7FFFFFFF bytes, far beyond the file', (b) => {
    const out = Buffer.from(b)
    let pos = 0
    while (pos + 8 <= out.length) {
      const size = out.readUInt32BE(pos)
      if (out.toString('latin1', pos + 4, pos + 8) === 'moov') { out.writeUInt32BE(0x7fffffff, pos); return out }
      pos += size
    }
    throw new Error('no moov')
  }),
  hostile('mp4-trailing-size0-box.mp4', 'mp4-h264-aac-faststart.mp4', 'A valid MP4 plus a final `free` box with size 0 ("to the end of the file") and junk after its header', (b) =>
    Buffer.concat([b, Buffer.from([0, 0, 0, 0, 0x66, 0x72, 0x65, 0x65]), Buffer.from('junk after a size-0 box')])),
  hostile('mkv-oversized-element.mkv', 'mkv-h264-aac-multitrack.mkv', 'The Info element claims a size larger than the whole file', (b) => {
    const out = Buffer.from(b)
    const seg = mkvSegment(out)
    const info = seg.children.find((e) => e.name === 'Info')
    // Info's size field: rewrite as an 8-byte size of 2^40 (0x01 then 7 bytes).
    const sizeLen = info.dataStart - info.offset - 4
    if (sizeLen !== 1 && sizeLen !== 2 && sizeLen !== 8) { /* any length: overwrite in place with the widest value that fits */ }
    const huge = Buffer.from([0x01, 0x00, 0x00, 0x10, 0x00, 0x00, 0x00, 0x00])
    if (sizeLen === 8) { huge.copy(out, info.offset + 4); return out }
    // Not 8 bytes wide: grow the header by rebuilding the element.
    return Buffer.concat([out.subarray(0, info.offset + 4), huge, out.subarray(info.dataStart)])
  }),
  hostile('empty.mp4', null, 'A zero-byte file with a media extension', () => Buffer.alloc(0)),
  hostile('garbage.mkv', null, 'Seeded pseudo-random bytes with a media extension (4096 bytes)', () => {
    let x = 0x9e3779b9 >>> 0
    const b = Buffer.alloc(4096)
    for (let i = 0; i < b.length; i++) { x ^= x << 13; x >>>= 0; x ^= x >>> 17; x ^= x << 5; x >>>= 0; b[i] = x & 0xff }
    return b
  }),
  hostile('text-not-media.mp4', null, 'Plain text named .mp4', () => Buffer.from('This is not a media file.\n'.repeat(20))),

  // ===== Extended (local only) =====
  f('mov-h264-pcm.mov', 'extended', 'mov', 'QuickTime MOV: H.264 + 16-bit PCM', [...video(), ...sine(440, 48000), ...H264, '-c:a', 'pcm_s16le', '-f', 'mov']),
  f('mov-prores-pcm24.mov', 'extended', 'mov', 'QuickTime MOV: ProRes 422 + 24-bit PCM stereo', [...video(), ...sine(440, 48000), '-c:v', 'prores_ks', '-profile:v', '0', '-c:a', 'pcm_s24le', '-f', 'mov']),
  f('mp4-opus.mp4', 'extended', 'mp4', 'H.264 + Opus in MP4', [...video(), ...tones('stereo', 48000), ...H264, ...OPUS, '-strict', '-2']),
  f('mp4-flac.mp4', 'extended', 'mp4', 'H.264 + FLAC in MP4', [...video(), ...sine(440, 44100), ...H264, ...FLAC, '-strict', '-2']),
  f('mp4-ac3-eac3.mp4', 'extended', 'mp4', 'H.264 + AC-3 5.1 + E-AC-3 stereo in MP4', [...video(), ...tones('5.1'), ...tones('stereo'), '-map', '0:v', '-map', '1:a', '-map', '2:a', ...H264, '-c:a:0', 'ac3', '-b:a:0', '192k', '-c:a:1', 'eac3', '-b:a:1', '96k']),
  f('mp4-av1-aac.mp4', 'extended', 'mp4', 'AV1 + AAC in MP4', [...video(), ...sine(440), ...AV1, ...AAC, '-movflags', '+faststart']),
  f('mp4-vp9-opus.mp4', 'extended', 'mp4', 'VP9 + Opus in MP4', [...video(), ...tones('stereo', 48000), ...VP9, ...OPUS, '-strict', '-2']),
  f('mp4-rotated-90.mp4', 'extended', 'mp4', 'H.264 with a 90 degree display matrix (a phone video)', [...video('96x128'), ...sine(440), ...H264, ...AAC], { remux: ['-display_rotation:v:0', '90'] }),
  f('mp4-anamorphic.mp4', 'extended', 'mp4', 'H.264 with a 4:3 sample aspect ratio (anamorphic)', [...video('96x96'), ...sine(440), '-vf', 'setsar=4/3', ...H264, ...AAC]),
  f('mp4-odd-dimensions.mp4', 'extended', 'mp4', 'H.264 126x94: not a multiple of 16, so the SPS crops the picture', [...video('126x94'), ...sine(440), ...H264, ...AAC]),
  f('mp4-ntsc-29.97.mp4', 'extended', 'mp4', 'H.264 at 30000/1001 fps', [...video('128x96', '30000/1001', 1), ...sine(440), ...H264, ...AAC]),
  f('mp4-h264-10bit.mp4', 'extended', 'mp4', 'H.264 High 10 (10-bit 4:2:0)', [...video(), ...sine(440), '-c:v', 'libx264', '-preset', 'veryfast', '-crf', '34', '-pix_fmt', 'yuv420p10le', '-g', '6', '-threads', '1', ...AAC]),
  f('mp4-alac.m4a', 'extended', 'audio', 'Apple Lossless in M4A', [...sine(440, 44100), '-c:a', 'alac', '-f', 'ipod']),
  f('m4a-cover-art.m4a', 'extended', 'audio', 'AAC M4A with an attached JPEG cover (a video stream with the attached_pic disposition)', [
    ...sine(440, 44100), '-i', 'cover.jpg', '-map', '0:a', '-map', '1:v', ...AAC, '-c:v', 'mjpeg', '-disposition:v:0', 'attached_pic', '-f', 'ipod'],
    { aux: { 'cover.jpg': { lavfi: 'testsrc2=size=96x96:rate=1', frames: 1 } } }),
  f('3gp-h264-aac.3gp', 'extended', '3gp', 'H.264 + AAC in 3GP', [...video(), ...sine(440, 44100), ...H264, ...AAC, '-f', '3gp']),
  f('mp4-av-start-offset.mp4', 'extended', 'mp4', 'Audio starts 0.5 s after the video (an edit-list start offset)', [...video(), '-itsoffset', '0.5', ...sine(440), '-map', '0:v', '-map', '1:a', ...H264, ...AAC]),
  f('mkv-vp8-vorbis.mkv', 'extended', 'mkv', 'VP8 + Vorbis in Matroska', [...video(), ...sine(440, 44100), ...VP8, '-c:a', 'vorbis', '-strict', '-2', '-ac', '2']),
  f('mkv-mpeg2-ac3.mkv', 'extended', 'mkv', 'MPEG-2 video + AC-3 stereo in Matroska', [...video('160x120'), ...sine(440, 48000), '-c:v', 'mpeg2video', '-q:v', '8', '-g', '6', '-c:a', 'ac3', '-b:a', '96k', '-ac', '2']),
  f('mkv-av1-flac.mkv', 'extended', 'mkv', 'AV1 + FLAC 5.1 in Matroska', [...video(), ...tones('5.1', 48000), ...AV1, ...FLAC]),
  f('mka-flac-7.1.mka', 'extended', 'audio', 'FLAC 7.1 audio-only Matroska, a different tone on every channel', [...tones('7.1'), ...FLAC]),
  f('mka-dts.mka', 'extended', 'audio', 'DTS core 5.1 audio-only Matroska (FFmpeg encoder, experimental)', [...tones('5.1'), '-c:a', 'dca', '-strict', '-2', '-b:a', '768k']),
  f('mkv-cues-at-front.mkv', 'extended', 'mkv', 'Cues before the Clusters (cues_to_front)', [...video(), ...sine(440), ...H264, ...AAC, '-cues_to_front', '1']),
  f('mkv-live-unknown-size.mkv', 'extended', 'mkv', 'Written to a pipe: unknown-size Segment, no Cues, no SeekHead targets', [...video(), ...sine(440), ...H264, ...AAC, '-f', 'matroska'], { pipe: true }),
  f('mkv-vfr.mkv', 'extended', 'mkv', 'Variable frame rate video (every third frame dropped, timestamps kept)', [...video('128x96', 12, 2), ...sine(440, 44100, 2), '-vf', "select='not(mod(n,3))'", '-fps_mode', 'vfr', ...H264, ...AAC]),
  f('mkv-many-tracks.mkv', 'extended', 'mkv', 'One video and six audio tracks with six different languages', [
    ...video(), ...tones('5.1'), ...sine(300, 44100), ...sine(400, 44100), ...sine(500, 44100), ...sine(600, 44100), ...sine(700, 44100),
    '-map', '0:v', '-map', '1:a', '-map', '2:a', '-map', '3:a', '-map', '4:a', '-map', '5:a', '-map', '6:a', ...H264, '-c:a', 'aac', '-b:a', '32k',
    ...lang('a:0', 'eng'), ...lang('a:1', 'hin'), ...lang('a:2', 'fra'), ...lang('a:3', 'deu'), ...lang('a:4', 'jpn'), ...lang('a:5', 'zho')]),
  f('mkv-attachments.mkv', 'extended', 'mkv', 'Matroska with a cover image and a (synthetic, text) attachment', [
    ...video(), ...sine(440), ...H264, ...AAC, '-attach', 'cover.jpg', '-metadata:s:t:0', 'mimetype=image/jpeg', '-attach', 'note.txt', '-metadata:s:t:1', 'mimetype=text/plain'],
    { aux: { 'cover.jpg': { lavfi: 'testsrc2=size=96x96:rate=1', frames: 1 }, 'note.txt': 'attachment text\n' } }),
  f('mkv-h264-subs-only-forced.mkv', 'extended', 'mkv', 'H.264 with two SRT tracks, one forced and one hearing-impaired', [
    ...video(), '-f', 'srt', '-i', 'en.srt', '-f', 'srt', '-i', 'en.srt', '-map', '0', '-map', '1', '-map', '2', ...H264, '-c:s', 'srt',
    ...lang('s:0', 'eng'), ...lang('s:1', 'eng'), '-disposition:s:0', 'forced', '-disposition:s:1', 'hearing_impaired'], { aux: { 'en.srt': SRT_EN } }),
  f('ts-h264-ac3.ts', 'extended', 'ts', 'MPEG-TS: H.264 + AC-3 5.1', [...video(), ...tones('5.1'), ...H264, '-c:a', 'ac3', '-b:a', '192k', '-f', 'mpegts']),
  f('ts-hevc-aac.ts', 'extended', 'ts', 'MPEG-TS: HEVC + AAC', [...video(), ...sine(440, 48000), ...HEVC, ...AAC, '-f', 'mpegts']),
  f('ts-timestamp-wrap.ts', 'extended', 'ts', 'MPEG-TS whose timestamps cross the 33-bit (2^33 / 90 kHz, about 95443.7 s) wrap in the middle of the clip', [...video(), ...sine(440, 48000), ...H264, ...AAC, '-f', 'mpegts', '-output_ts_offset', '95443.2', '-muxdelay', '0']),
  f('avi-mpeg4-mp3.avi', 'extended', 'avi', 'AVI: MPEG-4 part 2 + MP3', [...video(), ...sine(440, 44100), '-c:v', 'mpeg4', '-q:v', '8', '-g', '6', '-c:a', 'libmp3lame', '-b:a', '64k', '-ac', '2', '-f', 'avi']),
  f('wav-pcm16.wav', 'extended', 'audio', 'WAV 16-bit PCM stereo', [...tones('stereo', 44100), '-c:a', 'pcm_s16le']),
  f('wav-pcm24-5.1.wav', 'extended', 'audio', 'WAV 24-bit PCM 5.1 (WAVE_FORMAT_EXTENSIBLE)', [...tones('5.1', 48000), '-c:a', 'pcm_s24le']),
  f('aac-adts.aac', 'extended', 'audio', 'Raw ADTS AAC', [...sine(440, 44100), ...AAC, '-f', 'adts']),
  f('flac-24bit-96k.flac', 'extended', 'audio', 'FLAC 24-bit 96 kHz stereo', [...sine(440, 96000), '-c:a', 'flac', '-sample_fmt', 's32', '-strict', '-2']),
  f('mp4-hevc-hdr10.mp4', 'extended', 'hdr', 'HEVC 10-bit PQ in MP4 (mastering display and MaxCLL from the stream SEI)', [...video(), ...HEVC.slice(0, 8), '-pix_fmt', 'yuv420p10le', '-x265-params', HDR10_X265, ...colour('bt2020', 'smpte2084', 'bt2020nc'), '-tag:v', 'hvc1', '-an', '-movflags', '+faststart'], HDR10_REMUX),
]
