#!/usr/bin/env node
// ks-hotspot-audit: scans 90-day git history for churn hotspots and cross-module co-change coupling
// pairs (Spec 84 §3.1.2). Pure Node.js standard library + git only.
//
// Usage:
//   node typescript/tools/ks-hotspot-audit.mjs [repoDir] [--days 90] [--top-percent 3] [--min-cochange 2] [--max-pairs 20] [--json]

import { execFileSync } from "node:child_process";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";

export const DEFAULT_DAYS = 90;
export const DEFAULT_TOP_PERCENT = 3;
export const DEFAULT_MIN_COCHANGE = 2;
export const DEFAULT_MAX_PAIRS = 20;

const COMMIT_MARKER = "COMMIT:";

/** Maps a repo-relative file path to its logical module name for co-change analysis. */
export function moduleOf(filePath) {
  const norm = String(filePath || "").replaceAll("\\", "/").replace(/^\.\//, "");
  const parts = norm.split("/").filter(Boolean);
  if (parts.length <= 1) return "(root)";
  // Deeper module groupings used across KS-Suite repos.
  if (parts[0] === "shared" && parts[1] === "plugins" && parts.length >= 4) {
    return `${parts[0]}/${parts[1]}/${parts[2]}`;
  }
  if (
    ["shared", "desktop", "mobile", "tv", "crates", "kotlin", "rust", "typescript"].includes(parts[0]) &&
    parts.length >= 3
  ) {
    return `${parts[0]}/${parts[1]}`;
  }
  return parts[0];
}

/** Parses `git log --no-merges --numstat --format=COMMIT:%H` output into commits. */
export function parseGitLogNumstat(rawLog) {
  const commits = [];
  let current = null;
  for (const line of String(rawLog || "").split(/\r?\n/)) {
    if (!line.trim()) continue;
    if (line.startsWith(COMMIT_MARKER)) {
      if (current) commits.push(current);
      current = { sha: line.slice(COMMIT_MARKER.length).trim(), files: [] };
      continue;
    }
    if (!current) continue;
    const parts = line.split("\t");
    if (parts.length < 3) continue;
    const added = parts[0] === "-" ? 0 : Number.parseInt(parts[0], 10) || 0;
    const deleted = parts[1] === "-" ? 0 : Number.parseInt(parts[1], 10) || 0;
    const rawPath = parts.slice(2).join("\t").trim();
    // Normalize simple rename syntax `old => new` or `dir/{old => new}/file`.
    const filePath = rawPath.replace(/\{[^{}]*=>\s*([^{}]*)\}/g, "$1").replace(/^.*=>\s*/, "").trim();
    if (!filePath) continue;
    current.files.push({ path: filePath.replaceAll("\\", "/"), added, deleted, churn: added + deleted });
  }
  if (current) commits.push(current);
  return commits;
}

/** Computes top `topPercent`% churn hotspots and cross-module co-change coupling pairs. */
export function analyzeHotspots(
  commits,
  {
    topPercent = DEFAULT_TOP_PERCENT,
    minCommitsForPair = DEFAULT_MIN_COCHANGE,
    maxPairs = DEFAULT_MAX_PAIRS,
  } = {},
) {
  const fileStats = new Map();
  const moduleCommits = new Map();
  const pairCounts = new Map();

  for (const commit of commits) {
    const touchedModules = new Set();
    const seenFilesInCommit = new Set();
    for (const file of commit.files) {
      let st = fileStats.get(file.path);
      if (!st) {
        st = { path: file.path, commits: 0, added: 0, deleted: 0, churn: 0, score: 0 };
        fileStats.set(file.path, st);
      }
      if (!seenFilesInCommit.has(file.path)) {
        st.commits += 1;
        seenFilesInCommit.add(file.path);
      }
      st.added += file.added;
      st.deleted += file.deleted;
      st.churn += file.churn;
      touchedModules.add(moduleOf(file.path));
    }

    const mods = [...touchedModules].sort();
    for (const mod of mods) {
      moduleCommits.set(mod, (moduleCommits.get(mod) ?? 0) + 1);
    }
    for (let i = 0; i < mods.length; i++) {
      for (let j = i + 1; j < mods.length; j++) {
        const key = `${mods[i]}\0${mods[j]}`;
        pairCounts.set(key, (pairCounts.get(key) ?? 0) + 1);
      }
    }
  }

  const allFiles = [...fileStats.values()].map((f) => ({
    ...f,
    score: f.commits * Math.max(1, f.churn),
  }));
  allFiles.sort((a, b) => b.score - a.score || b.commits - a.commits || b.churn - a.churn || a.path.localeCompare(b.path));

  const hotspotCount = allFiles.length === 0 ? 0 : Math.max(1, Math.ceil(allFiles.length * (topPercent / 100)));
  const hotspots = allFiles.slice(0, hotspotCount);

  const couplings = [];
  for (const [key, sharedCommits] of pairCounts.entries()) {
    if (sharedCommits < minCommitsForPair) continue;
    const [a, b] = key.split("\0");
    const commitsA = moduleCommits.get(a) ?? 0;
    const commitsB = moduleCommits.get(b) ?? 0;
    const union = commitsA + commitsB - sharedCommits;
    const minCount = Math.min(commitsA, commitsB);
    couplings.push({
      a,
      b,
      sharedCommits,
      commitsA,
      commitsB,
      overlap: minCount > 0 ? Number((sharedCommits / minCount).toFixed(3)) : 0,
      jaccard: union > 0 ? Number((sharedCommits / union).toFixed(3)) : 0,
    });
  }
  couplings.sort(
    (x, y) =>
      y.sharedCommits - x.sharedCommits ||
      y.overlap - x.overlap ||
      y.jaccard - x.jaccard ||
      x.a.localeCompare(y.a) ||
      x.b.localeCompare(y.b),
  );

  return {
    commitCount: commits.length,
    fileCount: allFiles.length,
    moduleCount: moduleCommits.size,
    topPercent,
    hotspots,
    couplings: couplings.slice(0, maxPairs),
  };
}

/** Runs `git log` for the last `days` days on `repoDir` and returns the hotspot/coupling report. */
export function auditHotspots(
  repoDir = ".",
  {
    days = DEFAULT_DAYS,
    topPercent = DEFAULT_TOP_PERCENT,
    minCommitsForPair = DEFAULT_MIN_COCHANGE,
    maxPairs = DEFAULT_MAX_PAIRS,
    exec = execFileSync,
  } = {},
) {
  const raw = String(
    exec(
      "git",
      ["-C", resolve(repoDir), "log", `--since=${days}.days`, "--no-merges", "--numstat", `--format=${COMMIT_MARKER}%H`],
      { encoding: "utf8", maxBuffer: 64 * 1024 * 1024, stdio: ["ignore", "pipe", "pipe"] },
    ),
  );
  const commits = parseGitLogNumstat(raw);
  return {
    days,
    ...analyzeHotspots(commits, { topPercent, minCommitsForPair, maxPairs }),
  };
}

function parseArgs(argv) {
  const opts = {
    repoDir: ".",
    days: DEFAULT_DAYS,
    topPercent: DEFAULT_TOP_PERCENT,
    minCommitsForPair: DEFAULT_MIN_COCHANGE,
    maxPairs: DEFAULT_MAX_PAIRS,
    json: false,
  };
  let positionalSeen = false;
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--days") {
      opts.days = Number(argv[++i]);
      if (!Number.isInteger(opts.days) || opts.days <= 0) throw new Error("--days must be a positive integer");
    } else if (arg === "--top-percent") {
      opts.topPercent = Number(argv[++i]);
      if (!Number.isFinite(opts.topPercent) || opts.topPercent <= 0 || opts.topPercent > 100) {
        throw new Error("--top-percent must be in (0, 100]");
      }
    } else if (arg === "--min-cochange") {
      opts.minCommitsForPair = Number(argv[++i]);
      if (!Number.isInteger(opts.minCommitsForPair) || opts.minCommitsForPair < 1) {
        throw new Error("--min-cochange must be a positive integer");
      }
    } else if (arg === "--max-pairs") {
      opts.maxPairs = Number(argv[++i]);
      if (!Number.isInteger(opts.maxPairs) || opts.maxPairs < 1) {
        throw new Error("--max-pairs must be a positive integer");
      }
    } else if (arg === "--json") {
      opts.json = true;
    } else if (arg.startsWith("-")) {
      throw new Error(`unknown flag: ${arg}`);
    } else if (!positionalSeen) {
      opts.repoDir = arg;
      positionalSeen = true;
    } else {
      throw new Error(`unexpected argument: ${arg}`);
    }
  }
  return opts;
}

function main(argv) {
  let opts;
  try {
    opts = parseArgs(argv);
  } catch (err) {
    console.error(`ks-hotspot-audit: ${err.message}`);
    console.error("usage: ks-hotspot-audit.mjs [repoDir] [--days 90] [--top-percent 3] [--min-cochange 2] [--max-pairs 20] [--json]");
    return 2;
  }

  const report = auditHotspots(opts.repoDir, opts);
  if (opts.json) {
    console.log(JSON.stringify(report, null, 2));
    return 0;
  }

  console.log(
    `ks-hotspot-audit (${report.days}d): ${report.commitCount} commit(s), ${report.fileCount} file(s), ${report.moduleCount} module(s).`,
  );
  console.log(`Top ${report.topPercent}% churn hotspots (${report.hotspots.length}):`);
  for (const h of report.hotspots) {
    console.log(`  - ${h.path} (score=${h.score}, commits=${h.commits}, +${h.added}/-${h.deleted}, churn=${h.churn})`);
  }
  console.log(`Cross-module co-change coupling pairs (${report.couplings.length}):`);
  for (const c of report.couplings) {
    console.log(`  - ${c.a} <-> ${c.b} (shared=${c.sharedCommits}, overlap=${c.overlap}, jaccard=${c.jaccard})`);
  }
  return 0;
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  process.exit(main(process.argv.slice(2)));
}
