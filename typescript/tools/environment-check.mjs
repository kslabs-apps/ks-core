#!/usr/bin/env node
// Is the environment "production" of an app's repository really protected? Run by both release
// checks (kotlin-app-release.yml, tauri-app-release-check.yml) in every production run, before
// anything waits for an approval or reads a secret (specs/release-workflow.md, "Secrets"). Node's
// standard library and gh (GH_TOKEN: the job's own read token).
//
//   GH_REPO=<owner>/<repo> [KS_HANDS_FREE_RELEASE=true] node environment-check.mjs
//
// Fails when the environment does not exist, has no required reviewer, is not limited to branch and
// tag patterns, allows a pattern that is not in shared/release-secrets.json, or cannot be read. A
// hands-free release (D53) may have no reviewer, only while GitHub's rules guard main instead. It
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

/** What is wrong with the environment, one line each. `get(path)`: GitHub's answer, or it throws. `note` hears why no reviewer is needed. */
export function environmentProblems(get, handsFree = false, note = () => {}, wanted = WANTED) {
  const at = `environments/${wanted.name}`;
  let environment;
  try { environment = get(at); } catch (e) {
    return [/HTTP 404/.test(e.message) ? "it does not exist" : unreadable("its rules", e)];
  }
  if (!Array.isArray(environment?.protection_rules) || environment.deployment_branch_policy === undefined) return [unreadable("its rules", new Error("an answer without them"))];
  const problems = [];
  const reviewed = environment.protection_rules.some((r) => r.type === "required_reviewers" && r.reviewers?.length);
  if (!reviewed && !handsFree) problems.push("it has no required reviewer, so nothing waits for the owner's approval");
  if (!reviewed && handsFree) {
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
  const get = (path) => {
    try { return JSON.parse(execFileSync("gh", ["api", `repos/${repo}/${path}`], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] })); } catch (e) {
      throw new Error(String(e.stderr || e.message).trim().split("\n")[0]);
    }
  };
  let gate = "";
  const problems = environmentProblems(get, process.env.KS_HANDS_FREE_RELEASE === "true", (why) => { gate = why; });
  for (const p of problems) console.log(`::error::The environment ${WANTED.name} of ${repo}: ${p}.`);
  if (problems.length) console.log("::error::This production run stops before any approval or secret. The owner repairs the environment with scripts/sync-prod-secrets.sh of KS-Suite, then runs it again.");
  else console.log(`${gate && `::notice::${gate}\n`}The environment ${WANTED.name} of ${repo} is protected: it allows only ${WANTED.branches.join(", ")} and the release tags.`);
  return problems.length ? 1 : 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main());
