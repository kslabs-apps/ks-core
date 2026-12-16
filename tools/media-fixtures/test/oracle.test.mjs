// Test-only harness: asks ffprobe again about every fixture and compares with the stored baseline,
// so a baseline can never drift from its file. Skipped when ffprobe is absent (CI, the apps' builds):
// no normal test depends on FFmpeg. FFmpeg here is a program on the dev Mac, never a dependency.
import assert from 'node:assert/strict'
import { join } from 'node:path'
import { test } from 'node:test'
import { buildBaseline, ffprobeVersion, sameBaseline } from '../lib/baseline.mjs'
import { fixtureDirs, readBaseline, readManifest } from './helpers.mjs'

const skip = ffprobeVersion() === null ? 'ffprobe is not on PATH (this oracle test is for the dev Mac only)' : false

for (const dir of fixtureDirs()) {
  test(`${dir}: ffprobe still gives every stored baseline`, { skip }, () => {
    const different = []
    for (const e of readManifest(dir).fixtures) {
      const now = buildBaseline(join(dir, e.file), { kind: e.kind })
      if (!sameBaseline(now, readBaseline(dir, e))) different.push(e.file)
    }
    assert.deepEqual(different, [], 'regenerate with: node tools/media-fixtures/generate.mjs' + (dir.includes('/media-core/') ? ' --committed' : ''))
  })
}
