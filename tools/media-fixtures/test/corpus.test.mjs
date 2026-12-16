// Checks the fixture corpus on its own terms: files, hashes, sizes, baseline shape.
// Needs no FFmpeg, so it runs everywhere (including CI).
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { test } from 'node:test'
import { FIXTURES } from '../lib/corpus.mjs'
import { validateBaseline } from '../lib/schema.mjs'
import { COMMITTED_BUDGET, COMMITTED_DIR } from '../paths.mjs'
import { fixtureDirs, readBaseline, readManifest } from './helpers.mjs'

for (const dir of fixtureDirs()) {
  const manifest = readManifest(dir)

  test(`${dir}: every manifest entry has its file and its baseline, with the recorded hash and size`, () => {
    for (const e of manifest.fixtures) {
      const bytes = readFileSync(join(dir, e.file))
      assert.equal(bytes.length, e.size, `${e.file} size`)
      assert.equal(createHash('sha256').update(bytes).digest('hex'), e.sha256, `${e.file} sha256`)
      const b = readBaseline(dir, e)
      assert.equal(b.file, e.file)
      assert.equal(b.sha256, e.sha256, `${e.file}: baseline was made from another file`)
      assert.equal(b.size, e.size)
      assert.equal(b.kind, e.kind)
    }
  })

  test(`${dir}: no stray files, no unlisted fixtures`, () => {
    const listed = new Set(['manifest.json', ...manifest.fixtures.flatMap((e) => [e.file, e.baseline])])
    const onDisk = readdirSync(dir).filter((n) => !n.startsWith('.'))
    assert.deepEqual(onDisk.filter((n) => !listed.has(n)), [])
    assert.deepEqual([...listed].filter((n) => !onDisk.includes(n)), [])
  })

  test(`${dir}: every baseline follows the schema in README.md`, () => {
    for (const e of manifest.fixtures) {
      assert.deepEqual(validateBaseline(readBaseline(dir, e)), [], e.file)
    }
  })
}

test('the committed corpus has every core fixture of the catalogue and stays tiny', () => {
  const manifest = readManifest(COMMITTED_DIR)
  const core = FIXTURES.filter((x) => x.tier === 'core').map((x) => x.name).sort()
  assert.deepEqual(manifest.fixtures.map((e) => e.file).sort(), core)
  const total = manifest.fixtures.reduce((n, e) => n + e.size, 0)
  assert.ok(total <= COMMITTED_BUDGET, `${total} bytes is over the ${COMMITTED_BUDGET} byte budget`)
})

test('the corpus covers the codecs, containers and cases the media engine plan names', () => {
  const baselines = readManifest(COMMITTED_DIR).fixtures.map((e) => readBaseline(COMMITTED_DIR, e))
  const codecs = new Set(baselines.flatMap((b) => b.tracks.map((t) => t.codec)))
  for (const c of ['h264', 'hevc', 'av1', 'vp9', 'aac', 'opus', 'flac', 'vorbis', 'ac3', 'eac3', 'mp3', 'subrip', 'ass', 'webvtt', 'mov_text']) {
    assert.ok(codecs.has(c), `no core fixture has codec ${c}`)
  }
  const kinds = new Set(baselines.map((b) => b.container?.kind))
  for (const k of ['mp4', 'matroska', 'webm', 'ogg', 'flac', 'mp3']) assert.ok(kinds.has(k), `no core fixture in ${k}`)
  assert.ok(baselines.some((b) => b.structure?.fragmented), 'a fragmented MP4')
  assert.ok(baselines.some((b) => b.structure?.moovBeforeMdat === false && b.container?.kind === 'mp4'), 'an MP4 with moov at the end')
  assert.ok(baselines.some((b) => b.chapters.length >= 3), 'chapters')
  assert.ok(baselines.some((b) => b.tracks.filter((t) => t.kind === 'audio').length >= 3), 'several audio tracks')
  assert.ok(baselines.some((b) => b.tracks.some((t) => t.video?.hdr.summary === 'hdr10')), 'HDR10')
  assert.ok(baselines.some((b) => b.tracks.some((t) => t.video?.hdr.summary === 'hlg')), 'HLG')
  assert.ok(baselines.some((b) => b.tracks.some((t) => t.language === 'hin')), 'a Hindi track')
  assert.ok(baselines.some((b) => b.kind === 'hostile' && !b.oracle.ok), 'a file ffprobe refuses')
})
