import assert from "node:assert/strict";
import { test } from "node:test";
import { evaluateDroppedRetry, formatGiveUpMessage, inferRunnerLabel, isDroppedBeforeStart } from "../tools/retry-dropped-jobs.mjs";

const droppedMac = {
  id: 1,
  name: "package-mac",
  conclusion: "cancelled",
  labels: ["macos-15"],
  steps: [],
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

test("isDroppedBeforeStart matches only cancelled jobs with zero started/completed steps", () => {
  assert.equal(isDroppedBeforeStart(droppedMac), true);
  assert.equal(isDroppedBeforeStart({ ...droppedMac, steps: [{ name: "Set up job", started_at: null, completed_at: null }] }), true);
  assert.equal(isDroppedBeforeStart(failedBuild), false);
  assert.equal(isDroppedBeforeStart(cancelledAfterStart), false);
  assert.equal(isDroppedBeforeStart({ ...droppedMac, conclusion: "success" }), false);
});

const capacityAnnotations = () => [{ message: "The job was not acquired by Runner of type hosted even after multiple attempts." }];

test("reruns capacity-dropped job on attempts 1 and 2, never on attempt 3+", () => {
  const reruns: number[] = [];
  const r1 = evaluateDroppedRetry({
    run: { id: 99, run_attempt: 1, html_url: "https://example.invalid/run/99" },
    jobs: [droppedMac],
    app: "Karya Code",
    version: "1.4.0",
    getAnnotations: capacityAnnotations,
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(r1.action, "rerun");
  assert.deepEqual(reruns, [99]);

  const r2 = evaluateDroppedRetry({
    run: { id: 99, run_attempt: 2, html_url: "https://example.invalid/run/99" },
    jobs: [droppedMac],
    app: "Karya Code",
    version: "1.4.0",
    getAnnotations: capacityAnnotations,
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(r2.action, "rerun");
  assert.deepEqual(reruns, [99, 99]);

  const r3 = evaluateDroppedRetry({
    run: { id: 99, run_attempt: 3, html_url: "https://example.invalid/run/99" },
    jobs: [droppedMac],
    app: "Karya Code",
    version: "1.4.0",
    getAnnotations: capacityAnnotations,
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(r3.action, "give-up");
  assert.equal(r3.message, "GitHub has no free Mac, Karya Code 1.4.0 waits (https://example.invalid/run/99)");
  assert.deepEqual(reruns, [99, 99]);
});

test("does NOT rerun manual cancel with zero steps and no capacity annotation", () => {
  const reruns: number[] = [];
  const res = evaluateDroppedRetry({
    run: { id: 77, run_attempt: 1 },
    jobs: [droppedMac],
    app: "Karya Code",
    version: "1.4.0",
    getAnnotations: () => [],
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(res.action, "none");
  assert.deepEqual(reruns, []);
});

test("never reruns when a job failed or was cancelled after starting a step", () => {
  const reruns: number[] = [];
  const withFailure = evaluateDroppedRetry({
    run: { id: 42, run_attempt: 1 },
    jobs: [droppedMac, failedBuild],
    app: "Karya Code",
    version: "1.4.0",
    getAnnotations: capacityAnnotations,
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(withFailure.action, "none");
  assert.deepEqual(reruns, []);

  const afterStart = evaluateDroppedRetry({
    run: { id: 42, run_attempt: 1 },
    jobs: [cancelledAfterStart],
    app: "Karya Code",
    version: "1.4.0",
    getAnnotations: capacityAnnotations,
    rerun: (id: number) => { reruns.push(id); },
  });
  assert.equal(afterStart.action, "none");
  assert.deepEqual(reruns, []);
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
