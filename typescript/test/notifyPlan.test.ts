// Which tag notify-apps.yml announces and which release it is compared with
// (typescript/tools/notify-plan.mjs, AST-028), on disposable repositories with real tags.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync, readdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
// @ts-ignore: a plain JavaScript module
import { compareTags, planNotification, stableTags } from "../tools/notify-plan.mjs";
// @ts-ignore: a plain JavaScript module
import { ALL_APPS, DEFAULT_OWNER, KOTLIN_APPS, PLAYBACK_APPS, TAURI_APPS } from "../tools/affected-apps.mjs";
import { fileURLToPath } from "node:url";

const env = { ...process.env, GIT_AUTHOR_NAME: "t", GIT_AUTHOR_EMAIL: "t@e.com", GIT_COMMITTER_NAME: "t", GIT_COMMITTER_EMAIL: "t@e.com" };
function git(cwd: string, ...a: string[]) {
  const r = spawnSync("git", a, { cwd, env, encoding: "utf8" });
  assert.equal(r.status, 0, r.stderr);
  return r.stdout.trim();
}
const notifyPlan = fileURLToPath(new URL("../tools/notify-plan.mjs", import.meta.url));

/** A ks-utility-like repository: a first commit with the modules, then one commit and tag per entry of `releases`. */
function repo(releases: [string, Record<string, string>][]) {
  const dir = mkdtempSync(join(tmpdir(), "ks-notify-"));
  git(dir, "init", "-q", "-b", "dev");
  const put = (p: string, t: string) => { mkdirSync(dirname(join(dir, p)), { recursive: true }); writeFileSync(join(dir, p), t); };
  put("kotlin/archive-engine/settings.gradle.kts", "");
  put("kotlin/file-engine/settings.gradle.kts", 'includeBuild("../archive-engine")\n');
  put("kotlin/playback-engine/settings.gradle.kts", 'includeBuild("../media-core")\n');
  put("kotlin/media-core/settings.gradle.kts", "");
  put("README.md", "x\n");
  git(dir, "add", "."); git(dir, "commit", "-q", "-m", "base");
  for (const [tag, files] of releases) {
    for (const [p, t] of Object.entries(files)) put(p, t);
    git(dir, "add", "."); git(dir, "commit", "-q", "--allow-empty", "-m", tag); git(dir, "tag", tag);
  }
  return dir;
}
const plan = (dir: string, over: Record<string, unknown>) => {
  const tags = git(dir, "tag", "-l").split("\n").filter(Boolean);
  return planNotification({
    tags,
    changed: (a: string, b: string) => git(dir, "diff", "--name-only", a, b).split("\n").filter(Boolean),
    ...over,
  });
};
const RELEASES: [string, Record<string, string>][] = [
  ["v0.9.0", { "kotlin/archive-engine/A.kt": "1" }],
  ["v0.10.0", { "rust/src/lib.rs": "1" }], // a version sort, not a name sort, puts it above v0.9.0
  ["v0.11.0", { "kotlin/playback-engine/B.kt": "1", "specs/log.md": "1" }],
  ["v0.12.0", { "kotlin/archive-engine/C.kt": "2" }],
];

// issue: KU-049
test("tags are ordered by version, and only stable tags count", () => {
  assert.deepEqual(stableTags(["v0.10.0", "v0.9.0", "v0.10.0-rc1", "android-v1.0.0", "v0.2.10", "v0.2.9"]), ["v0.2.9", "v0.2.10", "v0.9.0", "v0.10.0"]);
  assert.ok(compareTags("v0.10.0", "v0.9.0") > 0);
});

// issue: KU-049
test("the newest tag is compared with the tag just below it", () => {
  const d = repo(RELEASES);
  const p = plan(d, { event: "push", ref: "v0.12.0" });
  assert.equal(p.mode, "newest");
  assert.equal(p.prev, "v0.11.0");
  assert.deepEqual(p.apps, ["ks-streamflix", "ks-zipextractor"], "an archive-engine change reaches StreamFlix through file-engine");
});

// issue: KU-049
test("the first tag has nothing below it: every app", () => {
  const d = repo([["v0.1.0", { "kotlin/archive-engine/A.kt": "1" }]]);
  const p = plan(d, { event: "push", ref: "v0.1.0" });
  assert.equal(p.prev, "");
  assert.equal(p.mode, "newest");
  assert.deepEqual(p.apps, ALL_APPS);
});

// issue: KU-049
test("a retry for an old tag is compared with its own predecessor, never with a newer release, and is announced as historical", () => {
  const d = repo(RELEASES);
  const old = plan(d, { event: "push", ref: "v0.10.0" });
  assert.equal(old.prev, "v0.9.0", "not the highest tag that is not v0.10.0, which is v0.12.0");
  assert.equal(old.newest, "v0.12.0");
  assert.equal(old.mode, "historical");
  assert.deepEqual(old.apps, TAURI_APPS, "what v0.10.0 changed: the Rust crate");
  const mid = plan(d, { event: "push", ref: "v0.11.0" });
  assert.equal(mid.prev, "v0.10.0");
  assert.equal(mid.mode, "historical");
  assert.deepEqual(mid.apps, PLAYBACK_APPS, "what v0.11.0 changed: the playback engine");
  const first = plan(d, { event: "push", ref: "v0.9.0" });
  assert.equal(first.prev, "", "v0.9.0 is the lowest tag here: every app");
  assert.equal(first.mode, "historical");
  assert.deepEqual(first.apps, ALL_APPS);
});

// issue: KU-049
test("a manual run: empty tag means the newest, `all` tells everyone, a chosen old tag is historical", () => {
  const d = repo(RELEASES);
  const newest = plan(d, { event: "workflow_dispatch", inputTag: "", all: false });
  assert.equal(newest.tag, "v0.12.0");
  assert.equal(newest.mode, "newest");
  assert.deepEqual(newest.apps, ["ks-streamflix", "ks-zipextractor"]);
  const everyone = plan(d, { event: "workflow_dispatch", inputTag: "", all: true });
  assert.deepEqual(everyone.apps, ALL_APPS);
  assert.equal(everyone.mode, "newest");
  const oldAll = plan(d, { event: "workflow_dispatch", inputTag: "v0.10.0", all: true });
  assert.equal(oldAll.mode, "historical");
  assert.deepEqual(oldAll.apps, ALL_APPS);
  const oldPath = plan(d, { event: "workflow_dispatch", inputTag: "v0.10.0", all: false });
  assert.equal(oldPath.prev, "v0.9.0");
  assert.deepEqual(oldPath.apps, TAURI_APPS);
});

// issue: KU-049
test("a docs-only release tells nobody, a tag that is unknown or not stable tells nobody", () => {
  const d = repo([...RELEASES, ["v0.13.0", { "specs/log.md": "2" }]]);
  assert.deepEqual(plan(d, { event: "push", ref: "v0.13.0" }).apps, []);
  assert.equal(plan(d, { event: "push", ref: "v0.13.0-rc1" }).mode, "none");
  assert.equal(plan(d, { event: "workflow_dispatch", inputTag: "v9.9.9", all: false }).mode, "none");
  assert.equal(plan(d, { event: "push", ref: "" }).mode, "none");
});

// issue: KU-049
test("the apps of a tag are judged by that tag's build files, not today's", () => {
  // file-engine includes archive-engine only from v0.2.0; at v0.1.0 archive-engine is ZipExtractor's alone.
  const dir = mkdtempSync(join(tmpdir(), "ks-notify-"));
  git(dir, "init", "-q", "-b", "dev");
  const put = (p: string, t: string) => { mkdirSync(dirname(join(dir, p)), { recursive: true }); writeFileSync(join(dir, p), t); };
  put("kotlin/archive-engine/settings.gradle.kts", ""); put("kotlin/file-engine/settings.gradle.kts", "");
  git(dir, "add", "."); git(dir, "commit", "-q", "-m", "base");
  put("kotlin/archive-engine/A.kt", "1"); git(dir, "add", "."); git(dir, "commit", "-q", "-m", "a"); git(dir, "tag", "v0.1.0");
  put("kotlin/archive-engine/A.kt", "2"); git(dir, "add", "."); git(dir, "commit", "-q", "-m", "b"); git(dir, "tag", "v0.1.1");
  put("kotlin/file-engine/settings.gradle.kts", 'includeBuild("../archive-engine")\n'); put("kotlin/archive-engine/A.kt", "3");
  git(dir, "add", "."); git(dir, "commit", "-q", "-m", "c"); git(dir, "tag", "v0.2.0");
  const run = (tag: string) => {
    const r = spawnSync(process.execPath, [notifyPlan], { cwd: dir, encoding: "utf8", env: { ...env, KS_EVENT: "push", KS_REF: tag, KS_ALL: "false", GITHUB_OUTPUT: "" } });
    assert.equal(r.status, 0, r.stderr);
    return JSON.parse(/^apps=(.*)$/m.exec(r.stdout)![1]);
  };
  assert.deepEqual(run("v0.1.1"), ["ks-zipextractor"], "a historical tag before file-engine took archive-engine");
  assert.deepEqual(run("v0.2.0"), ["ks-streamflix", "ks-zipextractor"]);
});

// issue: KU-049
test("the CLI writes the outputs the workflow reads", () => {
  const d = repo(RELEASES);
  const out = join(d, "..", `out-${Date.now()}`);
  writeFileSync(out, "");
  const r = spawnSync(process.execPath, [notifyPlan], { cwd: d, encoding: "utf8", env: { ...env, KS_EVENT: "push", KS_REF: "v0.11.0", KS_ALL: "false", GITHUB_OUTPUT: out } });
  assert.equal(r.status, 0, r.stderr);
  const o = Object.fromEntries(readFileSync(out, "utf8").trim().split("\n").map((l) => [l.slice(0, l.indexOf("=")), l.slice(l.indexOf("=") + 1)]));
  assert.equal(o.tag, "v0.11.0");
  assert.equal(o.prev, "v0.10.0");
  assert.equal(o.newest, "v0.12.0");
  assert.equal(o.mode, "historical");
  assert.deepEqual(JSON.parse(o.apps), PLAYBACK_APPS);
  assert.equal(JSON.parse(o.repos)["ks-jaiplayer"], `${DEFAULT_OWNER}/jaiplayer`);
  assert.ok(KOTLIN_APPS.length > 0);
});

// issue: KU-049
test("the workflows: the announcement says historical, and the bump never takes a tag from the payload", () => {
  const notify = readFileSync(new URL("../../.github/workflows/notify-apps.yml", import.meta.url), "utf8");
  assert.match(notify, /client_payload\[historical\]/);
  assert.match(notify, /client_payload\[newest\]/);
  assert.doesNotMatch(notify, /grep -vxF/, "no 'highest tag that is not this one'");
  const bump = readFileSync(new URL("../../.github/workflows/ks-utility-bump.yml", import.meta.url), "utf8");
  assert.doesNotMatch(bump, /client_payload/, "the move always goes to the newest tag");
  assert.match(bump, /ls-remote --tags --refs/);
});

// issue: KU-077
test("the apps are told one after the other, a minute apart, so their moves do not start together", () => {
  const notify = readFileSync(new URL("../../.github/workflows/notify-apps.yml", import.meta.url), "utf8");
  assert.match(notify, /max-parallel: 1\n/);
  assert.match(notify, /KS_INDEX: \$\{\{ strategy\.job-index \}\}\n +KS_TOTAL: \$\{\{ strategy\.job-total \}\}\n/);
  assert.match(notify, /\[ "\$\(\(KS_INDEX \+ 1\)\)" -ge "\$KS_TOTAL" \] \|\| sleep 60\n/);
});

// GitHub's expressions have no arithmetic: one `- 1` makes the whole workflow file invalid, and no app is told.
// issue: KU-077
test("no workflow calculates inside an expression", () => {
  const dir = new URL("../../.github/workflows/", import.meta.url);
  for (const f of readdirSync(dir).filter((n) => n.endsWith(".yml"))) {
    for (const m of readFileSync(new URL(f, dir), "utf8").matchAll(/\$\{\{([\s\S]*?)\}\}/g)) {
      assert.doesNotMatch(m[1].replace(/'[^']*'/g, "''"), / [-+*/%] /, `${f}: ${m[0]}`);
    }
  }
});
