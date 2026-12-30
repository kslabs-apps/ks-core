// Isolated release-only FFmpeg cache (R3, neon-specs/65): separate from STREAMFLIX_FFMPEG_CACHE
// so a production release never reads or writes the shared development folder, and DEV builds
// never touch this folder. Every entry is keyed by version, source SHA-256, configure flags, and
// compiler version; a SHA-256 manifest is written last and verified before use.

import { cpSync, existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, renameSync, rmSync, statSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { join, posix } from "node:path";
import { sha256Bytes, sha256File } from "./release-files.mjs";

export const FFMPEG_CACHE_MANIFEST = ".ks-release-ffmpeg-manifest-v1.sha256";
export const FFMPEG_CACHE_KEEP = 2;

const norm = (p) => String(p || "").replaceAll("\\", "/").replace(/\/+$/, "");

/** Refuses empty paths, STREAMFLIX_FFMPEG_CACHE, and shared development cache directories. */
export function assertDedicatedReleaseFfmpegCacheRoot(cacheRoot, env = process.env) {
  if (!cacheRoot || !String(cacheRoot).trim()) {
    throw new Error("release FFmpeg cache folder is required");
  }
  const normalized = norm(cacheRoot);
  const devEnv = env.STREAMFLIX_FFMPEG_CACHE ? norm(env.STREAMFLIX_FFMPEG_CACHE) : "";
  if (devEnv && normalized.toLowerCase() === devEnv.toLowerCase()) {
    throw new Error(`refusing to use shared STREAMFLIX_FFMPEG_CACHE folder "${cacheRoot}" for a release build`);
  }
  const homeNorm = norm(homedir());
  if (
    normalized === `${homeNorm}/.cache` ||
    normalized.startsWith(`${homeNorm}/.cache/`) ||
    normalized === `${homeNorm}/.gradle` ||
    normalized.startsWith(`${homeNorm}/.gradle/`) ||
    /\/ks-cache(?:\/|$)/i.test(normalized)
  ) {
    throw new Error(`refusing to use shared development cache folder "${cacheRoot}" for a release FFmpeg cache`);
  }
  return cacheRoot;
}

/** Deterministic `v1-prod-<16hex>` key from version, source SHA-256, flags, and compiler version. */
export function computeFfmpegCacheKey({
  version = "",
  sourceSha256 = "",
  flags = "",
  compilerVersion = "",
  platform = "windows",
  variant = "prod",
} = {}) {
  if (variant !== "prod") {
    throw new Error(`release FFmpeg cache is prod-only (refused variant "${variant}")`);
  }
  const ver = String(version).trim();
  const sha = String(sourceSha256).trim().toLowerCase();
  const flagStr = Array.isArray(flags) ? flags.map((f) => String(f).trim()).filter(Boolean).join(" ") : String(flags).trim().replace(/\s+/g, " ");
  const compiler = String(compilerVersion).replace(/\r\n/g, "\n").trim();
  if (!ver) throw new Error("FFmpeg version is required for cache key");
  if (!/^[0-9a-f]{64}$/.test(sha)) throw new Error("FFmpeg sourceSha256 must be 64 hex characters");
  if (!flagStr) throw new Error("FFmpeg configure flags are required for cache key");
  if (!compiler) throw new Error("FFmpeg compiler version is required for cache key");
  const payload = [
    "schema=v1",
    `variant=${variant}`,
    `platform=${String(platform).trim()}`,
    `version=${ver}`,
    `sourceSha256=${sha}`,
    `flags=${flagStr}`,
    `compiler=${compiler}`,
  ].join("\n---\n");
  const hash16 = sha256Bytes(Buffer.from(payload, "utf8")).slice(0, 16);
  return `v1-prod-${hash16}`;
}

function listFilesRecursive(root, rel = "") {
  const dir = rel ? join(root, rel) : root;
  const out = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const childRel = rel ? posix.join(rel, entry.name) : entry.name;
    if (entry.name === FFMPEG_CACHE_MANIFEST || entry.name === `${FFMPEG_CACHE_MANIFEST}.tmp`) continue;
    if (entry.isDirectory()) {
      out.push(...listFilesRecursive(root, childRel));
    } else if (entry.isFile()) {
      out.push(childRel);
    } else {
      throw new Error(`not a plain file: ${childRel}`);
    }
  }
  return out.sort();
}

/** Writes the SHA-256 manifest atomically to temp file then renames it into place last. */
export function writeFfmpegCacheManifest(cacheDir) {
  const files = listFilesRecursive(cacheDir);
  if (files.length === 0) throw new Error(`refusing to write empty FFmpeg cache manifest in ${cacheDir}`);
  const lines = files.map((rel) => `${sha256File(join(cacheDir, rel))}  ${rel}`);
  const tmpPath = join(cacheDir, `${FFMPEG_CACHE_MANIFEST}.tmp`);
  const finalPath = join(cacheDir, FFMPEG_CACHE_MANIFEST);
  writeFileSync(tmpPath, `${lines.join("\n")}\n`, "utf8");
  renameSync(tmpPath, finalPath);
  return { fileCount: files.length, manifestPath: finalPath };
}

/** Verifies every file listed in the manifest matches its SHA-256 and no extra files exist. */
export function verifyFfmpegCacheDir(cacheDir) {
  if (!existsSync(cacheDir)) return { ok: false, reason: "cache directory missing" };
  try {
    if (lstatSync(cacheDir).isSymbolicLink()) return { ok: false, reason: "cache directory is a symlink" };
  } catch (e) {
    return { ok: false, reason: `cannot inspect cache directory: ${e.message}` };
  }
  const manifestPath = join(cacheDir, FFMPEG_CACHE_MANIFEST);
  if (!existsSync(manifestPath)) return { ok: false, reason: "manifest missing" };
  try {
    if (lstatSync(manifestPath).isSymbolicLink()) return { ok: false, reason: "manifest is a symlink" };
  } catch (e) {
    return { ok: false, reason: `cannot inspect manifest: ${e.message}` };
  }
  let text = "";
  try { text = readFileSync(manifestPath, "utf8"); } catch (e) { return { ok: false, reason: `cannot read manifest: ${e.message}` }; }
  const rows = text.split(/\r?\n/).filter(Boolean);
  if (rows.length === 0) return { ok: false, reason: "manifest is empty" };
  const expected = new Map();
  for (const row of rows) {
    const m = /^([0-9a-f]{64})  (.+)$/.exec(row);
    if (!m) return { ok: false, reason: "malformed manifest line" };
    const [, digest, rel] = m;
    if (rel.startsWith("/") || rel.includes("\\") || rel.split("/").includes("..")) {
      return { ok: false, reason: `unsafe path in manifest: ${rel}` };
    }
    if (expected.has(rel)) return { ok: false, reason: `duplicate entry in manifest: ${rel}` };
    expected.set(rel, digest);
  }
  let actualFiles;
  try {
    actualFiles = listFilesRecursive(cacheDir);
  } catch (e) {
    return { ok: false, reason: e.message };
  }
  if (actualFiles.length !== expected.size) {
    return { ok: false, reason: `file count mismatch (expected ${expected.size}, found ${actualFiles.length})` };
  }
  for (const rel of actualFiles) {
    const want = expected.get(rel);
    if (!want) return { ok: false, reason: `unexpected file in cache: ${rel}` };
    const got = sha256File(join(cacheDir, rel));
    if (got !== want) return { ok: false, reason: `checksum mismatch for ${rel}` };
  }
  return { ok: true, fileCount: expected.size };
}

/** Copies a finished FFmpeg output directory into the release cache with manifest written last. */
export function populateFfmpegCacheDir(sourceDir, cacheDir) {
  const partial = `${cacheDir}.partial`;
  rmSync(partial, { recursive: true, force: true });
  mkdirSync(partial, { recursive: true });
  cpSync(sourceDir, partial, { recursive: true });
  const { fileCount } = writeFfmpegCacheManifest(partial);
  rmSync(cacheDir, { recursive: true, force: true });
  renameSync(partial, cacheDir);
  return { fileCount, cacheDir };
}

/** Checks a release FFmpeg cache entry; removes any corrupt/incomplete entry so rebuild starts clean. */
export function prepareReleaseFfmpegCache({ cacheRoot, inputs, env = process.env }) {
  assertDedicatedReleaseFfmpegCacheRoot(cacheRoot, env);
  const key = computeFfmpegCacheKey({ ...inputs, variant: "prod" });
  const dir = join(cacheRoot, key);
  const check = verifyFfmpegCacheDir(dir);
  if (check.ok) {
    return { hit: true, key, dir, fileCount: check.fileCount, reason: null };
  }
  if (existsSync(dir)) {
    rmSync(dir, { recursive: true, force: true });
  }
  return { hit: false, key, dir, fileCount: 0, reason: check.reason };
}

/** Keeps the newest `keep` prod FFmpeg cache entries carrying a manifest; never touches foreign or dev dirs. */
export function pruneFfmpegCacheDirs(cacheRoot, { keep = FFMPEG_CACHE_KEEP, activeName = "" } = {}) {
  if (!existsSync(cacheRoot)) return { kept: [], pruned: [] };
  const pattern = /^v1-prod-[0-9a-f]{16}$/;
  const managed = [];
  for (const entry of readdirSync(cacheRoot, { withFileTypes: true })) {
    if (!entry.isDirectory() || !pattern.test(entry.name)) continue;
    const fullDir = join(cacheRoot, entry.name);
    const manifestPath = join(fullDir, FFMPEG_CACHE_MANIFEST);
    if (!existsSync(manifestPath)) continue;
    let stamp = 0;
    try { stamp = statSync(manifestPath).mtimeMs; } catch { stamp = 0; }
    managed.push({ name: entry.name, fullDir, stamp });
  }
  managed.sort((a, b) => (b.stamp - a.stamp) || (a.name < b.name ? 1 : -1));
  const kept = [];
  const pruned = [];
  for (const item of managed) {
    if (item.name === activeName || kept.length < keep) {
      kept.push(item.name);
    } else {
      rmSync(item.fullDir, { recursive: true, force: true });
      pruned.push(item.name);
    }
  }
  return { kept, pruned };
}
