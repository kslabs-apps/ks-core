// The suite's self-test runner (specs/self-test.md, D61): starts an app's built or installed DEV
// executable in self-test mode, waits for it with a time limit, and decides PASS or FAIL from the one
// result line it writes. Node's standard library only; works the same on macOS, Windows and Linux.
//
//   node run-selftest.mjs <exe> --app <id> --required <selftest-required.json>
//        [--timeout s] [--shots dir] [--out file] [--alias-env NAME] [-- args...]
//   node run-selftest.mjs --result <file> --app <id> --required <selftest-required.json>
//        [--platform android|macos|windows|linux] [--shots dir]
//
// The second form checks a result file that was pulled from a device (Android, Google TV): the same
// rules, nothing is started.
//
// Exit codes: 0 PASS (every required step reported, the program exited 0), 1 FAIL (a FAIL line, a
// PASS that lacks a required step, no or a broken result, a nonzero exit, a PNG on PASS), 2 bad
// arguments or configuration, 124 hard timeout (the process tree this runner started is killed).
//
// On macOS pass the executable inside the bundle (`App.app/Contents/MacOS/app`), which is what the
// suite does: the runner never uses `open`, so nothing is activated. Taking no focus is the app's own
// job in self-test mode (accessory activation policy, window ordered back; D55); the runner only
// starts the executable as a plain child with no input.
import { spawn, spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmSync, statSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

export const DEFAULT_TIMEOUT_S = 180;
/** After the app's own time limit it still gets this long to write its FAIL line before it is killed. */
export const DEFAULT_GRACE_S = 10;
export const PLATFORMS = ["macos", "windows", "linux", "android"];
const TAIL_LINES = 30;

// ---- the result line -------------------------------------------------------------------------------

const ID = "[A-Za-z0-9][A-Za-z0-9._:-]*";
/** A JSON string literal: the writer escapes ", \, controls and line separators; everything else is raw. */
const STR = String.raw`"(?:[^"\\\u0000-\u001f]|\\["\\/bfnrt]|\\u[0-9a-fA-F]{4})*"`;
const LINE = new RegExp(
  String.raw`^KS_SELFTEST ([a-z0-9][a-z0-9-]*) (PASS|FAIL) platform=(${PLATFORMS.join("|")}) version=([A-Za-z0-9][A-Za-z0-9._+-]*) dur=(\d{1,15})ms steps=\[((?:${ID}(?:,${ID})*)?)\](?: failed=(${ID}) reason=(${STR}))?(?: shot=(${STR}))?$`,
);
const ID_ONLY = new RegExp(`^${ID}$`);

/** Whether a line is meant as the result line (so a broken one is reported, not ignored). */
export const isResultCandidate = (line) => /^KS_SELFTEST(\s|$)/.test(line);

/** Reads one result line. Throws an Error naming the problem when it is not exactly the D61 format. */
export function parseResultLine(line) {
  const m = LINE.exec(line);
  if (!m) throw new Error(`not a valid result line: ${line.length > 300 ? line.slice(0, 300) + "..." : line}`);
  const steps = m[6] === "" ? [] : m[6].split(",");
  if (new Set(steps).size !== steps.length) throw new Error("a step id appears twice in steps=[...]");
  const status = m[2];
  if (status === "PASS" && m[7] !== undefined) throw new Error("a PASS line must not carry failed=/reason=");
  return {
    app: m[1],
    status,
    platform: m[3],
    version: m[4],
    durMs: Number(m[5]),
    steps,
    failed: m[7] ?? null,
    reason: m[8] === undefined ? null : JSON.parse(m[8]),
    shot: m[9] === undefined ? null : JSON.parse(m[9]),
  };
}

/** The required step ids: a non-empty array of unique ids (letters, digits and . _ : -). Throws on anything else. */
export function readRequired(file) {
  let data;
  try {
    data = JSON.parse(readFileSync(file, "utf8"));
  } catch (e) {
    throw new Error(`cannot read the required steps from ${file}: ${e.message}`);
  }
  if (!Array.isArray(data) || data.length === 0) throw new Error(`${file} must be a non-empty JSON array of step ids`);
  for (const id of data) {
    if (typeof id !== "string" || !ID_ONLY.test(id)) throw new Error(`${file}: ${JSON.stringify(id)} is not a step id (letters, digits and . _ : - only)`);
  }
  if (new Set(data).size !== data.length) throw new Error(`${file}: a step id appears twice`);
  return data;
}

/**
 * The verdict, from what was seen. `fileLines` and `stdoutLines` are the result candidates found in
 * the result file and in stdout; `exitCode` is null when nothing was started. Returns { ok, line,
 * parsed, problems }; ok only when there is no problem.
 */
export function judge({ fileLines, stdoutLines = [], app, platform, required, exitCode = null, pngs = [] }) {
  const problems = [];
  const lines = fileLines.length > 0 ? fileLines : stdoutLines;
  let line = null;
  let parsed = null;
  if (lines.length === 0) problems.push("no result line (the app ended before reporting)");
  else if (lines.length > 1) problems.push(`${lines.length} result lines, exactly one is allowed`);
  if (lines.length === 1) {
    line = lines[0];
    if (fileLines.length > 0) {
      for (const other of stdoutLines) if (other !== line) problems.push("stdout and the result file hold different result lines");
    }
    if (stdoutLines.length > 1) problems.push(`${stdoutLines.length} result lines on stdout, exactly one is allowed`);
    try {
      parsed = parseResultLine(line);
    } catch (e) {
      problems.push(e.message);
    }
  }
  if (parsed) {
    if (parsed.app !== app) problems.push(`the result is for app "${parsed.app}", expected "${app}"`);
    if (parsed.platform !== platform) problems.push(`the result is for platform ${parsed.platform}, expected ${platform}`);
    if (parsed.status === "FAIL") {
      problems.push(parsed.failed === null ? "the app reported FAIL" : `the app reported FAIL: step ${parsed.failed}: ${parsed.reason}`);
    } else {
      const missing = required.filter((id) => !parsed.steps.includes(id));
      if (missing.length > 0) problems.push(`PASS without required steps: ${missing.join(", ")}`);
      if (parsed.shot !== null) problems.push("a PASS must not name a screenshot (shot=)");
      if (pngs.length > 0) problems.push(`a PASS must leave no screenshots, found: ${pngs.join(", ")}`);
    }
  }
  if (exitCode !== null && exitCode !== 0) problems.push(`the program did not exit cleanly: ${exitCode}`);
  return { ok: problems.length === 0, line, parsed, problems };
}

// ---- arguments -------------------------------------------------------------------------------------

class UsageError extends Error {}

const USAGE = `usage: node run-selftest.mjs <exe> --app <id> --required <selftest-required.json> [--timeout s] [--shots dir] [--out file] [--alias-env NAME] [-- args...]
       node run-selftest.mjs --result <file> --app <id> --required <selftest-required.json> [--platform p] [--shots dir]`;

const HOST_PLATFORM = { darwin: "macos", win32: "windows", linux: "linux" }[process.platform];

export function parseArgs(argv) {
  const o = { exe: null, args: [], app: null, required: null, timeout: DEFAULT_TIMEOUT_S, grace: DEFAULT_GRACE_S, shots: null, out: null, aliases: [], result: null, platform: null };
  const valued = new Set(["--app", "--required", "--timeout", "--grace", "--shots", "--out", "--alias-env", "--result", "--platform"]);
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--") {
      o.args = argv.slice(i + 1);
      break;
    }
    if (a.startsWith("--")) {
      if (!valued.has(a)) throw new UsageError(`unknown option ${a}`);
      const v = argv[++i];
      if (v === undefined) throw new UsageError(`${a} needs a value`);
      if (a === "--alias-env") o.aliases.push(v);
      else o[a.slice(2)] = v;
    } else if (o.exe === null) o.exe = a;
    else throw new UsageError(`unexpected argument ${a} (put the app's own arguments after --)`);
  }
  if (!o.app || !/^[a-z0-9][a-z0-9-]*$/.test(o.app)) throw new UsageError("--app <id> is required (lowercase letters, digits and -)");
  if (!o.required) throw new UsageError("--required <selftest-required.json> is required");
  for (const k of ["timeout", "grace"]) {
    const n = typeof o[k] === "number" ? o[k] : Number(o[k]);
    if (!Number.isFinite(n) || n < (k === "timeout" ? 0.1 : 0) || n > 3600) throw new UsageError(`--${k} must be a number of seconds (${k === "timeout" ? "0.1" : "0"} to 3600)`);
    o[k] = n;
  }
  for (const a of o.aliases) if (!/^[A-Z][A-Z0-9_]*$/.test(a) || a === "KS_SELFTEST") throw new UsageError(`--alias-env ${a}: not a usable variable name`);
  if (o.result !== null) {
    if (o.exe !== null || o.args.length > 0 || o.out !== null || o.aliases.length > 0) throw new UsageError("--result checks a file and starts nothing: no executable, --out, --alias-env or -- args");
    o.platform ??= "android";
  } else if (o.exe === null) throw new UsageError("an executable (or --result <file>) is required");
  else if (o.platform !== null) throw new UsageError("--platform only goes with --result (a started program must report the platform it runs on)");
  else o.platform = HOST_PLATFORM;
  if (o.platform === undefined || o.platform === null || !PLATFORMS.includes(o.platform)) throw new UsageError(`platform must be one of ${PLATFORMS.join(", ")}`);
  return o;
}

// ---- running the program ---------------------------------------------------------------------------

/** Kills the process tree this runner started: the process group on Unix, `taskkill /T` on Windows. Never anything else. */
export function killTree(child) {
  const pid = child.pid;
  if (pid === undefined) return;
  if (process.platform === "win32") {
    spawnSync("taskkill", ["/pid", String(pid), "/T", "/F"], { stdio: "ignore", windowsHide: true });
    return;
  }
  try {
    process.kill(-pid, "SIGKILL");
  } catch {
    try {
      child.kill("SIGKILL");
    } catch {
      // Already gone.
    }
  }
}

/** Keeps the last lines of everything written, and the result candidates of stdout. */
function collector() {
  const c = { tail: [], stdoutLines: [], progress: null, partial: { out: "", err: "" } };
  const push = (stream, line) => {
    line = line.replace(/\r$/, "");
    c.tail.push(line.length > 2000 ? line.slice(0, 2000) + "..." : line);
    if (c.tail.length > 200) c.tail.shift();
    if (stream === "out" && isResultCandidate(line)) c.stdoutLines.push(line);
    const p = /^KS_SELFTEST_PROGRESS (\S+)/.exec(line);
    if (p) c.progress = p[1];
  };
  c.feed = (stream, text) => {
    const parts = (c.partial[stream] + text).split("\n");
    c.partial[stream] = parts.pop();
    if (c.partial[stream].length > 100000) c.partial[stream] = c.partial[stream].slice(-100000);
    for (const l of parts) push(stream, l);
  };
  c.flush = () => {
    for (const s of ["out", "err"]) if (c.partial[s] !== "") push(s, c.partial[s]);
    c.partial = { out: "", err: "" };
  };
  return c;
}

function runProgram(o, env) {
  const c = collector();
  return new Promise((done) => {
    const state = { exited: false, finished: false, timedOut: false };
    const child = spawn(o.exe, o.args, { env, stdio: ["ignore", "pipe", "pipe"], detached: process.platform !== "win32", windowsHide: true });
    let timer;
    let closeWait;
    let killWatch;
    const finish = (extra) => {
      if (state.finished) return;
      state.finished = true;
      clearTimeout(timer);
      clearTimeout(closeWait);
      clearTimeout(killWatch);
      child.stdout?.destroy();
      child.stderr?.destroy();
      child.unref();
      c.flush();
      done({ c, timedOut: state.timedOut, ...extra });
    };
    child.stdout.setEncoding("utf8").on("data", (d) => c.feed("out", d));
    child.stderr.setEncoding("utf8").on("data", (d) => c.feed("err", d));
    child.on("error", (error) => finish({ error }));
    child.on("exit", (code, signal) => {
      state.exited = true;
      // The pipes close with the program; a helper it left running may keep them open, so wait only a moment.
      closeWait = setTimeout(() => finish({ code, signal }), 1000);
      child.on("close", () => finish({ code, signal }));
    });
    timer = setTimeout(() => {
      if (state.exited) return;
      state.timedOut = true;
      killTree(child);
      killWatch = setTimeout(() => finish({ code: null, signal: "SIGKILL", stuck: true }), 5000);
    }, (o.timeout + o.grace) * 1000);
  });
}

/** PNG files under `dir` that are new since `before` (a Map of path to mtime; null counts every PNG). */
function listPngs(dir, before) {
  if (!existsSync(dir)) return [];
  let names;
  try {
    names = readdirSync(dir, { recursive: true });
  } catch {
    return [];
  }
  return names
    .filter((n) => /\.png$/i.test(String(n)))
    .map((n) => join(dir, String(n)))
    .filter((p) => {
      try {
        return statSync(p).isFile() && (before === null || before.get(p) !== statSync(p).mtimeMs);
      } catch {
        return false;
      }
    });
}

const snapshot = (dir) => new Map(listPngs(dir, null).map((p) => [p, statSync(p).mtimeMs]));

function readResultFile(file) {
  let text;
  try {
    text = readFileSync(file, "utf8");
  } catch {
    return [];
  }
  return text.replace(/^﻿/, "").split("\n").map((l) => l.replace(/\r$/, "")).filter(isResultCandidate);
}

// ---- main ------------------------------------------------------------------------------------------

/** Runs everything and returns the exit code. `io` carries stdout and stderr writers (for tests). */
export async function main(argv, io = { out: (s) => process.stdout.write(s), err: (s) => process.stderr.write(s) }) {
  let o;
  let required;
  try {
    o = parseArgs(argv);
    required = readRequired(o.required);
    if (o.exe !== null) {
      const st = existsSync(o.exe) ? statSync(o.exe) : null;
      if (!st) throw new UsageError(`${o.exe} does not exist`);
      if (st.isDirectory()) throw new UsageError(`${o.exe} is a folder; pass the executable inside the bundle (App.app/Contents/MacOS/<name>)`);
    }
  } catch (e) {
    io.err(`${e.message}\n`);
    if (e instanceof UsageError) io.err(`${USAGE}\n`);
    return 2;
  }
  const fail = (lines) => io.err(`${lines.join("\n")}\n`);

  if (o.result !== null) {
    if (!existsSync(o.result)) {
      io.err(`FAIL ${o.app}: result file ${o.result} does not exist\n`);
      return 1;
    }
    const pngs = o.shots ? listPngs(o.shots, null) : [];
    const v = judge({ fileLines: readResultFile(o.result), app: o.app, platform: o.platform, required, pngs });
    if (v.ok) {
      io.out(`${v.line}\n`);
      return 0;
    }
    report(io, o, v, null, pngs);
    return 1;
  }

  // A temporary folder for what the caller did not name; it is removed unless a failure left a screenshot in it.
  const work = mkdtempSync(join(tmpdir(), "ks-selftest-"));
  const outFile = o.out ? resolve(o.out) : join(work, "result.txt");
  const shotsDir = o.shots ? resolve(o.shots) : join(work, "shots");
  mkdirSync(shotsDir, { recursive: true });
  mkdirSync(join(outFile, ".."), { recursive: true });
  rmSync(outFile, { force: true }); // an old result must never be taken for this run's
  const before = snapshot(shotsDir);
  const env = { ...process.env, KS_SELFTEST: "1", KS_SELFTEST_OUT: outFile, KS_SELFTEST_SHOTS: shotsDir, KS_SELFTEST_TIMEOUT: String(o.timeout) };
  for (const a of o.aliases) Object.assign(env, { [a]: "1", [`${a}_OUT`]: outFile, [`${a}_SHOTS`]: shotsDir, [`${a}_TIMEOUT`]: String(o.timeout) });
  const started = Date.now();
  const run = await runProgram(o, env);
  const pngs = listPngs(shotsDir, before);
  const fileLines = readResultFile(outFile);
  let code;
  if (run.error) {
    io.err(`could not start ${o.exe}: ${run.error.message}\n`);
    code = 2;
  } else if (run.timedOut) {
    const where = run.c.progress ? `; last progress line: ${run.c.progress}` : "; no progress line seen";
    fail([`TIMEOUT ${o.app}: no exit after ${o.timeout} s (+${o.grace} s grace); the process tree was killed${run.stuck ? " but the program is still running" : ""}${where}`]);
    printEvidence(io, o, run, fileLines, pngs);
    code = 124;
  } else {
    const exitCode = run.code ?? `(killed by ${run.signal})`;
    const v = judge({ fileLines, stdoutLines: run.c.stdoutLines, app: o.app, platform: o.platform, required, exitCode, pngs });
    if (v.ok) {
      io.out(`${v.line}\n`);
      code = 0;
    } else {
      report(io, o, v, run, pngs, Date.now() - started);
      code = 1;
    }
  }
  const keep = code !== 0 && pngs.length > 0 && !o.shots;
  if (keep) io.err(`screenshots kept in ${shotsDir}\n`);
  else if (basename(work).startsWith("ks-selftest-")) rmSync(work, { recursive: true, force: true });
  return code;
}

function printEvidence(io, o, run, fileLines, pngs) {
  if (fileLines.length > 0) io.err(`result file: ${fileLines.join(" | ")}\n`);
  if (pngs.length > 0) io.err(`screenshots: ${pngs.join(", ")}\n`);
  if (run) io.err(`--- last ${TAIL_LINES} output lines ---\n${run.c.tail.slice(-TAIL_LINES).join("\n")}\n`);
}

function report(io, o, v, run, pngs, elapsedMs) {
  io.err(`FAIL ${o.app}:\n${v.problems.map((p) => `  - ${p}`).join("\n")}\n`);
  if (v.line !== null) io.err(`result: ${v.line}\n`);
  if (v.parsed?.shot) io.err(`shot: ${v.parsed.shot}${existsSync(v.parsed.shot) ? "" : " (the file does not exist)"}\n`);
  if (pngs.length > 0) io.err(`screenshots: ${pngs.join(", ")}\n`);
  if (run) {
    if (elapsedMs !== undefined) io.err(`ran for ${elapsedMs} ms\n`);
    io.err(`--- last ${TAIL_LINES} output lines ---\n${run.c.tail.slice(-TAIL_LINES).join("\n")}\n`);
  }
}

const invokedDirectly = (() => {
  try {
    return process.argv[1] !== undefined && realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url));
  } catch {
    return false;
  }
})();
if (invokedDirectly) {
  const code = await main(process.argv.slice(2));
  process.exitCode = code;
  // Whatever still holds the event loop (a stuck child) must not keep the runner alive.
  setTimeout(() => process.exit(code), 3000).unref();
}
