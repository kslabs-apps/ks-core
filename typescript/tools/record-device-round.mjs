#!/usr/bin/env node
// Verified programmatic `device-round` status recorder (Spec 19 §4 / D85).
// Node standard library only.
//
// Hand-typed CLI pass flags are intentionally NOT accepted. Only the automated
// test runner (`test-round.mjs`) may call `recordDeviceRoundFromResults(...)` after
// verifying a clean git working tree and complete `core` case results.

import { execFileSync } from "node:child_process";
import { pathToFileURL } from "node:url";

const ALLOWED_PLATFORMS = new Set(["android", "google-tv", "mac", "windows", "chrome"]);
const ALLOWED_STATUSES = new Set(["pass", "fail", "skip"]);
const FULL_HEX_40 = /^[0-9a-f]{40}$/i;
const REPO_PATTERN = /^[^/\s]+\/[^/\s]+$/;
const SHA_PATTERN = /^[0-9a-f]{7,40}$/i;

function defaultGit(args) {
  return execFileSync("git", args, { encoding: "utf8" }).trim();
}

function defaultPostStatus({ repo, sha, payload }) {
  const args = [
    "api",
    `repos/${repo}/statuses/${sha}`,
    "-X",
    "POST",
    "-f",
    `context=${payload.context}`,
    "-f",
    `state=${payload.state}`,
    "-f",
    `description=${payload.description}`,
  ];
  if (payload.target_url) args.push("-f", `target_url=${payload.target_url}`);
  execFileSync("gh", args, { stdio: "inherit" });
}

/**
 * Normalizes and validates runner result objects before recording `device-round`.
 * Every entry must come from a runner object with `{ platform, status, coreComplete }`.
 */
export function buildVerifiedStatusPayload({ sha, tree, results, targetUrl }, git = defaultGit) {
  if (!sha || !SHA_PATTERN.test(sha)) {
    throw new Error("sha (7-40 hex chars) is required");
  }
  const dirty = git(["status", "--porcelain"]);
  if (dirty.length > 0) {
    throw new Error("refusing to record device-round: git working tree is dirty");
  }
  const resolvedTree = (tree || git(["rev-parse", `${sha}^{tree}`])).toLowerCase();
  if (!FULL_HEX_40.test(resolvedTree)) {
    throw new Error(`resolved tree SHA "${resolvedTree}" is not a full 40-char hex hash`);
  }
  if (!Array.isArray(results) || results.length === 0) {
    throw new Error("results must be a non-empty array of runner result objects");
  }

  const seen = new Map();
  for (const entry of results) {
    if (!entry || typeof entry !== "object") {
      throw new Error("each result must be an object with { platform, status, coreComplete }");
    }
    const { platform, status, coreComplete } = entry;
    if (!ALLOWED_PLATFORMS.has(platform)) {
      throw new Error(`unknown platform "${platform}" (allowed: ${[...ALLOWED_PLATFORMS].join(", ")})`);
    }
    if (!ALLOWED_STATUSES.has(status)) {
      throw new Error(`invalid status "${status}" for ${platform} (allowed: pass, fail, skip)`);
    }
    if (status === "pass" && coreComplete !== true) {
      throw new Error(`refusing to record ${platform}=pass: core cases are incomplete`);
    }
    seen.set(platform, { platform, status, coreComplete: coreComplete === true });
  }

  const normalized = [...seen.values()];
  const anyFail = normalized.some((r) => r.status === "fail");
  const state = anyFail ? "failure" : "success";
  const resultTokens = normalized
    .map((r) => `${r.platform}=${r.status === "pass" && r.coreComplete ? "pass" : r.status}`)
    .join(" ");
  const description = `tree=${resolvedTree} ${resultTokens}`;
  const payload = { context: "device-round", state, description };
  if (targetUrl) payload.target_url = targetUrl;
  return payload;
}

/**
 * Programmatic entry point called only by `test-round.mjs` (never via hand-typed CLI flags).
 */
export function recordDeviceRoundFromResults({
  repo,
  sha,
  tree,
  results,
  targetUrl,
  dryRun = false,
  git = defaultGit,
  postStatus = defaultPostStatus,
}) {
  if (!repo || !REPO_PATTERN.test(repo)) {
    throw new Error("repo (<owner/repo>) is required");
  }
  const payload = buildVerifiedStatusPayload({ sha, tree, results, targetUrl }, git);
  if (dryRun) {
    return { repo, sha, dryRun: true, ...payload };
  }
  postStatus({ repo, sha, payload });
  return { repo, sha, dryRun: false, ...payload };
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  console.error(
    "::error::Direct CLI recording is disabled (Spec 19 §4). Hand-typed pass flags are not accepted; only test-round.mjs may call recordDeviceRoundFromResults().",
  );
  process.exit(1);
}
