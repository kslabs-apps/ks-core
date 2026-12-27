#!/usr/bin/env node
// Owner-only helper to switch a single repository between standard manual-approval mode and
// solo mode (KS_RELEASE_MODE=solo, Spec 12 §3a.1). Never run live by AI agents.
//
// Usage:
//   node typescript/tools/solo-mode-switch.mjs --repo <owner/repo> --enable [--apply]
//   node typescript/tools/solo-mode-switch.mjs --repo <owner/repo> --undo [--reviewer <login>] [--apply]
//
// To compare every app with the wanted settings, or to change one app to all of them, use
// app-settings.mjs, which calls this file for the solo mode.
//
// Default is dry-run: prints the exact changes that would be made without writing anything.
// Only modifies GitHub when --apply is explicitly passed.

import { execFileSync } from "node:child_process";
import { realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { applyRefused } from "./owner-only.mjs";

const REPO_RE = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;

export function parseArgs(argv) {
  let repo = "";
  let action = "";
  let apply = false;
  let reviewer = "";
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--repo") repo = argv[++i] || "";
    else if (a === "--enable") action = action ? "conflict" : "enable";
    else if (a === "--undo") action = action ? "conflict" : "undo";
    else if (a === "--reviewer") reviewer = argv[++i] || "";
    else if (a === "--apply") apply = true;
    else if (a === "--dry-run") apply = false;
    else throw new Error(`Unknown argument: ${a}`);
  }
  if (!REPO_RE.test(repo)) throw new Error(`Invalid or missing --repo (<owner/repo>): ${repo || "(empty)"}`);
  if (action !== "enable" && action !== "undo") throw new Error("Specify exactly one of --enable or --undo");
  return { repo, action, apply, reviewer };
}

/**
 * Computes (and optionally applies) the exact solo-mode switch or undo for one repository.
 * Returns `{ applied, actions }` describing every planned or executed mutation.
 */
export function runSoloModeSwitch({ repo, action, apply = false, reviewer = "", get, request, log = console.log }) {
  const envPath = `environments/production`;
  const env = get(envPath);
  const currentRules = Array.isArray(env?.protection_rules) ? env.protection_rules : [];
  const otherRules = currentRules.filter((r) => r.type !== "required_reviewers");
  const hadReviewers = currentRules.some((r) => r.type === "required_reviewers" && r.reviewers?.length);

  let hasSoloVar = false;
  try {
    const v = get("actions/variables/KS_RELEASE_MODE");
    hasSoloVar = v?.value === "solo";
  } catch {
    hasSoloVar = false;
  }

  const actions = [];
  if (action === "enable") {
    actions.push(`SET repository variable KS_RELEASE_MODE=solo on ${repo} (currently: ${hasSoloVar ? "solo" : "unset/other"})`);
    actions.push(`PUT ${envPath}: remove required_reviewers (currently present: ${hadReviewers ? "yes" : "no"}); keep all other rules and deployment_branch_policy unchanged`);
  } else {
    const login = reviewer || env?.owner || "";
    actions.push(`DELETE repository variable KS_RELEASE_MODE on ${repo}`);
    actions.push(`PUT ${envPath}: restore required_reviewers${login ? ` (${login})` : ""}; keep all other rules and deployment_branch_policy unchanged`);
  }

  log(`[${apply ? "APPLY" : "DRY-RUN"}] ${action.toUpperCase()} solo mode for ${repo}:`);
  for (const line of actions) log(`  - ${line}`);

  if (!apply) {
    log("No changes made (dry-run). Re-run with --apply to execute.");
    return { applied: false, actions };
  }

  if (action === "enable") {
    try {
      request("PATCH", "actions/variables/KS_RELEASE_MODE", { name: "KS_RELEASE_MODE", value: "solo" });
    } catch {
      request("POST", "actions/variables", { name: "KS_RELEASE_MODE", value: "solo" });
    }
    request("PUT", envPath, {
      reviewers: [],
      deployment_branch_policy: env?.deployment_branch_policy ?? { protected_branches: false, custom_branch_policies: true },
      wait_timer: otherRules.find((r) => r.type === "wait_timer")?.wait_timer ?? 0,
    });
  } else {
    if (!reviewer) {
      throw new Error("--undo with --apply requires --reviewer <github-login> so required_reviewers is explicitly restored");
    }
    const user = get(`../users/${reviewer}`);
    request("PUT", envPath, {
      reviewers: [{ type: "User", id: user.id }],
      deployment_branch_policy: env?.deployment_branch_policy ?? { protected_branches: false, custom_branch_policies: true },
      wait_timer: otherRules.find((r) => r.type === "wait_timer")?.wait_timer ?? 0,
    });
    try {
      request("DELETE", "actions/variables/KS_RELEASE_MODE");
    } catch {
      // Variable may already be absent.
    }
  }
  return { applied: true, actions };
}

function ghApi(repo, method, path, body) {
  const fullPath = path.startsWith("../") ? path.slice(3) : `repos/${repo}/${path}`;
  const args = ["api", "-X", method, fullPath];
  if (body !== undefined) args.push("--input", "-");
  const out = execFileSync("gh", args, {
    encoding: "utf8",
    input: body !== undefined ? JSON.stringify(body) : undefined,
    stdio: ["pipe", "pipe", "pipe"],
  });
  return out.trim() ? JSON.parse(out) : null;
}

function main() {
  const opts = parseArgs(process.argv.slice(2));
  const refused = opts.apply ? applyRefused() : null;
  if (refused) { console.error(`solo-mode-switch: ${refused}`); return 2; }
  runSoloModeSwitch({
    ...opts,
    get: (p) => ghApi(opts.repo, "GET", p),
    request: (m, p, b) => ghApi(opts.repo, m, p, b),
  });
  return 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) {
  try {
    process.exit(main());
  } catch (e) {
    console.error(`solo-mode-switch: ${e.message}`);
    process.exit(1);
  }
}
