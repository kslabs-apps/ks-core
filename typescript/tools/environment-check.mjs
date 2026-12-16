#!/usr/bin/env node
// Is the environment "production" of an app's repository really protected? Run by both release checks
// (kotlin-app-release.yml, tauri-app-release-check.yml) in every production run, before anything waits
// for an approval or reads a secret (specs/release-workflow.md, "Secrets"). Node's standard library
// and gh (GH_TOKEN: the job's own read token).
//
//   GH_REPO=<owner>/<repo> node environment-check.mjs
//
// It fails when the environment does not exist, has no required reviewer, is not limited to branch and
// tag patterns, allows a pattern that is not in shared/release-secrets.json, or cannot be read. It
// changes nothing.

import { execFileSync } from "node:child_process";
import { readFileSync, realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

const WANTED = JSON.parse(readFileSync(new URL("../../shared/release-secrets.json", import.meta.url), "utf8")).environment;

/** What is wrong with the environment, one line each. `get(path)`: GitHub's answer, or it throws. */
export function environmentProblems(get, wanted = WANTED) {
  const at = `environments/${wanted.name}`;
  const unreadable = (what, e) => `${what} cannot be read (${e.message}), so nothing shows that the production secrets are protected`;
  let environment;
  try { environment = get(at); } catch (e) {
    return [/HTTP 404/.test(e.message) ? "it does not exist" : unreadable("its rules", e)];
  }
  if (!Array.isArray(environment?.protection_rules) || environment.deployment_branch_policy === undefined) return [unreadable("its rules", new Error("an answer without them"))];
  const problems = [];
  if (!environment.protection_rules.some((r) => r.type === "required_reviewers" && r.reviewers?.length)) problems.push("it has no required reviewer, so nothing waits for the owner's approval");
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
  const problems = environmentProblems((path) => {
    try { return JSON.parse(execFileSync("gh", ["api", `repos/${repo}/${path}`], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] })); } catch (e) {
      throw new Error(String(e.stderr || e.message).trim().split("\n")[0]);
    }
  });
  for (const p of problems) console.log(`::error::The environment ${WANTED.name} of ${repo}: ${p}.`);
  if (problems.length) console.log("::error::This production run stops before any approval or secret. The owner repairs the environment with scripts/sync-prod-secrets.sh of KS-Suite, then runs it again.");
  else console.log(`The environment ${WANTED.name} of ${repo} has a required reviewer and allows only ${WANTED.branches.join(", ")} and the release tags.`);
  return problems.length ? 1 : 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main());
