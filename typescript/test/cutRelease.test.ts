// scripts/cut-release.mjs against a disposable server and a pretended GitHub: what it refuses, that a
// dry run writes nothing, and that the tag and the branch `release` arrive together or not at all.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore - a plain .mjs tool
import { ciProblem } from "../../scripts/cut-release.mjs";

const tool = fileURLToPath(new URL("../../scripts/cut-release.mjs", import.meta.url));
const ID = { GIT_AUTHOR_NAME: "t", GIT_AUTHOR_EMAIL: "t@example.com", GIT_COMMITTER_NAME: "t", GIT_COMMITTER_EMAIL: "t@example.com", GIT_CONFIG_GLOBAL: "/dev/null" };

function world(changelog = "## [0.2.0] - 2026-12-16\n") {
  const root = mkdtempSync(join(tmpdir(), "ks-cut-"));
  const dir = join(root, "repo"), server = join(root, "server.git");
  const git = (...a: string[]) => {
    const r = spawnSync("git", a, { encoding: "utf8", env: { PATH: process.env.PATH, ...ID } });
    assert.equal(r.status, 0, `git ${a.join(" ")}: ${r.stderr}`);
    return r.stdout.trim();
  };
  const here = (...a: string[]) => git("-C", dir, ...a);
  git("init", "-q", "--bare", "-b", "main", server);
  git("init", "-q", "-b", "main", dir);
  here("remote", "add", "origin", server);
  const commit = (text: string) => { writeFileSync(join(dir, "CHANGELOG.md"), text); here("add", "."); here("commit", "-q", "--allow-empty", "-m", "c"); here("push", "-q", "origin", "main"); return here("rev-parse", "HEAD"); };
  const first = commit("first\n");
  const tip = commit(changelog);
  const refs = () => git("ls-remote", server).split("\n").map((l) => l.split("\t")[1]).sort().join(" ");
  const run = (args: string[], runs: object[] | null = [{ id: 1, path: ".github/workflows/ci.yml", event: "push", status: "completed", conclusion: "success", head_sha: here("rev-parse", "HEAD") }]) => {
    writeFileSync(join(root, "runs.json"), JSON.stringify({ workflow_runs: runs }));
    writeFileSync(join(root, "gh"), `#!/bin/sh\n${runs ? `cat "${root}/runs.json"` : "echo 'no network' >&2; exit 1"}\n`);
    chmodSync(join(root, "gh"), 0o755);
    const r = spawnSync(process.execPath, [tool, ...args], { cwd: dir, encoding: "utf8", env: { ...ID, PATH: `${root}:${process.env.PATH}` } });
    return { status: r.status, out: r.stdout + r.stderr };
  };
  return { dir, server, git, here, commit, first, tip, refs, run };
}
const shell = { skip: process.platform === "win32" };

test("the first tag makes the branch release, and only with --push", shell, () => {
  const w = world();
  const before = w.refs();
  const dry = w.run(["v0.2.0"]);
  assert.equal(dry.status, 0, dry.out);
  assert.match(dry.out, /Dry run: every check passed\. .*v0\.2\.0 and release \(new, /);
  assert.equal(w.refs(), before, "a dry run writes nothing");
  assert.equal(w.here("tag", "-l"), "");
  const done = w.run(["v0.2.0", "--push"]);
  assert.equal(done.status, 0, done.out);
  assert.equal(w.git("-C", w.server, "rev-parse", "release"), w.tip);
  assert.equal(w.git("-C", w.server, "rev-parse", "v0.2.0^{commit}"), w.tip);
  assert.equal(w.git("-C", w.server, "cat-file", "-t", "v0.2.0"), "tag", "annotated");
  // The next one moves it forward.
  const next = w.commit("## [0.3.0] - 2026-12-17\n## [0.2.0] - 2026-12-16\n");
  assert.equal(w.run(["v0.3.0", "--push"]).status, 0);
  assert.equal(w.git("-C", w.server, "rev-parse", "release"), next);
});

test("it refuses anything but a new, higher, dated version on main's green tip", shell, () => {
  const refused = (w: ReturnType<typeof world>, why: RegExp, args = ["v0.2.0", "--push"], runs?: object[] | null) => {
    const before = w.refs();
    const r = runs === undefined ? w.run(args) : w.run(args, runs);
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, why);
    assert.equal(w.refs(), before, "nothing was pushed");
  };
  refused(world("## [0.2.0] - unreleased\n"), /no line "## \[0\.2\.0\] - YYYY-MM-DD"/);
  const w = world();
  refused(w, /could not be read \(no network\)/, undefined, null);
  refused(w, /no successful run of ci\.yml/, undefined, []);
  w.here("checkout", "-q", "--detach", w.first);
  refused(w, /is not the tip of origin's main/);
  w.here("checkout", "-q", "main");
  w.here("commit", "-q", "--allow-empty", "-m", "not pushed");
  refused(w, /is not the tip of origin's main/);
  w.here("reset", "-q", "--hard", "origin/main");
  w.here("push", "-q", "origin", `${w.first}:refs/tags/v0.2.1`);
  refused(w, /v0\.2\.0 is not higher than v0\.2\.1/);
  w.here("push", "-q", "origin", `${w.first}:refs/tags/v0.2.0`);
  refused(w, /v0\.2\.0 exists already/);
  for (const bad of ["0.2.0", "v0.2", "v0.2.0-rc1", "v00.2.0"]) assert.equal(w.run([bad]).status, 2, bad);
});

test("release never moves sideways, and a push the server refuses leaves no tag", shell, () => {
  const w = world();
  w.here("checkout", "-q", "-b", "side", w.first);
  w.here("commit", "-q", "--allow-empty", "-m", "side");
  w.here("push", "-q", "origin", "side:refs/heads/release");
  w.here("checkout", "-q", "main");
  const r = w.run(["v0.2.0", "--push"]);
  assert.equal(r.status, 1);
  assert.match(r.out, /only fast-forwards/);

  const x = world();
  writeFileSync(join(x.server, "hooks/update"), '#!/bin/sh\ncase "$1" in refs/heads/release) echo "protected" >&2; exit 1;; esac\n');
  chmodSync(join(x.server, "hooks/update"), 0o755);
  const before = x.refs();
  const p = x.run(["v0.2.0", "--push"]);
  assert.equal(p.status, 1);
  assert.match(p.out, /refused by the server, nothing was pushed/);
  assert.equal(x.refs(), before, "the tag did not arrive alone");
  assert.equal(x.here("tag", "-l"), "");
});

test("green means the newest run of every workflow on that commit", () => {
  const run = (id: number, path: string, conclusion: string | null, event = "push", head_sha = "a") => ({ id, path: `.github/workflows/${path}`, event, status: conclusion ? "completed" : "in_progress", conclusion, head_sha });
  assert.equal(ciProblem([run(1, "ci.yml", "failure"), run(2, "ci.yml", "success"), run(3, "media-core.yml", "skipped")], "a"), "");
  assert.match(ciProblem([run(1, "ci.yml", "success"), run(2, "media-core.yml", "failure")], "a"), /media-core\.yml is failure/);
  assert.match(ciProblem([run(1, "ci.yml", "success"), run(2, "file-engine.yml", null)], "a"), /file-engine\.yml is in_progress/);
  assert.match(ciProblem([run(1, "ci.yml", "success", "push", "b")], "a"), /no successful run of ci\.yml/);
});
