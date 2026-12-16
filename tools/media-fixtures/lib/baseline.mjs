// Builds a fixture's baseline.json: what ffprobe says about the file (the oracle), normalized
// to the schema in README.md, plus the byte-level structure from structure.mjs.
// FFmpeg is only run here, as a program, on the dev machine. Never in a build or release job.
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { readFileSync, statSync } from 'node:fs'
import { basename } from 'node:path'
import { isoStructure, mkvStructure } from './structure.mjs'

export const SCHEMA = 'ks-media-baseline/1'

export function ffprobeVersion() {
  const r = spawnSync('ffprobe', ['-version'], { encoding: 'utf8' })
  if (r.error || r.status !== 0) return null
  return /ffprobe version (\S+)/.exec(r.stdout)?.[1] ?? 'unknown'
}

function probeJson(file, args) {
  const r = spawnSync('ffprobe', ['-v', 'error', '-print_format', 'json', ...args, file], {
    encoding: 'utf8', maxBuffer: 256 * 1024 * 1024, timeout: 60_000,
  })
  let json = null
  try { json = JSON.parse(r.stdout) } catch { /* no usable output */ }
  return { ok: r.status === 0 && json !== null, json }
}

const TEXT_SUBS = new Set(['subrip', 'srt', 'ass', 'ssa', 'webvtt', 'mov_text', 'text', 'eia_608'])
const BITMAP_SUBS = new Set(['dvd_subtitle', 'hdmv_pgs_subtitle', 'dvb_subtitle', 'xsub', 'dvb_teletext'])
const FORMAT_TAGS = ['title', 'artist', 'album', 'album_artist', 'genre', 'date', 'track', 'disc', 'comment', 'composer', 'description', 'copyright']

const us = (sec) => (sec == null || sec === 'N/A' ? null : Math.round(parseFloat(sec) * 1e6))
const num = (v) => (v == null || v === 'N/A' ? null : Number(v))
const lower = (o) => Object.fromEntries(Object.entries(o ?? {}).map(([k, v]) => [k.toLowerCase(), v]))
const clean = (v) => (v == null || v === 'unknown' || v === 'unspecified' || v === 'N/A' ? null : v)

function parseDurationTag(s) { // "00:00:01.000000000"
  const m = /^(\d+):(\d+):(\d+(?:\.\d+)?)$/.exec(s ?? '')
  return m ? Math.round((Number(m[1]) * 3600 + Number(m[2]) * 60 + Number(m[3])) * 1e6) : null
}

function rate(v) {
  if (!v || v === '0/0') return null
  const [n, d] = v.split('/').map(Number)
  if (!n || !d) return null
  const g = (a, b) => (b ? g(b, a % b) : a)
  const k = g(n, d)
  return `${n / k}/${d / k}`
}

const sideData = (o, type) => (o?.side_data_list ?? []).find((s) => s.side_data_type === type)

/** HDR facts from the container signalling (stream) and the first decoded frame's bitstream (VUI/SEI/OBU). */
function hdrOf(stream, frame) {
  const transfer = clean(stream.color_transfer) ?? clean(frame?.color_transfer)
  const pq = transfer === 'smpte2084'
  const hlg = transfer === 'arib-std-b67'
  const at = (type) => sideData(stream, type) ?? sideData(frame, type)
  const cll = at('Content light level metadata')
  const dv = !!at('DOVI configuration record')
  const plus = !!at('HDR Dynamic Metadata SMPTE2094-40 (HDR10+)')
  return {
    summary: dv ? 'dolby-vision' : plus ? 'hdr10-plus' : pq ? 'hdr10' : hlg ? 'hlg' : 'sdr',
    pq, hlg, masteringDisplay: !!at('Mastering display metadata'), contentLightLevel: !!cll, dolbyVision: dv, hdr10Plus: plus,
    maxContentLight: cll ? num(cll.max_content) : null,
    maxAverageLight: cll ? num(cll.max_average) : null,
  }
}

function kindOf(s) {
  return ['video', 'audio', 'subtitle', 'attachment', 'data'].includes(s.codec_type) ? s.codec_type : 'data'
}

function normalizeTrack(s, pk, codecIds, frame) {
  const kind = kindOf(s)
  const tags = lower(s.tags)
  const disp = s.disposition ?? {}
  const durationUs = us(s.duration) ?? parseDurationTag(tags.duration)
  const tag = s.codec_tag_string && !s.codec_tag_string.startsWith('[') ? s.codec_tag_string : null
  const t = {
    index: s.index,
    kind,
    codec: s.codec_name ?? null,
    codecTag: tag,
    containerCodecId: codecIds?.[s.index]?.codecId ?? null,
    profile: clean(s.profile),
    level: s.level != null && s.level > 0 ? s.level : null,
    durationUs,
    startTimeUs: us(s.start_time),
    language: tags.language ?? null,
    title: tags.title ?? null,
    default: !!disp.default,
    forced: !!disp.forced,
    hearingImpaired: !!disp.hearing_impaired,
    attachedPicture: !!disp.attached_pic,
    packetCount: pk?.count ?? null,
    keyframeCount: pk?.keys ?? null,
    payloadBytes: pk?.bytes ?? null,
    firstTimestampUs: pk?.first ?? null,
    lastTimestampUs: pk?.last ?? null,
  }
  if (kind === 'video') {
    t.video = {
      width: s.width ?? null,
      height: s.height ?? null,
      frameRate: rate(s.avg_frame_rate),
      pixelFormat: clean(s.pix_fmt),
      bitDepth: num(s.bits_per_raw_sample) || Number(/(\d+)(?:le|be)$/.exec(s.pix_fmt ?? '')?.[1] ?? 8),
      sampleAspectRatio: clean(s.sample_aspect_ratio),
      rotation: num(sideData(s, 'Display Matrix')?.rotation ?? tags.rotate) ?? 0,
      colour: {
        primaries: clean(s.color_primaries), transfer: clean(s.color_transfer),
        matrix: clean(s.color_space), range: clean(s.color_range),
      },
      bitstreamColour: frame ? {
        primaries: clean(frame.color_primaries), transfer: clean(frame.color_transfer),
        matrix: clean(frame.color_space), range: clean(frame.color_range),
      } : null,
      hdr: hdrOf(s, frame),
    }
  } else if (kind === 'audio') {
    t.audio = {
      sampleRate: num(s.sample_rate),
      channels: s.channels ?? null,
      channelLayout: clean(s.channel_layout),
      bitDepth: num(s.bits_per_raw_sample) || num(s.bits_per_sample) || null,
    }
  } else if (kind === 'subtitle') {
    t.subtitle = { format: TEXT_SUBS.has(s.codec_name) ? 'text' : BITMAP_SUBS.has(s.codec_name) ? 'bitmap' : 'other' }
  } else if (kind === 'attachment') {
    t.attachment = { fileName: tags.filename ?? null, mimeType: tags.mimetype ?? null }
  }
  return t
}

function packetStats(file) {
  const { ok, json } = probeJson(file, ['-show_entries', 'packet=stream_index,pts_time,dts_time,flags,size', '-show_packets'])
  const by = new Map()
  if (!ok) return by
  for (const p of json.packets ?? []) {
    let e = by.get(p.stream_index)
    if (!e) by.set(p.stream_index, (e = { count: 0, keys: 0, bytes: 0, first: null, last: null }))
    e.count++
    if ((p.flags ?? '').includes('K')) e.keys++
    e.bytes += Number(p.size)
    const t = us(p.pts_time ?? p.dts_time)
    if (t !== null) {
      e.first = e.first === null ? t : Math.min(e.first, t)
      e.last = e.last === null ? t : Math.max(e.last, t)
    }
  }
  return by
}

function firstFrame(file, index) {
  const { ok, json } = probeJson(file, ['-select_streams', String(index), '-read_intervals', '%+#1', '-show_frames',
    '-show_entries', 'frame=color_transfer,color_primaries,color_space,color_range:frame_side_data'])
  return ok ? (json.frames?.[0] ?? null) : null
}

function containerKind(buf, fmt, structure) {
  const name = fmt?.format_name ?? ''
  if (structure?.docType === 'webm') return 'webm'
  if (structure?.docType) return 'matroska'
  if (name.includes('mp4') || name.includes('mov')) {
    const brand = fmt?.tags?.major_brand ?? buf.toString('latin1', 8, 12)
    if (brand === 'qt  ') return 'mov'
    if (/^3g/.test(brand)) return '3gp'
    return 'mp4'
  }
  const map = { ogg: 'ogg', flac: 'flac', mp3: 'mp3', aac: 'adts', mpegts: 'mpegts', wav: 'wav', avi: 'avi', matroska: 'matroska' }
  return map[name.split(',')[0]] ?? (name || null)
}

/** The baseline object for one file. `kind` is "valid" (exact comparison) or "hostile" (lenient). */
export function buildBaseline(file, { kind = 'valid' } = {}) {
  const buf = readFileSync(file)
  const base = {
    schema: SCHEMA,
    file: basename(file),
    kind,
    size: statSync(file).size,
    sha256: createHash('sha256').update(buf).digest('hex'),
    oracle: { tool: 'ffprobe', version: ffprobeVersion(), ok: false },
  }
  const iso = buf.length >= 12 && buf.toString('latin1', 4, 8) === 'ftyp' ? isoStructure(buf) : null
  const mkv = buf.length >= 4 && buf.readUInt32BE(0) === 0x1a45dfa3 ? mkvStructure(buf) : null
  const structure = mkv ?? iso
  const { ok, json } = probeJson(file, ['-show_format', '-show_streams', '-show_chapters'])
  base.oracle.ok = ok
  if (structure) base.structure = structure
  if (!ok) return { ...base, container: null, tags: {}, tracks: [], chapters: [] }

  const pk = packetStats(file)
  const fmtTags = lower(json.format?.tags)
  const tags = {}
  for (const k of FORMAT_TAGS) if (fmtTags[k] != null) tags[k] = fmtTags[k]
  const kindName = containerKind(buf, json.format, mkv)
  const codecIds = mkv?.codecIds
  base.container = {
    kind: kindName,
    ffprobeFormat: json.format?.format_name ?? null,
    brand: kindName === 'mp4' || kindName === 'mov' || kindName === '3gp' ? (fmtTags.major_brand ?? null) : null,
    durationUs: us(json.format?.duration),
    startTimeUs: us(json.format?.start_time),
    trackCount: json.streams?.length ?? 0,
  }
  base.tags = tags
  base.tracks = (json.streams ?? []).map((s) =>
    normalizeTrack(s, pk.get(s.index), codecIds, s.codec_type === 'video' && !s.disposition?.attached_pic ? firstFrame(file, s.index) : null))
  // Ogg comments sit on the stream in ffprobe's output; a file's tags are its comments, so copy them up.
  if (kindName === 'ogg' && !Object.keys(tags).length) {
    const st = lower(json.streams?.[0]?.tags)
    for (const k of FORMAT_TAGS) if (st[k] != null) tags[k] = st[k]
  }
  base.chapters = (json.chapters ?? []).map((c) => ({
    startUs: us(c.start_time), endUs: us(c.end_time), title: lower(c.tags).title ?? null,
  }))
  return base
}

/** Two baselines equal, ignoring the oracle's own version (it changes with every FFmpeg update). */
export function sameBaseline(a, b) {
  const strip = (x) => JSON.stringify({ ...x, oracle: { ...x.oracle, version: undefined } })
  return strip(a) === strip(b)
}
