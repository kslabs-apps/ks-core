import assert from "node:assert/strict";
import { test } from "node:test";
import { environmentProblems } from "../tools/environment-check.mjs";

const basePolicy = {
  total_count: 2,
  branch_policies: [
    { name: "main", type: "branch" },
    { name: "v*.*.*", type: "tag" },
  ],
};

function makeApi({
  reviewers = [],
  policy = { custom_branch_policies: true },
  policies = basePolicy,
  branchRules = [{ type: "required_status_checks", ruleset_id: 10, parameters: { required_status_checks: [{ context: "ci-pass" }] } }],
  rulesets = [{ id: 10, target: "branch" }, { id: 20, target: "tag" }],
  rulesetDetails = {
    10: { target: "branch", rules: [{ type: "required_status_checks" }], bypass_actors: [] },
    20: { target: "tag", rules: [{ type: "deletion" }, { type: "update" }], bypass_actors: [] },
  },
} = {}) {
  return (path: string) => {
    if (path === "environments/production") {
      return {
        protection_rules: reviewers.length ? [{ type: "required_reviewers", reviewers }] : [],
        deployment_branch_policy: policy,
      };
    }
    if (path.startsWith("environments/production/deployment-branch-policies")) return policies;
    if (path.startsWith("rules/branches/")) return branchRules;
    if (path.startsWith("rulesets?per_page=100")) return rulesets;
    const m = /^rulesets\/(\d+)$/.exec(path);
    if (m) {
      const id = Number(m[1]);
      if (id in rulesetDetails) {
        const val = (rulesetDetails as Record<number, unknown>)[id];
        if (val instanceof Error) throw val;
        return val;
      }
      throw new Error("HTTP 403");
    }
    throw new Error(`Unexpected path: ${path}`);
  };
}

const WANTED = { name: "production", branches: ["main"], tags: ["v*.*.*"] };

test("solo mode PASSES with no reviewer when ci-pass, tag rules, and branch/tag policies are valid", () => {
  const notes: string[] = [];
  const problems = environmentProblems(makeApi(), false, (n) => notes.push(n), WANTED, "solo");
  assert.deepEqual(problems, []);
  assert.ok(notes.some((n) => n.includes("Solo mode active")));
});

test("solo mode FAILS when ci-pass status check is missing on main", () => {
  const problems = environmentProblems(
    makeApi({ branchRules: [{ type: "required_status_checks", ruleset_id: 10, parameters: { required_status_checks: [{ context: "other" }] } }] }),
    false,
    () => {},
    WANTED,
    "solo",
  );
  assert.ok(problems.some((p) => p.includes("ci-pass")));
});

test("solo mode FAILS when no tag ruleset protects release tags", () => {
  const problems = environmentProblems(
    makeApi({ rulesets: [{ id: 10, target: "branch" }] }),
    false,
    () => {},
    WANTED,
    "solo",
  );
  assert.ok(problems.some((p) => p.includes("tag ruleset")));
});

test("solo mode emits notice (not error) when GitHub hides bypass_actors from token", () => {
  const notes: string[] = [];
  const problems = environmentProblems(
    makeApi({
      rulesetDetails: {
        10: { target: "branch", rules: [{ type: "required_status_checks" }] }, // no bypass_actors
        20: { target: "tag", rules: [{ type: "deletion" }] }, // no bypass_actors
      },
    }),
    false,
    (n) => notes.push(n),
    WANTED,
    "solo",
  );
  assert.deepEqual(problems, []);
  assert.ok(notes.some((n) => n.includes("bypass_actors")));
});

test("solo mode FAILS when deployment branch policy allows an unexpected branch", () => {
  const problems = environmentProblems(
    makeApi({
      policies: { total_count: 2, branch_policies: [{ name: "main", type: "branch" }, { name: "dev", type: "branch" }] },
    }),
    false,
    () => {},
    WANTED,
    "solo",
  );
  assert.ok(problems.some((p) => p.includes('"dev"')));
});

test("non-solo mode still demands a required reviewer", () => {
  const problems = environmentProblems(makeApi(), false, () => {}, WANTED, "");
  assert.ok(problems.some((p) => p.includes("no required reviewer")));
});
