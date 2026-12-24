import assert from "node:assert/strict";
import { test } from "node:test";
import { parseArgs, runSoloModeSwitch } from "../tools/solo-mode-switch.mjs";

test("parseArgs validates repo and mutually exclusive flags", () => {
  assert.deepEqual(parseArgs(["--repo", "kslabs-apps/demo", "--enable"]), {
    repo: "kslabs-apps/demo",
    action: "enable",
    apply: false,
    reviewer: "",
  });
  assert.throws(() => parseArgs(["--repo", "bad", "--enable"]));
  assert.throws(() => parseArgs(["--repo", "kslabs-apps/demo", "--enable", "--undo"]));
  assert.throws(() => parseArgs(["--repo", "kslabs-apps/demo"]));
});

test("enable dry-run performs zero writes and prints exact plan", () => {
  const writes: string[] = [];
  const logs: string[] = [];
  const res = runSoloModeSwitch({
    repo: "kslabs-apps/demo",
    action: "enable",
    apply: false,
    get: (p: string) => {
      if (p === "environments/production") {
        return {
          protection_rules: [{ type: "required_reviewers", reviewers: [{ type: "User", id: 1 }] }],
          deployment_branch_policy: { protected_branches: false, custom_branch_policies: true },
        };
      }
      throw new Error("HTTP 404");
    },
    request: (m: string, p: string) => { writes.push(`${m} ${p}`); },
    log: (s: string) => { logs.push(s); },
  });
  assert.equal(res.applied, false);
  assert.deepEqual(writes, []);
  assert.ok(logs.some((l) => l.includes("DRY-RUN")));
  assert.ok(logs.some((l) => l.includes("KS_RELEASE_MODE=solo")));
  assert.ok(logs.some((l) => l.includes("remove required_reviewers")));
});

test("undo dry-run performs zero writes and prints restore plan", () => {
  const writes: string[] = [];
  const logs: string[] = [];
  const res = runSoloModeSwitch({
    repo: "kslabs-apps/demo",
    action: "undo",
    reviewer: "owner-login",
    apply: false,
    get: (p: string) => {
      if (p === "environments/production") return { protection_rules: [], deployment_branch_policy: { protected_branches: false, custom_branch_policies: true } };
      if (p === "actions/variables/KS_RELEASE_MODE") return { value: "solo" };
      throw new Error("HTTP 404");
    },
    request: (m: string, p: string) => { writes.push(`${m} ${p}`); },
    log: (s: string) => { logs.push(s); },
  });
  assert.equal(res.applied, false);
  assert.deepEqual(writes, []);
  assert.ok(logs.some((l) => l.includes("DELETE repository variable KS_RELEASE_MODE")));
  assert.ok(logs.some((l) => l.includes("restore required_reviewers (owner-login)")));
});

test("enable --apply sets KS_RELEASE_MODE=solo and removes required_reviewers", () => {
  const writes: Array<{ m: string; p: string; b: unknown }> = [];
  const res = runSoloModeSwitch({
    repo: "kslabs-apps/demo",
    action: "enable",
    apply: true,
    get: () => ({
      protection_rules: [{ type: "required_reviewers", reviewers: [{ type: "User", id: 1 }] }],
      deployment_branch_policy: { protected_branches: false, custom_branch_policies: true },
    }),
    request: (m: string, p: string, b?: unknown) => { writes.push({ m, p, b }); },
    log: () => {},
  });
  assert.equal(res.applied, true);
  assert.equal(writes[0].m, "PATCH");
  assert.equal(writes[0].p, "actions/variables/KS_RELEASE_MODE");
  assert.equal(writes[1].m, "PUT");
  assert.equal(writes[1].p, "environments/production");
});

test("undo --apply requires --reviewer and restores reviewer before deleting variable", () => {
  assert.throws(() =>
    runSoloModeSwitch({
      repo: "kslabs-apps/demo",
      action: "undo",
      apply: true,
      get: () => ({ protection_rules: [], deployment_branch_policy: { protected_branches: false, custom_branch_policies: true } }),
      request: () => {},
      log: () => {},
    }),
  );

  const writes: Array<{ m: string; p: string }> = [];
  const res = runSoloModeSwitch({
    repo: "kslabs-apps/demo",
    action: "undo",
    reviewer: "owner-login",
    apply: true,
    get: (p: string) => {
      if (p === "../users/owner-login") return { id: 42 };
      return { protection_rules: [], deployment_branch_policy: { protected_branches: false, custom_branch_policies: true } };
    },
    request: (m: string, p: string) => { writes.push({ m, p }); },
    log: () => {},
  });
  assert.equal(res.applied, true);
  assert.deepEqual(writes, [
    { m: "PUT", p: "environments/production" },
    { m: "DELETE", p: "actions/variables/KS_RELEASE_MODE" },
  ]);
});
