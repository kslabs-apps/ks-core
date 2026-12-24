// Spec 19 (D85): unit tests for typescript/tools/test-round.mjs
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
// @ts-ignore: plain JavaScript module
import {
  DEVICE_BUDGET_SECS,
  TOTAL_BUDGET_SECS,
  buildStatusDescription,
  checkBudgets,
  loadAndValidateSuite,
  pruneOldResults,
  resolveResultsDir,
  runTestRound,
  selectCases,
  validateCase,
  validateSuite,
} from "../tools/test-round.mjs";

const SAMPLE_SHA = "1111111111111111111111111111111111111111";
const SAMPLE_TREE = "2222222222222222222222222222222222222222";

function makeTemp(label: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), `ks-test-round-${label}-`));
}

function writeSuite(repoDir: string, suite: unknown, cases: Array<{ file: string; data: unknown }>) {
  const casesDir = path.join(repoDir, "test-suite", "cases");
  fs.mkdirSync(casesDir, { recursive: true });
  fs.writeFileSync(path.join(repoDir, "test-suite", "suite.json"), JSON.stringify(suite, null, 2));
  for (const c of cases) {
    fs.writeFileSync(path.join(casesDir, c.file), JSON.stringify(c.data, null, 2));
  }
}

function writeScript(repoDir: string, relPath: string, body = "#!/bin/sh\nexit 0\n") {
  const full = path.join(repoDir, relPath);
  fs.mkdirSync(path.dirname(full), { recursive: true });
  fs.writeFileSync(full, body, { mode: 0o755 });
}

function cleanGit(_repo: string, args: string[]): string {
  if (args[0] === "status") return "";
  if (args[1] === "HEAD") return SAMPLE_SHA;
  if (args[1] === "HEAD^{tree}") return SAMPLE_TREE;
  return "";
}

test("schema validation checks suite.json and cases/*.json strictly", () => {
  assert.deepEqual(validateSuite({ app: "demo", devices: ["mac", "windows"] }), []);
  assert.match(validateSuite({ app: "../bad", devices: ["mac"] }).join("\n"), /safe non-empty/);
  assert.match(validateSuite({ app: "demo", devices: ["projector"] }).join("\n"), /invalid device/);
  assert.match(validateSuite({ app: "demo", devices: ["mac"], maxDeviceSeconds: 1201 }).join("\n"), /1200s/);
  assert.match(validateSuite({ app: "demo", devices: ["mac"], maxTotalSeconds: 1801 }).join("\n"), /1800s/);

  assert.deepEqual(
    validateCase(
      {
        id: "001",
        title: "Starts cleanly",
        devices: ["mac"],
        run: "scripts/start.sh",
        expect: "window visible",
        seconds: 30,
        level: "core",
        paths: [],
        from: "baseline",
      },
      ["mac", "windows"],
      "001.json",
    ),
    [],
  );

  const badCase = validateCase(
    {
      id: "",
      title: "",
      devices: ["unknown"],
      run: "projector-check.sh",
      expect: "",
      seconds: -5,
      level: "changed",
      paths: [],
      from: "",
    },
    ["mac"],
    "bad.json",
  ).join("\n");
  for (const needle of ["\"id\"", "\"title\"", "invalid device", "projector", "\"expect\"", "\"seconds\"", "\"paths\"", "\"from\""]) {
    assert.match(badCase, new RegExp(needle));
  }

  const repo = makeTemp("schema");
  try {
    writeSuite(repo, { app: "demo", devices: ["mac"] }, [
      { file: "001.json", data: { id: "001", title: "A", devices: ["mac"], run: "s.sh", expect: "ok", seconds: 10, level: "core", paths: [], from: "x" } },
      { file: "002.json", data: { id: "001", title: "Dup", devices: ["mac"], run: "s.sh", expect: "ok", seconds: 10, level: "core", paths: [], from: "x" } },
    ]);
    const loaded = loadAndValidateSuite(repo, { checkScripts: false });
    assert.match(loaded.errors.join("\n"), /duplicate case id/);
  } finally {
    fs.rmSync(repo, { recursive: true, force: true });
  }
});

test("D80 budgets refuse >20 min per device and >30 min total, naming longest cases", () => {
  const overDevice = [
    { id: "c1", title: "Fast", devices: ["mac"], seconds: 100 },
    { id: "c2", title: "Very slow", devices: ["mac"], seconds: 900 },
    { id: "c3", title: "Medium slow", devices: ["mac"], seconds: 250 },
  ];
  const r1 = checkBudgets(overDevice, ["mac"]);
  assert.equal(r1.ok, false);
  assert.equal(r1.deviceTotals.mac, 1250);
  assert.ok(r1.deviceTotals.mac > DEVICE_BUDGET_SECS);
  assert.match(r1.errors[0]!, /c2 \(900s\)/);
  assert.match(r1.errors[0]!, /c3 \(250s\)/);

  const overTotal = [
    { id: "m1", title: "Mac long", devices: ["mac"], seconds: 1000 },
    { id: "w1", title: "Win long", devices: ["windows"], seconds: 900 },
  ];
  const r2 = checkBudgets(overTotal, ["mac", "windows"]);
  assert.equal(r2.ok, false);
  assert.equal(r2.totalSeconds, 1900);
  assert.ok(r2.totalSeconds > TOTAL_BUDGET_SECS);
  assert.match(r2.errors[0]!, /total suite budget exceeded/);
  assert.match(r2.errors[0]!, /m1 \(1000s\)/);
  assert.match(r2.errors[0]!, /w1 \(900s\)/);
});

test("selection runs core always, changed by paths, large only with --large", () => {
  const cases = [
    { id: "core-1", level: "core", devices: ["mac"], paths: [] },
    { id: "chg-1", level: "changed", devices: ["mac"], paths: ["src/video.rs", "shared/"] },
    { id: "chg-2", level: "changed", devices: ["mac"], paths: ["docs/"] },
    { id: "big-1", level: "large", devices: ["mac"], paths: [] },
  ];

  const base = selectCases(cases, { changedFiles: ["shared/player.kt"], includeLarge: false });
  assert.deepEqual(base.selected.map((c: { id: string }) => c.id), ["core-1", "chg-1"]);
  assert.deepEqual(base.notRun.map((n: { case: { id: string } }) => n.case.id), ["chg-2", "big-1"]);

  const withLarge = selectCases(cases, { changedFiles: [], includeLarge: true });
  assert.deepEqual(withLarge.selected.map((c: { id: string }) => c.id), ["core-1", "big-1"]);
  assert.deepEqual(withLarge.notRun.map((n: { case: { id: string } }) => n.case.id), ["chg-1", "chg-2"]);
});

test("dirty tree and foreign fork PR refuse execution/recording", async () => {
  const repo = makeTemp("guards");
  const resultsRoot = makeTemp("guards-out");
  try {
    writeScript(repo, "scripts/ok.sh");
    writeSuite(repo, { app: "demo", devices: ["mac"] }, [
      { file: "001.json", data: { id: "001", title: "Core", devices: ["mac"], run: "scripts/ok.sh", expect: "ok", seconds: 10, level: "core", paths: [], from: "init" } },
    ]);

    const fork = await runTestRound({ repoDir: repo, resultsRoot, isForkPr: true, git: cleanGit });
    assert.equal(fork.ok, false);
    assert.equal(fork.phase, "safety");

    const dirtyGit = (_r: string, args: string[]) => (args[0] === "status" ? " M src/app.rs" : SAMPLE_SHA);
    const dirty = await runTestRound({ repoDir: repo, resultsRoot, git: dirtyGit });
    assert.equal(dirty.ok, false);
    assert.equal(dirty.phase, "dirty");
  } finally {
    fs.rmSync(repo, { recursive: true, force: true });
    fs.rmSync(resultsRoot, { recursive: true, force: true });
  }
});

test("incomplete core does not mark device passed; passing core records tree=<40hex> outside repo and keeps last 3 versions", async () => {
  const repo = makeTemp("run");
  const resultsRoot = makeTemp("run-out");
  try {
    writeScript(repo, "scripts/ok.sh");
    writeSuite(repo, { app: "demo", devices: ["mac", "windows"] }, [
      { file: "001.json", data: { id: "001", title: "Core Mac", devices: ["mac"], run: "scripts/ok.sh", expect: "ok", seconds: 10, level: "core", paths: [], from: "init" } },
      { file: "002.json", data: { id: "002", title: "Core Win", devices: ["windows"], run: "scripts/ok.sh", expect: "ok", seconds: 10, level: "core", paths: [], from: "init" } },
      { file: "003.json", data: { id: "003", title: "Large Mac", devices: ["mac"], run: "scripts/ok.sh", expect: "ok", seconds: 20, level: "large", paths: [], from: "init" } },
    ]);

    // Refuse writing inside repo.
    assert.throws(() => resolveResultsDir(repo, path.join(repo, "out"), "demo", "1.0.0"), /inside repository/);

    let recordedDesc = "";
    const partial = await runTestRound({
      repoDir: repo,
      version: "1.0.0",
      resultsRoot,
      git: cleanGit,
      executeCase: async (tc: { id: string }, dev: string) => ({
        id: tc.id,
        title: tc.id,
        level: tc.level,
        status: dev === "mac" ? "pass" : "fail",
        durationMs: 5,
        exitCode: dev === "mac" ? 0 : 1,
        error: dev === "mac" ? null : "exit 1",
        logFile: null,
      }),
      recorder: ({ tree, results }: { tree: string; results: Record<string, unknown> }) => {
        recordedDesc = buildStatusDescription(tree, results);
        return { posted: true, description: recordedDesc };
      },
    });

    assert.equal(partial.ok, false);
    assert.equal(partial.report.devices.mac.coreComplete, true);
    assert.equal(partial.report.devices.mac.status, "pass");
    assert.equal(partial.report.devices.windows.coreComplete, false);
    assert.equal(partial.report.devices.windows.status, "fail");
    // Unrun large case appears as "not run", never as pass!
    const largeEntry = partial.report.devices.mac.cases.find((c: { id: string }) => c.id === "003");
    assert.equal(largeEntry.status, "not run");
    // Recorded status contains full 40-char tree and ONLY mac=pass (NOT windows=pass).
    assert.equal(recordedDesc, `tree=${SAMPLE_TREE} mac=pass`);

    // Zero writes inside repo directory.
    assert.deepEqual(fs.readdirSync(repo).sort(), ["scripts", "test-suite"]);

    // Verify keep-last-3 versions pruning.
    const appDir = path.join(resultsRoot, "demo");
    for (const [idx, ver] of ["1.0.1", "1.0.2", "1.0.3"].entries()) {
      const dir = path.join(appDir, ver);
      fs.mkdirSync(dir, { recursive: true });
      const ts = new Date(Date.now() + (idx + 1) * 1000);
      fs.utimesSync(dir, ts, ts);
    }
    const removed = pruneOldResults(appDir, 3);
    assert.deepEqual(removed, ["1.0.0"]);
    assert.deepEqual(fs.readdirSync(appDir).sort(), ["1.0.1", "1.0.2", "1.0.3"]);
  } finally {
    fs.rmSync(repo, { recursive: true, force: true });
    fs.rmSync(resultsRoot, { recursive: true, force: true });
  }
});
