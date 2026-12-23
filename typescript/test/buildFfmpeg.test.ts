// Validates .github/workflows/build-ffmpeg.yml and specs/prebuilt-ffmpeg.md (ARC-011 / D79).
import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";

const workflowUrl = new URL("../../.github/workflows/build-ffmpeg.yml", import.meta.url);
const specUrl = new URL("../../specs/prebuilt-ffmpeg.md", import.meta.url);

const workflow = readFileSync(workflowUrl, "utf8");
const jobsBlock = workflow.slice(workflow.indexOf("\njobs:\n") + "\njobs:\n".length);
const jobEntries = jobsBlock
  .split(/\n(?=  [a-z0-9-]+:\n)/)
  .map((block) => {
    const trimmed = block.replace(/^\n+/, "");
    const name = trimmed.slice(2, trimmed.indexOf(":"));
    return [name, trimmed] as const;
  });
const jobs = new Map(jobEntries);

test("build-ffmpeg.yml triggers only on workflow_dispatch", () => {
  const onSection = workflow.slice(workflow.indexOf("\non:\n"), workflow.indexOf("\npermissions:\n"));
  assert.match(onSection, /^\s{2}workflow_dispatch:/m);
  assert.doesNotMatch(onSection, /^\s{2}(push|pull_request|pull_request_target|schedule|workflow_call|workflow_run):/m);
  assert.match(onSection, /\bpublish_tag:/);
  assert.match(onSection, /\btarget:/);
});

test("all jobs run on named GitHub-hosted runners with zero self-hosted or -latest labels", () => {
  const allowed = new Set(["ubuntu-24.04", "macos-15", "windows-2025"]);
  const runsOnMatches = [...workflow.matchAll(/^\s+runs-on:\s*(.+)$/gm)];
  assert.ok(runsOnMatches.length >= 6, `expected at least 6 jobs, found ${runsOnMatches.length}`);
  for (const [, runnerRaw] of runsOnMatches) {
    const runner = runnerRaw.trim().replace(/^['"]|['"]$/g, "");
    assert.ok(allowed.has(runner), `unexpected runner: ${runner}`);
    assert.doesNotMatch(runner, /self-hosted/i);
    assert.doesNotMatch(runner, /-latest$/i);
  }
  assert.doesNotMatch(workflow, /self-hosted/i);
});

test("every uses: action is pinned to a 40-char commit SHA", () => {
  const usesMatches = [...workflow.matchAll(/^\s*(?:-\s*)?uses:\s*([^\s#]+)/gm)];
  assert.ok(usesMatches.length >= 10, `expected action references, found ${usesMatches.length}`);
  for (const [, ref] of usesMatches) {
    assert.match(ref, /^[^@]+@[0-9a-f]{40}$/, `action is not commit-pinned: ${ref}`);
  }
});

test("workflow contains no --enable-gpl or --enable-nonfree flags", () => {
  assert.doesNotMatch(workflow, /--enable-gpl\b/i);
  assert.doesNotMatch(workflow, /--enable-nonfree\b/i);
  assert.match(workflow, /CONFIG_\$\{flag\} 0/);
});

test("workflow verifies source SHA-256, generates SHA256SUMS, and attests build provenance", () => {
  assert.match(workflow, /FFMPEG_SHA256:\s*"1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433"/);
  assert.match(workflow, /ZLIB_SHA256:\s*"d7a0654783a4da529d1bb793b7ad9c3318020af77667bcae35f95d0e42a792f3"/);
  assert.match(workflow, /sha256sum -c -/);
  assert.match(workflow, /shasum -a 256 -c -/);
  assert.match(workflow, /SHA256SUMS/);
  assert.match(workflow, /actions\/attest-build-provenance@[0-9a-f]{40}/);
  assert.match(workflow, /refusing to overwrite/i);
});

test("write permissions are scoped strictly to the publish job", () => {
  const header = workflow.slice(0, workflow.indexOf("\njobs:\n"));
  assert.doesNotMatch(header, /:\s*write\b/, "top-level permissions must be read-only");
  assert.ok(jobs.has("publish"), "publish job must exist");
  for (const [name, body] of jobs) {
    if (name === "publish") {
      assert.match(body, /contents:\s*write/);
      assert.match(body, /id-token:\s*write/);
      assert.match(body, /attestations:\s*write/);
    } else {
      assert.doesNotMatch(body, /:\s*write\b/, `job ${name} must not declare write permissions`);
    }
  }
});

test("specs/prebuilt-ffmpeg.md exists and documents SHA256SUMS and attestation", () => {
  assert.ok(existsSync(specUrl), "specs/prebuilt-ffmpeg.md must exist");
  const spec = readFileSync(specUrl, "utf8");
  assert.match(spec, /SHA256SUMS/);
  assert.match(spec, /attest/i);
  assert.match(spec, /LGPL/i);
});
