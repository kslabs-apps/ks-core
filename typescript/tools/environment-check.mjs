#!/usr/bin/env node
// Is the environment "production" of an app's repository really protected? Run by both release checks
// (kotlin-app-release.yml, tauri-app-release-check.yml) in every production run, before anything waits
// for an approval or reads a secret (specs/release-workflow.md, "Secrets"). Node's standard library
// and gh (GH_TOKEN: the job's own read token).
//
//   GH_REPO=<owner>/<repo> [KS_HANDS_FREE_RELEASE=true] [KS_RELEASE_MODE=solo] node environment-check.mjs
//
// It fails when the environment does not exist, has no required reviewer, is not limited to branch and
// tag patterns, allows a pattern that is not in shared/release-secrets.json, or cannot be read. A
// hands-free release (D53) may have no reviewer, only while GitHub's rules guard main instead. In
// solo mode (KS_RELEASE_MODE=solo, a repository variable — never org-level), no required reviewer is
// needed on production, while main must still require ci-pass, tag rules must protect release tags,
// and production's deployment branch policy must allow only main and the release tags. If GitHub
// hides bypass_actors from the token in solo mode, it emits a ::notice:: instead of failing. It
// changes nothing.

import { execFileSync } from "node:child_process";
import { readFileSync, realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

const WANTED = JSON.parse(readFileSync(new URL("../../shared/release-secrets.json", import.meta.url), "utf8")).environment;

const unreadable = (what, e) => `${what} cannot be read (${e.message}), so nothing shows that the production secrets are protected`;

/**
 * Why GitHub's rulesets do not make `branch` the gate of a release, one line each: a pull request and
 * a status check must be required, each by a ruleset that nobody may bypass. GitHub shows who may
 * bypass a ruleset only to a token that may change it; without that list the answer is no.
 */
export function branchProblems(get, branch) {
  let rules;
  try {
    rules = get(`rules/branches/${branch}?per_page=100`);
    if (!Array.isArray(rules) || rules.length === 100) throw new Error("an incomplete list");
  } catch (e) { return [unreadable(`the rules of ${branch}`, e)]; }
  const bypass = (id) => {
    try {
      const actors = get(`rulesets/${id}`)?.bypass_actors;
      if (!Array.isArray(actors)) return unreadable(`who may bypass it (ruleset ${id})`, new Error("GitHub does not show it to this token"));
      return actors.length ? `someone may bypass it (ruleset ${id})` : "";
    } catch (e) { return unreadable(`who may bypass it (ruleset ${id})`, e); }
  };
  return [
    ["a pull request", (r) => r.type === "pull_request"],
    ["a status check", (r) => r.type === "required_status_checks" && r.parameters?.required_status_checks?.length],
  ].flatMap(([what, is]) => {
    const why = rules.filter(is).map((r) => bypass(r.ruleset_id));
    if (!why.length) return [`${branch} does not require ${what}`];
    return why.includes("") ? [] : [`${branch} requires ${what}, but ${why[0]}`];
  });
}

function hasCiPassCheck(rules) {
  return rules.some(
    (r) =>
      r.type === "required_status_checks" &&
      Array.isArray(r.parameters?.required_status_checks) &&
      r.parameters.required_status_checks.some((c) => c?.context === "ci-pass"),
  );
}

function patternCovers(rulePattern, wantedTag) {
  const pat = String(rulePattern).replace(/^refs\/tags\//, "");
  if (pat === "~ALL" || pat === "*" || pat === wantedTag) return true;
  const sample = wantedTag.replace(/\*/g, "1");
  const re = new RegExp("^" + pat.replace(/[.+?^${}()|[\]\\]/g, "\\$&").replace(/\*/g, ".*") + "$");
  return re.test(sample);
}

/** Whether a ruleset's `ref_name` condition covers every one of these tag patterns. */
export function coversReleaseTags(refName, wantedTags) {
  const include = refName?.include;
  const exclude = Array.isArray(refName?.exclude) ? refName.exclude : [];
  if (!Array.isArray(include) || !include.length) return false;
  const targets = Array.isArray(wantedTags) && wantedTags.length ? wantedTags : ["v*.*.*"];
  return targets.every((tag) => {
    const included = include.some((pat) => patternCovers(pat, tag));
    const excluded = exclude.some((pat) => patternCovers(pat, tag));
    return included && !excluded;
  });
}

/**
 * Checks required when KS_RELEASE_MODE === "solo" and production has no required reviewer:
 * - `branch` must require the `ci-pass` status check.
 * - Release tags must be protected by an active tag ruleset (`enforcement === "active"`) whose
 *   `conditions.ref_name.include` covers the release tag pattern(s) and includes deletion or update.
 * - Unreadable ruleset details (HTTP error or missing fields) are treated as not proven (FAIL).
 * - If GitHub hides `bypass_actors` from this token on a readable ruleset, emit a notice instead of failing.
 */
export function soloProblems(get, branch, note = () => {}, wantedTags = WANTED.tags) {
  const problems = [];
  let branchRules = [];
  try {
    branchRules = get(`rules/branches/${branch}?per_page=100`);
    if (!Array.isArray(branchRules) || branchRules.length === 100) throw new Error("an incomplete list");
  } catch (e) {
    return [unreadable(`the rules of ${branch}`, e)];
  }
  if (!hasCiPassCheck(branchRules)) {
    problems.push(`${branch} does not require the "ci-pass" status check`);
  }

  let rulesets;
  try {
    rulesets = get("rulesets?per_page=100");
    if (!Array.isArray(rulesets) || rulesets.length === 100) throw new Error("an incomplete list");
  } catch (e) {
    problems.push(unreadable("the repository rulesets", e));
    return problems;
  }

  let hasTagRule = false;
  const unreadableRulesets = [];
  for (const rs of rulesets) {
    let detail;
    try {
      detail = get(`rulesets/${rs.id}`);
    } catch (e) {
      if (rs.target === "tag") unreadableRulesets.push(unreadable(`tag ruleset ${rs.id}`, e));
      else note(`GitHub hid details for non-tag ruleset ${rs.id} from this token (${e.message}).`);
      continue;
    }
    if (!detail || typeof detail !== "object") {
      if (rs.target === "tag") unreadableRulesets.push(`tag ruleset ${rs.id} details are missing or unreadable`);
      continue;
    }
    if (!Array.isArray(detail.bypass_actors)) {
      note(`GitHub hid bypass_actors for ruleset ${rs.id} from this token; continuing in solo mode.`);
    }
    const target = detail.target ?? rs.target;
    if (target !== "tag") continue;
    if (detail.enforcement !== "active") continue;
    const include = detail.conditions?.ref_name?.include;
    const rules = detail.rules;
    if (!Array.isArray(include) || !Array.isArray(rules)) {
      unreadableRulesets.push(`tag ruleset ${rs.id} is missing conditions.ref_name.include or rules`);
      continue;
    }
    const protectsTags = rules.some((r) => r.type === "deletion") && rules.some((r) => r.type === "update");
    if (protectsTags && coversReleaseTags(detail.conditions?.ref_name, wantedTags)) {
      hasTagRule = true;
    }
  }
  if (!hasTagRule) {
    if (unreadableRulesets.length) problems.push(...unreadableRulesets);
    else problems.push("no active tag ruleset covers release tags against deletion or update");
  }
  if (!problems.length) {
    note(`Solo mode active (KS_RELEASE_MODE=solo): no manual reviewer required because ${branch} requires "ci-pass" and active tag rules protect release tags.`);
  }
  return problems;
}

/** What is wrong with the environment, one line each. `get(path)`: GitHub's answer, or it throws. `note` hears notices (e.g. why no reviewer is needed). */
export function environmentProblems(get, handsFree = false, note = () => {}, wanted = WANTED, releaseMode = "") {
  const at = `environments/${wanted.name}`;
  let environment;
  try { environment = get(at); } catch (e) {
    return [/HTTP 404/.test(e.message) ? "it does not exist" : unreadable("its rules", e)];
  }
  if (!Array.isArray(environment?.protection_rules) || environment.deployment_branch_policy === undefined) return [unreadable("its rules", new Error("an answer without them"))];
  const problems = [];
  const reviewed = environment.protection_rules.some((r) => r.type === "required_reviewers" && r.reviewers?.length);
  const solo = releaseMode === "solo";
  if (!reviewed && solo) {
    const [branch] = wanted.branches;
    const open = soloProblems(get, branch, note, wanted.tags);
    problems.push(...open.map((p) => `it has no required reviewer in solo mode (KS_RELEASE_MODE=solo), but ${p}`));
  } else if (!reviewed && !handsFree) {
    problems.push("it has no required reviewer, so nothing waits for the owner's approval");
  } else if (!reviewed && handsFree) {
    const [branch] = wanted.branches;
    const open = branchProblems(get, branch);
    problems.push(...open.map((p) => `it has no required reviewer, and KS_HANDS_FREE_RELEASE is true, but ${p}`));
    if (!open.length) note(`This release has no manual approval because ${branch} is the gate: KS_HANDS_FREE_RELEASE is true, and ${branch} requires a pull request and a status check that nobody may bypass.`);
  }
  const policy = environment.deployment_branch_policy;
  if (policy === null) return [...problems, "it allows every branch and tag"];
  if (policy.custom_branch_policies !== true) return [...problems, 'it allows every protected branch ("protected branches only") instead of chosen branches and tags'];
  try {
    const { total_count: total, branch_policies: list } = get(`${at}/deployment-branch-policies?per_page=100`);
    if (!Array.isArray(list) || list.length !== total) throw new Error("an incomplete list");
    if (!list.length) problems.push("it names no branch or tag that may use it");
    for (const { name, type = "branch" } of list) {
      if (!(type === "tag" ? wanted.tags : wanted.branches).includes(name)) problems.push(`it allows the ${type} pattern "${name}", which is not one of: branch ${wanted.branches.join(", ")}; tags ${wanted.tags.join(", ")}`);
    }
  } catch (e) { problems.push(unreadable("the branches and tags it allows", e)); }
  return problems;
}

function main() {
  const repo = process.env.GH_REPO;
  if (!repo) { console.error("environment-check: GH_REPO is not set"); return 2; }
  const notes = [];
  const problems = environmentProblems(
    (path) => {
      try { return JSON.parse(execFileSync("gh", ["api", `repos/${repo}/${path}`], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] })); } catch (e) {
        throw new Error(String(e.stderr || e.message).trim().split("\n")[0]);
      }
    },
    process.env.KS_HANDS_FREE_RELEASE === "true",
    (why) => { if (why) notes.push(why); },
    WANTED,
    (process.env.KS_RELEASE_MODE || "").trim(),
  );
  if (problems.length) {
    for (const p of problems) console.log(`::error::The environment ${WANTED.name} of ${repo}: ${p}.`);
    console.log("::error::This production run stops before any approval or secret. The owner repairs the environment with scripts/sync-prod-secrets.sh of KS-Suite, then runs it again.");
  } else {
    for (const n of notes) console.log(`::notice::${n}`);
    console.log(`The environment ${WANTED.name} of ${repo} is protected: it allows only ${WANTED.branches.join(", ")} and the release tags.`);
  }
  return problems.length ? 1 : 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main());
