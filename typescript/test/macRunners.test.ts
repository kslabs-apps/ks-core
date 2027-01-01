// A release must not compete with its own tests for macOS runners (specs/release-workflow.md,
// "macOS runners").
import { test } from "node:test";
import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";

const read = (name: string) => readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
/** The jobs of a workflow: name and text. */
function jobs(name: string): Map<string, string> {
  const text = read(name);
  const parts = text.slice(text.indexOf("\njobs:\n")).split(/\n  (?=[\w-]+:\n)/).slice(1);
  return new Map(parts.map((p) => [p.slice(0, p.indexOf(":")), p]));
}

test("this repository's checks run for pull requests and main only, and a newer push cancels the older run", () => {
  for (const [name, group] of [
    ["ci.yml", "ci"],
    ["playback-engine.yml", "playback-engine"],
    ["playback-ui.yml", "playback-ui"],
    ["archive-engine.yml", "archive-engine"],
    ["file-engine.yml", "file-engine"],
    ["media-core.yml", "media-core"],
  ]) {
    const text = read(name);
    const on = text.slice(text.indexOf("\non:\n") + 1, text.indexOf("\npermissions:"));
    assert.match(on, /  push:\n    branches: \[main\]\n/, name);
    assert.match(on, /\n  pull_request:\n/, name);
    assert.doesNotMatch(on, /tags/, `${name}: no run for a tag`);
    assert.doesNotMatch(text, /refs\/heads\/dev\b/, name);
    if (name === "archive-engine.yml" || name === "file-engine.yml") {
      // Per job (KU-069): a newer push cancels the Linux, Windows and Android jobs, never a Mac job.
      assert.doesNotMatch(text, /^concurrency:/m, name);
      for (const [job, body] of jobs(name)) {
        if (job === "macos-runner" || job === "passed") continue;
        const cancel = job === "macos" ? "false" : "true";
        assert.ok(body.includes(`concurrency:\n      group: ${group}-\${{ github.ref }}-${job}\n      cancel-in-progress: ${cancel}\n`), `${name} ${job}`);
      }
    } else {
      // A workflow with a Mac job: a run by hand has its own group, so no push cancels it.
      const manual = name === "ci.yml" || name === "playback-engine.yml" ? "${{ github.event_name == 'workflow_dispatch' && '-manual' || '' }}" : "";
      assert.ok(text.includes(`concurrency:\n  group: ${group}-\${{ github.ref }}${manual}\n  cancel-in-progress: true\n`), name);
    }
  }
});

/** Every job that can ask for a macOS runner, as [workflow, job, text]. */
function macJobs(): [string, string, string][] {
  return readdirSync(new URL("../../.github/workflows/", import.meta.url))
    .filter((f) => f.endsWith(".yml"))
    .flatMap((f) => [...jobs(f)].map(([job, text]): [string, string, string] => [f, job, text.replace(/^\s*#.*$/gm, "")]))
    .filter(([, , text]) => /macos-\d/.test(text));
}

// issue: KU-069
test("no push and no pull request waits for a hosted Mac: this repository's Mac jobs run by hand only (D62)", () => {
  const own = macJobs().filter(([f]) => !/on:\n  workflow_call:/.test(read(f)));
  assert.deepEqual(own.map(([f, job]) => `${f} ${job}`).sort(), ["archive-engine.yml macos", "build-ffmpeg.yml garuda-macos-arm64", "build-ffmpeg.yml griha-macos-arm64", "ci.yml rust", "file-engine.yml macos", "playback-engine.yml macos"]);
  for (const [f, job, text] of own) {
    assert.match(read(f), /\n  workflow_dispatch:\n/, f);
    if (f === "build-ffmpeg.yml") assert.match(text, /\n    if: github\.event_name == 'workflow_dispatch' && /, `${f} ${job}`);
    else if (f !== "ci.yml") assert.match(text, /\n    if: github\.event_name == 'workflow_dispatch'\n/, `${f} ${job}`);
    else {
      const [, hand, routine] = /os: \$\{\{ fromJSON\(github\.event_name == 'workflow_dispatch' && '([^']*)' \|\| '([^']*)'\) \}\}/.exec(text)!;
      assert.deepEqual(JSON.parse(hand), ["ubuntu-24.04", "windows-2025", "macos-15"]);
      assert.deepEqual(JSON.parse(routine), ["ubuntu-24.04", "windows-2025"]);
    }
  }
  // Nothing but the "no runner came" report waits for a Mac job, and a skipped one does not start it.
  for (const f of ["archive-engine.yml", "file-engine.yml", "playback-engine.yml"])
    for (const [job, text] of jobs(f)) if (/needs: .*macos/.test(text)) assert.equal(job, "macos-runner", f);
});

test("a Kotlin release uses one Mac job, which builds the dmg and then verifies it", () => {
  const all = jobs("kotlin-app-release.yml");
  assert.deepEqual([...all].filter(([, t]) => /runs-on: .*(macos-|mac-runner)/.test(t)).map(([n]) => n), ["mac"]);
  const mac = all.get("mac")!;
  const steps = mac.split("\n      - ");
  const at = (re: RegExp) => steps.findIndex((s) => re.test(s));
  const order = [/name: Build the dmg/, /actions\/upload-artifact/, /verify previous /, /verify identity /, /verify start /, /name: Tests after the upload/].map(at);
  assert.deepEqual(order, [...order].sort((a, b) => a - b));
  assert.ok(order[0] > 0);
  assert.match(steps[order[2]], /if: needs\.version\.outputs\.prod == 'true'/);
  assert.doesNotMatch(steps[order[4]], /GH_TOKEN|github\.token|secrets\./, "the app starts without a token or a secret");
  for (const s of steps.slice(order[2], order[4] + 1)) assert.match(s, /KS_MODE: \$\{\{ needs\.version\.outputs\.prod != 'true' && '--report' \|\| '' \}\}/);
  assert.doesNotMatch(mac, /: write\b|continue-on-error/);
  assert.match(all.get("draft")!, /needs\.mac\.result == 'success'/, "a failed check drafts nothing");
  const temurin25At = at(/id: temurin25[\s\S]*actions\/setup-java@[0-9a-f]{40}[\s\S]*distribution: temurin[\s\S]*java-version: "25"[\s\S]*architecture: arm64/);
  const exportAt = at(/KS_TEMURIN_25_HOME=/);
  const java17At = at(/actions\/setup-java@[0-9a-f]{40}[\s\S]*distribution: temurin[\s\S]*java-version: "17"/);
  assert.ok(temurin25At > 0 && temurin25At < exportAt && exportAt < java17At && java17At < order[0], "mac job sets up Temurin 25 (arm64), exports KS_TEMURIN_25_HOME, then sets Java 17 before Build the dmg");
});

test("a Kotlin release uses one Windows job, which builds the msi and then verifies it", () => {
  const all = jobs("kotlin-app-release.yml");
  assert.deepEqual([...all].filter(([, t]) => /runs-on: .*windows-/.test(t)).map(([n]) => n), ["windows"]);
  const win = all.get("windows")!;
  const steps = win.split("\n      - ");
  const at = (re: RegExp) => steps.findIndex((s) => re.test(s));
  const order = [/name: Build the msi/, /actions\/upload-artifact/, /verify previous /, /verify identity /, /verify start /, /name: Tests after the upload/].map(at);
  assert.deepEqual(order, [...order].sort((a, b) => a - b));
  assert.ok(order[0] > 0);
  assert.match(steps[order[2]], /if: needs\.version\.outputs\.prod == 'true'/);
  assert.doesNotMatch(steps[order[4]], /GH_TOKEN|github\.token|secrets\./, "the app starts without a token or a secret");
  for (const s of steps.slice(order[2], order[4] + 1)) assert.match(s, /KS_MODE: \$\{\{ needs\.version\.outputs\.prod != 'true' && '--report' \|\| '' \}\}/);
  assert.doesNotMatch(win, /: write\b|continue-on-error/);
  assert.match(all.get("draft")!, /needs\.windows\.result == 'success'/, "a failed check drafts nothing");
});

test("a Mac job that no runner takes is reported as a failure, not left as a cancelled job", () => {
  for (const [name, mac, reporter] of [
    ["kotlin-app-release.yml", "mac", "mac-runner"],
    ["tauri-app-release-publish.yml", "verify-mac", "mac-runner"],
    ["playback-engine.yml", "macos", "macos-runner"],
    ["archive-engine.yml", "macos", "macos-runner"],
    ["file-engine.yml", "macos", "macos-runner"],
  ]) {
    const all = jobs(name);
    assert.match(all.get(mac)!, /outputs:\n      started: \$\{\{ steps\.started\.outputs\.started \}\}/, name);
    assert.match(all.get(mac)!, /\n    steps:\n(?:      #.*\n)*      - name: The wait for a macOS runner\n        id: started\n/, `${name}: its first step`);
    const text = all.get(reporter)!;
    assert.match(text, new RegExp(`!cancelled\\(\\)[\\s\\S]*needs\\.${mac}\\.result != 'success' && needs\\.${mac}\\.result != 'skipped' &&\\s+needs\\.${mac}\\.outputs\\.started != 'true'`), name);
    assert.match(text, /runs-on: ubuntu-24\.04[\s\S]*permissions: \{\}[\s\S]*::error::[\s\S]*exit 1/, name);
  }
});

test("every Mac job of the shared release workflows takes the label `mac-runner`, macos-15 by default", () => {
  const shared = macJobs().filter(([f]) => f === "kotlin-app-release.yml" || f === "tauri-app-release-publish.yml").filter(([, , t]) => /runs-on: .*mac/.test(t));
  assert.deepEqual(shared.map(([f, job]) => `${f} ${job}`).sort(), ["kotlin-app-release.yml mac", "tauri-app-release-publish.yml verify-mac"]);
  for (const [f, , text] of shared) {
    assert.match(text, /\n    runs-on: \$\{\{ inputs\.mac-runner \|\| 'macos-15' \}\}\n/, f);
    assert.doesNotMatch(text, /KS_RELEASE_RUNNERS|self-hosted/i, f);
    assert.match(text, /github\.event_name != 'pull_request' && github\.event_name != 'pull_request_target'/, f);
    assert.match(read(f), /\n      mac-runner:\n        description: .*\n        type: string\n        default: "macos-15"\n/, f);
  }
  for (const [f, winJob] of [["kotlin-app-release.yml", "windows"], ["tauri-app-release-publish.yml", "verify-windows"]]) {
    const winText = jobs(f).get(winJob)!;
    assert.match(winText, /\n    runs-on: \$\{\{ inputs\.windows-runner \|\| 'windows-2025' \}\}\n/, f);
    assert.doesNotMatch(winText, /KS_RELEASE_RUNNERS|self-hosted/i, f);
    assert.match(winText, /github\.event_name != 'pull_request' && github\.event_name != 'pull_request_target'/, f);
    assert.match(read(f), /\n      windows-runner:\n        description: .*\n        type: string\n        default: "windows-2025"\n/, f);
  }
});

test("file-engine reuses archive-engine's warm UnRAR native cache key on all OS jobs", () => {
  const archive = read("archive-engine.yml");
  const file = read("file-engine.yml");
  const expectedKey = "archive-engine-unrar-${{ runner.os }}-${{ runner.arch }}-${{ hashFiles('kotlin/archive-engine/native/**', 'kotlin/archive-engine/build.gradle.kts') }}";
  assert.equal(archive.split(expectedKey).length - 1, 3);
  // Linux, Android (file-engine-android builds file-engine and so archive-engine), macOS, Windows.
  assert.equal(file.split(expectedKey).length - 1, 4);
  assert.doesNotMatch(file, /file-engine-unrar-/);
});
