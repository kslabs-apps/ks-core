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
  cleanupReleasedResults,
  defaultRecorder,
  loadAndValidateSuite,
  resolveResultsDir,
  runTestRound,
  selectCases,
  statusStateFor,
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

test("incomplete core does not mark device passed; passing core records tree=<40hex> outside repo without keep-3 pruning", async () => {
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

    // Pre-populate 3 other versions to confirm test-round no longer silently prunes "keep 3" (D86).
    const appDir = path.join(resultsRoot, "demo");
    for (const ver of ["0.9.0", "0.9.1", "0.9.2"]) {
      fs.mkdirSync(path.join(appDir, ver), { recursive: true });
    }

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
    // Recorded status contains full 40-char tree, mac=pass, and windows=fail (never drops failures).
    assert.equal(recordedDesc, `tree=${SAMPLE_TREE} mac=pass windows=fail`);
    assert.equal(statusStateFor(recordedDesc, partial.report.devices), "failure");

    // Zero writes inside repo directory.
    assert.deepEqual(fs.readdirSync(repo).sort(), ["scripts", "test-suite"]);
    // All 4 versions stay until explicit cleanupReleasedResults after release + update check.
    assert.deepEqual(fs.readdirSync(appDir).sort(), ["0.9.0", "0.9.1", "0.9.2", "1.0.0"]);
  } finally {
    fs.rmSync(repo, { recursive: true, force: true });
    fs.rmSync(resultsRoot, { recursive: true, force: true });
  }
});

test("cleanupReleasedResults deletes exact version folder and refuses outside root or symlink traversal (D86)", () => {
  const resultsRoot = makeTemp("cleanup-root");
  const outside = makeTemp("cleanup-outside");
  try {
    const v1 = path.join(resultsRoot, "demo", "1.4.0");
    const v2 = path.join(resultsRoot, "demo", "1.5.0");
    fs.mkdirSync(v1, { recursive: true });
    fs.mkdirSync(v2, { recursive: true });
    fs.writeFileSync(path.join(v1, "report.json"), "{}");

    // Deletes only 1.4.0, leaving 1.5.0 intact.
    const removed = cleanupReleasedResults("demo", "1.4.0", { resultsRoot, allowedRoot: resultsRoot });
    assert.equal(removed.removed, true);
    assert.equal(removed.reason, "deleted");
    assert.equal(fs.existsSync(v1), false);
    assert.equal(fs.existsSync(v2), true);

    // Repeating returns not-found safely.
    const again = cleanupReleasedResults("demo", "1.4.0", { resultsRoot, allowedRoot: resultsRoot });
    assert.equal(again.removed, false);
    assert.equal(again.reason, "not-found");

    // Refuses outside allowedRoot, invalid names, and traversal.
    assert.throws(
      () => cleanupReleasedResults("demo", "1.5.0", { resultsRoot: outside, allowedRoot: resultsRoot }),
      /outside/,
    );
    assert.throws(
      () => cleanupReleasedResults("../outside", "1.5.0", { resultsRoot, allowedRoot: resultsRoot }),
      /invalid app name/,
    );
    assert.throws(
      () => cleanupReleasedResults("demo", "../other", { resultsRoot, allowedRoot: resultsRoot }),
      /invalid version/,
    );
    assert.throws(
      () => cleanupReleasedResults("", "1.5.0", { resultsRoot, allowedRoot: resultsRoot }),
      /invalid app name/,
    );

    // Refuses symlink traversal at version folder.
    const victim = path.join(outside, "victim");
    fs.mkdirSync(victim, { recursive: true });
    const link = path.join(resultsRoot, "demo", "1.6.0-link");
    fs.symlinkSync(victim, link);
    assert.throws(
      () => cleanupReleasedResults("demo", "1.6.0-link", { resultsRoot, allowedRoot: resultsRoot }),
      /symlink/,
    );
    assert.equal(fs.existsSync(victim), true);

    // Deleting last real version removes empty app dir cleanly.
    const last = cleanupReleasedResults("demo", "1.5.0", { resultsRoot, allowedRoot: resultsRoot });
    assert.equal(last.removed, true);
    assert.equal(fs.existsSync(v2), false);
  } finally {
    fs.rmSync(resultsRoot, { recursive: true, force: true });
    fs.rmSync(outside, { recursive: true, force: true });
  }
});

test("runs for the same version on two commits keep separate reports and logs, and cleanup deletes both", async () => {
  const repo = makeTemp("per-commit");
  const resultsRoot = makeTemp("per-commit-out");
  const shaA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  const shaB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
  const treeA = "cccccccccccccccccccccccccccccccccccccccc";
  const treeB = "dddddddddddddddddddddddddddddddddddddddd";
  try {
    writeScript(repo, "scripts/ok.sh");
    writeSuite(repo, { app: "demo", devices: ["mac"] }, [
      { file: "001.json", data: { id: "001", title: "Core", devices: ["mac"], run: "scripts/ok.sh", expect: "ok", seconds: 10, level: "core", paths: [], from: "init" } },
    ]);

    const gitFor = (sha: string, tree: string) => (_r: string, args: string[]) => {
      if (args[0] === "status") return "";
      if (args[1] === "HEAD") return sha;
      if (args[1] === "HEAD^{tree}") return tree;
      return "";
    };

    const runA = await runTestRound({
      repoDir: repo,
      version: "1.5.0",
      resultsRoot,
      git: gitFor(shaA, treeA),
      executeCase: async (tc: { id: string; level: string }, _dev: string, _repo: string, logFile: string) => {
        fs.writeFileSync(logFile, "log from commit A\n");
        return { id: tc.id, title: tc.id, level: tc.level, status: "fail", durationMs: 5, exitCode: 1, error: "exit 1", logFile };
      },
      recorder: () => ({ posted: false, description: "" }),
    });
    const runB = await runTestRound({
      repoDir: repo,
      version: "1.5.0",
      resultsRoot,
      git: gitFor(shaB, treeB),
      executeCase: async (tc: { id: string; level: string }, _dev: string, _repo: string, logFile: string) => {
        fs.writeFileSync(logFile, "log from commit B\n");
        return { id: tc.id, title: tc.id, level: tc.level, status: "pass", durationMs: 5, exitCode: 0, error: null, logFile };
      },
      recorder: () => ({ posted: true, description: `tree=${treeB} mac=pass` }),
    });

    assert.equal(runA.resultsDir, path.join(resultsRoot, "demo", "1.5.0", shaA));
    assert.equal(runB.resultsDir, path.join(resultsRoot, "demo", "1.5.0", shaB));
    assert.equal(JSON.parse(fs.readFileSync(path.join(runA.resultsDir, "report.json"), "utf8")).sha, shaA);
    assert.equal(JSON.parse(fs.readFileSync(path.join(runB.resultsDir, "report.json"), "utf8")).sha, shaB);
    assert.equal(fs.readFileSync(path.join(runA.resultsDir, "logs", "mac", "001.log"), "utf8"), "log from commit A\n");
    assert.equal(fs.readFileSync(path.join(runB.resultsDir, "logs", "mac", "001.log"), "utf8"), "log from commit B\n");
    assert.throws(() => resolveResultsDir(repo, resultsRoot, "demo", "1.5.0", "../escape"), /unsafe sha segment/);

    const cleaned = cleanupReleasedResults("demo", "1.5.0", { resultsRoot, allowedRoot: resultsRoot });
    assert.equal(cleaned.removed, true);
    assert.equal(fs.existsSync(path.join(resultsRoot, "demo", "1.5.0")), false);
  } finally {
    fs.rmSync(repo, { recursive: true, force: true });
    fs.rmSync(resultsRoot, { recursive: true, force: true });
  }
});

test("defaultRecorder posts state=success only when all ran devices pass, and state=failure with =fail when any fails", () => {
  const calls: Array<{ cmd: string; args: string[] }> = [];
  const exec = (cmd: string, args: string[]) => { calls.push({ cmd, args }); return ""; };

  const allPass = {
    mac: { status: "pass", coreComplete: true },
    windows: { status: "pass", coreComplete: true },
  };
  const r1 = defaultRecorder({ repo: "kslabs-apps/demo", sha: SAMPLE_SHA, tree: SAMPLE_TREE, results: allPass, dryRun: false, exec });
  assert.deepEqual(r1, { posted: true, state: "success", description: `tree=${SAMPLE_TREE} mac=pass windows=pass` });
  assert.deepEqual(calls.at(-1), {
    cmd: "gh",
    args: ["api", `repos/kslabs-apps/demo/statuses/${SAMPLE_SHA}`, "-f", "state=success", "-f", "context=device-round", "-f", `description=tree=${SAMPLE_TREE} mac=pass windows=pass`],
  });

  const partial = {
    mac: { status: "pass", coreComplete: true },
    windows: { status: "fail", coreComplete: false },
  };
  const r2 = defaultRecorder({ repo: "kslabs-apps/demo", sha: SAMPLE_SHA, tree: SAMPLE_TREE, results: partial, dryRun: false, exec });
  assert.deepEqual(r2, { posted: true, state: "failure", description: `tree=${SAMPLE_TREE} mac=pass windows=fail` });
  assert.deepEqual(calls.at(-1), {
    cmd: "gh",
    args: ["api", `repos/kslabs-apps/demo/statuses/${SAMPLE_SHA}`, "-f", "state=failure", "-f", "context=device-round", "-f", `description=tree=${SAMPLE_TREE} mac=pass windows=fail`],
  });

  const allFail = {
    mac: { status: "fail", coreComplete: false },
    windows: { status: "fail", coreComplete: false },
  };
  const r3 = defaultRecorder({ repo: "kslabs-apps/demo", sha: SAMPLE_SHA, tree: SAMPLE_TREE, results: allFail, dryRun: false, exec });
  assert.deepEqual(r3, { posted: true, state: "failure", description: `tree=${SAMPLE_TREE} mac=fail windows=fail` });
  assert.deepEqual(calls.at(-1), {
    cmd: "gh",
    args: ["api", `repos/kslabs-apps/demo/statuses/${SAMPLE_SHA}`, "-f", "state=failure", "-f", "context=device-round", "-f", `description=tree=${SAMPLE_TREE} mac=fail windows=fail`],
  });

  assert.equal(calls.length, 3);
});
