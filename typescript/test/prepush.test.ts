// scripts/prepush.sh: which areas a round's changes touch, with the settings an app would keep.
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { copyFileSync, mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const template = fileURLToPath(new URL("../../scripts/prepush.sh", import.meta.url));

function repo(config?: string) {
  const dir = mkdtempSync(join(tmpdir(), "ks-prepush-"));
  const git = (...a: string[]) => execFileSync("git", ["-C", dir, "-c", "user.email=t@t", "-c", "user.name=t", ...a], { encoding: "utf8" });
  git("init", "-q", "-b", "dev");
  mkdirSync(join(dir, "scripts"));
  copyFileSync(template, join(dir, "scripts/prepush.sh"));
  if (config) writeFileSync(join(dir, "scripts/prepush.config.sh"), config);
  writeFileSync(join(dir, "README.md"), "x");
  git("add", "-A");
  git("commit", "-qm", "first");
  const run = (...args: string[]) => spawnSync("bash", ["scripts/prepush.sh", ...args], { cwd: dir, encoding: "utf8" });
  return { dir, git, run };
}

test("only the touched platforms are checked, and nothing is when only documents changed", { skip: process.platform === "win32" }, () => {
  const { dir, git, run } = repo();
  git("branch", "base");
  writeFileSync(join(dir, "README.md"), "y");
  assert.match(run("--list", "base").stdout, /nothing to check/);
  mkdirSync(join(dir, "src-tauri"));
  writeFileSync(join(dir, "src-tauri/main.rs"), "");
  git("add", "-A");
  git("commit", "-qm", "tauri");
  const listed = run("--list", "base").stdout;
  assert.match(listed, /\[TAURI\] \$ cargo test/);
  assert.match(listed, /build:extension:dev/);
  assert.match(listed, /build:extension:prod/);
  assert.doesNotMatch(listed, /\[KOTLIN\]|\[TS\]/);
  assert.match(run("--all", "--list").stdout, /\[KOTLIN\][\s\S]*\[TAURI\][\s\S]*\[TS\]/);
});

test("the app's config sets the commands, a failure is reported and exits non-zero", { skip: process.platform === "win32" }, () => {
  const { dir, run } = repo('TS_CMDS=("true" "echo boom >&2; false")\nTAURI_CMDS=()\nKOTLIN_CMDS=()\n');
  writeFileSync(join(dir, "package.json"), "{}");
  const failed = run("--all");
  assert.equal(failed.status, 1);
  assert.match(failed.stdout, /FAILED[\s\S]*\[TS\] echo boom/);
  const { dir: d2, run: run2 } = repo('TS_CMDS=("true")\nTAURI_CMDS=()\nKOTLIN_CMDS=()\nprepush_extra() { echo extra-ran; }\n');
  writeFileSync(join(d2, "package.json"), "{}");
  const ok = run2("--all");
  assert.equal(ok.status, 0, ok.stdout + ok.stderr);
  assert.match(ok.stdout, /extra-ran[\s\S]*all passed/);
});
