#!/usr/bin/env node
// Shared release proof gate (Spec 12 §§3a & 3b). Node standard library only.
//
// Confirms BEFORE any release builds, approves, or publishes that:
//   1. `ci-pass` succeeded on a `ci.yml` run whose tree matches the target or latest code commit.
//   2. `device-round` commit status succeeded with an exact 40-char `tree=<40hex>` match and exact
//      `<platform>=pass` tokens for every platform this release publishes.
//
// Env:
//   GH_TOKEN            GitHub token with actions:read and statuses:read
//   GITHUB_REPOSITORY   owner/repo
//   KS_VARIANT          "dev" (skips with notice) or "prod" (default)
//   KS_PLATFORMS        Space- or comma-separated list from: android, google-tv, mac, windows, chrome
//   KS_TARGET_SHA       Target commit SHA (defaults to HEAD)
//   KS_CI_WORKFLOW      CI workflow filename (default: "ci.yml")

import { execFileSync } from "node:child_process";
import { pathToFileURL } from "node:url";
import { GIT_OID_FULL_LOWER } from "./git-oid.mjs";

export const ALLOWED_PLATFORMS = Object.freeze(["android", "google-tv", "mac", "windows", "chrome"]);
const ALLOWED_PLATFORM_SET = new Set(ALLOWED_PLATFORMS);
const ALLOWED_EVENTS = new Set(["pull_request", "push", "workflow_dispatch"]);

/** True when a repo-relative path is documentation only. */
export function isDocsOnly(filePath) {
  const norm = String(filePath).replace(/\\/g, "/").replace(/^\.\//, "");
  return norm.startsWith("specs/") || norm.startsWith("docs/") || norm.toLowerCase().endsWith(".md");
}

/** Parses and validates the exact list of platforms this release publishes. */
export function parsePlatforms(raw) {
  const items = String(raw || "")
    .split(/[\s,]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  if (items.length === 0) {
    return { ok: false, platforms: [], error: `KS_PLATFORMS is required (allowed: ${ALLOWED_PLATFORMS.join(", ")})` };
  }
  const unknown = items.filter((p) => !ALLOWED_PLATFORM_SET.has(p));
  if (unknown.length > 0) {
    return {
      ok: false,
      platforms: [],
      error: `unknown platform(s): ${unknown.join(", ")} (allowed: ${ALLOWED_PLATFORMS.join(", ")})`,
    };
  }
  return { ok: true, platforms: [...new Set(items)], error: null };
}

function defaultGit(args) {
  return execFileSync("git", args, { encoding: "utf8" }).trim();
}

/**
 * Resolves `{ targetSha, targetTree, codeSha, codeTree }`.
 * If every file changed between `codeSha` and `targetSha` is docs-only (`specs/**`, `docs/**`, `*.md`),
 * proofs for `codeTree` are accepted alongside `targetTree`.
 */
export function resolveCodeCommit(targetSha, git = defaultGit) {
  const targetTree = git(["rev-parse", `${targetSha}^{tree}`]).toLowerCase();
  const codeSha = git(["log", "-n", "1", "--format=%H", targetSha, "--", ".", ":!specs/**", ":!docs/**", ":(exclude,glob)**/*.md"]) || targetSha;
  if (codeSha === targetSha) {
    return { targetSha, targetTree, codeSha, codeTree: targetTree };
  }
  const changedRaw = git(["diff", "--name-only", codeSha, targetSha]);
  const changed = changedRaw ? changedRaw.split(/\r?\n/).filter(Boolean) : [];
  if (changed.every(isDocsOnly)) {
    const codeTree = git(["rev-parse", `${codeSha}^{tree}`]).toLowerCase();
    return { targetSha, targetTree, codeSha, codeTree };
  }
  return { targetSha, targetTree, codeSha: targetSha, codeTree: targetTree };
}

/** Extracts the exact 40- or 64-char `tree=<sha>` token from a `device-round` status description. */
export function extractTreeSha(description) {
  const tokens = String(description || "").trim().split(/\s+/).filter(Boolean);
  const matches = tokens.filter((t) => t.startsWith("tree="));
  if (matches.length !== 1) return null;
  const value = matches[0].slice("tree=".length).toLowerCase();
  return GIT_OID_FULL_LOWER.test(value) ? value : null;
}

/** Strict token check: ONLY exact `<platform>=pass` counts (rejects `mac:pass`, `mac=skip`, `mac=fail`, `mac not run`, etc.). */
export function hasExactPlatformPass(description, platform) {
  const tokens = String(description || "").trim().split(/\s+/).filter(Boolean);
  return tokens.includes(`${platform}=pass`);
}

/** Finds all successful CI runs matching `targetTree` or `codeTree` (any allowed event). */
export function matchingTreeRuns(runs, targetTree, codeTree) {
  const trees = new Set([targetTree, codeTree].filter(Boolean).map((t) => t.toLowerCase()));
  return (runs || []).filter((r) => {
    const treeId = r?.head_commit?.tree_id?.toLowerCase();
    return r && r.conclusion === "success" && ALLOWED_EVENTS.has(r.event) && treeId && trees.has(treeId);
  });
}

/**
 * Evaluates Proof 1 (`ci-pass`) across matching-tree workflow runs.
 */
export async function checkCiPass({ runs, targetTree, codeTree, fetchJobs }) {
  const candidates = matchingTreeRuns(runs, targetTree, codeTree);
  for (const run of candidates) {
    const jobs = await fetchJobs(run.id);
    const ciPass = (jobs || []).find((j) => j && j.name === "ci-pass" && j.conclusion === "success");
    if (ciPass) {
      return { ok: true, runId: run.id, event: run.event, tree: run.head_commit.tree_id.toLowerCase() };
    }
  }
  return { ok: false, reason: "no successful CI run with passing ci-pass job for target/code tree" };
}

/**
 * Evaluates Proof 2 (`device-round`) across `targetSha`, `codeSha`, and any matching-tree CI run `head_sha`s.
 * Survives squash and rebase merges because every status must carry an exact 40-char `tree=<40hex>`.
 */
export function evaluateDeviceRound({
  statusesBySha,
  candidateShas,
  targetSha,
  targetTree,
  codeSha,
  codeTree,
  platforms,
}) {
  const trees = new Set([targetTree, codeTree].filter(Boolean).map((t) => t.toLowerCase()));
  const order = [...new Set((candidateShas || [targetSha, codeSha]).filter(Boolean))];
  const seenReasons = [];

  for (const sha of order) {
    const statuses = statusesBySha[sha] || [];
    const latest = statuses.find((s) => s && s.context === "device-round");
    if (!latest) continue;

    // A failing/pending device-round status directly on the target commit fails immediately.
    if (sha === targetSha && latest.state !== "success") {
      return { ok: false, reason: `device-round state is "${latest.state}" on target commit ${sha}` };
    }
    if (latest.state !== "success") {
      seenReasons.push(`state is "${latest.state}" on ${sha}`);
      continue;
    }

    const desc = String(latest.description || "");
    const foundTree = extractTreeSha(desc);
    if (!foundTree) {
      seenReasons.push(`missing full 40/64-char tree=<sha> on ${sha}`);
      continue;
    }
    if (!trees.has(foundTree)) {
      seenReasons.push(`tree=${foundTree} on ${sha} does not match target/code tree`);
      continue;
    }

    const missingPlatforms = platforms.filter((p) => !hasExactPlatformPass(desc, p));
    if (missingPlatforms.length > 0) {
      seenReasons.push(`missing exact pass token(s) ${missingPlatforms.map((p) => `${p}=pass`).join(", ")} on ${sha}`);
      continue;
    }
    return { ok: true, sha, tree: foundTree, description: desc };
  }

  return {
    ok: false,
    reason: seenReasons.length > 0 ? seenReasons.join("; ") : "no device-round commit status found for target/code tree",
  };
}

/** Full release-proof check with injectable `git` and `apiGet` for unit tests. */
export async function checkReleaseProofs({ env = process.env, git = defaultGit, apiGet }) {
  const variant = env.KS_VARIANT || "prod";
  if (variant === "dev") {
    return {
      ok: true,
      skipped: true,
      message: "DEV build: skipping production ci-pass and device-round proofs.",
    };
  }

  const parsedPlatforms = parsePlatforms(env.KS_PLATFORMS);
  if (!parsedPlatforms.ok) {
    return { ok: false, skipped: false, errors: [parsedPlatforms.error] };
  }

  const repo = env.GITHUB_REPOSITORY;
  if (!repo) {
    return { ok: false, skipped: false, errors: ["GITHUB_REPOSITORY is required for production proof checks"] };
  }

  const targetSha = env.KS_TARGET_SHA || git(["rev-parse", "HEAD"]);
  const ciWorkflow = env.KS_CI_WORKFLOW || "ci.yml";
  const { targetTree, codeSha, codeTree } = resolveCodeCommit(targetSha, git);

  const runsResp = await apiGet(`/repos/${repo}/actions/workflows/${encodeURIComponent(ciWorkflow)}/runs?status=success&per_page=50`);
  const allRuns = runsResp?.workflow_runs || [];
  const ci = await checkCiPass({
    runs: allRuns,
    targetTree,
    codeTree,
    fetchJobs: async (runId) => {
      const jobsResp = await apiGet(`/repos/${repo}/actions/runs/${runId}/jobs?per_page=100`);
      return jobsResp?.jobs || [];
    },
  });

  // Check target commit, latest code commit, AND every matching-tree CI run head_sha (squash/rebase safe).
  const candidateShas = [
    ...new Set([
      targetSha,
      codeSha,
      ...matchingTreeRuns(allRuns, targetTree, codeTree).map((r) => r.head_sha),
    ].filter(Boolean)),
  ];
  const statusesBySha = {};
  for (const sha of candidateShas) {
    statusesBySha[sha] = await apiGet(`/repos/${repo}/commits/${sha}/statuses?per_page=50`);
  }

  const device = evaluateDeviceRound({
    statusesBySha,
    candidateShas,
    targetSha,
    targetTree,
    codeSha,
    codeTree,
    platforms: parsedPlatforms.platforms,
  });

  const errors = [];
  if (!ci.ok) errors.push(`missing proof ci-pass: ${ci.reason}`);
  if (!device.ok) errors.push(`missing proof device-round: ${device.reason}`);
  return {
    ok: errors.length === 0,
    skipped: false,
    targetSha,
    targetTree,
    codeSha,
    codeTree,
    platforms: parsedPlatforms.platforms,
    ci,
    device,
    errors,
  };
}

function makeApiGet(token) {
  return async (path) => {
    const headers = {
      Accept: "application/vnd.github+json",
      "X-GitHub-Api-Version": "2022-11-28",
      "User-Agent": "ks-core-release-proofs",
    };
    if (token) headers.Authorization = `Bearer ${token}`;
    const res = await fetch(`https://api.github.com${path}`, { headers });
    if (!res.ok) {
      throw new Error(`GitHub API ${path} returned ${res.status}: ${await res.text()}`);
    }
    return res.json();
  };
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  const token = process.env.GH_TOKEN;
  const variant = process.env.KS_VARIANT || "prod";
  if (variant !== "dev" && !token) {
    console.error("::error::GH_TOKEN is required to check ci-pass and device-round proofs.");
    process.exit(1);
  }
  try {
    const result = await checkReleaseProofs({ env: process.env, apiGet: makeApiGet(token) });
    if (result.skipped) {
      console.log(`::notice::${result.message}`);
      process.exit(0);
    }
    if (!result.ok) {
      for (const err of result.errors) console.error(`::error::${err}`);
      process.exit(1);
    }
    console.log(
      `Proofs OK for ${result.targetSha.slice(0, 12)} (code ${result.codeSha.slice(0, 12)}, tree ${result.codeTree}): ` +
        `ci-pass run ${result.ci.runId} (${result.ci.event}), device-round on ${result.device.sha.slice(0, 12)} "${result.device.description}"`,
    );
  } catch (err) {
    console.error(`::error::failed to check release proofs: ${err.message}`);
    process.exit(1);
  }
}
