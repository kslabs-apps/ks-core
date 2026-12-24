// Shared release proof gate tests (Spec 12 §§3a & 3b).
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
// @ts-ignore: plain JavaScript modules
import { ALLOWED_PLATFORMS, checkCiPass, checkReleaseProofs, evaluateDeviceRound, extractTreeSha, hasExactPlatformPass, isDocsOnly, parsePlatforms, resolveCodeCommit } from "../tools/check-release-proofs.mjs";
// @ts-ignore: plain JavaScript modules
import { buildStatusPayload, parseArgs } from "../tools/record-device-round.mjs";

const root = fileURLToPath(new URL("../..", import.meta.url));
const TARGET_SHA = "1111111111111111111111111111111111111111";
const PR_HEAD_SHA = "9999999999999999999999999999999999999999";
const CODE_SHA = "2222222222222222222222222222222222222222";
const TARGET_TREE = "aaaaaaa111111111111111111111111111111111";
const CODE_TREE = "bbbbbbb222222222222222222222222222222222";
const STALE_TREE = "ccccccc333333333333333333333333333333333";

function makeGit({ targetTree = TARGET_TREE, codeSha = TARGET_SHA, codeTree = CODE_TREE, diff = "" } = {}) {
  return (args: string[]) => {
    const cmd = args.join(" ");
    if (cmd === `rev-parse ${TARGET_SHA}^{tree}`) return targetTree;
    if (cmd === `rev-parse ${CODE_SHA}^{tree}`) return codeTree;
    if (cmd.startsWith("log -n 1 --format=%H")) return codeSha;
    if (cmd === `diff --name-only ${CODE_SHA} ${TARGET_SHA}`) return diff;
    throw new Error(`unexpected git call: ${cmd}`);
  };
}

function makeApi({ runs = [], jobsByRun = {}, statusesBySha = {} }: any = {}) {
  return async (path: string) => {
    if (path.includes("/actions/workflows/") && path.includes("/runs")) return { workflow_runs: runs };
    const jobMatch = /\/actions\/runs\/(\d+)\/jobs/.exec(path);
    if (jobMatch) return { jobs: jobsByRun[jobMatch[1]] || [] };
    const statusMatch = /\/commits\/([0-9a-f]+)\/statuses/.exec(path);
    if (statusMatch) return statusesBySha[statusMatch[1]] || [];
    throw new Error(`unexpected API path: ${path}`);
  };
}

test("all 5 allowed platform names are accepted and unknown names are rejected", () => {
  assert.deepEqual([...ALLOWED_PLATFORMS], ["android", "google-tv", "mac", "windows", "chrome"]);
  assert.equal(parsePlatforms("android google-tv mac windows chrome").ok, true);
  assert.equal(parsePlatforms("mac,windows").ok, true);
  assert.equal(parsePlatforms("").ok, false);
  assert.equal(parsePlatforms("mac linux").ok, false);
  assert.equal(parsePlatforms("ios").ok, false);
  assert.equal(parsePlatforms("tv").ok, false);
});

test("strict <platform>=pass rejects ambiguous, skipped, failed, colon, and empty descriptions", () => {
  assert.equal(hasExactPlatformPass(`tree=${TARGET_TREE} mac=pass windows=pass`, "mac"), true);
  assert.equal(hasExactPlatformPass(`tree=${TARGET_TREE} google-tv=pass android=pass`, "google-tv"), true);
  assert.equal(hasExactPlatformPass(`tree=${TARGET_TREE} chrome=pass`, "chrome"), true);

  for (const bad of [
    "",
    `tree=${TARGET_TREE}`,
    `tree=${TARGET_TREE} mac not run`,
    `tree=${TARGET_TREE} mac=skip`,
    `tree=${TARGET_TREE} mac=fail`,
    `tree=${TARGET_TREE} mac:pass`,
    `tree=${TARGET_TREE} mac`,
    `tree=${TARGET_TREE} mac=passed`,
  ]) {
    assert.equal(hasExactPlatformPass(bad, "mac"), false, `should reject: ${bad}`);
  }
});

test("full 40-char tree=<sha> is strictly required", () => {
  assert.equal(extractTreeSha(`tree=${TARGET_TREE} mac=pass`), TARGET_TREE);
  assert.equal(extractTreeSha(`mac=pass`), null);
  assert.equal(extractTreeSha(`tree=${TARGET_TREE.slice(0, 12)} mac=pass`), null);
  assert.equal(extractTreeSha(`tree=nothex mac=pass`), null);
  assert.equal(extractTreeSha(`tree=${TARGET_TREE} tree=${CODE_TREE} mac=pass`), null);
});

test("squash-merged commit matches device-round posted on PR head with identical 40-char tree", async () => {
  const res = await checkReleaseProofs({
    env: {
      GITHUB_REPOSITORY: "example/app",
      KS_VARIANT: "prod",
      KS_PLATFORMS: "mac windows",
      KS_TARGET_SHA: TARGET_SHA,
    },
    git: makeGit(),
    apiGet: makeApi({
      runs: [{ id: 10, event: "pull_request", conclusion: "success", head_sha: PR_HEAD_SHA, head_commit: { tree_id: TARGET_TREE } }],
      jobsByRun: { 10: [{ name: "ci-pass", conclusion: "success" }] },
      statusesBySha: {
        [TARGET_SHA]: [],
        [PR_HEAD_SHA]: [{ context: "device-round", state: "success", description: `tree=${TARGET_TREE} mac=pass windows=pass` }],
      },
    }),
  });
  assert.equal(res.ok, true);
  assert.equal(res.device.sha, PR_HEAD_SHA);
  assert.equal(res.ci.runId, 10);
});

test("wrong or short tree hash fails even when status state is success", () => {
  for (const desc of [
    `mac=pass windows=pass`,
    `tree=${TARGET_TREE.slice(0, 12)} mac=pass windows=pass`,
    `tree=${STALE_TREE} mac=pass windows=pass`,
  ]) {
    const dev = evaluateDeviceRound({
      statusesBySha: { [TARGET_SHA]: [{ context: "device-round", state: "success", description: desc }] },
      targetSha: TARGET_SHA,
      targetTree: TARGET_TREE,
      codeSha: TARGET_SHA,
      codeTree: TARGET_TREE,
      platforms: ["mac", "windows"],
    });
    assert.equal(dev.ok, false, `should fail for: ${desc}`);
  }
});

test("missing ci-pass, missing device-round, or both fail naming the exact proof(s)", async () => {
  const missingCi = await checkReleaseProofs({
    env: { GITHUB_REPOSITORY: "example/app", KS_VARIANT: "prod", KS_PLATFORMS: "android", KS_TARGET_SHA: TARGET_SHA },
    git: makeGit(),
    apiGet: makeApi({
      runs: [{ id: 11, event: "push", conclusion: "success", head_sha: TARGET_SHA, head_commit: { tree_id: TARGET_TREE } }],
      jobsByRun: { 11: [{ name: "other-job", conclusion: "success" }] },
      statusesBySha: { [TARGET_SHA]: [{ context: "device-round", state: "success", description: `tree=${TARGET_TREE} android=pass` }] },
    }),
  });
  assert.equal(missingCi.ok, false);
  assert.match(missingCi.errors.join("\n"), /ci-pass/);

  const missingDevice = await checkReleaseProofs({
    env: { GITHUB_REPOSITORY: "example/app", KS_VARIANT: "prod", KS_PLATFORMS: "chrome", KS_TARGET_SHA: TARGET_SHA },
    git: makeGit(),
    apiGet: makeApi({
      runs: [{ id: 12, event: "workflow_dispatch", conclusion: "success", head_sha: TARGET_SHA, head_commit: { tree_id: TARGET_TREE } }],
      jobsByRun: { 12: [{ name: "ci-pass", conclusion: "success" }] },
      statusesBySha: { [TARGET_SHA]: [] },
    }),
  });
  assert.equal(missingDevice.ok, false);
  assert.match(missingDevice.errors.join("\n"), /device-round/);

  const missingBoth = await checkReleaseProofs({
    env: { GITHUB_REPOSITORY: "example/app", KS_VARIANT: "prod", KS_PLATFORMS: "mac windows", KS_TARGET_SHA: TARGET_SHA },
    git: makeGit(),
    apiGet: makeApi({ runs: [], statusesBySha: { [TARGET_SHA]: [] } }),
  });
  assert.equal(missingBoth.ok, false);
  assert.equal(missingBoth.errors.length, 2);
  assert.match(missingBoth.errors.join("\n"), /ci-pass/);
  assert.match(missingBoth.errors.join("\n"), /device-round/);
});

test("docs-only commit after code commit accepts code commit tree proofs", async () => {
  assert.equal(isDocsOnly("specs/release.md"), true);
  assert.equal(isDocsOnly("src/main.rs"), false);
  const resolved = resolveCodeCommit(TARGET_SHA, makeGit({ codeSha: CODE_SHA, diff: "specs/release.md\nCHANGELOG.md\n" }));
  assert.equal(resolved.codeSha, CODE_SHA);
  assert.equal(resolved.codeTree, CODE_TREE);

  const res = await checkReleaseProofs({
    env: { GITHUB_REPOSITORY: "example/app", KS_VARIANT: "prod", KS_PLATFORMS: "android google-tv", KS_TARGET_SHA: TARGET_SHA },
    git: makeGit({ codeSha: CODE_SHA, diff: "specs/release.md\nCHANGELOG.md\n" }),
    apiGet: makeApi({
      runs: [{ id: 13, event: "pull_request", conclusion: "success", head_sha: CODE_SHA, head_commit: { tree_id: CODE_TREE } }],
      jobsByRun: { 13: [{ name: "ci-pass", conclusion: "success" }] },
      statusesBySha: {
        [TARGET_SHA]: [],
        [CODE_SHA]: [{ context: "device-round", state: "success", description: `tree=${CODE_TREE} android=pass google-tv=pass` }],
      },
    }),
  });
  assert.equal(res.ok, true);
});

test("ci-pass rejects stale tree hash", async () => {
  const ci = await checkCiPass({
    runs: [{ id: 14, event: "pull_request", conclusion: "success", head_commit: { tree_id: STALE_TREE } }],
    targetTree: TARGET_TREE,
    codeTree: TARGET_TREE,
    fetchJobs: async () => [{ name: "ci-pass", conclusion: "success" }],
  });
  assert.equal(ci.ok, false);
});

test("variant=dev skips production proof checks", async () => {
  const res = await checkReleaseProofs({
    env: { KS_VARIANT: "dev", KS_PLATFORMS: "mac windows" },
    apiGet: async () => {
      throw new Error("should not call API for dev");
    },
  });
  assert.equal(res.ok, true);
  assert.equal(res.skipped, true);
});

test("record-device-round emits full 40-char tree and exact platform=result tokens", () => {
  const opts = parseArgs(["--repo", "example/app", "--sha", TARGET_SHA, "--results", "mac=pass windows=pass", "--dry-run"]);
  const payload = buildStatusPayload(opts, () => TARGET_TREE);
  assert.deepEqual(payload, {
    context: "device-round",
    state: "success",
    description: `tree=${TARGET_TREE} mac=pass windows=pass`,
  });

  const failPayload = buildStatusPayload(parseArgs(["--repo", "example/app", "--sha", TARGET_SHA, "--results", "mac=pass windows=fail"]), () => TARGET_TREE);
  assert.equal(failPayload.state, "failure");
  assert.throws(() => parseArgs(["--repo", "example/app", "--sha", TARGET_SHA, "--results", "ios=pass"]), /unknown platform/);
  assert.throws(() => parseArgs(["--repo", "example/app", "--sha", TARGET_SHA, "--results", "mac:pass"]), /invalid result token/);
});

test("release-proofs.yml uses zero secrets and required read-only permissions", () => {
  const wf = readFileSync(join(root, ".github/workflows/release-proofs.yml"), "utf8");
  assert.ok(!/secrets\./.test(wf), "must not use secrets");
  assert.ok(wf.includes("ubuntu-24.04"));
  assert.ok(wf.includes("timeout-minutes: 5"));
  assert.ok(wf.includes("contents: read") && wf.includes("actions: read") && wf.includes("statuses: read"));
  assert.ok(wf.includes("check-release-proofs.mjs"));
});
