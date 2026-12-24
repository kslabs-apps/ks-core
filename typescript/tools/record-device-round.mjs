#!/usr/bin/env node
// Records the `device-round` commit status checked by check-release-proofs.mjs (Spec 12 §§3a & 3b).
// Node standard library only.
//
//   node typescript/tools/record-device-round.mjs --repo <owner/repo> --sha <commit>
//                                                 --results "mac=pass windows=pass"
//                                                 [--tree <40hex>] [--target-url <url>] [--dry-run]
//
// Allowed platforms: android, google-tv, mac, windows, chrome.
// Allowed results:   pass, fail, skip.

import { execFileSync } from "node:child_process";
import { pathToFileURL } from "node:url";

const ALLOWED_PLATFORMS = new Set(["android", "google-tv", "mac", "windows", "chrome"]);
const ALLOWED_RESULTS = new Set(["pass", "fail", "skip"]);
const FULL_HEX_40 = /^[0-9a-f]{40}$/i;

export function parseResults(raw) {
  const tokens = String(raw || "")
    .split(/[\s,]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  if (tokens.length === 0) throw new Error("--results is required (e.g. \"mac=pass windows=pass\")");
  const seen = new Map();
  for (const token of tokens) {
    const idx = token.indexOf("=");
    if (idx <= 0) throw new Error(`invalid result token "${token}"; expected <platform>=<pass|fail|skip>`);
    const platform = token.slice(0, idx);
    const result = token.slice(idx + 1);
    if (!ALLOWED_PLATFORMS.has(platform)) {
      throw new Error(`unknown platform "${platform}" (allowed: ${[...ALLOWED_PLATFORMS].join(", ")})`);
    }
    if (!ALLOWED_RESULTS.has(result)) {
      throw new Error(`invalid result "${result}" for ${platform} (allowed: pass, fail, skip)`);
    }
    seen.set(platform, result);
  }
  return [...seen.entries()].map(([platform, result]) => ({ platform, result }));
}

export function parseArgs(argv) {
  const out = { dryRun: false, results: null };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--dry-run") out.dryRun = true;
    else if (arg === "--repo") out.repo = argv[++i];
    else if (arg === "--sha") out.sha = argv[++i];
    else if (arg === "--results") out.results = parseResults(argv[++i]);
    else if (arg === "--tree") out.tree = argv[++i];
    else if (arg === "--target-url") out.targetUrl = argv[++i];
    else throw new Error(`unknown argument: ${arg}`);
  }
  if (!out.repo || !/^[^/\s]+\/[^/\s]+$/.test(out.repo)) throw new Error("--repo <owner/repo> is required");
  if (!out.sha || !/^[0-9a-f]{7,40}$/i.test(out.sha)) throw new Error("--sha <hex> is required");
  if (!out.results || out.results.length === 0) throw new Error("--results is required (e.g. \"mac=pass windows=pass\")");
  if (out.tree && !FULL_HEX_40.test(out.tree)) throw new Error("--tree must be a full 40-char hex tree SHA");
  return out;
}

export function buildStatusPayload(opts, git = (args) => execFileSync("git", args, { encoding: "utf8" }).trim()) {
  const tree = (opts.tree || git(["rev-parse", `${opts.sha}^{tree}`])).toLowerCase();
  if (!FULL_HEX_40.test(tree)) throw new Error(`resolved tree SHA "${tree}" is not a full 40-char hex hash`);
  const anyFail = opts.results.some((r) => r.result === "fail");
  const state = anyFail ? "failure" : "success";
  const resultTokens = opts.results.map((r) => `${r.platform}=${r.result}`).join(" ");
  const description = `tree=${tree} ${resultTokens}`;
  const payload = { context: "device-round", state, description };
  if (opts.targetUrl) payload.target_url = opts.targetUrl;
  return payload;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    const opts = parseArgs(process.argv.slice(2));
    const payload = buildStatusPayload(opts);
    if (opts.dryRun) {
      console.log(JSON.stringify({ repo: opts.repo, sha: opts.sha, ...payload }, null, 2));
      process.exit(0);
    }
    const args = [
      "api",
      `repos/${opts.repo}/statuses/${opts.sha}`,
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
  } catch (err) {
    console.error(`::error::${err.message}`);
    process.exit(1);
  }
}
