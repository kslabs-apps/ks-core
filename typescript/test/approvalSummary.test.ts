// The ready-for-approval summary (AST-030; typescript/tools/approval-summary.mjs).
import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
// @ts-ignore: a plain .mjs tool
import { platforms, remaining, summary, timings } from "../tools/approval-summary.mjs";

const t0 = Date.parse("2026-12-14T15:00:00Z");
const at = (s: number) => new Date(t0 + s * 1000).toISOString();
const step = (name: string, a: number, b: number) => ({ name, started_at: at(a), completed_at: at(b), conclusion: "success" });
const jobs = {
  jobs: [
    { name: "release / Version", created_at: at(0), started_at: at(5), completed_at: at(16), conclusion: "success", steps: [] },
    { name: "release / Android and Google TV", created_at: at(16), started_at: at(35), completed_at: at(300), conclusion: "success", steps: [step("Build release APK", 60, 230), step("Run actions/upload-artifact@x", 240, 250)] },
    { name: "release / Windows", created_at: at(16), started_at: at(34), completed_at: at(420), conclusion: "success", steps: [step("Run actions/upload-artifact@x", 300, 320), step("Install and start", 320, 350)] },
    { name: "release / Verify Android (emulator)", created_at: at(300), started_at: at(305), completed_at: at(450), conclusion: "success", steps: [step("Install and start on an emulator", 320, 440)] },
    { name: "release / Publish", created_at: at(460), started_at: null, completed_at: null, conclusion: null, steps: [] },
  ],
};

test("timings: runner wait, builds, first artifact per platform, verification, all checks", () => {
  const t = timings(jobs);
  assert.equal(t.maxQueue, 19);
  assert.deepEqual(t.builds, { android: 265, windows: 386 });
  assert.deepEqual(t.firstArtifact, { android: 250, windows: 320 });
  assert.equal(t.verify["release / Verify Android (emulator)"], 120);
  assert.equal(t.allChecks, 450, "Publish is not a check");
  assert.equal(timings({ jobs: [] }), null);
  assert.equal(timings({ jobs: [{ name: "release / Windows", createdAt: at(0), startedAt: at(10), completedAt: at(70), steps: [] }] }).builds.windows, 60, "gh's camelCase too");
});

test("one remaining action: fix what failed, else the approval the mode needs", () => {
  assert.match(remaining({ mode: "release", results: { Windows: "failure", macOS: "success" } }), /^Fix: Windows/);
  assert.match(remaining({ mode: "release", results: { Windows: "success" }, runUrl: "u" }), /approve the environment "production" for the Publish job \(u\)/);
  assert.match(remaining({ mode: "production", results: {} }), /^None/);
  assert.match(remaining({ mode: "dev", results: { Windows: "success" } }), /accept this DEV build/);
  assert.match(remaining({ mode: "dev", results: { "Android emulator": "cancelled" } }), /^Fix/);
});

test("the page: candidate, pin, results, SHA256SUMS, retries with their cause", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-ready-"));
  mkdirSync(join(dir, "ev/android"), { recursive: true });
  writeFileSync(join(dir, "ev/android/attempts.jsonl"), [
    JSON.stringify({ label: "android-build", attempt: 1, result: "fail", class: "dependency-resolution", retried: true, evidence: "Read timed out", seconds: 62 }),
    JSON.stringify({ label: "android-build", attempt: 2, result: "pass", seconds: 170 }),
  ].join("\n"));
  writeFileSync(join(dir, "SHA256SUMS"), `${"a".repeat(64)}  ks-app-v1.2.0.apk\n${"b".repeat(64)}  ks-app-v1.2.0-windows-x64.msi\n`);
  const { json, md } = summary({ mode: "release", app: "ks-app", version: "1.2.0", sha: "c".repeat(40), pin: "v0.31.0 (abc1234)", needs: { android: { result: "success" }, windows: { result: "success" }, "verify-android": { result: "success" } }, jobs, sums: join(dir, "SHA256SUMS"), evidence: join(dir, "ev"), runUrl: "https://x/run/1" });
  assert.equal(json.files.length, 2);
  assert.equal(json.retries.length, 1);
  assert.match(md, /ks-utility: v0\.31\.0 \(abc1234\)/);
  assert.match(md, /android-build \(dependency-resolution: Read timed out; first attempt 1 min 2 s\)/);
  assert.match(md, /\| ks-app-v1\.2\.0\.apk \| `a{64}` \|/);
  assert.match(md, /\*\*Remaining action:\*\* Owner: approve/);
  const noApi = summary({ mode: "dev", app: "ks-app", version: "1.2.0", sha: "c", pin: "", needs: {}, jobs: null });
  assert.match(noApi.md, /jobs API did not answer/);
  assert.match(noApi.md, /Retries: none \(0 build steps recorded\)/);
});

test("a Tauri app's own build jobs and the Tauri verify jobs are found too", () => {
  const t0 = "2026-12-14T14:55:13Z";
  const jobs = { jobs: [
    { name: "windows", created_at: t0, started_at: "2026-12-14T14:55:54Z", completed_at: "2026-12-14T15:07:56Z", conclusion: "success", steps: [{ name: "Run actions/upload-artifact@cf43", conclusion: "success", started_at: "2026-12-14T15:07:00Z", completed_at: "2026-12-14T15:07:03Z" }] },
    { name: "publish / Verify Windows", created_at: "2026-12-14T15:08:18Z", started_at: "2026-12-14T15:08:21Z", completed_at: "2026-12-14T15:09:21Z", conclusion: "success", steps: [{ name: "Install and start", started_at: "2026-12-14T15:08:40Z", completed_at: "2026-12-14T15:09:10Z" }] },
  ] };
  const t = timings(jobs, t0)!;
  assert.equal(t.builds.windows, 722);
  assert.equal(t.firstArtifact.windows, 710);
  assert.equal(t.verify["publish / Verify Windows"], 30);
  assert.deepEqual(platforms({ "verify-windows": { result: "success" }, "mac-runner": { result: "skipped" } }), { "Windows install and start": "success", "macOS runner": "skipped" });
});

test("a failed build's evidence upload is not its first installable file", () => {
  const t0 = "2026-12-14T17:40:53Z";
  const steps = [
    { name: "Build release APK", conclusion: "failure", started_at: "2026-12-14T17:42:04Z", completed_at: "2026-12-14T17:42:45Z" },
    { name: "Run actions/upload-artifact@cf43", conclusion: "skipped", started_at: "2026-12-14T17:42:45Z", completed_at: "2026-12-14T17:42:45Z" },
    { name: "Run actions/upload-artifact@cf43", conclusion: "success", started_at: "2026-12-14T17:42:45Z", completed_at: "2026-12-14T17:42:47Z" },
  ];
  const t = timings({ jobs: [{ name: "release / Android and Google TV", created_at: t0, started_at: "2026-12-14T17:41:37Z", completed_at: "2026-12-14T17:42:50Z", conclusion: "failure", steps }] }, t0)!;
  assert.equal(t.firstArtifact.android, undefined);
});

test("a macOS job no runner took is 'no runner', not a failure: a DEV build's other platforms stand", () => {
  const needs = { mac: { result: "cancelled", outputs: {} }, windows: { result: "success" }, android: { result: "success" }, "mac-runner": { result: "success" } };
  const r = platforms(needs);
  assert.equal(r.macOS, "no runner");
  assert.match(remaining({ mode: "dev", results: r }), /^Re-run the macOS job when hosted Mac runners are free \(no runner took it; nothing failed\)/);
  assert.match(remaining({ mode: "release", results: r }), /a release needs every platform/);
  assert.equal(platforms({ mac: { result: "failure", outputs: { started: "true" } } }).macOS, "failure", "a Mac that ran and failed is a failure");
});
