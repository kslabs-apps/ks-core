import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
export const REPO = resolve(here, '../..')
export const COMMITTED_DIR = join(REPO, 'kotlin/media-core/src/test/resources/fixtures')
export const LOCAL_DIR = join(here, 'out')
export const COMMITTED_BUDGET = 1_000_000 // bytes
