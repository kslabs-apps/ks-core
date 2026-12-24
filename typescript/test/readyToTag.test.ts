// ready-to-tag (typescript/tools/ready-to-tag.mjs): all 7 gates, full PASS, "not checked" on HTTP 403,
// and deterministic replays of the 12 real failed release runs from 2026-12-17..2026-12-22.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { tmpdir } from "node:os";
import { fileURLToPath } from "node:url";
// @ts-ignore: plain ESM .mjs tool
import { compareVersions, formatResult, parseTag, runReadyToTag } from "../tools/ready-to-tag.mjs";

const TOOL = fileURLToPath(new URL("../tools/ready-to-tag.mjs", import.meta.url));
const HEAD = "1111111111111111111111111111111111111111";
const NEWEST = { tag: "v0.35.0", commit: "ceba3a0c250a71642575c8890a22c7a758ba133a" };

function write(root: string, rel: string, content: string) {
  const full = join(root, rel);
  mkdirSync(dirname(full), { recursive: true });
  writeFileSync(full, content);
}

const GOOD_ENV_POLICY = [
  { name: "main", type: "branch" },
  { name: "v*", type: "tag" },
  { name: "android-v*", type: "tag" },
  { name: "google-tv-v*", type: "tag" },
  { name: "mac-v*", type: "tag" },
  { name: "windows-v*", type: "tag" },
  { name: "chrome-v*", type: "tag" },
];

const GOOD_ENV = {
  protection_rules: [{ type: "required_reviewers", reviewers: [{ type: "User" }] }],
  deployment_branch_policy: { protected_branches: false, custom_branch_policies: true },
};

const ALL_SECRETS = {
  repo: ["DEV_KEYSTORE_BASE64", "DEV_KEYSTORE_PASSWORD", "DEV_KEY_ALIAS", "DEV_KEY_PASSWORD"],
  production: ["KEYSTORE_BASE64", "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD", "KS_UPDATE_KEY"],
  organization: ["KS_SITE_DISPATCH_TOKEN"],
};

interface FixtureOpts {
  tag?: string;
  repo?: string;
  branch?: string;
  status?: string;
  head?: string;
  remoteMain?: string;
  localTags?: string[];
  remoteTags?: string[];
  runs?: object[];
  changelog?: string;
  files?: Record<string, string>;
  appConfig?: Record<string, unknown>;
  suiteProblems?: string[];
  repoSecrets?: string[] | { status: number };
  prodSecrets?: string[] | { status: number };
  orgSecrets?: string[] | { status: number };
  env?: object | Error;
  envPolicies?: object[] | Error;
  record?: object | null;
}

function makeFixture(o: FixtureOpts = {}) {
  const dir = mkdtempSync(join(tmpdir(), "ks-ready-"));
  const repo = o.repo ?? "kslabs-apps/sample-app";
  const head = o.head ?? HEAD;
  const remoteMain = o.remoteMain ?? head;
  const branch = o.branch ?? "main";
  const status = o.status ?? "";
  const localTags = o.localTags ?? ["v1.0.0"];
  const remoteTags = o.remoteTags ?? ["v1.0.0"];

  write(dir, "CHANGELOG.md", o.changelog ?? "# Changelog\n\n## [1.1.0] - 2026-12-24\n\n- Fixed release checks.\n");
  write(dir, "package.json", JSON.stringify({ name: "sample-app", version: "0.0.0" }));
  if (o.files) for (const [p, c] of Object.entries(o.files)) write(dir, p, c);
  if (o.record !== null) {
    const rec = o.record ?? {
      commit: head,
      tests: { mac: "pass", windows: "pass" },
      selftest: { mac: "pass", windows: "pass" },
    };
    write(dir, ".local/ready-to-tag.json", JSON.stringify(rec));
  }

  const git = (_d: string, args: string[]) => {
    const cmd = args.join(" ");
    if (cmd === "status --porcelain") return status;
    if (cmd === "rev-parse --abbrev-ref HEAD") return branch;
    if (cmd === "rev-parse HEAD") return head;
    if (cmd === "ls-remote origin refs/heads/main") return remoteMain ? `${remoteMain}\trefs/heads/main` : "";
    if (cmd === "remote get-url origin") return `https://github.com/${repo}.git`;
    if (cmd === "tag -l") return localTags.join("\n");
    if (cmd === "ls-remote --tags --refs origin") return remoteTags.map((t) => `${head}\trefs/tags/${t}`).join("\n");
    throw new Error(`unexpected git args: ${cmd}`);
  };

  const runs = o.runs ?? [{ id: 10, path: ".github/workflows/ci.yml", event: "push", status: "completed", conclusion: "success", head_sha: head }];

  const ghApi = (path: string) => {
    if (path.includes("/actions/runs")) return { workflow_runs: runs };
    if (path.endsWith("/environments/production")) {
      if (o.env instanceof Error) throw o.env;
      return o.env ?? GOOD_ENV;
    }
    if (path.includes("/deployment-branch-policies")) {
      if (o.envPolicies instanceof Error) throw o.envPolicies;
      const list = o.envPolicies ?? GOOD_ENV_POLICY;
      return { total_count: list.length, branch_policies: list };
    }
    throw new Error(`unexpected ghApi path: ${path}`);
  };

  const secretAnswer = (val: string[] | { status: number } | undefined, fallback: string[]) => {
    const chosen = val ?? fallback;
    if (Array.isArray(chosen)) return { ok: true, status: 200, data: { total_count: chosen.length, secrets: chosen.map((name) => ({ name })) } };
    return { ok: false, status: chosen.status, error: `HTTP ${chosen.status}` };
  };

  const ghStatusApi = (path: string) => {
    if (path.includes("/actions/variables/KS_HANDS_FREE_RELEASE")) return { ok: false, status: 404, error: "HTTP 404" };
    if (path.includes("/environments/production/secrets")) return secretAnswer(o.prodSecrets, ALL_SECRETS.production);
    if (path.startsWith("orgs/")) return secretAnswer(o.orgSecrets, ALL_SECRETS.organization);
    if (path.includes("/actions/secrets")) return secretAnswer(o.repoSecrets, ALL_SECRETS.repo);
    return { ok: false, status: 404, error: "HTTP 404" };
  };

  const appConfig = o.appConfig ?? {
    kind: "tauri",
    platforms: ["mac", "windows"],
    signedUpdates: false,
    usesMacCert: false,
    usesAppleDevId: false,
    usesTmdb: false,
    hasReleaseYml: true,
  };

  const run = (tag = o.tag ?? "v1.1.0") => runReadyToTag(tag, {
    dir,
    repo,
    git,
    ghApi,
    ghStatusApi,
    appConfig,
    newest: NEWEST,
    runSuiteCheck: () => o.suiteProblems ?? [],
  });

  return { dir, run };
}

test("parseTag and compareVersions handle plain and platform-scoped tags", () => {
  assert.deepEqual(parseTag("v1.2.3"), { tag: "v1.2.3", platform: "all", version: "1.2.3", parts: [1, 2, 3] });
  assert.deepEqual(parseTag("android-v1.7.0"), { tag: "android-v1.7.0", platform: "android", version: "1.7.0", parts: [1, 7, 0] });
  assert.deepEqual(parseTag("windows-v0.8.0"), { tag: "windows-v0.8.0", platform: "windows", version: "0.8.0", parts: [0, 8, 0] });
  assert.equal(parseTag("1.2.3"), null);
  assert.equal(parseTag("v01.2.3"), null);
  assert.equal(parseTag("linux-v1.0.0"), null);
  assert.ok(compareVersions([1, 2, 0], [1, 1, 9]) > 0);
  assert.equal(compareVersions([1, 2, 0], [1, 2, 0]), 0);
});

test("CLI --help exits 0 and missing tag exits 2", () => {
  const help = spawnSync(process.execPath, [TOOL, "--help"], { encoding: "utf8" });
  assert.equal(help.status, 0);
  assert.match(help.stdout, /Usage: node ready-to-tag\.mjs/);
  const bad = spawnSync(process.execPath, [TOOL], { encoding: "utf8" });
  assert.equal(bad.status, 2);
});

test("full PASS: all 7 gates pass and output has one line per gate", () => {
  const res = makeFixture().run("v1.1.0");
  assert.equal(res.ok, true, formatResult(res));
  assert.equal(res.gates.length, 7);
  for (const g of res.gates) assert.equal(g.status, "pass", `${g.name}: ${g.detail}`);
  const out = formatResult(res);
  assert.match(out, /ready-to-tag: OK \(7\/7 gates passed\)/);
});

test("gate 1 (Git & CI): catches dirty tree, wrong branch, unsynced HEAD, and failing CI", () => {
  const dirty = makeFixture({ status: " M src/index.ts" }).run();
  assert.equal(dirty.ok, false);
  assert.equal(dirty.gates[0].status, "fail");
  assert.match(dirty.gates[0].detail, /uncommitted/);
  assert.ok(dirty.gates[0].fix.length > 0);

  const offMain = makeFixture({ branch: "feat/x" }).run();
  assert.equal(offMain.gates[0].status, "fail");
  assert.match(offMain.gates[0].detail, /not main/);

  const stale = makeFixture({ remoteMain: "2222222222222222222222222222222222222222" }).run();
  assert.equal(stale.gates[0].status, "fail");
  assert.match(stale.gates[0].detail, /does not match origin\/main/);

  const redCi = makeFixture({
    runs: [{ id: 1, path: ".github/workflows/ci.yml", event: "push", status: "completed", conclusion: "failure", head_sha: HEAD }],
  }).run();
  assert.equal(redCi.gates[0].status, "fail");
  assert.match(redCi.gates[0].detail, /ci\.yml is failure/);
});

test("gate 2 (Version): catches bad syntax, duplicate tag, lower version, and version mismatch", () => {
  const badSyntax = makeFixture().run("1.1.0");
  assert.equal(badSyntax.gates[1].status, "fail");
  assert.match(badSyntax.gates[1].detail, /invalid tag syntax/);

  const exists = makeFixture({ remoteTags: ["v1.1.0"] }).run("v1.1.0");
  assert.equal(exists.gates[1].status, "fail");
  assert.match(exists.gates[1].detail, /already exists/);

  const lower = makeFixture({ remoteTags: ["v2.0.0"] }).run("v1.1.0");
  assert.equal(lower.gates[1].status, "fail");
  assert.match(lower.gates[1].detail, /not higher than/);

  const mismatch = makeFixture({
    files: {
      "Cargo.toml": '[package]\nname = "app"\nversion = "1.0.9"\n',
      "tauri.conf.json": JSON.stringify({ productName: "App", version: "1.1.0" }),
    },
  }).run("v1.1.0");
  assert.equal(mismatch.gates[1].status, "fail");
  assert.match(mismatch.gates[1].detail, /version mismatch.*Cargo\.toml=1\.0\.9/);
});

test("gate 3 (Changelog): catches missing file, missing/undated section, and empty section", () => {
  const undated = makeFixture({ changelog: "# Changelog\n\n## [1.1.0] - unreleased\n\n- Stuff.\n" }).run("v1.1.0");
  assert.equal(undated.gates[2].status, "fail");
  assert.match(undated.gates[2].detail, /no dated section/);

  const empty = makeFixture({ changelog: "# Changelog\n\n## [1.1.0] - 2026-12-24\n\n<!-- TODO -->\n\n## [1.0.0] - 2026-12-01\n- Old\n" }).run("v1.1.0");
  assert.equal(empty.gates[2].status, "fail");
  assert.match(empty.gates[2].detail, /empty/);

  const invalidDate = makeFixture({ changelog: "# Changelog\n\n## [1.1.0] - 2026-13-40\n\n- Stuff.\n" }).run("v1.1.0");
  assert.equal(invalidDate.gates[2].status, "fail");
  assert.match(invalidDate.gates[2].detail, /invalid date/);
});

test("gate 4 (Suite check): fails when strict suite-check reports problems", () => {
  const res = makeFixture({ suiteProblems: ["package.json pins ks-utility v0.33.0, not the newest tag v0.35.0"] }).run();
  assert.equal(res.ok, false);
  assert.equal(res.gates[3].status, "fail");
  assert.match(res.gates[3].detail, /v0\.33\.0/);
});

test("gate 5 (Signing secrets): catches missing secret name and prints 'not checked' on HTTP 403 (never OK)", () => {
  const missing = makeFixture({ prodSecrets: ["KEYSTORE_BASE64"] }).run();
  assert.equal(missing.ok, false);
  assert.equal(missing.gates[4].status, "fail");
  assert.match(missing.gates[4].detail, /KS_UPDATE_KEY/);

  const forbiddenOrg = makeFixture({ orgSecrets: { status: 403 } }).run();
  assert.equal(forbiddenOrg.ok, false);
  assert.equal(forbiddenOrg.gates[4].status, "not_checked");
  const text = formatResult(forbiddenOrg);
  assert.match(text, /\[NOT CHECKED\] 5\. Signing secrets: not checked \(organization: HTTP 403\)/);
  assert.doesNotMatch(text, /\[PASS\] 5\. Signing secrets/);
  assert.doesNotMatch(text, /OK \(/);
});

test("gate 6 (Environment): fails when production environment is missing or unprotected", () => {
  const missingEnv = makeFixture({ env: new Error("gh: Not Found (HTTP 404)") }).run();
  assert.equal(missingEnv.ok, false);
  assert.equal(missingEnv.gates[5].status, "fail");
  assert.match(missingEnv.gates[5].detail, /does not exist/);

  const noReviewer = makeFixture({
    env: { protection_rules: [], deployment_branch_policy: { protected_branches: false, custom_branch_policies: true } },
  }).run();
  assert.equal(noReviewer.gates[5].status, "fail");
  assert.match(noReviewer.gates[5].detail, /no required reviewer/);
});

test("gate 7 (Local record): catches missing record, stale commit SHA, and missing platform pass", () => {
  const missing = makeFixture({ record: null }).run();
  assert.equal(missing.ok, false);
  assert.equal(missing.gates[6].status, "fail");
  assert.match(missing.gates[6].detail, /missing \.local\/ready-to-tag\.json/);

  const staleSha = makeFixture({
    record: { commit: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", tests: { mac: "pass", windows: "pass" }, selftest: { mac: "pass", windows: "pass" } },
  }).run();
  assert.equal(staleSha.gates[6].status, "fail");
  assert.match(staleSha.gates[6].detail, /not HEAD/);

  const missingWin = makeFixture({
    record: { commit: HEAD, tests: { mac: "pass", windows: "pass" }, selftest: { mac: "pass" } },
  }).run();
  assert.equal(missingWin.gates[6].status, "fail");
  assert.match(missingWin.gates[6].detail, /DEV self-test not passed for windows/);
});

// ---- Replay of the 12 real failed release runs (2026-12-17..2026-12-22) ----

const REAL_12_REPLAYS: Array<{ label: string; tag: string; opts: FixtureOpts; gateIdx: number; match: RegExp }> = [
  {
    label: "1. agni-forge#50591111309 (2026-12-20): missing ## [Windows 0.7.0] - YYYY-MM-DD (and off main)",
    tag: "windows-v0.7.0",
    opts: {
      repo: "kslabs-apps/agni-forge",
      branch: "feat/d67-updater",
      changelog: "# Changelog\n\n## [Unreleased]\n\n- Changes.\n",
      record: { commit: HEAD, tests: { windows: "pass" }, selftest: { windows: "pass" } },
    },
    gateIdx: 2,
    match: /## \[Windows 0\.7\.0\] - YYYY-MM-DD/,
  },
  {
    label: "2. agni-forge#50194791484 (2026-12-18): missing dated Windows 0.6.1 changelog on main",
    tag: "windows-v0.6.1",
    opts: {
      repo: "kslabs-apps/agni-forge",
      changelog: "# Changelog\n\n## [0.6.0] - 2026-12-17\n- Prior.\n",
      record: { commit: HEAD, tests: { windows: "pass" }, selftest: { windows: "pass" } },
    },
    gateIdx: 2,
    match: /## \[Windows 0\.6\.1\] - YYYY-MM-DD/,
  },
  {
    label: "3. garuda-downloader#50591114033 (2026-12-20): missing ## [Windows 0.8.0] - YYYY-MM-DD",
    tag: "windows-v0.8.0",
    opts: {
      repo: "kslabs-apps/garuda-downloader",
      branch: "feat/d67-updater",
      changelog: "# Changelog\n\n## [0.8.0] - 2026-12-20\n- Plain heading instead of Windows.\n",
      record: { commit: HEAD, tests: { windows: "pass" }, selftest: { windows: "pass" } },
    },
    gateIdx: 2,
    match: /## \[Windows 0\.8\.0\] - YYYY-MM-DD/,
  },
  {
    label: "4. garuda-downloader#50193227674 (2026-12-18): suite-check issue marker DM-031 missing",
    tag: "v0.7.1",
    opts: {
      repo: "kslabs-apps/garuda-downloader",
      branch: "fix/theme-list-selftest",
      changelog: "# Changelog\n\n## [0.7.1] - 2026-12-18\n- Self-test fix.\n",
      suiteProblems: ["shared/test/ui/selftestPage.test.ts:23: issue marker DM-031 is not in specs/issues.md"],
    },
    gateIdx: 3,
    match: /DM-031/,
  },
  {
    label: "5. karya-code#50717454581 (2026-12-21): suite-check CD-023 fixed without test marker",
    tag: "v1.2.0",
    opts: {
      repo: "kslabs-apps/karya-code",
      branch: "integrate/1.2.0",
      changelog: "# Changelog\n\n## [1.2.0] - 2026-12-21\n- Integration.\n",
      suiteProblems: ['CD-023 is fixed but no test carries "// issue: CD-023"'],
    },
    gateIdx: 3,
    match: /CD-023/,
  },
  {
    label: "6. karya-code#50715031015 (2026-12-21): missing ## [macOS 1.2.0] - YYYY-MM-DD",
    tag: "mac-v1.2.0",
    opts: {
      repo: "kslabs-apps/karya-code",
      branch: "integrate/1.2.0",
      changelog: "# Changelog\n\n## [Unreleased]\n- Pending.\n",
      record: { commit: HEAD, tests: { mac: "pass" }, selftest: { mac: "pass" } },
    },
    gateIdx: 2,
    match: /## \[macOS 1\.2\.0\] - YYYY-MM-DD/,
  },
  {
    label: "7. karya-code#50579447940 (2026-12-20): stale ks-utility pin v0.33.0 vs v0.33.1",
    tag: "v1.0.2",
    opts: {
      repo: "kslabs-apps/karya-code",
      changelog: "# Changelog\n\n## [1.0.2] - 2026-12-20\n- Patch.\n",
      suiteProblems: ["Cargo.toml pins ks-utility v0.33.0, not the newest tag v0.33.1 (STALE: v0.33.0 is older than the newest tag v0.33.1)"],
    },
    gateIdx: 3,
    match: /STALE: v0\.33\.0/,
  },
  {
    label: "8. potli-zip#49957785309 (2026-12-17): unsupported platform tag android-v1.2.0",
    tag: "android-v1.2.0",
    opts: {
      repo: "kslabs-apps/potli-zip",
      appConfig: { kind: "kotlin", platforms: ["mac", "windows"], signedUpdates: false, usesMacCert: false, usesAppleDevId: false, usesTmdb: false, hasReleaseYml: true },
      changelog: "# Changelog\n\n## [Android 1.2.0] - 2026-12-17\n- Wrong platform.\n",
      record: { commit: HEAD, tests: { android: "pass" }, selftest: { android: "pass" } },
    },
    gateIdx: 1,
    match: /no android build/,
  },
  {
    label: "9. potli-zip#49962201315 (2026-12-17): macOS & Windows PackagingConfigTest failed",
    tag: "v1.2.0",
    opts: {
      repo: "kslabs-apps/potli-zip",
      changelog: "# Changelog\n\n## [1.2.0] - 2026-12-17\n- Rename.\n",
      record: { commit: HEAD, tests: { mac: "fail", windows: "fail" }, selftest: { mac: "pass", windows: "pass" } },
    },
    gateIdx: 6,
    match: /tests not passed for mac, windows/,
  },
  {
    label: "10. jaiplayer#49960647176 (2026-12-17): macOS DEV self-test failed",
    tag: "v1.17.0",
    opts: {
      repo: "kslabs-apps/jaiplayer",
      appConfig: { kind: "kotlin", platforms: ["android", "google-tv", "mac", "windows"], signedUpdates: false, usesMacCert: false, usesAppleDevId: false, usesTmdb: false, hasReleaseYml: true },
      changelog: "# Changelog\n\n## [1.17.0] - 2026-12-17\n- Release.\n",
      record: {
        commit: HEAD,
        tests: { android: "pass", "google-tv": "pass", mac: "pass", windows: "pass" },
        selftest: { android: "pass", "google-tv": "pass", mac: "fail", windows: "pass" },
      },
    },
    gateIdx: 6,
    match: /DEV self-test not passed for mac/,
  },
  {
    label: "11. garuda-downloader#49946739042 (2026-12-17): Windows DEV self-test failed",
    tag: "v0.7.0",
    opts: {
      repo: "kslabs-apps/garuda-downloader",
      changelog: "# Changelog\n\n## [0.7.0] - 2026-12-17\n- Release.\n",
      record: { commit: HEAD, tests: { mac: "pass", windows: "pass" }, selftest: { mac: "pass", windows: "fail" } },
    },
    gateIdx: 6,
    match: /DEV self-test not passed for windows/,
  },
  {
    label: "12. kavach-vault#49955203976 (2026-12-17): missing Android signing secrets",
    tag: "android-v1.5.0",
    opts: {
      repo: "kslabs-apps/kavach-vault",
      appConfig: { kind: "kotlin", platforms: ["android"], signedUpdates: false, usesMacCert: false, usesAppleDevId: false, usesTmdb: false, hasReleaseYml: true },
      changelog: "# Changelog\n\n## [Android 1.5.0] - 2026-12-17\n- Release.\n",
      prodSecrets: [],
      record: { commit: HEAD, tests: { android: "pass" }, selftest: { android: "pass" } },
    },
    gateIdx: 4,
    match: /KEYSTORE_BASE64.*KEYSTORE_PASSWORD.*KEY_ALIAS.*KEY_PASSWORD/,
  },
];

for (const tc of REAL_12_REPLAYS) {
  test(`replay real failure: ${tc.label}`, () => {
    const res = makeFixture(tc.opts).run(tc.tag);
    assert.equal(res.ok, false, `expected failure for ${tc.label}:\n${formatResult(res)}`);
    const targetGate = res.gates[tc.gateIdx];
    assert.equal(targetGate.status, "fail", `expected gate ${tc.gateIdx + 1} to fail: ${formatResult(res)}`);
    assert.match(targetGate.detail, tc.match);
    assert.ok(targetGate.fix.trim().length > 10, "must include an actionable 1-sentence fix");
  });
}
