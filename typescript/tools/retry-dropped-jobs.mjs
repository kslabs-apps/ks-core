#!/usr/bin/env node
// Shared release safety tool (Spec 12 §3b & §3f): inspects a failed workflow run and reruns ONLY
// when GitHub cancelled job(s) before step 1 due to hosted runner capacity on a release tag.
//
// Guardrails:
// - Belongs to a release tag (`v*`, or `<platform>-v*`). Never reruns branch/PR runs.
// - Every non-success job must be either `skipped`, or `cancelled` with 0 started/completed steps
//   AND the exact capacity annotation below.
// - Never reruns real failures, timed-out jobs, or jobs cancelled after starting a step.
// - Retries at most 6 times (`run_attempt < 7` -> max 7 total attempts).
// - After 6 retries, emits: "GitHub has no free <runner>, <app> <version> waits" with the run URL.

import { execFileSync } from "node:child_process";
import { realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

export const MAX_RETRIES = 6;

export const CAPACITY_ANNOTATION = "The job was not acquired by Runner of type hosted even after multiple attempts";

export const RELEASE_TAG_RE = /^(?:(?:android|google-tv|mac|windows|chrome)-)?v\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.-]+)?$/;

export function isReleaseTag(headBranch) {
  return typeof headBranch === "string" && RELEASE_TAG_RE.test(headBranch.trim());
}

export function isDroppedBeforeStart(job) {
  if (!job || job.conclusion !== "cancelled") return false;
  const steps = Array.isArray(job.steps) ? job.steps : [];
  return steps.every((s) => !s?.started_at && !s?.completed_at);
}

export function hasCapacityAnnotation(annotations) {
  return (Array.isArray(annotations) ? annotations : []).some(
    (a) => typeof a?.message === "string" && a.message.includes(CAPACITY_ANNOTATION),
  );
}

export function findDroppedJobs(jobs, getAnnotations = () => []) {
  return (Array.isArray(jobs) ? jobs : []).filter(
    (job) => isDroppedBeforeStart(job) && hasCapacityAnnotation(getAnnotations(job.id)),
  );
}

export function inferRunnerLabel(job) {
  const labels = Array.isArray(job?.labels) ? job.labels.join(" ").toLowerCase() : "";
  const name = String(job?.name || "").toLowerCase();
  const hay = `${labels} ${name}`;
  if (hay.includes("mac")) return "Mac";
  if (hay.includes("win")) return "Windows";
  if (hay.includes("ubuntu") || hay.includes("linux")) return "Linux";
  return "runner";
}

export function formatGiveUpMessage({ app, version, runnerLabel = "Mac", runUrl = "" }) {
  const base = `GitHub has no free ${runnerLabel}, ${app} ${version} waits`;
  return runUrl ? `${base} (${runUrl})` : base;
}

/**
 * Pure evaluator for unit testing and CLI execution.
 * Returns `{ action: "none" | "rerun" | "give-up", dropped: [...], message }`.
 */
export function evaluateDroppedRetry({ run, jobs, app, version, dryRun = false, getAnnotations = () => [], rerun = () => {} }) {
  if (run?.head_branch !== undefined && !isReleaseTag(run.head_branch)) {
    return { action: "none", dropped: [], message: `Refusing auto-retry: run ref "${run.head_branch}" is not a release tag.` };
  }
  const allJobs = Array.isArray(jobs) ? jobs : [];
  const dropped = findDroppedJobs(allJobs, getAnnotations);
  if (!dropped.length) {
    return { action: "none", dropped: [], message: "No capacity-dropped jobs before step 1." };
  }
  const droppedIds = new Set(dropped.map((j) => j.id));
  const hasBadJob = allJobs.some((j) => {
    const c = j?.conclusion;
    if (c === "success" || c === "skipped" || c === "neutral") return false;
    return !(c === "cancelled" && droppedIds.has(j.id));
  });
  if (hasBadJob) {
    return { action: "none", dropped, message: "Refusing auto-retry: another job failed or did not stop due to runner capacity." };
  }
  const attempt = Number(run?.run_attempt ?? 1);
  const runUrl = run?.html_url || "";
  if (attempt > MAX_RETRIES) {
    const runnerLabel = inferRunnerLabel(dropped[0]);
    return { action: "give-up", dropped, message: formatGiveUpMessage({ app, version, runnerLabel, runUrl }) };
  }
  const names = dropped.map((j) => j.name).join(", ");
  if (!dryRun) rerun(run.id);
  return {
    action: "rerun",
    dropped,
    message: `${dryRun ? "[dry-run] Would rerun" : "Rerunning"} dropped job(s) [${names}] (attempt ${attempt} -> ${attempt + 1}).`,
  };
}

function parseArgs(argv) {
  const o = { dryRun: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--repo") o.repo = argv[++i];
    else if (a === "--run-id") o.runId = argv[++i];
    else if (a === "--app") o.app = argv[++i];
    else if (a === "--version") o.version = argv[++i];
    else if (a === "--dry-run") o.dryRun = true;
    else throw new Error(`Unknown argument: ${a}`);
  }
  if (!o.repo || !o.runId || !o.app || !o.version) {
    throw new Error("Usage: retry-dropped-jobs.mjs --repo <owner/repo> --run-id <id> --app <name> --version <ver> [--dry-run]");
  }
  return o;
}

function main() {
  const opts = parseArgs(process.argv.slice(2));
  const run = JSON.parse(execFileSync("gh", ["api", `repos/${opts.repo}/actions/runs/${opts.runId}`], { encoding: "utf8" }));
  const jobsResp = JSON.parse(execFileSync("gh", ["api", `repos/${opts.repo}/actions/runs/${opts.runId}/jobs?per_page=100`], { encoding: "utf8" }));
  const res = evaluateDroppedRetry({
    run,
    jobs: jobsResp.jobs ?? [],
    app: opts.app,
    version: opts.version,
    dryRun: opts.dryRun,
    getAnnotations: (jobId) => {
      try {
        return JSON.parse(execFileSync("gh", ["api", `repos/${opts.repo}/check-runs/${jobId}/annotations`], { encoding: "utf8" }));
      } catch {
        return [];
      }
    },
    rerun: (id) => execFileSync("gh", ["run", "rerun", String(id), "--failed", "-R", opts.repo], { stdio: "inherit" }),
  });
  console.log(res.message);
  if (res.action === "give-up") {
    console.log(`::warning::${res.message}`);
    return 1;
  }
  return 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) {
  try {
    process.exit(main());
  } catch (e) {
    console.error(`retry-dropped-jobs: ${e.message}`);
    process.exit(1);
  }
}
