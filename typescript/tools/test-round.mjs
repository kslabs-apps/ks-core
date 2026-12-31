#!/usr/bin/env node
// Spec 19 (D85): shared `test-suite/` validator, D80 budget enforcer, parallel device runner,
// external report writer, and verified `device-round` result emitter.
//
// Usage:
//   node typescript/tools/test-round.mjs [--repo <dir>] [--version <ver>] [--results-root <dir>]
//     [--large] [--base <git-ref>] [--changed <a,b>] [--device <name>] [--validate-only] [--dry-run]
//   node typescript/tools/test-round.mjs --cleanup-released <app> <version>
//
// Never writes results inside the repository. Never accepts hand-typed pass flags.
// Per D86, test results are deleted after release + in-app update check (no keep-N retention).

import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn, execFileSync } from "node:child_process";
import { pathToFileURL } from "node:url";
import { GIT_OID_FULL } from "./git-oid.mjs";

export const VALID_DEVICES = ["android", "google-tv", "mac", "windows", "chrome"];
export const VALID_LEVELS = ["core", "changed", "large"];
export const DEVICE_BUDGET_SECS = 1200; // 20 minutes (D80)
export const TOTAL_BUDGET_SECS = 1800; // 30 minutes (D80)
export const DEFAULT_RESULTS_ROOT = path.join(os.homedir(), "aiDevTest", "results");

const SAFE_SEGMENT = /^[A-Za-z0-9][A-Za-z0-9._-]*$/;
const PROJECTOR_RE = /\bprojector\b/i;

function isInside(childPath, parentPath) {
  const rel = path.relative(path.resolve(parentPath), path.resolve(childPath));
  return rel === "" || (!rel.startsWith("..") && !path.isAbsolute(rel));
}

function readJsonFile(filePath) {
  const raw = fs.readFileSync(filePath, "utf8");
  return JSON.parse(raw);
}

function globToRegex(pattern) {
  const normalized = String(pattern).replace(/\\/g, "/").trim();
  if (normalized.endsWith("/")) {
    const escaped = normalized.replace(/[.+?^${}()|[\]\\]/g, "\\$&");
    return new RegExp(`^${escaped}`);
  }
  let rx = "^";
  for (let i = 0; i < normalized.length; i++) {
    const ch = normalized[i];
    if (ch === "*" && normalized[i + 1] === "*") {
      rx += ".*";
      i++;
      if (normalized[i + 1] === "/") i++;
    } else if (ch === "*") {
      rx += "[^/]*";
    } else if (ch === "?") {
      rx += "[^/]";
    } else {
      rx += ch.replace(/[.+^${}()|[\]\\]/g, "\\$&");
    }
  }
  rx += "$";
  return new RegExp(rx);
}

/** Validates `suite.json` object shape. */
export function validateSuite(suite) {
  const errors = [];
  if (!suite || typeof suite !== "object" || Array.isArray(suite)) {
    return ["suite.json must be a JSON object"];
  }
  if (typeof suite.app !== "string" || !SAFE_SEGMENT.test(suite.app.trim())) {
    errors.push("suite.json: \"app\" must be a safe non-empty identifier");
  }
  if (!Array.isArray(suite.devices) || suite.devices.length === 0) {
    errors.push("suite.json: \"devices\" must be a non-empty array");
  } else {
    const seen = new Set();
    for (const dev of suite.devices) {
      if (typeof dev !== "string" || !VALID_DEVICES.includes(dev)) {
        errors.push(`suite.json: invalid device ${JSON.stringify(dev)} (allowed: ${VALID_DEVICES.join(", ")})`);
      } else if (seen.has(dev)) {
        errors.push(`suite.json: duplicate device ${JSON.stringify(dev)}`);
      } else {
        seen.add(dev);
      }
    }
  }
  if (suite.maxDeviceSeconds !== undefined) {
    if (typeof suite.maxDeviceSeconds !== "number" || !Number.isFinite(suite.maxDeviceSeconds) || suite.maxDeviceSeconds <= 0) {
      errors.push("suite.json: \"maxDeviceSeconds\" must be a positive number");
    } else if (suite.maxDeviceSeconds > DEVICE_BUDGET_SECS) {
      errors.push(`suite.json: \"maxDeviceSeconds\" (${suite.maxDeviceSeconds}) exceeds D80 limit (${DEVICE_BUDGET_SECS}s)`);
    }
  }
  if (suite.maxTotalSeconds !== undefined) {
    if (typeof suite.maxTotalSeconds !== "number" || !Number.isFinite(suite.maxTotalSeconds) || suite.maxTotalSeconds <= 0) {
      errors.push("suite.json: \"maxTotalSeconds\" must be a positive number");
    } else if (suite.maxTotalSeconds > TOTAL_BUDGET_SECS) {
      errors.push(`suite.json: \"maxTotalSeconds\" (${suite.maxTotalSeconds}) exceeds D80 limit (${TOTAL_BUDGET_SECS}s)`);
    }
  }
  return errors;
}

/** Validates a single case object against schema rules and suite devices. */
export function validateCase(testCase, suiteDevices, fileName = "<case>", repoDir = null) {
  const errors = [];
  if (!testCase || typeof testCase !== "object" || Array.isArray(testCase)) {
    return [`${fileName}: case must be a JSON object`];
  }
  if (typeof testCase.id !== "string" || !testCase.id.trim()) {
    errors.push(`${fileName}: "id" must be a non-empty string`);
  }
  if (typeof testCase.title !== "string" || !testCase.title.trim()) {
    errors.push(`${fileName}: "title" must be a non-empty string`);
  }
  if (!Array.isArray(testCase.devices) || testCase.devices.length === 0) {
    errors.push(`${fileName}: "devices" must be a non-empty array`);
  } else {
    for (const dev of testCase.devices) {
      if (typeof dev !== "string" || !VALID_DEVICES.includes(dev)) {
        errors.push(`${fileName}: invalid device ${JSON.stringify(dev)}`);
      } else if (PROJECTOR_RE.test(dev)) {
        errors.push(`${fileName}: projector device is forbidden`);
      } else if (Array.isArray(suiteDevices) && !suiteDevices.includes(dev)) {
        errors.push(`${fileName}: device ${JSON.stringify(dev)} is not declared in suite.json`);
      }
    }
  }
  if (typeof testCase.run !== "string" || !testCase.run.trim()) {
    errors.push(`${fileName}: "run" must be a non-empty string`);
  } else {
    if (PROJECTOR_RE.test(testCase.run)) {
      errors.push(`${fileName}: "run" must never target the projector`);
    }
    if (repoDir && !/\s/.test(testCase.run.trim())) {
      const candidate = path.resolve(repoDir, testCase.run.trim());
      if (!isInside(candidate, repoDir)) {
        errors.push(`${fileName}: "run" path escapes repository root: ${testCase.run}`);
      } else if (!fs.existsSync(candidate)) {
        errors.push(`${fileName}: "run" script does not exist: ${testCase.run}`);
      } else if (process.platform !== "win32") {
        try {
          fs.accessSync(candidate, fs.constants.X_OK);
        } catch {
          errors.push(`${fileName}: "run" script is not executable: ${testCase.run}`);
        }
      }
    }
  }
  const hasExpectString = typeof testCase.expect === "string" && testCase.expect.trim().length > 0;
  const hasExpectArray = Array.isArray(testCase.expect) && testCase.expect.length > 0 && testCase.expect.every((e) => typeof e === "string" && e.trim().length > 0);
  if (!hasExpectString && !hasExpectArray) {
    errors.push(`${fileName}: "expect" must be a non-empty string or non-empty string array`);
  }
  if (typeof testCase.seconds !== "number" || !Number.isFinite(testCase.seconds) || testCase.seconds <= 0) {
    errors.push(`${fileName}: "seconds" must be a positive finite number`);
  }
  if (typeof testCase.level !== "string" || !VALID_LEVELS.includes(testCase.level)) {
    errors.push(`${fileName}: "level" must be one of ${VALID_LEVELS.join(", ")}`);
  }
  if (!Array.isArray(testCase.paths) || !testCase.paths.every((p) => typeof p === "string" && p.trim().length > 0)) {
    errors.push(`${fileName}: "paths" must be an array of non-empty strings`);
  } else if (testCase.level === "changed" && testCase.paths.length === 0) {
    errors.push(`${fileName}: "paths" must be non-empty when level is "changed"`);
  }
  if (typeof testCase.from !== "string" || !testCase.from.trim()) {
    errors.push(`${fileName}: "from" must be a non-empty string`);
  }
  return errors;
}

/** Loads and validates `<repoDir>/test-suite/suite.json` and `<repoDir>/test-suite/cases/*.json`. */
export function loadAndValidateSuite(repoDir, { checkScripts = true } = {}) {
  const suiteDir = path.join(repoDir, "test-suite");
  const suiteFile = path.join(suiteDir, "suite.json");
  const casesDir = path.join(suiteDir, "cases");
  const errors = [];

  if (!fs.existsSync(suiteFile)) {
    return { suite: null, cases: [], errors: [`missing ${suiteFile}`] };
  }
  let suite;
  try {
    suite = readJsonFile(suiteFile);
  } catch (err) {
    return { suite: null, cases: [], errors: [`invalid JSON in suite.json: ${err.message}`] };
  }
  errors.push(...validateSuite(suite));

  if (!fs.existsSync(casesDir)) {
    errors.push(`missing ${casesDir}`);
    return { suite, cases: [], errors };
  }
  const files = fs.readdirSync(casesDir).filter((f) => f.endsWith(".json")).sort();
  if (files.length === 0) {
    errors.push("test-suite/cases has no *.json case files");
  }

  const cases = [];
  const seenIds = new Set();
  for (const file of files) {
    const fullPath = path.join(casesDir, file);
    let parsed;
    try {
      parsed = readJsonFile(fullPath);
    } catch (err) {
      errors.push(`${file}: invalid JSON: ${err.message}`);
      continue;
    }
    const caseErrors = validateCase(parsed, suite?.devices, file, checkScripts ? repoDir : null);
    errors.push(...caseErrors);
    if (typeof parsed?.id === "string" && parsed.id.trim()) {
      const id = parsed.id.trim();
      if (seenIds.has(id)) {
        errors.push(`${file}: duplicate case id ${JSON.stringify(id)}`);
      }
      seenIds.add(id);
    }
    cases.push({ ...parsed, _file: file });
  }
  return { suite, cases, errors };
}

/**
 * Selects cases according to Spec 19 §3:
 * - `core` always runs
 * - `changed` runs when `changedFiles` matches any entry in `case.paths`
 * - `large` runs only when `includeLarge` is true
 * Unrun cases are returned in `notRun` so reports record them as "not run", never passed.
 */
export function selectCases(allCases, { changedFiles = [], includeLarge = false, devices = null } = {}) {
  const normalizedChanged = changedFiles.map((f) => String(f).replace(/\\/g, "/").replace(/^\.\//, ""));
  const deviceFilter = devices ? new Set(devices) : null;
  const selected = [];
  const notRun = [];

  for (const testCase of allCases) {
    const matchingDevices = deviceFilter
      ? testCase.devices.filter((d) => deviceFilter.has(d))
      : [...testCase.devices];

    if (matchingDevices.length === 0) {
      notRun.push({ case: testCase, reason: "device-filtered" });
      continue;
    }

    let runIt = false;
    let reason = "";
    if (testCase.level === "core") {
      runIt = true;
    } else if (testCase.level === "changed") {
      const patterns = testCase.paths.map(globToRegex);
      runIt = normalizedChanged.some((file) => patterns.some((rx) => rx.test(file)));
      if (!runIt) reason = "paths-unchanged";
    } else if (testCase.level === "large") {
      runIt = Boolean(includeLarge);
      if (!runIt) reason = "large-not-requested";
    }

    if (runIt) {
      selected.push({ ...testCase, devices: matchingDevices });
    } else {
      notRun.push({ case: testCase, reason });
    }
  }
  return { selected, notRun };
}

/**
 * Enforces D80 budgets BEFORE starting:
 * - per-device sum of `seconds` <= 1200 (20 min)
 * - total selected suite sum of `seconds` <= 1800 (30 min)
 * Lists the longest cases when over budget.
 */
export function checkBudgets(selectedCases, suiteDevices = [], {
  maxDeviceSeconds = DEVICE_BUDGET_SECS,
  maxTotalSeconds = TOTAL_BUDGET_SECS,
} = {}) {
  const perDeviceLimit = Math.min(maxDeviceSeconds, DEVICE_BUDGET_SECS);
  const totalLimit = Math.min(maxTotalSeconds, TOTAL_BUDGET_SECS);

  const deviceTotals = {};
  const deviceCases = {};
  for (const device of suiteDevices) {
    deviceTotals[device] = 0;
    deviceCases[device] = [];
  }

  let totalSeconds = 0;
  for (const testCase of selectedCases) {
    totalSeconds += testCase.seconds;
    for (const device of testCase.devices) {
      deviceTotals[device] = (deviceTotals[device] ?? 0) + testCase.seconds;
      if (!deviceCases[device]) deviceCases[device] = [];
      deviceCases[device].push(testCase);
    }
  }

  const errors = [];
  const longestCases = {};
  const sortLongest = (list) =>
    [...list].sort((a, b) => b.seconds - a.seconds || String(a.id).localeCompare(String(b.id))).slice(0, 5);

  for (const [device, secs] of Object.entries(deviceTotals)) {
    if (secs > perDeviceLimit) {
      const longest = sortLongest(deviceCases[device]);
      longestCases[device] = longest.map((c) => ({ id: c.id, title: c.title, seconds: c.seconds }));
      const desc = longest.map((c) => `${c.id} (${c.seconds}s)`).join(", ");
      errors.push(`device "${device}" budget exceeded: ${secs}s > ${perDeviceLimit}s. Longest cases: ${desc}`);
    }
  }

  if (totalSeconds > totalLimit) {
    const longest = sortLongest(selectedCases);
    longestCases.total = longest.map((c) => ({ id: c.id, title: c.title, seconds: c.seconds }));
    const desc = longest.map((c) => `${c.id} (${c.seconds}s)`).join(", ");
    errors.push(`total suite budget exceeded: ${totalSeconds}s > ${totalLimit}s. Longest cases: ${desc}`);
  }

  const slowestDeviceSeconds = Math.max(0, ...Object.values(deviceTotals));
  return {
    ok: errors.length === 0,
    deviceTotals,
    totalSeconds,
    slowestDeviceSeconds,
    errors,
    longestCases,
  };
}

function defaultGit(repoDir, args) {
  return execFileSync("git", args, { cwd: repoDir, encoding: "utf8" }).trim();
}

/** Checks fork-PR safety and git cleanliness/state without touching the repository. */
export function inspectRepoState(repoDir, { isForkPr = false, git = defaultGit } = {}) {
  if (isForkPr) {
    return { ok: false, dirty: false, sha: "", tree: "", error: "refusing to run test-round for a foreign fork pull request" };
  }
  try {
    const status = git(repoDir, ["status", "--porcelain"]);
    const dirty = status.length > 0;
    const sha = git(repoDir, ["rev-parse", "HEAD"]);
    const tree = git(repoDir, ["rev-parse", "HEAD^{tree}"]);
    return { ok: !dirty, dirty, sha, tree, error: dirty ? "working tree has uncommitted changes; results cannot be recorded" : null };
  } catch (err) {
    return { ok: false, dirty: true, sha: "", tree: "", error: `git check failed: ${err.message}` };
  }
}

/**
 * Deletes `<resultsRoot>/<app>/<version>` after a release and its in-app update check finish (D86).
 * Refuses empty/invalid segments, any path outside `allowedRoot` (default `~/aiDevTest/results`),
 * and any symlink at `resultsRoot`, `<app>`, or `<version>` so traversal is impossible.
 */
export function cleanupReleasedResults(
  app,
  version,
  { resultsRoot = DEFAULT_RESULTS_ROOT, allowedRoot = DEFAULT_RESULTS_ROOT } = {},
) {
  if (typeof app !== "string" || !SAFE_SEGMENT.test(app) || app === "." || app === "..") {
    throw new Error(`refusing cleanup: invalid app name ${JSON.stringify(app)}`);
  }
  if (typeof version !== "string" || !SAFE_SEGMENT.test(version) || version === "." || version === "..") {
    throw new Error(`refusing cleanup: invalid version ${JSON.stringify(version)}`);
  }
  const resolvedAllowed = path.resolve(allowedRoot);
  const resolvedRoot = path.resolve(resultsRoot);
  if (!isInside(resolvedRoot, resolvedAllowed)) {
    throw new Error(`refusing cleanup outside ${resolvedAllowed}: ${resolvedRoot}`);
  }
  const appDir = path.resolve(resolvedRoot, app);
  const versionDir = path.resolve(appDir, version);
  if (!isInside(appDir, resolvedRoot) || appDir === resolvedRoot || !isInside(versionDir, appDir) || versionDir === appDir) {
    throw new Error(`refusing cleanup: path escapes ${resolvedRoot}`);
  }

  for (const candidate of [resolvedRoot, appDir, versionDir]) {
    if (fs.existsSync(candidate)) {
      if (fs.lstatSync(candidate).isSymbolicLink()) {
        throw new Error(`refusing cleanup through symlink: ${candidate}`);
      }
    } else {
      // Check dangling symlink too (existsSync follows symlinks and returns false for dangling ones).
      try {
        if (fs.lstatSync(candidate).isSymbolicLink()) {
          throw new Error(`refusing cleanup through symlink: ${candidate}`);
        }
      } catch (err) {
        if (err?.code !== "ENOENT") throw err;
      }
    }
  }

  if (!fs.existsSync(versionDir)) {
    return { removed: false, path: versionDir, reason: "not-found" };
  }
  const realRoot = fs.realpathSync(resolvedRoot);
  const realTarget = fs.realpathSync(versionDir);
  if (!isInside(realTarget, realRoot) || realTarget === realRoot) {
    throw new Error(`refusing cleanup: real path escapes ${realRoot}: ${realTarget}`);
  }
  fs.rmSync(versionDir, { recursive: true, force: false });
  if (fs.existsSync(appDir) && fs.readdirSync(appDir).length === 0) {
    fs.rmdirSync(appDir);
  }
  return { removed: true, path: versionDir, reason: "deleted" };
}

/** Resolves and validates the external output directory (`<resultsRoot>/<app>/<version>` or `<...>/<sha>`). */
export function resolveResultsDir(repoDir, resultsRoot, app, version, sha = null) {
  if (!SAFE_SEGMENT.test(app) || !SAFE_SEGMENT.test(version)) {
    throw new Error(`unsafe app/version segment for results directory: ${app}/${version}`);
  }
  const appDir = path.resolve(resultsRoot, app);
  const versionDir = path.resolve(appDir, version);
  let runDir = versionDir;
  if (sha !== null && sha !== undefined && String(sha).trim() !== "") {
    const cleanSha = String(sha).trim();
    if (!SAFE_SEGMENT.test(cleanSha) || cleanSha === "." || cleanSha === "..") {
      throw new Error(`unsafe sha segment for results directory: ${cleanSha}`);
    }
    runDir = path.resolve(versionDir, cleanSha);
  }
  if (isInside(runDir, repoDir)) {
    throw new Error(`refusing to write test-round results inside repository: ${runDir}`);
  }
  return { appDir, versionDir, runDir };
}

function defaultRunCase(testCase, device, repoDir, logFile) {
  return new Promise((resolve) => {
    const start = Date.now();
    const timeoutMs = Math.max(1000, Math.ceil(testCase.seconds * 1000));
    const logStream = fs.createWriteStream(logFile, { flags: "w" });
    const child = spawn(testCase.run, [], {
      cwd: repoDir,
      shell: /\s/.test(testCase.run.trim()),
      env: { ...process.env, KS_TEST_DEVICE: device, KS_TEST_CASE_ID: testCase.id },
      stdio: ["ignore", "pipe", "pipe"],
    });

    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      child.kill("SIGTERM");
    }, timeoutMs);

    child.stdout?.pipe(logStream);
    child.stderr?.pipe(logStream);

    child.on("error", (err) => {
      clearTimeout(timer);
      logStream.end(`\n[runner error] ${err.message}\n`);
      resolve({
        id: testCase.id,
        title: testCase.title,
        level: testCase.level,
        status: "fail",
        durationMs: Date.now() - start,
        exitCode: null,
        error: err.message,
        logFile,
      });
    });

    child.on("close", (code) => {
      clearTimeout(timer);
      logStream.end();
      const passed = !timedOut && code === 0;
      resolve({
        id: testCase.id,
        title: testCase.title,
        level: testCase.level,
        status: passed ? "pass" : "fail",
        durationMs: Date.now() - start,
        exitCode: code,
        error: timedOut ? `timed out after ${testCase.seconds}s` : code !== 0 ? `exit ${code}` : null,
        logFile,
      });
    });
  });
}

/** Builds the `device-round` status description string from verified device results. */
export function buildStatusDescription(tree, deviceResults) {
  const parts = [`tree=${tree}`];
  for (const device of VALID_DEVICES) {
    const res = deviceResults[device];
    if (res && res.coreComplete === true && res.status === "pass") {
      parts.push(`${device}=pass`);
    } else if (res && res.status === "fail") {
      parts.push(`${device}=fail`);
    }
  }
  return parts.join(" ");
}

/** Determines the GitHub commit status state (`success` or `failure`) from device results and description. */
export function statusStateFor(description, deviceResults = {}) {
  const hasFail =
    description.includes("=fail") ||
    Object.values(deviceResults).some((r) => r && r.status === "fail");
  if (hasFail) return "failure";
  return description.includes("=pass") ? "success" : null;
}

export function defaultRecorder({ repo, sha, tree, results, dryRun, exec = execFileSync }) {
  const description = buildStatusDescription(tree, results);
  const state = statusStateFor(description, results);
  if (dryRun) return { posted: false, state, description };
  if (!repo || !sha || !GIT_OID_FULL.test(tree)) {
    throw new Error("cannot post device-round status without repo, sha, and 40/64-char tree hash");
  }
  if (!state) {
    return { posted: false, state: null, description };
  }
  exec(
    "gh",
    [
      "api",
      `repos/${repo}/statuses/${sha}`,
      "-f", `state=${state}`,
      "-f", "context=device-round",
      "-f", `description=${description}`,
    ],
    { encoding: "utf8" },
  );
  return { posted: true, state, description };
}

function renderMarkdownReport(report) {
  const lines = [
    `# test-round report: ${report.app} (${report.version})`,
    "",
    `- **SHA:** \`${report.sha || "unknown"}\``,
    `- **Tree:** \`${report.tree || "unknown"}\``,
    `- **Dry run:** ${report.dryRun ? "yes" : "no"}`,
    `- **Recorded:** ${report.recorded ? "yes" : "no"} (${report.recordReason})`,
    "",
    "## Devices",
    "",
    "| Device | Status | Core complete | Cases |",
    "|---|---|---|---|",
  ];
  for (const [dev, res] of Object.entries(report.devices)) {
    lines.push(`| ${dev} | ${res.status} | ${res.coreComplete ? "yes" : "no"} | ${res.cases.length} |`);
  }
  if (report.notRun.length > 0) {
    lines.push("", "## Not run", "");
    for (const item of report.notRun) {
      lines.push(`- \`${item.id}\` (${item.level}) — **not run** (${item.reason})`);
    }
  }
  return `${lines.join("\n")}\n`;
}

/**
 * Full programmatic entry point for running (or dry-running) a repository's `test-suite/`.
 */
export async function runTestRound({
  repoDir = process.cwd(),
  version = "dev",
  resultsRoot = path.join(os.homedir(), "aiDevTest", "results"),
  changedFiles = [],
  includeLarge = false,
  devices = null,
  validateOnly = false,
  dryRun = false,
  isForkPr = false,
  repo = process.env.GITHUB_REPOSITORY ?? "",
  git = defaultGit,
  executeCase = defaultRunCase,
  recorder = defaultRecorder,
} = {}) {
  const { suite, cases, errors } = loadAndValidateSuite(repoDir, { checkScripts: !dryRun });
  if (errors.length > 0) {
    return { ok: false, phase: "validate", errors };
  }

  const safety = inspectRepoState(repoDir, { isForkPr, git });
  if (isForkPr) {
    return { ok: false, phase: "safety", errors: [safety.error] };
  }

  const { selected, notRun } = selectCases(cases, { changedFiles, includeLarge, devices });
  const activeDevices = [...new Set(selected.flatMap((c) => c.devices))].sort(
    (a, b) => VALID_DEVICES.indexOf(a) - VALID_DEVICES.indexOf(b),
  );
  const budgets = checkBudgets(selected, activeDevices, {
    maxDeviceSeconds: suite.maxDeviceSeconds ?? DEVICE_BUDGET_SECS,
    maxTotalSeconds: suite.maxTotalSeconds ?? TOTAL_BUDGET_SECS,
  });
  if (!budgets.ok) {
    return { ok: false, phase: "budget", errors: budgets.errors, budgets };
  }

  if (validateOnly) {
    return { ok: true, phase: "validate", suite, selected, notRun, budgets };
  }

  // Never run dirty tree when recording real results; dry-run may still preview.
  if (!dryRun && safety.dirty) {
    return { ok: false, phase: "dirty", errors: [safety.error], budgets };
  }

  const { runDir } = resolveResultsDir(repoDir, resultsRoot, suite.app, version, safety.sha || null);
  fs.mkdirSync(path.join(runDir, "logs"), { recursive: true });

  // Run all active devices in parallel; each device runs its cases sequentially.
  const deviceResults = {};
  await Promise.all(
    activeDevices.map(async (device) => {
      const devLogDir = path.join(runDir, "logs", device);
      fs.mkdirSync(devLogDir, { recursive: true });
      const devSelected = selected.filter((c) => c.devices.includes(device));
      const allCoreForDevice = cases.filter((c) => c.level === "core" && c.devices.includes(device));
      const caseResults = [];

      for (const testCase of devSelected) {
        if (dryRun) {
          caseResults.push({
            id: testCase.id,
            title: testCase.title,
            level: testCase.level,
            status: "not run",
            durationMs: 0,
            exitCode: null,
            error: null,
            logFile: null,
          });
        } else {
          const logFile = path.join(devLogDir, `${testCase.id}.log`);
          const res = await executeCase(testCase, device, repoDir, logFile);
          caseResults.push(res);
        }
      }

      // Add any unrun cases targeting this device explicitly as "not run" (never passed).
      for (const entry of notRun) {
        if (entry.case.devices.includes(device)) {
          caseResults.push({
            id: entry.case.id,
            title: entry.case.title,
            level: entry.case.level,
            status: "not run",
            durationMs: 0,
            exitCode: null,
            error: null,
            logFile: null,
          });
        }
      }

      const coreComplete =
        allCoreForDevice.length > 0 &&
        allCoreForDevice.every((coreCase) =>
          caseResults.some((r) => r.id === coreCase.id && r.status === "pass"),
        );
      const anyFailed = caseResults.some((r) => r.status === "fail");
      deviceResults[device] = {
        status: !dryRun && coreComplete && !anyFailed ? "pass" : dryRun ? "not run" : "fail",
        coreComplete,
        cases: caseResults,
      };
    }),
  );

  let recorded = false;
  let recordReason = "dry-run";
  let statusDescription = null;
  if (!dryRun) {
    if (safety.dirty) {
      recordReason = "dirty-working-tree";
    } else if (!GIT_OID_FULL.test(safety.tree)) {
      recordReason = "missing-tree-hash";
    } else if (!Object.values(deviceResults).some((r) => (r.coreComplete && r.status === "pass") || r.status === "fail")) {
      recordReason = "no-device-ran";
    } else {
      const outcome = recorder({
        repo,
        sha: safety.sha,
        tree: safety.tree,
        results: deviceResults,
        dryRun: false,
      });
      recorded = Boolean(outcome?.posted);
      statusDescription = outcome?.description ?? buildStatusDescription(safety.tree, deviceResults);
      recordReason = recorded ? "posted" : "skipped";
    }
  }

  const report = {
    app: suite.app,
    version,
    sha: safety.sha,
    tree: safety.tree,
    dryRun,
    recorded,
    recordReason,
    statusDescription,
    budgets,
    devices: deviceResults,
    notRun: notRun.map((item) => ({
      id: item.case.id,
      title: item.case.title,
      level: item.case.level,
      status: "not run",
      reason: item.reason,
    })),
  };

  fs.writeFileSync(path.join(runDir, "report.json"), `${JSON.stringify(report, null, 2)}\n`);
  fs.writeFileSync(path.join(runDir, "report.md"), renderMarkdownReport(report));

  const ok = dryRun || !Object.values(deviceResults).some((r) => r.status === "fail");
  return { ok, phase: dryRun ? "dry-run" : "done", report, resultsDir: runDir };
}

function parseCliArgs(argv) {
  const opts = {
    repoDir: process.cwd(),
    version: "dev",
    resultsRoot: DEFAULT_RESULTS_ROOT,
    changedFiles: [],
    includeLarge: false,
    devices: null,
    validateOnly: false,
    dryRun: false,
    isForkPr: false,
    baseRef: null,
    cleanupReleased: null,
  };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--cleanup-released") {
      const app = argv[++i];
      const version = argv[++i];
      if (!app || !version) {
        throw new Error("--cleanup-released requires <app> <version>");
      }
      opts.cleanupReleased = { app, version };
    } else if (arg === "--repo" && argv[i + 1]) opts.repoDir = argv[++i];
    else if (arg === "--version" && argv[i + 1]) opts.version = argv[++i];
    else if (arg === "--results-root" && argv[i + 1]) opts.resultsRoot = argv[++i];
    else if (arg === "--changed" && argv[i + 1]) {
      opts.changedFiles.push(...argv[++i].split(",").map((s) => s.trim()).filter(Boolean));
    } else if (arg === "--base" && argv[i + 1]) opts.baseRef = argv[++i];
    else if (arg === "--device" && argv[i + 1]) {
      if (!opts.devices) opts.devices = [];
      opts.devices.push(argv[++i]);
    } else if (arg === "--large") opts.includeLarge = true;
    else if (arg === "--validate-only") opts.validateOnly = true;
    else if (arg === "--dry-run") opts.dryRun = true;
    else if (arg === "--fork-pr") opts.isForkPr = true;
    else {
      throw new Error(`unknown or disallowed argument: ${arg} (hand-typed pass flags are never accepted)`);
    }
  }
  return opts;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  try {
    const opts = parseCliArgs(process.argv.slice(2));
    if (opts.cleanupReleased) {
      const res = cleanupReleasedResults(opts.cleanupReleased.app, opts.cleanupReleased.version, {
        resultsRoot: opts.resultsRoot,
        allowedRoot: DEFAULT_RESULTS_ROOT,
      });
      console.log(`test-round: cleanup ${res.reason} -> ${res.path}`);
      process.exit(0);
    }
    if (opts.baseRef && opts.changedFiles.length === 0) {
      const diff = defaultGit(opts.repoDir, ["diff", "--name-only", `${opts.baseRef}...HEAD`]);
      opts.changedFiles = diff.split("\n").map((s) => s.trim()).filter(Boolean);
    }
    const result = await runTestRound(opts);
    if (!result.ok) {
      for (const err of result.errors ?? []) console.error(`test-round: ${err}`);
      process.exit(1);
    }
    console.log(`test-round: OK (${result.phase})${result.resultsDir ? ` -> ${result.resultsDir}` : ""}`);
  } catch (err) {
    console.error(`test-round: ${err.message}`);
    process.exit(1);
  }
}
