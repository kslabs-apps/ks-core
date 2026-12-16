#!/usr/bin/env node
// The ready-for-approval summary of a release workflow run (AST-030). Node's standard library only.
//
//   node approval-summary.mjs --mode <release|production|dev> --app <name> --version <v> --sha <sha>
//        --pin <ks-utility pin> --needs <needs.json> [--jobs <jobs.json>] [--sums <SHA256SUMS>]
//        [--evidence <dir>] [--run-url <url>] [--out <file.json>]
//
// One page for whoever approves: the candidate (commit, version, ks-utility pin), each platform's
// result, the SHA-256 of every file, the time spent waiting for runners, building, retrying and
// verifying (from the run's jobs and steps, when the API answers), the retries with their cause,
// and the one action that remains. It reads; it decides nothing and approves nothing.
//
// --needs is the workflow's toJSON(needs); --jobs the answer of GET .../actions/runs/<id>/jobs;
// --evidence the folder with each build job's evidence (attempts.jsonl from gradle-retry.mjs and
// build-evidence.mjs's JSON, one sub-folder per platform).

import { existsSync, readFileSync, readdirSync, realpathSync, statSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

// The build jobs: the Kotlin workflow's names, and a Tauri app's own jobs (windows, mac, mac (arm64)).
const BUILD_JOBS = { android: /^(.* \/ )?Android and Google TV$/, mac: /^(.* \/ )?(macOS arm64|mac( \(arm64\))?)$/i, windows: /^(.* \/ )?windows$/i };
const secs = (a, b) => (a && b ? Math.round((Date.parse(b) - Date.parse(a)) / 1000) : null);
const fmt = (s) => (s == null ? "unknown" : s >= 60 ? `${Math.floor(s / 60)} min ${s % 60} s` : `${s} s`);

function files(dir, pick) {
  if (!dir || !existsSync(dir)) return [];
  const out = [];
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) out.push(...files(p, pick));
    else if (pick(name)) out.push(p);
  }
  return out;
}

/** Retry records from every build job. */
export function attempts(dir) {
  return files(dir, (n) => n === "attempts.jsonl").flatMap((f) => readFileSync(f, "utf8").split("\n").filter(Boolean).map((l) => { try { return JSON.parse(l); } catch { return null; } }).filter(Boolean));
}

/** Timings from the jobs API answer: queue, build, first artifact, verify, all checks. */
export function timings(jobsAnswer, createdAt) {
  // The REST answer (snake_case) or gh's --json (camelCase).
  const norm = (x) => ({ ...x, created_at: x.created_at ?? x.createdAt ?? x.started_at ?? x.startedAt, started_at: x.started_at ?? x.startedAt, completed_at: x.completed_at ?? x.completedAt });
  const jobs = (jobsAnswer?.jobs ?? []).map((j) => ({ ...norm(j), steps: (j.steps ?? []).map(norm) }));
  if (jobs.length === 0) return null;
  const created = createdAt ?? jobs.map((j) => j.created_at).sort()[0];
  const byName = (re) => jobs.filter((j) => re.test(j.name));
  const job = (j) => ({ name: j.name, conclusion: j.conclusion ?? j.status, queued: secs(j.created_at, j.started_at), took: secs(j.started_at, j.completed_at), startedAfter: secs(created, j.started_at), endedAfter: secs(created, j.completed_at) });
  const firstArtifact = {};
  for (const [platform, re] of Object.entries(BUILD_JOBS)) {
    const j = jobs.find((x) => re.test(x.name));
    // The job's first upload is its installable files; a later one (the evidence, kept after a
    // failure too) is not.
    const up = j?.steps?.find((s) => /upload-artifact/.test(s.name));
    if (up?.conclusion !== "success") continue;
    if (up) firstArtifact[platform] = secs(created, up.completed_at);
  }
  const verifySteps = {};
  for (const j of jobs) {
    const v = (j.steps ?? []).filter((s) => /^(Version and identity|Install and start|Install and start on an emulator|Android identity and signing|Files and SHA256SUMS|Attestation of every file|The updater)/.test(s.name));
    const total = v.reduce((t, s) => t + (secs(s.started_at, s.completed_at) ?? 0), 0);
    if (v.length) verifySteps[j.name] = total;
  }
  const checks = jobs.filter((j) => !/Publish|Ready for approval|Delete the draft/.test(j.name) && j.completed_at);
  const allChecks = checks.length ? Math.max(...checks.map((j) => secs(created, j.completed_at))) : null;
  const queues = jobs.map((j) => secs(j.created_at, j.started_at)).filter((x) => x != null);
  return {
    created,
    jobs: jobs.map(job),
    maxQueue: queues.length ? Math.max(...queues) : null,
    firstArtifact,
    verify: verifySteps,
    allChecks,
    builds: Object.fromEntries(Object.entries(BUILD_JOBS).map(([p, re]) => [p, byName(re)[0]]).filter(([, j]) => j).map(([p, j]) => [p, secs(j.started_at, j.completed_at)])),
  };
}

/** Each platform's result from toJSON(needs). */
export function platforms(needs) {
  const out = {};
  for (const [job, label] of [["android", "Android and Google TV"], ["mac", "macOS"], ["windows", "Windows"], ["self-test-android", "Android self-test"], ["verify-android", "Android emulator"], ["verify-release", "Release files"], ["verify-mac", "macOS install and start"], ["verify-windows", "Windows install and start"], ["mac-runner", "macOS runner"], ["sizes", "Size budgets"], ["draft", "Draft"]]) {
    if (needs?.[job]) out[label] = needs[job].result;
  }
  // A macOS job that never started was cancelled by GitHub for want of a runner, not by a fault.
  if (needs?.mac && needs.mac.result !== "success" && needs.mac.result !== "skipped" && needs.mac.outputs?.started !== "true") out.macOS = "no runner";
  return out;
}

/** The one action that remains. */
export function remaining({ mode, results, runUrl }) {
  const failed = Object.entries(results).filter(([, r]) => r === "failure" || r === "cancelled").map(([n]) => n);
  if (failed.length) return `Fix: ${failed.join(", ")} did not pass. Nothing is ready for approval.`;
  if (results.macOS === "no runner") return mode === "dev" ? `Re-run the macOS job when hosted Mac runners are free (no runner took it; nothing failed). The other platforms passed${runUrl ? ` (${runUrl})` : ""}.` : "Re-run the macOS job when hosted Mac runners are free: a release needs every platform.";
  if (mode === "release") return `Owner: approve the environment "production" for the Publish job${runUrl ? ` (${runUrl})` : ""}. Nothing else is needed; the files are verified.`;
  if (mode === "production") return "None: the production rehearsal passed; its draft is deleted and nothing was published.";
  return "Owner: accept this DEV build for release (the release tag on main, or its pull request, records the approval).";
}

export function summary(o) {
  const results = platforms(o.needs);
  const t = timings(o.jobs, o.created);
  const tries = attempts(o.evidence);
  const retried = tries.filter((a) => a.retried);
  const sums = o.sums && existsSync(o.sums) ? readFileSync(o.sums, "utf8").trim().split("\n").filter(Boolean).map((l) => { const [sha, ...name] = l.trim().split(/\s+/); return { sha, file: name.join(" ").replace(/^\*/, "") }; }) : [];
  const action = remaining({ mode: o.mode, results, runUrl: o.runUrl });
  const json = { mode: o.mode, app: o.app, version: o.version, sha: o.sha, pin: o.pin, results, files: sums, timings: t, retries: retried.map((a) => ({ label: a.label, class: a.class, evidence: a.evidence, firstAttemptSeconds: a.seconds })), attempts: tries.length, remaining: action };
  const md = [`## Ready for approval: ${o.app} ${o.version} (${o.mode === "release" ? "release" : o.mode === "production" ? "production rehearsal" : "DEV build"})`, ""];
  md.push(`- Candidate: \`${o.sha}\`${o.runUrl ? `, run ${o.runUrl}` : ""}`);
  md.push(`- ks-utility: ${o.pin || "unknown"}`);
  md.push(`- Results: ${Object.entries(results).map(([k, v]) => `${k} ${v}`).join(", ") || "none"}`);
  if (t) {
    md.push(`- Runner wait: longest ${fmt(t.maxQueue)}`);
    md.push(`- Builds: ${Object.entries(t.builds).map(([k, v]) => `${k} ${fmt(v)}`).join(", ") || "none"}`);
    md.push(`- First installable file after the run started: ${Object.entries(t.firstArtifact).map(([k, v]) => `${k} ${fmt(v)}`).join(", ") || "none"}`);
    md.push(`- Verification steps: ${Object.entries(t.verify).map(([k, v]) => `${k} ${fmt(v)}`).join(", ") || "none"}`);
    md.push(`- All checks done: ${fmt(t.allChecks)} after the run started`);
  } else md.push("- Timings: the jobs API did not answer; see the run's jobs.");
  md.push(`- Retries: ${retried.length ? retried.map((a) => `${a.label} (${a.class}: ${a.evidence || "see its attempt-1 log"}; first attempt ${fmt(a.seconds)})`).join("; ") : "none"} (${tries.length} build steps recorded)`);
  if (o.mode === "release") md.push("- Approval wait: measured by the Publish job when the owner approves.");
  if (sums.length) md.push("", "| File | SHA-256 |", "|---|---|", ...sums.map((s) => `| ${s.file} | \`${s.sha}\` |`));
  md.push("", `**Remaining action:** ${action}`, "");
  return { json, md: md.join("\n") };
}

function main(argv) {
  const o = {};
  for (let i = 0; i < argv.length; i += 2) o[argv[i].replace(/^--/, "").replace(/-(\w)/g, (_, c) => c.toUpperCase())] = argv[i + 1];
  if (!o.mode || !o.app || !o.sha) { console.error("usage: approval-summary.mjs --mode <m> --app <a> --version <v> --sha <sha> --pin <pin> --needs <f> [--jobs <f>] [--sums <f>] [--evidence <dir>] [--run-url <u>] [--out <f>]"); return 2; }
  const read = (f) => { try { return f && existsSync(f) ? JSON.parse(readFileSync(f, "utf8")) : null; } catch { return null; } };
  const { json, md } = summary({ ...o, needs: read(o.needs) ?? {}, jobs: read(o.jobs) });
  if (o.out) writeFileSync(o.out, `${JSON.stringify(json, null, 2)}\n`);
  console.log(md);
  if (process.env.GITHUB_STEP_SUMMARY) writeFileSync(process.env.GITHUB_STEP_SUMMARY, `${md}\n`, { flag: "a" });
  return 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main(process.argv.slice(2)));
