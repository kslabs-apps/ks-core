#!/usr/bin/env node
// Full-state snapshot and verified restore (Replit-style checkpoint):
// captures git state (HEAD, branch, staged/unstaged patches, untracked file list/small copies),
// optional status-board.json, and test-seed metadata (SHA-256 + byte size).
//
//   node checkpoint.mjs save [--root <dir>] [--store <dir>] [--label <text>] [--board <file>] [--seed <path>]...
//   node checkpoint.mjs list [--store <dir>]
//   node checkpoint.mjs verify <id> [--store <dir>]
//   node checkpoint.mjs restore <id> [--root <dir>] [--store <dir>] [--board <file>] [--dry-run] [--apply-git]
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from "node:fs";
import { dirname, isAbsolute, join, relative, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const SCHEMA_VERSION = 1;
const MAX_UNTRACKED_COPY_BYTES = 1024 * 1024; // 1 MiB per untracked file
const SAFE_ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;

function assertSafeId(id) {
  if (typeof id !== "string" || !SAFE_ID.test(id) || id.includes("..") || id.includes("/") || id.includes("\\")) {
    throw new Error(`invalid checkpoint id: ${JSON.stringify(id)}`);
  }
  return id;
}

function resolveContained(baseDir, candidate, label, { allowSame = false } = {}) {
  if (typeof candidate !== "string" || candidate.length === 0 || candidate.includes("\0")) {
    throw new Error(`invalid ${label}: ${JSON.stringify(candidate)}`);
  }
  const absBase = resolve(baseDir);
  const absTarget = resolve(absBase, candidate);
  const rel = relative(absBase, absTarget);
  const escaped = rel.startsWith("..") || isAbsolute(rel) || (!allowSame && rel === "");
  if (escaped) {
    throw new Error(`${label} escapes allowed directory: ${candidate}`);
  }
  return absTarget;
}

function assertSafeRelativeEntry(rel, label) {
  if (typeof rel !== "string" || rel.length === 0 || rel.includes("\0") || isAbsolute(rel) || /^[A-Za-z]:/.test(rel)) {
    throw new Error(`invalid relative ${label}: ${JSON.stringify(rel)}`);
  }
  const normalized = rel.replaceAll("\\", "/");
  if (normalized.split("/").some((part) => part === "..")) {
    throw new Error(`${label} must not contain parent traversal: ${rel}`);
  }
  return normalized;
}

function sha256(buf) {
  return createHash("sha256").update(buf).digest("hex");
}

function defaultStore(root) {
  return join(root, ".ks-checkpoints");
}

function makeId(label = "") {
  const stamp = new Date().toISOString().replace(/[:.]/g, "-");
  const slug = label
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, 32);
  return slug ? `${stamp}-${slug}` : stamp;
}

function git(root, args) {
  return execFileSync("git", args, { cwd: root, encoding: "utf8" });
}

function collectSeedMeta(root, seedPaths) {
  const entries = [];
  const walk = (absPath) => {
    const st = statSync(absPath);
    if (st.isDirectory()) {
      for (const name of readdirSync(absPath).sort()) {
        walk(join(absPath, name));
      }
      return;
    }
    if (!st.isFile()) return;
    const data = readFileSync(absPath);
    entries.push({
      path: relative(root, absPath).replaceAll("\\", "/"),
      bytes: st.size,
      sha256: sha256(data),
    });
  };
  for (const seed of seedPaths) {
    const abs = resolveContained(absRootOrFallback(root), seed, "seed", { allowSame: true });
    if (!existsSync(abs)) {
      entries.push({ path: relative(absRootOrFallback(root), abs).replaceAll("\\", "/"), missing: true });
      continue;
    }
    walk(abs);
  }
  return entries;
}

function absRootOrFallback(root) {
  return resolve(root);
}

function writeTracked(dir, relPath, content, manifestFiles) {
  const full = join(dir, relPath);
  mkdirSync(dirname(full), { recursive: true });
  const buf = Buffer.isBuffer(content) ? content : Buffer.from(content, "utf8");
  writeFileSync(full, buf);
  manifestFiles[relPath.replaceAll("\\", "/")] = { bytes: buf.length, sha256: sha256(buf) };
}

export function saveCheckpoint({
  root = process.cwd(),
  store = defaultStore(root),
  label = "",
  boardPath = join(root, "status-board.json"),
  seedPaths = [],
} = {}) {
  const absRoot = resolve(root);
  const absStore = resolve(store);
  const id = assertSafeId(makeId(label));
  const snapDir = resolveContained(absStore, id, "checkpoint id");
  mkdirSync(snapDir, { recursive: true });

  const files = {};
  const isGit = existsSync(join(absRoot, ".git"));
  if (isGit) {
    const head = git(absRoot, ["rev-parse", "HEAD"]).trim();
    const branch = git(absRoot, ["rev-parse", "--abbrev-ref", "HEAD"]).trim();
    const stagedPatch = git(absRoot, ["diff", "--cached", "--binary"]);
    const unstagedPatch = git(absRoot, ["diff", "--binary"]);
    const untracked = git(absRoot, ["ls-files", "--others", "--exclude-standard"])
      .split("\n")
      .map((s) => s.trim())
      .filter(Boolean);
    const copiedUntracked = [];
    for (const rel of untracked) {
      const safeRel = assertSafeRelativeEntry(rel, "untracked");
      const full = resolveContained(absRoot, safeRel, "untracked");
      if (!existsSync(full)) continue;
      const st = statSync(full);
      if (st.isFile() && st.size <= MAX_UNTRACKED_COPY_BYTES) {
        const destRel = join("untracked", safeRel).replaceAll("\\", "/");
        writeTracked(snapDir, destRel, readFileSync(full), files);
        copiedUntracked.push(safeRel);
      }
    }
    writeTracked(
      snapDir,
      "git-state.json",
      JSON.stringify({ head, branch, dirty: Boolean(stagedPatch || unstagedPatch || untracked.length), untracked, copiedUntracked }, null, 2) + "\n",
      files,
    );
    writeTracked(snapDir, "staged.patch", stagedPatch, files);
    writeTracked(snapDir, "unstaged.patch", unstagedPatch, files);
  }

  let hasBoard = false;
  const absBoard = resolveContained(absRoot, boardPath, "boardPath");
  if (existsSync(absBoard)) {
    hasBoard = true;
    writeTracked(snapDir, "status-board.json", readFileSync(absBoard), files);
  }

  const seedMeta = collectSeedMeta(absRoot, seedPaths);
  writeTracked(snapDir, "seed-meta.json", JSON.stringify({ entries: seedMeta }, null, 2) + "\n", files);

  const manifest = {
    schemaVersion: SCHEMA_VERSION,
    id,
    label,
    createdAt: new Date().toISOString(),
    hasGit: isGit,
    hasBoard,
    seedCount: seedMeta.length,
    files,
  };
  writeFileSync(join(snapDir, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
  return { id, dir: snapDir, manifest };
}

export function listCheckpoints(store) {
  const absStore = resolve(store);
  if (!existsSync(absStore)) return [];
  return readdirSync(absStore)
    .sort()
    .map((entry) => {
      const mPath = join(absStore, entry, "manifest.json");
      if (!existsSync(mPath)) return null;
      const manifest = JSON.parse(readFileSync(mPath, "utf8"));
      return { id: manifest.id, label: manifest.label, createdAt: manifest.createdAt, hasGit: manifest.hasGit, hasBoard: manifest.hasBoard, seedCount: manifest.seedCount };
    })
    .filter(Boolean);
}

export function verifyCheckpoint(id, store) {
  assertSafeId(id);
  const absStore = resolve(store);
  const snapDir = resolveContained(absStore, id, "checkpoint id");
  const mPath = join(snapDir, "manifest.json");
  if (!existsSync(mPath)) throw new Error(`checkpoint "${id}" not found in ${store}`);
  const manifest = JSON.parse(readFileSync(mPath, "utf8"));
  const problems = [];
  for (const [rel, meta] of Object.entries(manifest.files ?? {})) {
    let full;
    try {
      const safeRel = assertSafeRelativeEntry(rel, "manifest file");
      full = resolveContained(snapDir, safeRel, "manifest file");
    } catch (e) {
      problems.push(e.message);
      continue;
    }
    if (!existsSync(full)) {
      problems.push(`missing file: ${rel}`);
      continue;
    }
    const buf = readFileSync(full);
    if (buf.length !== meta.bytes) problems.push(`size mismatch for ${rel}: got ${buf.length}, expected ${meta.bytes}`);
    const digest = sha256(buf);
    if (digest !== meta.sha256) problems.push(`sha256 mismatch for ${rel}: got ${digest}, expected ${meta.sha256}`);
  }
  return { ok: problems.length === 0, problems, manifest, snapDir };
}

export function restoreCheckpoint(
  id,
  {
    root = process.cwd(),
    store = defaultStore(root),
    boardPath = join(root, "status-board.json"),
    dryRun = false,
    applyGit = false,
  } = {},
) {
  assertSafeId(id);
  const absRoot = resolve(root);
  const check = verifyCheckpoint(id, store);
  if (!check.ok) {
    throw new Error(`checkpoint "${id}" integrity check failed:\n${check.problems.join("\n")}`);
  }
  const actions = [];
  const { manifest, snapDir } = check;

  if (manifest.hasBoard) {
    const dest = resolveContained(absRoot, boardPath, "boardPath");
    actions.push(`restore status-board -> ${dest}`);
    if (!dryRun) {
      mkdirSync(dirname(dest), { recursive: true });
      copyFileSync(join(snapDir, "status-board.json"), dest);
    }
  }

  if (applyGit && manifest.hasGit) {
    const state = JSON.parse(readFileSync(join(snapDir, "git-state.json"), "utf8"));
    const stagedPatch = readFileSync(join(snapDir, "staged.patch"), "utf8");
    const unstagedPatch = readFileSync(join(snapDir, "unstaged.patch"), "utf8");
    if (unstagedPatch.trim()) {
      actions.push("apply unstaged.patch");
      if (!dryRun) git(absRoot, ["apply", "--whitespace=nowarn", join(snapDir, "unstaged.patch")]);
    }
    if (stagedPatch.trim()) {
      actions.push("apply staged.patch (--index)");
      if (!dryRun) git(absRoot, ["apply", "--index", "--whitespace=nowarn", join(snapDir, "staged.patch")]);
    }
    for (const rel of state.copiedUntracked ?? []) {
      const safeRel = assertSafeRelativeEntry(rel, "untracked");
      const src = resolveContained(join(snapDir, "untracked"), safeRel, "untracked source");
      const dest = resolveContained(absRoot, safeRel, "untracked destination");
      actions.push(`restore untracked ${safeRel}`);
      if (!dryRun) {
        mkdirSync(dirname(dest), { recursive: true });
        copyFileSync(src, dest);
      }
    }
  }

  const seedMeta = JSON.parse(readFileSync(join(snapDir, "seed-meta.json"), "utf8"));
  const seedDiffs = [];
  for (const entry of seedMeta.entries ?? []) {
    const safePath = assertSafeRelativeEntry(entry.path, "seed");
    const full = resolveContained(absRoot, safePath, "seed");
    if (entry.missing) {
      if (existsSync(full)) seedDiffs.push(`unexpected seed file present: ${safePath}`);
      continue;
    }
    if (!existsSync(full)) {
      seedDiffs.push(`missing seed file: ${safePath}`);
      continue;
    }
    const actual = sha256(readFileSync(full));
    if (actual !== entry.sha256) seedDiffs.push(`seed hash drift: ${safePath}`);
  }

  return { id, dryRun, actions, seedDiffs, manifest };
}

function parseCliArgs(argv) {
  const opts = { command: argv[0] ?? null, id: null, root: process.cwd(), store: null, label: "", boardPath: null, seedPaths: [], dryRun: false, applyGit: false };
  for (let i = 1; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--root" && i + 1 < argv.length) opts.root = resolve(argv[++i]);
    else if (arg === "--store" && i + 1 < argv.length) opts.store = resolve(argv[++i]);
    else if (arg === "--label" && i + 1 < argv.length) opts.label = argv[++i];
    else if (arg === "--board" && i + 1 < argv.length) opts.boardPath = argv[++i];
    else if (arg === "--seed" && i + 1 < argv.length) opts.seedPaths.push(argv[++i]);
    else if (arg === "--dry-run") opts.dryRun = true;
    else if (arg === "--apply-git") opts.applyGit = true;
    else if (!opts.id && !arg.startsWith("-")) opts.id = arg;
    else throw new Error(`unexpected argument: ${arg}`);
  }
  opts.store = opts.store ?? defaultStore(opts.root);
  opts.boardPath = opts.boardPath ?? join(opts.root, "status-board.json");
  return opts;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    const opts = parseCliArgs(process.argv.slice(2));
    if (opts.command === "save") {
      const res = saveCheckpoint(opts);
      console.log(`saved checkpoint ${res.id}`);
    } else if (opts.command === "list") {
      for (const item of listCheckpoints(opts.store)) {
        console.log(`${item.id}\t${item.createdAt}\t${item.label || "-"}`);
      }
    } else if (opts.command === "verify" && opts.id) {
      const res = verifyCheckpoint(opts.id, opts.store);
      if (!res.ok) {
        console.error(res.problems.join("\n"));
        process.exitCode = 1;
      } else {
        console.log(`checkpoint ${opts.id}: OK`);
      }
    } else if (opts.command === "restore" && opts.id) {
      const res = restoreCheckpoint(opts.id, opts);
      console.log(JSON.stringify({ id: res.id, dryRun: res.dryRun, actions: res.actions, seedDiffs: res.seedDiffs }, null, 2));
    } else {
      console.error("usage: node checkpoint.mjs save|list|verify <id>|restore <id> [--root <dir>] [--store <dir>] [--label <text>] [--board <file>] [--seed <path>]... [--dry-run] [--apply-git]");
      process.exitCode = 2;
    }
  } catch (e) {
    console.error(`checkpoint: ${e.message}`);
    process.exitCode = 1;
  }
}
