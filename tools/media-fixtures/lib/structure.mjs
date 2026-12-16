// Container structure read straight from a file's bytes, by this tool's own tiny walkers.
// This is NOT the FFmpeg oracle: it adds the facts ffprobe does not print (box and element
// order, EBML DocType, the Matroska CodecID strings, fragmented or not).
// spec: ISO/IEC 14496-12 §4.2 (box header: size, type, 64-bit largesize, size 0 = to end of file).
// spec: RFC 8794 §4 (EBML element ID and size as variable-length integers), RFC 9559 §5 (element IDs).

const u32 = (b, o) => b.readUInt32BE(o)

// ---- ISO base media file format ----

/** Top-level boxes of an ISO BMFF file: [{type, offset, size, truncated?}]. Never throws. */
export function isoTopLevel(buf) {
  const boxes = []
  let pos = 0
  while (pos + 8 <= buf.length) {
    let size = u32(buf, pos)
    const type = buf.toString('latin1', pos + 4, pos + 8)
    if (size === 1) {
      if (pos + 16 > buf.length) break
      size = Number(buf.readBigUInt64BE(pos + 8))
    } else if (size === 0) {
      size = buf.length - pos
    }
    if (size < 8) break // not a box: stop, the walk only describes what it can read
    const box = { type, offset: pos, size }
    if (pos + size > buf.length) box.truncated = true
    boxes.push(box)
    pos += size
  }
  return boxes
}

/** Child box types of one box (for example the children of `moov`), same limits as above. */
export function isoChildren(buf, box) {
  const out = []
  let pos = box.offset + 8
  const end = Math.min(buf.length, box.offset + box.size)
  while (pos + 8 <= end) {
    const size = u32(buf, pos)
    const type = buf.toString('latin1', pos + 4, pos + 8)
    if (size < 8) break
    out.push(type)
    pos += size
  }
  return out
}

export function isoStructure(buf) {
  const top = isoTopLevel(buf)
  const types = top.map((b) => b.type)
  const moov = top.find((b) => b.type === 'moov')
  const moovChildren = moov ? isoChildren(buf, moov) : []
  const mdatAt = types.indexOf('mdat')
  const moovAt = types.indexOf('moov')
  return {
    topLevel: types,
    fragmented: types.includes('moof') || moovChildren.includes('mvex'),
    moovBeforeMdat: moovAt >= 0 && (mdatAt < 0 || moovAt < mdatAt),
  }
}

// ---- Matroska / WebM ----

const IDS = {
  0x1a45dfa3: 'EBML', 0x4282: 'DocType', 0x18538067: 'Segment', 0x114d9b74: 'SeekHead',
  0x1549a966: 'Info', 0x1654ae6b: 'Tracks', 0x1f43b675: 'Cluster', 0x1c53bb6b: 'Cues',
  0x1043a770: 'Chapters', 0x1254c367: 'Tags', 0x1941a469: 'Attachments', 0xec: 'Void',
  0xbf: 'CRC-32', 0xae: 'TrackEntry', 0xd7: 'TrackNumber', 0x86: 'CodecID', 0x83: 'TrackType',
}

/** Reads an EBML element header at `pos`: {id, size|null (unknown), dataStart} or null. */
function ebmlHeader(buf, pos) {
  if (pos >= buf.length) return null
  const first = buf[pos]
  if (first === 0) return null
  const idLen = Math.clz32(first) - 24 + 1
  if (idLen > 4 || pos + idLen >= buf.length) return null
  let id = 0
  for (let i = 0; i < idLen; i++) id = id * 256 + buf[pos + i]
  const sPos = pos + idLen
  const s0 = buf[sPos]
  if (s0 === 0) return null
  const sLen = Math.clz32(s0) - 24 + 1
  if (sPos + sLen > buf.length) return null
  let size = s0 & (0xff >> sLen)
  let allOnes = size === (0xff >> sLen)
  for (let i = 1; i < sLen; i++) {
    size = size * 256 + buf[sPos + i]
    if (buf[sPos + i] !== 0xff) allOnes = false
  }
  return { id, size: allOnes ? null : size, dataStart: sPos + sLen, headerStart: pos }
}

/** Children of the element whose data is [start, end): [{id, name, offset, dataStart, size}]. */
export function ebmlChildren(buf, start, end) {
  const out = []
  let pos = start
  while (pos < end) {
    const h = ebmlHeader(buf, pos)
    if (!h) break
    const size = h.size === null ? end - h.dataStart : h.size
    out.push({
      id: h.id, name: IDS[h.id] ?? '0x' + h.id.toString(16), offset: pos,
      dataStart: h.dataStart, size, unknownSize: h.size === null,
      end: Math.min(h.dataStart + size, buf.length), truncated: h.dataStart + size > buf.length,
    })
    if (h.dataStart + size >= end) break
    pos = h.dataStart + size
  }
  return out
}

const uint = (buf, e) => {
  let v = 0
  for (let i = e.dataStart; i < e.end; i++) v = v * 256 + buf[i]
  return v
}

export function mkvSegment(buf) {
  const top = ebmlChildren(buf, 0, buf.length)
  const header = top.find((e) => e.name === 'EBML')
  const segment = top.find((e) => e.name === 'Segment')
  if (!header || !segment) return null
  const docType = ebmlChildren(buf, header.dataStart, header.end).find((e) => e.name === 'DocType')
  return {
    docType: docType ? buf.toString('latin1', docType.dataStart, docType.end) : null,
    segment,
    children: ebmlChildren(buf, segment.dataStart, segment.end),
  }
}

/** Matroska structure: DocType, Segment child order, and the CodecID of every track in order. */
export function mkvStructure(buf) {
  const seg = mkvSegment(buf)
  if (!seg) return null
  const names = seg.children.map((e) => e.name)
  const tracks = seg.children.find((e) => e.name === 'Tracks')
  const codecIds = []
  if (tracks) {
    for (const entry of ebmlChildren(buf, tracks.dataStart, tracks.end)) {
      if (entry.name !== 'TrackEntry') continue
      const kids = ebmlChildren(buf, entry.dataStart, entry.end)
      const c = kids.find((k) => k.name === 'CodecID')
      const n = kids.find((k) => k.name === 'TrackNumber')
      codecIds.push({
        trackNumber: n ? uint(buf, n) : null,
        codecId: c ? buf.toString('latin1', c.dataStart, c.end) : null,
      })
    }
  }
  const firstCluster = names.indexOf('Cluster')
  const tracksAt = names.indexOf('Tracks')
  return {
    docType: seg.docType,
    segmentChildren: names.filter((n, i) => n !== 'Cluster' || names.indexOf('Cluster') === i),
    clusterCount: names.filter((n) => n === 'Cluster').length,
    tracksBeforeFirstCluster: tracksAt >= 0 && (firstCluster < 0 || tracksAt < firstCluster),
    segmentSizeKnown: !seg.segment.unknownSize,
    codecIds,
  }
}

/** A copy of a Matroska file whose Tracks element stands after the first Cluster. */
export function moveTracksAfterFirstCluster(buf) {
  const seg = mkvSegment(buf)
  if (!seg) throw new Error('not a Matroska file')
  const tracks = seg.children.find((e) => e.name === 'Tracks')
  const cluster = seg.children.find((e) => e.name === 'Cluster')
  if (!tracks || !cluster || tracks.offset > cluster.offset) throw new Error('layout not as expected')
  const tracksBytes = buf.subarray(tracks.offset, tracks.end)
  const clusterEnd = cluster.end
  return Buffer.concat([
    buf.subarray(0, tracks.offset),
    buf.subarray(tracks.end, clusterEnd),
    tracksBytes,
    buf.subarray(clusterEnd),
  ])
}
