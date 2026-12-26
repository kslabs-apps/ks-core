// own-release-publish.yml: the publish half of a release built on our own computers (specs/own-build.md).
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { writeChecksums } from "../tools/release-files.mjs";

const read = (name: string) => readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
const text = read("own-release-publish.yml");
const jobs = new Map(text.split("\njobs:\n")[1].split(/\n(?=  [\w-]+:\n)/).map((p) => [/^\s*(?:#.*\n\s*)*([\w-]+):/.exec(p)![1], p] as [string, string]));
const script = (from: string, name: string) => from.slice(from.indexOf(`# ${name} script: begin`), from.indexOf(`# ${name} script: end`));
const shell = { skip: process.platform === "win32" };

test("who may do what: one job publishes, a rehearsal and a pull request never do", () => {
  assert.deepEqual([...jobs.keys()], ["rehearse", "verify-draft", "verify-windows", "publish"]);
  for (const [name, job] of jobs) {
    assert.equal(/environment: production/.test(job), name === "publish", name);
    assert.equal(/secrets\.KS_UPDATE_KEY/.test(job), name === "publish", name);
    assert.equal(/gh release (edit|upload|create|delete)/.test(job), name === "publish", name);
    assert.equal(/contents: write/.test(job), ["publish", "verify-draft"].includes(name), name);
    // Which tools: those of this very workflow, in every job.
    assert.match(job, /ref: \$\{\{ job\.workflow_sha \|\| 'release' \}\}/, name);
    for (const step of job.split("\n      - ").filter((s) => /secrets\.KS_UPDATE_KEY/.test(s))) assert.doesNotMatch(step, /GH_TOKEN|github\.token|upload/, "the key's step only signs");
    for (const step of job.split("\n      - ").filter((s) => /-c "\$(NOTES|TEST)"/.test(s))) assert.doesNotMatch(step, /GH_TOKEN|secrets\./, "the app's own commands see no token");
  }
  for (const name of ["verify-draft", "publish"]) assert.match(jobs.get(name)!, /!inputs\.rehearsal\s+&& github\.event_name == 'push' && github\.ref_type == 'tag'/, name);
  assert.match(jobs.get("rehearse")!, /if: inputs\.rehearsal && github\.event_name != 'pull_request'/);
  assert.match(jobs.get("rehearse")!, /rehearse --at-github[\s\S]*tell-site\.mjs --check/);
  assert.doesNotMatch(jobs.get("publish")!, /-c "\$NOTES"|own-release-files/, "publish runs no code of the app and downloads no package");
});

test("publishing: unchanged, sign, attach, publish, check, count, and the site whenever it is public", () => {
  const publish = jobs.get("publish")!, order = ["mjs unchanged", "update-sign.mjs sign", "gh release upload", "gh release edit", "mjs published --dir release", "mjs baseline", "id: public", "tell-site.mjs"].map((s) => publish.indexOf(s));
  assert.ok(order.every((n, i) => n > 0 && (i === 0 || n > order[i - 1])), order.join());
  assert.equal(script(text, "public"), script(read("tauri-app-release-publish.yml"), "public"));
  assert.match(publish.trimEnd(), /- name: Tell the site\n        if: always\(\) && steps\.public\.outputs\.yes == 'true'\n        continue-on-error: true\n[^\n]*\n[^\n]*KS_SITE_DISPATCH_TOKEN \}\}\n        run: node ks-core\/typescript\/tools\/tell-site\.mjs$/);
});

/** Runs a script of the workflow with a stand-in for gh. */
function run(name: string, dir: string, env: Record<string, string>, gh = "") {
  const bin = mkdtempSync(join(tmpdir(), "ks-gh-"));
  writeFileSync(join(bin, "gh"), `#!/bin/bash\necho "$*" >> "${bin}/log"\n${gh}\n`);
  chmodSync(join(bin, "gh"), 0o755);
  const r = spawnSync("bash", ["-eo", "pipefail", "-c", script(text, name)], { cwd: dir, encoding: "utf8", env: { PATH: `${bin}:${process.env.PATH}`, HOME: dir, GITHUB_OUTPUT: join(dir, "output"), KS_REPO: "o/sample-code", ...env } });
  return { status: r.status, out: r.stdout + r.stderr, log: existsSync(join(bin, "log")) ? readFileSync(join(bin, "log"), "utf8") : "" };
}

test("only a draft of this tag is taken, and only with the files we built from this tree", shell, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-own-publish-"));
  const git = (...args: string[]) => spawnSync("git", ["-C", dir, "-c", "user.name=t", "-c", "user.email=t", ...args], { encoding: "utf8" }).stdout.trim();
  const names = ["sample-code-v1.3.0-macos-arm64.dmg", "sample-code-v1.3.0-windows-x64.msi", "extra-1.3.0.zip"];
  writeFileSync(join(dir, "release-build.json"), readFileSync(new URL("own-build/cargo-app.json", import.meta.url)));
  git("init", "-q");
  git("add", "release-build.json");
  git("commit", "-qm", "one");
  const sha = git("rev-parse", "HEAD"), tree = git("rev-parse", "HEAD^{tree}");
  mkdirSync(join(dir, "built"));
  for (const n of names) writeFileSync(join(dir, "built", n), n);
  const { filesSha256 } = writeChecksums(join(dir, "built"), join(dir, "built-meta"));

  const fetch = (view: string, ref = "v1.3.0") => run("fetch", dir, { KS_TAG: "v1.3.0", GITHUB_REF_NAME: ref }, `case "$*" in "release view"*) ${view};; "release download"*) cp built/* built-meta/* draft/;; *) echo "{}";; esac`);
  assert.match(fetch('echo "true 7"', "v1.2.0").out, /the run is for v1\.2\.0/);
  assert.match(fetch("exit 1").out, /There is no draft release v1\.3\.0/);
  assert.match(fetch('echo "false 7"').out, /published already/);
  assert.ok(!existsSync(join(dir, "draft")), "nothing was downloaded");
  const ok = fetch('echo "true 7"');
  assert.equal(ok.status, 0, ok.out);
  assert.match(ok.log, /api repos\/o\/sample-code\/releases\/7\n/);

  mkdirSync(join(dir, "ks-core"));
  spawnSync("ln", ["-s", fileURLToPath(new URL("..", import.meta.url)), join(dir, "ks-core", "typescript")]);
  const files = (description: string) => run("files", dir, { KS_TAG: "v1.3.0", KS_PLATFORM: "all", GITHUB_SHA: sha }, `echo '[{"context":"release-files","state":"success","description":"${description}"}]'`);
  assert.match(files(`tree=${tree} files-sha256=${"0".repeat(64)}`).out, /!= draft files-sha256/);
  assert.match(files(`tree=${"1".repeat(40)} files-sha256=${filesSha256}`).out, /!= target tree/);
  assert.deepEqual(readdirSync(join(dir, "release", "files")), [], "nothing is handed on");
  const good = files(`tree=${tree} files-sha256=${filesSha256}`);
  assert.equal(good.status, 0, good.out);
  assert.deepEqual(readdirSync(join(dir, "release", "files")).sort(), [...names].sort());
  assert.match(readFileSync(join(dir, "output"), "utf8"), /^windows=sample-code-v1\.3\.0-windows-x64\.msi$/m);
});

test("a plain tag becomes the latest release, a system's does not, and the notes are replaced only by new ones", shell, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-own-publish-"));
  mkdirSync(join(dir, "release", "meta"), { recursive: true });
  assert.equal(run("publish", dir, { KS_TAG: "windows-v1.3.0" }).log, "release edit windows-v1.3.0 --repo o/sample-code --draft=false --prerelease=false --latest=false\n");
  writeFileSync(join(dir, "release", "meta", "notes.md"), "notes");
  assert.equal(run("publish", dir, { KS_TAG: "v1.3.0" }).log, "release edit v1.3.0 --repo o/sample-code --draft=false --prerelease=false --latest --notes-file release/meta/notes.md\n");
});
