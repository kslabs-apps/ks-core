#!/usr/bin/env node
// One bounded retry of a release workflow's build step, and only for a dependency-resolution
// failure on an unchanged candidate (AST-030, D45). Node's standard library only.
//
//   node gradle-retry.mjs --label <name> [--log-dir <dir>] -- <command> [args...]
//
// The command runs once, its output shown as it comes and kept in <log-dir>/<label>-attempt1.log.
// If it fails, typescript/tools/failure-class.mjs reads that log: only "dependency-resolution" (Maven
// Central, the Gradle plugin portal or a mirror not answering, and no sign of a fault in the tree:
// no compile error, failing test, assertion, signing or verification error, no 404 or 401) earns
// one more run, and only when the checkout is the same candidate as before (same HEAD, same
// tracked files). The second run's log is <label>-attempt2.log; both stay. A failure of the second
// run fails the step; nothing is ever retried twice. Every attempt is recorded, one JSON line each,
// in <log-dir>/attempts.jsonl, which the ready-for-approval summary reads.
//
// The kept logs are scrubbed of the values of secret-looking environment variables (the job log
// itself is masked by GitHub; these files are not).
//
// A refusal by Gradle's dependency verification is never retried (a checksum cannot change on a
// retry): it is found in the log or by the verification report Gradle writes under
// build/reports/dependency-verification/ (the plain log of a refused plugin marker says only
// "Plugin ... was not found"); the reports are copied next to the logs and named.
//
// KS_RETRY_PAUSE (seconds, default 20) is the pause before the retry.

import { spawn, spawnSync } from "node:child_process";
import { appendFileSync, copyFileSync, existsSync, mkdirSync, readdirSync, realpathSync, statSync, writeFileSync } from "node:fs";
import { basename, join } from "node:path";
import { fileURLToPath } from "node:url";
import { classify } from "./failure-class.mjs";

/** The most runs of one step: the first and one retry. Never more. */
export const MAX_ATTEMPTS = 2;

const SECRET_NAME = /PASSWORD|SECRET|TOKEN|KEYSTORE|_KEY$|^KEY_|API_KEY|KS_SEAL|SIGNING_/i;

/** The log with every secret-looking variable's value replaced by ***. */
export function scrub(text, env = process.env) {
  let out = String(text);
  const values = Object.entries(env)
    .filter(([k, v]) => SECRET_NAME.test(k) && typeof v === "string" && v.length >= 6)
    .map(([, v]) => v)
    .sort((a, b) => b.length - a.length);
  for (const v of values) out = out.split(v).join("***");
  return out;
}

/** The first line of the log that made the class, for the record (or ""). */
export function evidenceLine(log) {
  const lines = String(log).split(/\r?\n/).map((l) => l.trim());
  // The most specific cause first: the network's own words, then the artifact, then the summary.
  const order = [
    /timed out|Connection reset|status code (403|429|5\d\d)|ETIMEDOUT|ECONNRESET|EAI_AGAIN|handshake|Premature end/i,
    /could not (download|get|head)\b|failed to download/i,
    /was not found in any of the following sources|could not resolve plugin artifact/i,
    /could not resolve/i,
  ];
  for (const re of order) {
    const hit = lines.find((l) => re.test(l));
    if (hit) return hit.slice(0, 300);
  }
  return "";
}

/**
 * Whether a failed run may be retried: only a dependency-resolution failure, only the first
 * attempt, only on the same candidate. Returns {retry, reason, cls}.
 */
export function decide({ log, attempt, before, after, reports = [] }) {
  if (reports.length || VERIFICATION.test(log)) return { retry: false, cls: "dependency-verification", reason: "Gradle's dependency verification refused a file (its checksum is not in gradle/verification-metadata.xml); a retry cannot change that" };
  const cls = classify(log);
  if (attempt >= MAX_ATTEMPTS) return { retry: false, cls, reason: "already retried once" };
  if (cls !== "dependency-resolution") return { retry: false, cls, reason: cls === "deterministic" ? "a fault in the tree (compile, test, signing or verification), never retried" : "not a dependency-resolution failure" };
  if (!before || !after || before.head !== after.head || before.tracked !== after.tracked) return { retry: false, cls, reason: "the candidate changed during the run" };
  return { retry: true, cls, reason: "dependency resolution failed on an unchanged candidate" };
}

const VERIFICATION = /Dependency verification failed|dependency-verification-report\.html|verification-metadata\.xml.*(not|fail)|One or more verification errors/i;
const SKIP = new Set([".git", ".gradle", "node_modules", ".idea", ".kotlin"]);

/** Gradle's dependency verification reports written since `since` (ms), in any build/ folder under root. */
export function verificationReports(root, since, depth = 5) {
  const out = [];
  const files = (dir) => readdirSync(dir, { withFileTypes: true }).flatMap((e) => (e.isDirectory() ? files(join(dir, e.name)) : [join(dir, e.name)]));
  const walk = (dir, d) => {
    let entries;
    try { entries = readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of entries) {
      if (!e.isDirectory() || SKIP.has(e.name)) continue;
      const p = join(dir, e.name);
      if (e.name === "build") {
        const r = join(p, "reports", "dependency-verification");
        if (existsSync(r)) for (const f of files(r)) if (statSync(f).mtimeMs >= since - 1000 && /\.html$/.test(f)) out.push(f);
      } else if (d < depth) walk(p, d + 1);
    }
  };
  walk(root, 0);
  return out;
}

/** HEAD and the state of the tracked files, to prove the retry builds the same candidate. */
export function candidate(cwd = process.cwd()) {
  const git = (...a) => spawnSync("git", a, { cwd, encoding: "utf8" });
  const head = git("rev-parse", "HEAD");
  if (head.status !== 0) return null;
  const tracked = git("status", "--porcelain", "--untracked-files=no");
  return { head: head.stdout.trim(), tracked: tracked.status === 0 ? tracked.stdout : "?" };
}

function runOnce(cmd, args) {
  return new Promise((done) => {
    // Through bash, so ./gradlew runs the same on Linux, macOS and Windows: KS_BASH is the bash
    // that called us (on Windows Git Bash's, as a Windows path; never WSL's bash.exe).
    const child = spawn(process.env.KS_BASH || "bash", ["-c", '"$@"', "bash", cmd, ...args], { stdio: ["inherit", "pipe", "pipe"] });
    const chunks = [];
    child.stdout.on("data", (d) => { process.stdout.write(d); chunks.push(d); });
    child.stderr.on("data", (d) => { process.stderr.write(d); chunks.push(d); });
    child.on("close", (code, signal) => done({ code: code ?? (signal ? 1 : 0), log: Buffer.concat(chunks).toString("utf8") }));
    child.on("error", (e) => { chunks.push(Buffer.from(String(e))); done({ code: 127, log: Buffer.concat(chunks).toString("utf8") }); });
  });
}

/**
 * The retry's arguments: for Gradle, --stacktrace (the plain "Plugin ... was not found" hides its
 * cause) and --refresh-dependencies (a missing or failed lookup Gradle cached, or a cache restored
 * from another run, is asked of the repositories again; every file is still verified).
 */
export function retryArgs(cmd, args) {
  if (!/(^|[\\/])gradlew?(\.bat)?$/.test(cmd)) return args;
  const out = [...args];
  if (!out.some((a) => /^(--stacktrace|--full-stacktrace|-s|-S)$/.test(a))) out.push("--stacktrace");
  if (!out.includes("--refresh-dependencies")) out.push("--refresh-dependencies");
  return out;
}

export async function run({ label, logDir, cmd, args, reports = (since) => verificationReports(process.cwd(), since), pause = 20, now = () => Date.now(), sleep = (s) => new Promise((r) => setTimeout(r, s * 1000)), runner = runOnce, cand = candidate }) {
  mkdirSync(logDir, { recursive: true });
  const record = (o) => appendFileSync(join(logDir, "attempts.jsonl"), `${JSON.stringify({ label, ...o })}\n`);
  let attempt = 1;
  for (;;) {
    const before = cand();
    const started = now();
    const { code, log } = await runner(cmd, attempt === 1 ? args : retryArgs(cmd, args));
    const seconds = Math.round((now() - started) / 1000);
    const file = join(logDir, `${label}-attempt${attempt}.log`);
    writeFileSync(file, scrub(log));
    if (code === 0) {
      record({ attempt, result: "pass", seconds, log: file });
      return code;
    }
    const refused = reports(started);
    refused.forEach((f, i) => { try { copyFileSync(f, join(logDir, `${label}-verification-${i + 1}-${basename(f)}`)); } catch { /* named below anyway */ } });
    if (refused.length) console.log(`::error::${label}: dependency verification refused a file; report(s): ${refused.join(", ")} (copied next to the logs). Fix gradle/verification-metadata.xml (review the new checksum), never by turning verification off.`);
    const verdict = decide({ log, attempt, before, after: cand(), reports: refused });
    record({ attempt, result: "fail", seconds, code, class: verdict.cls, retried: verdict.retry, reason: verdict.reason, evidence: evidenceLine(log), log: file });
    if (!verdict.retry) {
      if (attempt > 1) console.log(`::error::${label}: failed again after one retry (${verdict.cls}); both logs are kept (${label}-attempt1.log, ${label}-attempt2.log).`);
      else console.log(`::notice::${label}: not retried: ${verdict.reason}.`);
      return code;
    }
    console.log(`::warning::${label}: ${verdict.reason} (${evidenceLine(log) || "see the log"}); one retry in ${pause} s, with --stacktrace --refresh-dependencies for Gradle. The first log is kept as ${label}-attempt1.log.`);
    if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, `- Retry: ${label} failed resolving a dependency on an unchanged candidate; retried once.\n`);
    await sleep(pause);
    attempt += 1;
  }
}

async function main(argv) {
  const sep = argv.indexOf("--");
  const opts = sep < 0 ? argv : argv.slice(0, sep);
  const command = sep < 0 ? [] : argv.slice(sep + 1);
  const get = (name, fallback) => { const i = opts.indexOf(name); return i >= 0 ? opts[i + 1] : fallback; };
  const label = get("--label");
  if (!label || !/^[A-Za-z0-9_.-]+$/.test(label) || command.length === 0) {
    console.error("usage: gradle-retry.mjs --label <name> [--log-dir <dir>] -- <command> [args...]");
    return 2;
  }
  const logDir = get("--log-dir", join(process.env.RUNNER_TEMP ?? ".", "ks-logs"));
  const pause = Number(process.env.KS_RETRY_PAUSE ?? 20);
  return run({ label, logDir, cmd: command[0], args: command.slice(1), pause: Number.isFinite(pause) && pause >= 0 ? pause : 20 });
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(await main(process.argv.slice(2)));
