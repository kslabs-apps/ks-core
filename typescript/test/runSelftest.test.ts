// The self-test runner (typescript/tools/run-selftest.mjs, specs/self-test.md): the result line, the
// shared cases in shared/selftest/result-lines.tsv, and the whole runner against fake programs (node
// scripts) for every exit code. The fake programs are started as `node script.mjs`, so the tests run
// the same on every platform.
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFile, spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, utimesSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { judge, parseArgs, parseResultLine, readRequired } from "../tools/run-selftest.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const RUNNER = join(here, "../tools/run-selftest.mjs");
const FIXTURE = join(here, "../../shared/selftest/result-lines.tsv");
const PLATFORM = ({ darwin: "macos", win32: "windows", linux: "linux" } as Record<string, string>)[process.platform];

// ---- the shared cases ------------------------------------------------------------------------------

const unescapeCell = (s: string) =>
  s.replace(/\\(\\|n|t|r|u\{([0-9a-f]+)\})/g, (_m, c, hex) => (hex ? String.fromCodePoint(parseInt(hex, 16)) : ({ "\\": "\\", n: "\n", t: "\t", r: "\r" } as Record<string, string>)[c]));
interface Row { kind: string; name: string; app: string; status: string; platform: string; version: string; dur: string; steps: string; failed: string; reason: string; shot: string; line: string }
const rows: Row[] = readFileSync(FIXTURE, "utf8")
  .split("\n")
  .filter((l) => l !== "" && !l.startsWith("#"))
  .map((l) => {
    const c = l.split("\t").map(unescapeCell);
    assert.equal(c.length, 12, `fixture row ${c[1]} has ${c.length} cells`);
    const [kind, name, app, status, platform, version, dur, steps, failed, reason, shot, line] = c;
    return { kind, name, app, status, platform, version, dur, steps, failed, reason, shot, line };
  });

test("the shared cases have only known kinds and enough of each", () => {
  const kinds = new Set(rows.map((r) => r.kind));
  assert.deepEqual([...kinds].sort(), ["build", "invalid", "refuse"]);
  for (const k of kinds) assert.ok(rows.filter((r) => r.kind === k).length >= 10, k);
});

for (const r of rows.filter((x) => x.kind === "build")) {
  test(`the runner reads the line the writer writes: ${r.name}`, () => {
    const p = parseResultLine(r.line);
    assert.deepEqual(p, {
      app: r.app,
      status: r.status,
      platform: r.platform,
      version: r.version,
      durMs: Number(r.dur),
      steps: r.steps === "" ? [] : r.steps.split(","),
      failed: r.failed === "" ? null : r.failed,
      reason: r.reason === "" ? null : r.reason,
      shot: r.shot === "" ? null : r.shot,
    });
    assert.ok(!r.line.includes("\n") && !r.line.includes("\r") && !r.line.includes(" "), "one line");
  });
}

for (const r of rows.filter((x) => x.kind === "invalid")) {
  test(`the runner refuses a malformed line: ${r.name}`, () => {
    assert.throws(() => parseResultLine(r.line), Error);
  });
}

// ---- required steps and arguments --------------------------------------------------------------------

function temp(tag: string): string {
  return mkdtempSync(join(tmpdir(), `ks-runselftest-${tag}-`));
}
function required(dir: string, content: unknown, name = "selftest-required.json"): string {
  const f = join(dir, name);
  writeFileSync(f, typeof content === "string" ? content : JSON.stringify(content));
  return f;
}

test("readRequired takes a non-empty array of unique step ids and nothing else", () => {
  const d = temp("req");
  try {
    assert.deepEqual(readRequired(required(d, ["a", "b.c", "u1:en-hi"])), ["a", "b.c", "u1:en-hi"]);
    for (const bad of [[], {}, "x", ["a", "a"], ["a", 1], ["a b"], ["a,b"], [""], ["a]"], "not json", "null"]) {
      assert.throws(() => readRequired(required(d, bad)), Error, JSON.stringify(bad));
    }
    assert.throws(() => readRequired(join(d, "missing.json")), Error);
  } finally {
    rmSync(d, { recursive: true, force: true });
  }
});

test("parseArgs knows its options and rejects the rest", () => {
  const ok = parseArgs(["/x/app", "--app", "ks-a", "--required", "r.json", "--timeout", "5", "--alias-env", "KS_FORGE_SELFTEST", "--", "--flag", "v"]);
  assert.equal(ok.exe, "/x/app");
  assert.deepEqual(ok.args, ["--flag", "v"]);
  assert.equal(ok.timeout, 5);
  assert.deepEqual(ok.aliases, ["KS_FORGE_SELFTEST"]);
  assert.equal(ok.platform, PLATFORM);
  assert.equal(parseArgs(["--result", "f", "--app", "ks-a", "--required", "r"]).platform, "android");
  const bad: string[][] = [
    [],
    ["/x/app", "--required", "r.json"],
    ["/x/app", "--app", "ks-a"],
    ["/x/app", "--app", "Ks A", "--required", "r"],
    ["/x/app", "--app", "ks-a", "--required", "r", "--timeout", "0"],
    ["/x/app", "--app", "ks-a", "--required", "r", "--timeout", "abc"],
    ["/x/app", "--app", "ks-a", "--required", "r", "--timeout"],
    ["/x/app", "--app", "ks-a", "--required", "r", "--nope", "1"],
    ["/x/app", "/y/app", "--app", "ks-a", "--required", "r"],
    ["/x/app", "--app", "ks-a", "--required", "r", "--alias-env", "lower"],
    ["/x/app", "--app", "ks-a", "--required", "r", "--alias-env", "KS_SELFTEST"],
    ["/x/app", "--app", "ks-a", "--required", "r", "--platform", "android"],
    ["--result", "f", "/x/app", "--app", "ks-a", "--required", "r"],
    ["--result", "f", "--app", "ks-a", "--required", "r", "--out", "o"],
    ["--result", "f", "--app", "ks-a", "--required", "r", "--platform", "beos"],
  ];
  for (const a of bad) assert.throws(() => parseArgs(a), Error, a.join(" "));
});

// ---- judge ---------------------------------------------------------------------------------------------

const PASS_LINE = (steps = "a,b", app = "ks-a", platform = "macos") => `KS_SELFTEST ${app} PASS platform=${platform} version=1.0.0 dur=5ms steps=[${steps}]`;

test("judge: PASS needs every required step, the right app and platform, exit 0 and no PNG", () => {
  const base = { app: "ks-a", platform: "macos", required: ["a", "b"] };
  assert.equal(judge({ ...base, fileLines: [PASS_LINE()] }).ok, true);
  assert.equal(judge({ ...base, fileLines: [PASS_LINE()], exitCode: 0 }).ok, true);
  const cases: [string, Record<string, unknown>][] = [
    ["missing step", { fileLines: [PASS_LINE("a")] }],
    ["wrong app", { fileLines: [PASS_LINE("a,b", "ks-b")] }],
    ["wrong platform", { fileLines: [PASS_LINE("a,b", "ks-a", "windows")] }],
    ["nonzero exit", { fileLines: [PASS_LINE()], exitCode: 3 }],
    ["killed by a signal", { fileLines: [PASS_LINE()], exitCode: "(killed by SIGSEGV)" }],
    ["a png", { fileLines: [PASS_LINE()], pngs: ["/x/y.png"] }],
    ["no line", { fileLines: [] }],
    ["two lines", { fileLines: [PASS_LINE(), PASS_LINE()] }],
    ["a FAIL line", { fileLines: ["KS_SELFTEST ks-a FAIL platform=macos version=1.0.0 dur=5ms steps=[a,b]"] }],
    ["a PASS naming a shot", { fileLines: [PASS_LINE() + ' shot="/x.png"'] }],
    ["file and stdout differ", { fileLines: [PASS_LINE()], stdoutLines: [PASS_LINE("a,b,c")] }],
  ];
  for (const [name, extra] of cases) assert.equal(judge({ ...base, ...extra }).ok, false, name);
  assert.equal(judge({ ...base, fileLines: [], stdoutLines: [PASS_LINE()] }).ok, true, "stdout is the fallback");
});

// ---- the runner, end to end --------------------------------------------------------------------------

interface Out { code: number | null; stdout: string; stderr: string }
function runner(args: string[], env: Record<string, string> = {}): Promise<Out> {
  return new Promise((done) => {
    execFile(process.execPath, [RUNNER, ...args], { env: { ...process.env, ...env }, timeout: 60000 }, (err, stdout, stderr) => {
      done({ code: err ? ((err as { code?: number }).code ?? null) : 0, stdout, stderr });
    });
  });
}

/** A fake program: a node script run as `node fake.mjs`. `body` is its code; `L(steps)` makes a PASS line for this host. */
function fakeApp(dir: string, body: string): string {
  const f = join(dir, "fake.mjs");
  const prelude = `import { writeFileSync, mkdirSync } from "node:fs";
import { join } from "node:path";
const PLATFORM = ${JSON.stringify(PLATFORM)};
const L = (steps, app = "ks-a", status = "PASS", extra = "") => "KS_SELFTEST " + app + " " + status + " platform=" + PLATFORM + " version=1.0.0 dur=5ms steps=[" + steps + "]" + extra;
const OUT = process.env.KS_SELFTEST_OUT, SHOTS = process.env.KS_SELFTEST_SHOTS;
const report = (line, { stdout = true, file = true } = {}) => { if (file) writeFileSync(OUT, line + "\\n"); if (stdout) console.log(line); };
`;
  writeFileSync(f, prelude + body);
  return f;
}

async function run(body: string, opts: { steps?: string[] | unknown; extra?: string[]; env?: Record<string, string>; timeout?: string } = {}) {
  const dir = temp("run");
  try {
    const script = fakeApp(dir, body);
    const req = required(dir, opts.steps ?? ["a", "b"]);
    const args = [process.execPath, "--app", "ks-a", "--required", req, "--timeout", opts.timeout ?? "20", ...(opts.extra ?? []), "--", script];
    return { ...(await runner(args, opts.env)), dir, script };
  } finally {
    // The caller may still need `dir` for checks; it removes it when it is done (see cleanup()).
  }
}
const cleanup = (r: { dir: string }) => rmSync(r.dir, { recursive: true, force: true });

test("exit 0: PASS with every required step, the program exited 0; the line is printed once", async () => {
  const r = await run(`report(L("a,b,c"));`);
  assert.equal(r.code, 0, r.stderr);
  assert.equal(r.stdout.trim().split("\n").length, 1);
  assert.match(r.stdout, /^KS_SELFTEST ks-a PASS /);
  assert.equal(r.stderr, "");
  cleanup(r);
});

test("the program gets the four variables, the alias and its arguments after --", async () => {
  const dir = temp("env");
  try {
    const dump = join(dir, "env.json");
    const body = `writeFileSync(${JSON.stringify(dump)}, JSON.stringify({ env: process.env, argv: process.argv.slice(2) })); report(L("a,b"));`;
    const script = fakeApp(dir, body);
    const req = required(dir, ["a", "b"]);
    const out = join(dir, "sub", "result.txt");
    const shots = join(dir, "shots-here");
    const r = await runner([process.execPath, "--app", "ks-a", "--required", req, "--timeout", "30", "--out", out, "--shots", shots, "--alias-env", "KS_FORGE_SELFTEST", "--", script, "--flag", "with space"], { KS_SELFTEST_OUT: "stale", KS_FORGE_SELFTEST_OUT: "stale" });
    assert.equal(r.code, 0, r.stderr);
    const { env, argv } = JSON.parse(readFileSync(dump, "utf8"));
    assert.deepEqual(argv, ["--flag", "with space"]);
    assert.equal(env.KS_SELFTEST, "1");
    assert.equal(env.KS_SELFTEST_OUT, out);
    assert.equal(env.KS_SELFTEST_SHOTS, shots);
    assert.equal(env.KS_SELFTEST_TIMEOUT, "30");
    assert.deepEqual([env.KS_FORGE_SELFTEST, env.KS_FORGE_SELFTEST_OUT, env.KS_FORGE_SELFTEST_SHOTS, env.KS_FORGE_SELFTEST_TIMEOUT], ["1", out, shots, "30"]);
    assert.ok(existsSync(out), "the --out file is kept");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the result may come only on stdout", async () => {
  const r = await run(`report(L("a,b"), { file: false });`);
  assert.equal(r.code, 0, r.stderr);
  cleanup(r);
});

test("the result may come only in the file", async () => {
  const r = await run(`report(L("a,b"), { stdout: false });`);
  assert.equal(r.code, 0, r.stderr);
  cleanup(r);
});

test("exit 1: a PASS without a required step becomes FAIL and names the step", async () => {
  const r = await run(`report(L("a"));`);
  assert.equal(r.code, 1);
  assert.match(r.stderr, /PASS without required steps: b/);
  cleanup(r);
});

test("exit 1: a PASS whose program exits nonzero is FAIL", async () => {
  const r = await run(`report(L("a,b")); process.exit(3);`);
  assert.equal(r.code, 1);
  assert.match(r.stderr, /did not exit cleanly: 3/);
  assert.equal(r.stdout, "", "no PASS line is printed for it");
  cleanup(r);
});

test("exit 1: the program that ends without a result", async () => {
  const r = await run(`console.log("hello");`);
  assert.equal(r.code, 1);
  assert.match(r.stderr, /no result line/);
  cleanup(r);
});

test("exit 1: an old result file is never taken for this run's", async () => {
  const dir = temp("stale");
  try {
    const script = fakeApp(dir, `console.log("nothing");`);
    const out = join(dir, "result.txt");
    writeFileSync(out, PASS_LINE("a,b", "ks-a", PLATFORM));
    const r = await runner([process.execPath, "--app", "ks-a", "--required", required(dir, ["a", "b"]), "--out", out, "--", script]);
    assert.equal(r.code, 1);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("exit 1: a FAIL line prints the reason, its shot path and the last 30 output lines", async () => {
  const body = `
mkdirSync(SHOTS, { recursive: true });
const shot = join(SHOTS, "bad one.png");
writeFileSync(shot, "png");
for (let i = 1; i <= 40; i++) console.error("progress line " + i);
report(L("a", "ks-a", "FAIL", " failed=b reason=" + JSON.stringify("two [panes] expected, got \\"1\\"") + " shot=" + JSON.stringify(shot)));
process.exit(1);`;
  const r = await run(body);
  assert.equal(r.code, 1);
  assert.match(r.stderr, /step b: two \[panes\] expected, got "1"/);
  assert.match(r.stderr, /shot: .*bad one\.png/);
  assert.doesNotMatch(r.stderr, /the file does not exist/);
  assert.match(r.stderr, /progress line 40/);
  assert.match(r.stderr, /progress line 12\b/);
  assert.doesNotMatch(r.stderr, /progress line 11\b/, "only the last 30 lines");
  assert.match(r.stderr, /screenshots kept in /);
  const kept = /screenshots kept in (.+)/.exec(r.stderr)![1].trim();
  assert.ok(existsSync(join(kept, "bad one.png")));
  rmSync(kept.replace(/[\\/]shots$/, ""), { recursive: true, force: true });
  cleanup(r);
});

test("exit 1: a FAIL line with a reason full of spaces and brackets", async () => {
  const r = await run(`report(L("a", "ks-a", "FAIL", " failed=x reason=" + JSON.stringify("a [b] c = d, shot=e failed=f")));`);
  assert.equal(r.code, 1);
  assert.match(r.stderr, /step x: a \[b\] c = d, shot=e failed=f/);
  cleanup(r);
});

test("exit 1: a malformed line, two lines, the wrong app", async () => {
  for (const [body, re] of [
    [`report("KS_SELFTEST ks-a PASS platform=" + PLATFORM + " version=1.0.0 dur=5 steps=[a,b]");`, /not a valid result line/],
    [`report(L("a,b")); console.log(L("a,b"));`, /2 result lines|different result lines/],
    [`writeFileSync(OUT, L("a,b") + "\\n" + L("a,b") + "\\n");`, /2 result lines/],
    [`report(L("a,b", "ks-other"));`, /expected "ks-a"/],
    [`report(L("a,b").replace(PLATFORM, PLATFORM === "macos" ? "windows" : "macos"));`, /expected /],
    [`report(L("a,b").replace("PASS", "OK"));`, /not a valid result line/],
  ] as [string, RegExp][]) {
    const r = await run(body);
    assert.equal(r.code, 1, body);
    assert.match(r.stderr, re, body);
    cleanup(r);
  }
});

test("exit 1: stdout and the result file disagree", async () => {
  const r = await run(`writeFileSync(OUT, L("a,b") + "\\n"); console.log(L("a,b,c"));`);
  assert.equal(r.code, 1);
  assert.match(r.stderr, /different result lines/);
  cleanup(r);
});

test("exit 1: a PASS that left a screenshot; an old screenshot in a named folder does not count", async () => {
  const bad = await run(`mkdirSync(SHOTS, { recursive: true }); writeFileSync(join(SHOTS, "oops.png"), "x"); report(L("a,b"));`);
  assert.equal(bad.code, 1);
  assert.match(bad.stderr, /a PASS must leave no screenshots/);
  const kept = /screenshots kept in (.+)/.exec(bad.stderr)![1].trim();
  rmSync(kept.replace(/[\\/]shots$/, ""), { recursive: true, force: true });
  cleanup(bad);

  const dir = temp("oldshot");
  try {
    const shots = join(dir, "shots");
    mkdirSync(shots);
    const old = join(shots, "old.png");
    writeFileSync(old, "x");
    utimesSync(old, new Date(2020, 1, 1), new Date(2020, 1, 1));
    const script = fakeApp(dir, `report(L("a,b"));`);
    const r = await runner([process.execPath, "--app", "ks-a", "--required", required(dir, ["a", "b"]), "--shots", shots, "--", script]);
    assert.equal(r.code, 0, r.stderr);
    assert.ok(existsSync(old), "the runner never deletes a named folder's files");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("exit 2: bad arguments and bad configuration", async () => {
  const dir = temp("bad");
  try {
    const good = required(dir, ["a"]);
    const script = fakeApp(dir, `report(L("a"));`);
    const cases: [string, string[]][] = [
      ["no arguments", []],
      ["no --app", [process.execPath, "--required", good]],
      ["no --required", [process.execPath, "--app", "ks-a"]],
      ["unknown option", [process.execPath, "--app", "ks-a", "--required", good, "--wat"]],
      ["empty required list", [process.execPath, "--app", "ks-a", "--required", required(dir, [], "empty.json"), "--", script]],
      ["duplicate required ids", [process.execPath, "--app", "ks-a", "--required", required(dir, ["a", "a"], "dup.json"), "--", script]],
      ["required not a list", [process.execPath, "--app", "ks-a", "--required", required(dir, "{}", "object.json"), "--", script]],
      ["required is not json", [process.execPath, "--app", "ks-a", "--required", required(dir, "oops", "notjson.json"), "--", script]],
      ["required file missing", [process.execPath, "--app", "ks-a", "--required", join(dir, "nope.json"), "--", script]],
      ["executable missing", [join(dir, "nope"), "--app", "ks-a", "--required", good]],
      ["executable is a folder (an .app bundle)", [dir, "--app", "ks-a", "--required", good]],
      ["bad timeout", [process.execPath, "--app", "ks-a", "--required", good, "--timeout", "-3", "--", script]],
    ];
    for (const [name, args] of cases) {
      const r = await runner(args);
      assert.equal(r.code, 2, `${name}: ${r.stderr}`);
      assert.equal(r.stdout, "", name);
    }
    const dirCase = await runner([dir, "--app", "ks-a", "--required", good]);
    assert.match(dirCase.stderr, /inside the bundle/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("exit 2: a program that cannot be started", async () => {
  if (process.platform === "win32") return; // a file that is not executable is a POSIX notion
  const dir = temp("noexec");
  try {
    const f = join(dir, "plain.txt");
    writeFileSync(f, "not a program");
    const r = await runner([f, "--app", "ks-a", "--required", required(dir, ["a"])]);
    assert.equal(r.code, 2, r.stderr);
    assert.match(r.stderr, /could not start/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

// ---- the timeout, with a process tree --------------------------------------------------------------

const alive = (pid: number) => {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
};
const waitDead = async (pid: number, ms = 5000) => {
  const end = Date.now() + ms;
  while (alive(pid) && Date.now() < end) await new Promise((r) => setTimeout(r, 50));
  return !alive(pid);
};

test("exit 124: a hang is killed with the helper process it started, and nothing else", async () => {
  const dir = temp("hang");
  // Not started by the runner: must survive.
  const bystander = spawn(process.execPath, ["-e", "setInterval(()=>{},1000)"], { stdio: "ignore", detached: process.platform !== "win32" });
  try {
    const pids = join(dir, "pids.txt");
    const body = `
import { spawn } from "node:child_process";
console.error("KS_SELFTEST_PROGRESS stuck-step");
const g = spawn(process.execPath, ["-e", "setInterval(()=>{},1000)"], { stdio: "ignore" });
writeFileSync(${JSON.stringify(pids)}, g.pid + "\\n" + process.pid);
setInterval(() => {}, 1000);`;
    const script = fakeApp(dir, body);
    const started = Date.now();
    const r = await runner([process.execPath, "--app", "ks-a", "--required", required(dir, ["a"]), "--timeout", "1", "--grace", "0", "--", script]);
    assert.equal(r.code, 124, r.stderr);
    assert.ok(Date.now() - started < 20000);
    assert.match(r.stderr, /TIMEOUT ks-a/);
    assert.match(r.stderr, /last progress line: stuck-step/);
    const [grand, child] = readFileSync(pids, "utf8").split("\n").map(Number);
    assert.ok(await waitDead(child), "the program is gone");
    assert.ok(await waitDead(grand), "its helper is gone");
    assert.ok(alive(bystander.pid!), "a process the runner did not start is left alone");
  } finally {
    bystander.kill("SIGKILL");
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a helper that keeps the output pipes open does not hold the runner after the program exits", async () => {
  const dir = temp("pipes");
  let helper = 0;
  try {
    const pids = join(dir, "pid.txt");
    const body = `
import { spawn } from "node:child_process";
const g = spawn(process.execPath, ["-e", "setInterval(()=>{},1000)"], { stdio: ["ignore", "inherit", "inherit"], detached: true });
g.unref();
writeFileSync(${JSON.stringify(pids)}, String(g.pid));
report(L("a"));`;
    const script = fakeApp(dir, body);
    const started = Date.now();
    const r = await runner([process.execPath, "--app", "ks-a", "--required", required(dir, ["a"]), "--", script]);
    helper = Number(readFileSync(pids, "utf8"));
    assert.equal(r.code, 0, r.stderr);
    assert.ok(Date.now() - started < 15000);
  } finally {
    if (helper) try { process.kill(helper, "SIGKILL"); } catch { /* gone */ }
    rmSync(dir, { recursive: true, force: true });
  }
});

// ---- a result file pulled from a device ------------------------------------------------------------------

test("--result checks a pulled file with the same rules and starts nothing", async () => {
  const dir = temp("pulled");
  try {
    const req = required(dir, ["a", "b"]);
    const file = join(dir, "result.txt");
    const go = (lines: string, extra: string[] = [], app = "ks-a") => {
      writeFileSync(file, lines);
      return runner(["--result", file, "--app", app, "--required", req, ...extra]);
    };
    const A = (s = "a,b", app = "ks-a") => PASS_LINE(s, app, "android");
    const ok = await go(A() + "\n");
    assert.equal(ok.code, 0, ok.stderr);
    assert.match(ok.stdout, /^KS_SELFTEST ks-a PASS platform=android/);
    assert.equal((await go("﻿" + A() + "\r\n")).code, 0, "a BOM and CRLF are fine");
    assert.equal((await go(A("a"))).code, 1, "missing step");
    assert.equal((await go(A("a,b", "ks-other"))).code, 1, "wrong app");
    assert.equal((await go(PASS_LINE("a,b", "ks-a", "macos"))).code, 1, "a desktop result is not an Android one");
    assert.equal((await go(PASS_LINE("a,b", "ks-a", "macos"), ["--platform", "macos"])).code, 0);
    assert.equal((await go("")).code, 1, "no line");
    assert.equal((await go(A() + "\n" + A() + "\n")).code, 1, "two lines");
    assert.equal((await go("KS_SELFTEST ks-a FAIL platform=android version=1.0.0 dur=1ms steps=[a] failed=b reason=\"no\"\n")).code, 1);
    const missing = await runner(["--result", join(dir, "gone.txt"), "--app", "ks-a", "--required", req]);
    assert.equal(missing.code, 1);
    const shots = join(dir, "shots");
    mkdirSync(shots);
    writeFileSync(join(shots, "x.png"), "x");
    assert.equal((await go(A() + "\n", ["--shots", shots])).code, 1, "a PASS with a screenshot");
    const bad = await runner(["--result", file, "--required", req]);
    assert.equal(bad.code, 2);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
