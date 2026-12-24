import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import {
  CAPACITY_ANNOTATION,
  evaluateDroppedRetry,
  formatGiveUpMessage,
  inferRunnerLabel,
  isDroppedBeforeStart,
  isReleaseTag,
  MAX_RETRIES,
} from "../tools/retry-dropped-jobs.mjs";

const droppedMac = {
  id: 1,
  name: "package-mac",
  conclusion: "cancelled",
  labels: ["macos-15"],
  steps: [],
};

const skippedPublish = {
  id: 10,
  name: "publish",
  conclusion: "skipped",
  labels: ["ubuntu-24.04"],
  steps: [],
};

const passedWin = {
  id: 11,
  name: "package-windows",
  conclusion: "success",
  labels: ["windows-2025"],
  steps: [{ name: "Build", started_at: "2026-12-24T10:00:00Z", completed_at: "2026-12-24T10:05:00Z" }],
};

const failedBuild = {
  id: 2,
  name: "test-mac",
  conclusion: "failure",
  labels: ["macos-15"],
  steps: [{ name: "Build", started_at: "2026-12-24T10:00:00Z", completed_at: "2026-12-24T10:01:00Z" }],
};

const cancelledAfterStart = {
  id: 3,
  name: "package-mac",
  conclusion: "cancelled",
  labels: ["macos-15"],
  steps: [{ name: "Checkout", started_at: "2026-12-24T10:00:00Z", completed_at: "2026-12-24T10:00:05Z" }],
};

const capacityAnnotations = () => [{ message: `${CAPACITY_ANNOTATION}.` }];

test("MAX_RETRIES is 6 (Spec 12 §3f: run_attempt < 7)", () => {
  assert.equal(MAX_RETRIES, 6);
});

test("isReleaseTag accepts release tags and rejects branches", () => {
  assert.equal(isReleaseTag("v1.5.0"), true);
  assert.equal(isReleaseTag("mac-v1.5.0"), true);
  assert.equal(isReleaseTag("android-v2.0.1"), true);
  assert.equal(isReleaseTag("main"), false);
  assert.equal(isReleaseTag("feat/something"), false);
  assert.equal(isReleaseTag(""), false);
});

test("isDroppedBeforeStart matches only cancelled jobs with zero started/completed steps", () => {
  assert.equal(isDroppedBeforeStart(droppedMac), true);
  assert.equal(isDroppedBeforeStart({ ...droppedMac, steps: [{ name: "Set up job", started_at: null, completed_at: null }] }), true);
  assert.equal(isDroppedBeforeStart(failedBuild), false);
  assert.equal(isDroppedBeforeStart(cancelledAfterStart), false);
  assert.equal(isDroppedBeforeStart({ ...droppedMac, conclusion: "success" }), false);
});

test("reruns capacity-dropped v* tag runs across attempts 1..6 (with skipped downstream jobs), stops at attempt 7", () => {
  const reruns: number[] = [];
  for (let attempt = 1; attempt <= 6; attempt++) {
    const res = evaluateDroppedRetry({
      run: { id: 99, run_attempt: attempt, head_branch: "v1.5.0", html_url: "https://example.invalid/run/99" },
      jobs: [passedWin, droppedMac, skippedPublish],
      app: "Karya Code",
      version: "v1.5.0",
      getAnnotations: capacityAnnotations,
      rerun: (id: number) => { reruns.push(id); },
    });
    assert.equal(res.action, "rerun", `attempt ${attempt}`);
  }
  assert.equal(reruns.length, 6);

  const r7 = evaluateDroppedRetry({
    run: { id: 99, run_attempt: 7, head_branch: "v1.5.0", html_url: "https://example.invalid/run/99" },
    jobs: [passedWin, droppedMac, skippedPublish],
    app: "Karya Code",
    version: "v1.5.0",
    getAnnotations: capacityAnnotations,
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(r7.action, "give-up");
  assert.equal(r7.message, "GitHub has no free Mac, Karya Code v1.5.0 waits (https://example.invalid/run/99)");
  assert.equal(reruns.length, 6);
});

test("does NOT rerun non-tag branch runs, manual cancel, or shorter partial annotation", () => {
  const reruns: number[] = [];
  const branchRun = evaluateDroppedRetry({
    run: { id: 55, run_attempt: 1, head_branch: "main" },
    jobs: [droppedMac],
    app: "Karya Code",
    version: "main",
    getAnnotations: capacityAnnotations,
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(branchRun.action, "none");

  const manual = evaluateDroppedRetry({
    run: { id: 77, run_attempt: 1, head_branch: "v1.5.0" },
    jobs: [droppedMac],
    app: "Karya Code",
    version: "v1.5.0",
    getAnnotations: () => [],
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(manual.action, "none");

  const shortMsg = evaluateDroppedRetry({
    run: { id: 78, run_attempt: 1, head_branch: "v1.5.0" },
    jobs: [droppedMac],
    app: "Karya Code",
    version: "v1.5.0",
    getAnnotations: () => [{ message: "not acquired by Runner" }],
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(shortMsg.action, "none");
  assert.deepEqual(reruns, []);
});

test("never reruns when a job failed, timed out, or was cancelled after starting a step", () => {
  const reruns: number[] = [];
  for (const bad of [failedBuild, { ...failedBuild, conclusion: "timed_out" }, cancelledAfterStart]) {
    const res = evaluateDroppedRetry({
      run: { id: 42, run_attempt: 1, head_branch: "v1.5.0" },
      jobs: [droppedMac, bad],
      app: "Karya Code",
      version: "v1.5.0",
      getAnnotations: capacityAnnotations,
      rerun: (id: number) => { reruns.push(id); },
    });
    assert.equal(res.action, "none");
  }
  assert.deepEqual(reruns, []);
});

test("retry-dropped.yml and caller template enforce Spec 12 §3f permissions, no secrets, and no app checkout", () => {
  const shared = readFileSync(new URL("../../.github/workflows/retry-dropped.yml", import.meta.url), "utf8");
  assert.match(shared, /permissions:\s*\n\s*actions:\s*write\n\s*checks:\s*read\n\s*contents:\s*read/);
  assert.doesNotMatch(shared, /secrets\./);
  assert.match(shared, /repository:\s*kslabs-apps\/ks-core/);

  const caller = readFileSync(new URL("../../shared/retry-dropped-caller.yml", import.meta.url), "utf8");
  assert.match(caller, /workflow_run:/);
  assert.match(caller, /workflows:\s*\["Release"\]/);
  assert.match(caller, /github\.event\.workflow_run\.conclusion != 'success'/);
  assert.match(caller, /permissions:\s*\n\s*actions:\s*write\n\s*checks:\s*read\n\s*contents:\s*read/);
  assert.doesNotMatch(caller, /secrets\./);
  assert.match(caller, /kslabs-apps\/ks-core\/\.github\/workflows\/retry-dropped\.yml@release/);
});

test("inferRunnerLabel and formatGiveUpMessage generalize cleanly for non-Mac runners", () => {
  assert.equal(inferRunnerLabel({ labels: ["macos-15"], name: "package-mac" }), "Mac");
  assert.equal(inferRunnerLabel({ labels: ["windows-2025"], name: "package-windows" }), "Windows");
  assert.equal(inferRunnerLabel({ labels: ["ubuntu-24.04"], name: "linux" }), "Linux");
  assert.equal(
    formatGiveUpMessage({ app: "Griha Hub", version: "1.14.0", runnerLabel: "Windows", runUrl: "https://example.invalid/1" }),
    "GitHub has no free Windows, Griha Hub 1.14.0 waits (https://example.invalid/1)",
  );
});
