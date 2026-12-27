// The rule for the job "ci-pass" (typescript/tools/suite-check.mjs, specs/suite-check.md). The
// files in fixtures/ci are the apps' own ci.yml, as they were on main on 2026-12-26.
import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { ciPassProblems, ciProblems } from "../tools/suite-check.mjs";

const folder = new URL("fixtures/ci/", import.meta.url);
const real = (app: string) => readFileSync(new URL(`${app}.yml`, folder), "utf8");
const check = (text: string) => ciPassProblems("ci.yml", text);

test("every app's real ci.yml is accepted, also with a Mac job that may be skipped", () => {
  const apps = readdirSync(folder);
  assert.equal(apps.length, 10);
  for (const file of apps) assert.deepEqual(check(readFileSync(new URL(file, folder), "utf8")), [], file);
  assert.match(real("jaiplayer") + real("griha-hub"), /macos:/);
});

test("each real file is refused once a job is not waited for, not looked at, or ci-pass may be skipped", () => {
  for (const file of readdirSync(folder)) {
    const text = readFileSync(new URL(file, folder), "utf8");
    assert.match(check(text.replace(/^    if: always\(\)$/m, "    if: success()")).join(), /needs "if: always\(\)"/, file);
    assert.match(check(text.replace(/^jobs:$/m, "jobs:\n  forgotten:\n    runs-on: ubuntu-24.04\n    steps: []\n")).join(), /does not need forgotten/, file);
    assert.match(check(text.replaceAll(/needs\.([\w-]+)\.result/g, "needs.$1.outputs")).join(), /does not look at the result of/, file);
    assert.match(check(text.replace(/^  ci-pass:$/m, "  all:")).join(), /no job "ci-pass"/, file);
  }
});

const small = (job: string, on = "on: pull_request") => `name: CI\n${on}\njobs:\n  a:\n    runs-on: x\n    steps: []\n  b:\n    runs-on: x\n    steps: []\n  ci-pass:\n${job}`;
const good = "    if: ${{ always() }}\n    needs:\n    - a\n    - b\n    steps:\n      - run: echo \"${{ join(needs.*.result) }}\"\n";

test("the ways to write it, and what makes GitHub see another check or none", () => {
  assert.deepEqual(check(small(good)), []);
  assert.deepEqual(check(small(good.replace(/needs:\n.*\n.*\n/, "needs: [\n      a, # one\n      b\n    ]\n"))), []);
  assert.deepEqual(check(small(good, "on: [push, pull_request]")), []);
  assert.deepEqual(check(small(good, "on:\n  push:\n    paths: [x]\n  pull_request:\n    branches: [main]")), []);
  for (const [text, why] of [
    [small(`    name: All checks\n${good}`), /shown to GitHub as "All checks"/],
    [small(`    strategy:\n      matrix: { os: [x] }\n${good}`), /has a strategy/],
    [small(`    continue-on-error: true\n${good}`), /cannot fail/],
    [small(good.replace("always()", "!cancelled()")), /always\(\)/],
    [small("    uses: ./x.yml\n    if: always()\n    needs: [a, b]\n"), /calls another workflow/],
    [small(good, "on: push"), /does not run on pull_request/],
    [small(good, "on: pull_request_target"), /does not run on pull_request/],
    [small(good, "on:\n  pull_request:\n    paths-ignore: [\"**/*.md\"]\n  push:"), /paths filter/],
    [small("    if: always()\n    needs: a\n    steps:\n      - run: echo ${{ needs.a.result }}\n"), /does not need b/],
  ] as [string, RegExp][]) assert.match(check(text).join("; "), why);
});

test("an app without a ci.yml is told, not stopped, and ks-utility itself is not an app", () => {
  const notes: string[] = [];
  const root = mkdtempSync(join(tmpdir(), "ks-ci-pass-"));
  assert.deepEqual(ciProblems(root, (l: string) => notes.push(l)), []);
  assert.match(notes.join(), /^::notice::.*no \.github\/workflows\/ci\.yml/);
  mkdirSync(join(root, ".github/workflows"), { recursive: true });
  writeFileSync(join(root, ".github/workflows/ci.yml"), "on: push\njobs:\n  a:\n    steps: []\n");
  assert.match(ciProblems(root).join(), /^\.github\/workflows\/ci\.yml: no job "ci-pass"/);
  assert.deepEqual(ciProblems(fileURLToPath(new URL("../..", import.meta.url)), (l: string) => assert.fail(l)), []);
});
