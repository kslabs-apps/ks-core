// Cargo on an own computer that builds releases (specs/own-build.md): the downloads are checked
// against Cargo.lock before every build, and what was compiled from other people's crates may be
// used again (D112). Used by release-build.mjs. Node's standard library.

import { existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync, unlinkSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { sha256Bytes, sha256File } from "./release-files.mjs";

export const TARGET_CACHE_MARKER = ".ks-release-cache-v1";
export const TARGET_CACHE_KEEP = 2;
/** In a release Cargo home: the SHA-256 of the Cargo.lock whose crates were last checked there. */
export const CHECKED_LOCK_MARKER = ".ks-cargo-cache-lock-v1";

export const lockHash = (lockText) => sha256Bytes(Buffer.from(lockText, "utf8"));

/** Until the crates are checked again, nothing may say that they are there. */
export const forgetCheckedLock = (cargoHome) => rmSync(join(assertDedicatedReleaseCargoHome(cargoHome), CHECKED_LOCK_MARKER), { force: true });

/** Only after every crate matched this Cargo.lock: the next build with it need not bring them again. */
export const rememberCheckedLock = (cargoHome, lockText) => writeFileSync(join(assertDedicatedReleaseCargoHome(cargoHome), CHECKED_LOCK_MARKER), lockHash(lockText));

/** Extracts `[profile.release]` and `[profile.release.*]` sections deterministically from Cargo.toml. */
export function extractReleaseProfiles(cargoTomlText) {
  const lines = String(cargoTomlText || "").replace(/\r\n/g, "\n").split("\n");
  const sections = [];
  let inRelease = false;
  let current = [];
  for (const line of lines) {
    const trimmed = line.trim();
    if (/^\[/.test(trimmed)) {
      if (inRelease && current.length > 0) sections.push(current.join("\n").trim());
      inRelease = /^\[profile\.release(?:\.[^\]]+)?\]$/.test(trimmed);
      current = inRelease ? [trimmed] : [];
      continue;
    }
    if (inRelease && trimmed && !trimmed.startsWith("#")) current.push(trimmed);
  }
  if (inRelease && current.length > 0) sections.push(current.join("\n").trim());
  return sections.join("\n\n");
}

/**
 * Deterministic cache directory key for reusable third-party `cargo-target`.
 * `prod` and `dev` NEVER share a folder (variant is in both the name and hash input).
 */
export function computeTargetCacheKey({
  cargoLock = "",
  rustcVersion = "",
  cargoConfig = "",
  cargoToml = "",
  build = "",
  variant = "prod",
}) {
  if (!["prod", "dev"].includes(variant)) throw new Error(`variant must be prod or dev, got ${variant}`);
  const profileText = extractReleaseProfiles(cargoToml);
  const payload = [
    "schema=v1",
    `variant=${variant}`,
    `build=${String(build).trim()}`,
    `rustc=${String(rustcVersion).replace(/\r\n/g, "\n").trim()}`,
    `config=${String(cargoConfig).replace(/\r\n/g, "\n").trim()}`,
    `profile=${profileText}`,
    `lock=${String(cargoLock).replace(/\r\n/g, "\n")}`,
  ].join("\n---\n");
  const hash16 = sha256Bytes(Buffer.from(payload, "utf8")).slice(0, 16);
  return `v1-${variant}-${hash16}`;
}

/** Writes or refreshes the script-ownership marker inside a target cache directory. */
export function writeTargetCacheMarker(cacheDir, { key, variant, now = new Date().toISOString() }) {
  mkdirSync(cacheDir, { recursive: true });
  const markerPath = join(cacheDir, TARGET_CACHE_MARKER);
  let createdAt = now;
  if (existsSync(markerPath)) {
    try {
      const existing = JSON.parse(readFileSync(markerPath, "utf8"));
      if (typeof existing?.createdAt === "string") createdAt = existing.createdAt;
    } catch {
      // Rewrite corrupt marker cleanly.
    }
  }
  writeFileSync(
    markerPath,
    `${JSON.stringify({ version: 1, key, variant, createdAt, lastUsedAt: now }, null, 2)}\n`,
    "utf8",
  );
}

/**
 * Keeps the `keep` newest script-managed target cache directories for `variant`, removing only
 * older directories that carry `.ks-release-cache-v1` and match `^v1-<variant>-[0-9a-f]{16}$`.
 * Never touches `activeName`, foreign directories, or the other variant.
 */
export function pruneTargetCacheDirs(cacheRoot, variant, { keep = TARGET_CACHE_KEEP, activeName = "" } = {}) {
  if (!["prod", "dev"].includes(variant)) throw new Error(`variant must be prod or dev, got ${variant}`);
  if (!existsSync(cacheRoot)) return { kept: [], pruned: [] };
  const pattern = new RegExp(`^v1-${variant}-[0-9a-f]{16}$`);
  const managed = [];
  for (const entry of readdirSync(cacheRoot, { withFileTypes: true })) {
    if (!entry.isDirectory()) continue;
    if (!pattern.test(entry.name)) continue;
    const fullDir = join(cacheRoot, entry.name);
    const markerPath = join(fullDir, TARGET_CACHE_MARKER);
    if (!existsSync(markerPath)) continue;
    let stamp = 0;
    try {
      const data = JSON.parse(readFileSync(markerPath, "utf8"));
      const parsed = Date.parse(data?.lastUsedAt || data?.createdAt || "");
      stamp = Number.isFinite(parsed) ? parsed : 0;
    } catch {
      stamp = 0;
    }
    if (stamp === 0) {
      try { stamp = statSync(markerPath).mtimeMs; } catch { stamp = 0; }
    }
    managed.push({ name: entry.name, fullDir, stamp });
  }
  managed.sort((a, b) => (b.stamp - a.stamp) || (a.name < b.name ? 1 : -1));
  const kept = [];
  const pruned = [];
  for (const item of managed) {
    if (item.name === activeName || kept.length < keep) {
      kept.push(item.name);
      continue;
    }
    rmSync(item.fullDir, { recursive: true, force: true });
    pruned.push(item.name);
  }
  return { kept, pruned };
}

/** Refuses the owner's development `~/.cargo` directory. */
export function assertDedicatedReleaseCargoHome(cargoHome) {
  if (!cargoHome) throw new Error("release CARGO_HOME is required");
  const normalized = String(cargoHome).replaceAll("\\", "/").replace(/\/+$/, "");
  const homeNorm = homedir().replaceAll("\\", "/").replace(/\/+$/, "");
  if (normalized === `${homeNorm}/.cargo` || /\/\.cargo$/i.test(normalized)) {
    throw new Error(`refusing to use development Cargo folder "${cargoHome}"; use a dedicated release-only folder`);
  }
  return cargoHome;
}

/**
 * The crates that are always compiled anew, as `name@version`: the app's own (no source in
 * Cargo.lock) and those of the suite's repositories. What is kept is only other people's code.
 */
export function ownCrates(lockText) {
  const found = [];
  for (const block of String(lockText || "").split(/\r?\n\[\[package\]\]\r?\n/).slice(1)) {
    const field = (key) => new RegExp(`^${key} = "([^"]+)"`, "m").exec(block)?.[1];
    const source = field("source");
    if (!source || /^git\+https:\/\/github\.com\/kslabs-apps\//.test(source)) found.push(`${field("name")}@${field("version")}`);
  }
  return found;
}

/** Parses `Cargo.lock` into `Map<"<name>-<version>.crate", "<64-hex checksum>">`. */
export function parseCargoLockChecksums(lockText) {
  const map = new Map();
  const blocks = String(lockText || "").split(/\r?\n\[\[package\]\]\r?\n/).slice(1);
  for (const block of blocks) {
    const name = /^name = "([^"]+)"/m.exec(block)?.[1];
    const version = /^version = "([^"]+)"/m.exec(block)?.[1];
    const checksum = /^checksum = "([0-9a-fA-F]{64})"/m.exec(block)?.[1];
    if (name && version && checksum) {
      map.set(`${name}-${version}.crate`, checksum.toLowerCase());
    }
  }
  return map;
}

/** Walks `registry/cache` recursively for `.crate` files. */
function findCrateFiles(cacheDir) {
  const found = [];
  if (!existsSync(cacheDir)) return found;
  const walk = (dir) => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const full = join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.isFile() && entry.name.endsWith(".crate")) found.push({ name: entry.name, path: full });
    }
  };
  walk(cacheDir);
  return found;
}

/**
 * Verifies every `.crate` file inside the dedicated release `cargoHome` matches its SHA-256
 * checksum in `Cargo.lock` before any build runs. Optionally prunes stale `.crate` files not
 * referenced by `Cargo.lock`.
 */
export function verifyCargoCrateCache(cargoHome, lockText, { pruneStale = false } = {}) {
  assertDedicatedReleaseCargoHome(cargoHome);
  const expected = parseCargoLockChecksums(lockText);
  const cacheDir = join(cargoHome, "registry", "cache");
  const crates = findCrateFiles(cacheDir);
  const problems = [];
  let verifiedCount = 0;
  let prunedCount = 0;

  for (const crate of crates) {
    const want = expected.get(crate.name);
    if (!want) {
      if (pruneStale) {
        unlinkSync(crate.path);
        prunedCount++;
      } else {
        problems.push(`unexpected crate not in Cargo.lock: ${crate.name}`);
      }
      continue;
    }
    const got = sha256File(crate.path);
    if (got !== want) {
      problems.push(`checksum mismatch for ${crate.name}: got ${got}, expected ${want}`);
      continue;
    }
    verifiedCount++;
  }
  if (verifiedCount === 0) {
    problems.push(`no verified .crate files found in ${cacheDir}`);
  }
  return { ok: problems.length === 0, verifiedCount, prunedCount, problems };
}
