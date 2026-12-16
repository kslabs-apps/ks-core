// A baseline's shape check (the schema is written out in README.md). No FFmpeg needed.
import { SCHEMA } from './baseline.mjs'

const KINDS = ['video', 'audio', 'subtitle', 'attachment', 'data']
const isInt = (v) => Number.isInteger(v)
const intOrNull = (v) => v === null || Number.isInteger(v)
const strOrNull = (v) => v === null || typeof v === 'string'

export function validateBaseline(b) {
  const bad = []
  const need = (ok, what) => { if (!ok) bad.push(what) }
  need(b.schema === SCHEMA, `schema is ${b.schema}, expected ${SCHEMA}`)
  need(typeof b.file === 'string' && b.file.length > 0, 'file')
  need(b.kind === 'valid' || b.kind === 'hostile', 'kind')
  need(isInt(b.size) && b.size >= 0, 'size')
  need(/^[0-9a-f]{64}$/.test(b.sha256 ?? ''), 'sha256')
  need(b.oracle?.tool === 'ffprobe' && typeof b.oracle.ok === 'boolean', 'oracle')
  need(Array.isArray(b.tracks) && Array.isArray(b.chapters) && typeof b.tags === 'object', 'tracks, chapters, tags')
  if (!b.oracle?.ok) {
    need(b.kind === 'hostile', 'only a hostile file may be refused by ffprobe')
    need(b.container === null && b.tracks.length === 0, 'a refused file has no container and no tracks')
    return bad
  }
  const c = b.container
  need(c && typeof c.kind === 'string', 'container.kind')
  need(intOrNull(c?.durationUs) && intOrNull(c?.startTimeUs) && isInt(c?.trackCount), 'container numbers')
  need(c?.trackCount === b.tracks.length, 'container.trackCount equals tracks.length')
  b.tracks.forEach((t, i) => {
    const at = `tracks[${i}]`
    need(t.index === i, `${at}.index`)
    need(KINDS.includes(t.kind), `${at}.kind`)
    need(strOrNull(t.codec) && strOrNull(t.codecTag) && strOrNull(t.containerCodecId), `${at} codec fields`)
    need(strOrNull(t.language) && strOrNull(t.title), `${at} language, title`)
    need(['default', 'forced', 'hearingImpaired', 'attachedPicture'].every((k) => typeof t[k] === 'boolean'), `${at} flags`)
    need(intOrNull(t.durationUs) && intOrNull(t.packetCount) && intOrNull(t.keyframeCount) && intOrNull(t.payloadBytes), `${at} numbers`)
    if (t.kind === 'video') need(isInt(t.video?.width) && isInt(t.video?.height) && typeof t.video?.hdr?.summary === 'string', `${at}.video`)
    if (t.kind === 'audio') need(isInt(t.audio?.sampleRate) && isInt(t.audio?.channels), `${at}.audio`)
    if (t.kind === 'subtitle') need(['text', 'bitmap', 'other'].includes(t.subtitle?.format), `${at}.subtitle`)
  })
  b.chapters.forEach((ch, i) => need(isInt(ch.startUs) && isInt(ch.endUs) && strOrNull(ch.title), `chapters[${i}]`))
  return bad
}
