import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { COMMITTED_DIR, LOCAL_DIR } from '../paths.mjs'

/** The fixture folders the tests look at: KS_MEDIA_FIXTURES_DIR, or the committed corpus plus the local one if it exists. */
export function fixtureDirs() {
  if (process.env.KS_MEDIA_FIXTURES_DIR) return [process.env.KS_MEDIA_FIXTURES_DIR]
  return [COMMITTED_DIR, LOCAL_DIR].filter((d) => existsSync(join(d, 'manifest.json')))
}

export const readManifest = (dir) => JSON.parse(readFileSync(join(dir, 'manifest.json'), 'utf8'))
export const readBaseline = (dir, entry) => JSON.parse(readFileSync(join(dir, entry.baseline), 'utf8'))
