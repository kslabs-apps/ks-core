import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const ci = readFileSync(new URL("../../.github/workflows/ci.yml", import.meta.url), "utf8");

test("ci.yml runs SHA-256-pinned actionlint before tree-passed", () => {
  const lintIdx = ci.indexOf("- name: Check workflows with actionlint");
  const treeIdx = ci.indexOf("- name: Tree already passed");
  assert.ok(lintIdx > 0, "actionlint step must exist in ci.yml");
  assert.ok(treeIdx > 0, "Tree already passed step must exist in ci.yml");
  assert.ok(lintIdx < treeIdx, "actionlint must run before Tree already passed");

  const step = ci.slice(lintIdx, treeIdx);
  assert.match(step, /https:\/\/github\.com\/rhysd\/actionlint\/releases\/download\/v1\.7\.12\/actionlint_1\.7\.12_linux_amd64\.tar\.gz/);
  assert.match(step, /8aca8db96f1b94770f1b0d72b6dddcb1ebb8123cb3712530b08cc387b349a3d8/);
  assert.match(step, /sha256sum -c -/);
  assert.match(step, /"\$RUNNER_TEMP\/actionlint" -shellcheck= -ignore 'property "workflow_\(sha\|repository\)" is not defined' \.github\/workflows\/\*\.yml/);
});
