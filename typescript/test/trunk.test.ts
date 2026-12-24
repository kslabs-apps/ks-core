// One branch, main (decision D53): what a production run may build, what a DEV build of a feature
// branch may not reach, which ks-utility commits a DEV build may pin, and when a push to main of
// this repository is not tested again. The workflows' own scripts run against disposable repositories.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const workflow = (name: string) => readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
const script = (text: string, name: string) => text.slice(text.indexOf(`# ${name} script: begin`), text.indexOf(`# ${name} script: end`));
const shell = { skip: process.platform === "win32" };
const CHECKS = ["kotlin-app-release.yml", "tauri-app-release-check.yml"];
const ID = { GIT_AUTHOR_NAME: "t", GIT_AUTHOR_EMAIL: "t@example.com", GIT_COMMITTER_NAME: "t", GIT_COMMITTER_EMAIL: "t@example.com", GIT_CONFIG_GLOBAL: "/dev/null" };

function repo(dir = mkdtempSync(join(tmpdir(), "ks-trunk-"))) {
  const git = (...a: string[]) => {
    const r = spawnSync("git", a, { cwd: dir, encoding: "utf8", env: { PATH: process.env.PATH, ...ID } });
    assert.equal(r.status, 0, `git ${a.join(" ")}: ${r.stderr}`);
    return r.stdout.trim();
  };
  git("init", "-q", "-b", "main");
  const commit = (file: string, text = file) => {
    mkdirSync(join(dir, file, ".."), { recursive: true });
    writeFileSync(join(dir, file), text);
    git("add", "-A"); git("commit", "-q", "-m", file);
    return git("rev-parse", "HEAD");
  };
  return { dir, git, commit };
}
const bash = (text: string, cwd: string, env: Record<string, string>) => spawnSync("bash", ["-eo", "pipefail", "-c", text], { cwd, encoding: "utf8", env: { PATH: process.env.PATH, ...ID, ...env } });

test("a production rehearsal is a manual run on main of a commit on main, and nothing else", shell, () => {
  for (const name of CHECKS) {
    const text = workflow(name);
    assert.match(text, /- name: The production rehearsal's commit\n        if: inputs\.production-commit != ''\n/, `${name}: checked for every event`);
    const r = repo();
    const onMain = r.commit("a");
    r.git("checkout", "-q", "-b", "feat/x");
    const onFeature = r.commit("b");
    r.git("update-ref", "refs/remotes/origin/main", onMain);
    r.git("update-ref", "refs/remotes/origin/feat/x", onFeature);
    const run = (commit: string, ref = "refs/heads/main", event = "workflow_dispatch") => {
      r.git("checkout", "-q", "--detach", commit.length === 40 ? commit : onMain);
      return bash(script(text, "production-commit"), r.dir, { COMMIT: commit, GITHUB_REF: ref, GITHUB_EVENT_NAME: event });
    };
    assert.equal(run(onMain).status, 0, name);
    assert.match(run(onFeature).stdout, /is not on main/, name);
    assert.equal(run(onFeature).status, 1, name);
    for (const ref of ["refs/heads/feat/x", "refs/tags/v1.0.0"]) assert.match(run(onMain, ref).stdout, /A production rehearsal is a manual run on main/, name);
    assert.equal(run(onMain, "refs/heads/feat/x").status, 1, name);
    assert.equal(run(onMain, "refs/heads/main", "push").status, 1, name);
    assert.equal(run(onMain.slice(0, 7)).status, 1, name);
  }
});

test("a release tag must be on main, in both workflows", () => {
  for (const name of CHECKS) {
    const text = workflow(name);
    assert.match(text, /require-main:\n        description: [^\n]*\n        type: boolean\n        default: true\n/, name);
    assert.match(text, /merge-base --is-ancestor "\$GITHUB_SHA" origin\/main/, name);
  }
});

test("a DEV build, from any branch, gets no production secret and publishes nothing", () => {
  const kotlin = workflow("kotlin-app-release.yml");
  // The mode comes from the tag and production-commit alone, so a feature branch is always `dev`.
  const modes = shell.skip ? [] : [["true", ""], ["false", "a".repeat(40)], ["false", ""]].map(([RELEASE, COMMIT]) => {
    const at = kotlin.indexOf("        id: variant\n");
    const body = kotlin.slice(kotlin.indexOf("        run: |\n", at) + 15, kotlin.indexOf("\n      # ", at));
    const out = join(mkdtempSync(join(tmpdir(), "ks-trunk-")), "out");
    assert.equal(bash(body, tmpdir(), { RELEASE, COMMIT, NAME: "1.2.0", PLATFORM: "all", GITHUB_SHA: "b".repeat(40), GITHUB_REF_NAME: "feat/x", GITHUB_RUN_ID: "1", GITHUB_OUTPUT: out }).status, 0);
    return /prod=(\w+)/.exec(readFileSync(out, "utf8"))![1];
  });
  if (modes.length) assert.deepEqual(modes, ["true", "true", "false"]);

  // Every use of a production secret is tied to a production run: by the value itself, by the
  // step's condition, or by a job that only such a run starts.
  const jobs = (text: string) => text.slice(text.indexOf("\njobs:\n")).split(/\n  (?=[\w-]+:\n)/).slice(1);
  const PROD_JOBS: Record<string, RegExp> = {
    approve: /needs\.version\.outputs\.prod == 'true'/,
    publish: /needs\.version\.outputs\.prod == 'true'|needs\.version\.outputs\.release == 'true'|github\.event_name == 'push' && github\.ref_type == 'tag'/,
    android: /environment: \$\{\{ needs\.version\.outputs\.prod == 'true' && 'production' \|\| '' \}\}/,
  };
  let uses = 0;
  for (const name of ["kotlin-app-release.yml", "tauri-app-release-publish.yml", "tauri-app-release-check.yml"]) {
    for (const job of jobs(workflow(name))) {
      const id = job.slice(0, job.indexOf(":"));
      const head = job.slice(0, job.indexOf("\n    steps:"));
      for (const step of job.split("\n      - ").slice(1)) {
        for (const line of step.split("\n").filter((l) => /secrets\.(KEY|KS_UPDATE_KEY)/.test(l))) {
          uses++;
          const tied = /needs\.version\.outputs\.prod == 'true' && secrets\.KEY\w+ \|\| \(needs\.version\.outputs\.prod != 'true' && secrets\.DEV_/.test(line) ||
            (id !== "android" && id in PROD_JOBS && PROD_JOBS[id].test(head));
          assert.ok(tied, `${name} ${id}: ${line.trim()}`);
        }
      }
      if (/\n    environment: production/.test(head)) assert.ok(id in PROD_JOBS && (PROD_JOBS[id].test(head)), `${name} ${id}: the environment production`);
    }
  }
  assert.ok(uses >= 12, `${uses} uses seen`);
});

test("a DEV build may pin any commit of ks-utility's main; a production run takes the newest tag, its tools too", shell, () => {
  // A production rehearsal is a manual run too, and no DEV build.
  assert.match(workflow(CHECKS[0]), /KS_DEV: \$\{\{ steps\.variant\.outputs\.prod == 'false' \}\}/);
  assert.match(workflow(CHECKS[1]), /KS_DEV: \$\{\{ steps\.v\.outputs\.rehearsal == 'true' && inputs\.production-commit == '' \}\}/);
  for (const name of CHECKS) {
    const base = mkdtempSync(join(tmpdir(), "ks-trunk-"));
    mkdirSync(join(base, "o"));
    mkdirSync(join(base, "o/ks-utility.git"));
    const lib = repo(join(base, "o/ks-utility.git"));
    lib.git("config", "uploadpack.allowAnySHA1InWant", "true");
    // A stand-in for the check, which says where it is from and what it was given.
    const tool = (from: string) => `import { writeFileSync } from "node:fs"; writeFileSync(process.env.SEEN, JSON.stringify(["${from}", ...process.argv.slice(3)]));\n`;
    const older = lib.commit("typescript/tools/suite-check.mjs", tool("old"));
    const tagged = lib.commit("typescript/tools/suite-check.mjs", tool("tag"));
    lib.git("tag", "-a", "v0.32.0", "-m", "v0.32.0");
    const between = lib.commit("typescript/tools/suite-check.mjs", tool("main"));
    const tip = lib.commit(`.github/workflows/${name}`, "changed");
    lib.git("checkout", "-q", "-b", "feat/y");
    const unmerged = lib.commit("typescript/tools/suite-check.mjs", tool("feature"));
    lib.git("checkout", "-q", "main");

    const run = (pin: string, dev: boolean, WORKFLOW_SHA = tagged) => {
      const app = repo();
      app.commit("a");
      app.git("update-index", "--add", "--cacheinfo", `160000,${pin},ks-utility`);
      app.git("commit", "-q", "-m", "pin");
      const temp = mkdtempSync(join(tmpdir(), "ks-trunk-"));
      const env = {
        KS_DEV: String(dev), WORKFLOW_SHA, KS_UTILITY_REPO: "o/ks-utility", RUNNER_TEMP: temp, GITHUB_OUTPUT: join(temp, "out"), SEEN: join(temp, "seen"),
        GIT_CONFIG_COUNT: "1", GIT_CONFIG_KEY_0: `url.file://${base}/.insteadOf`, GIT_CONFIG_VALUE_0: "https://github.com/",
      };
      const r = bash(script(workflow(name), "suite"), app.dir, env);
      assert.equal(r.status, 0, r.stdout + r.stderr);
      return { seen: JSON.parse(readFileSync(env.SEEN, "utf8")), out: r.stdout };
    };
    const newest = ["--newest", "v0.32.0", "--newest-commit", tagged];
    for (const pin of [between, tip, older]) assert.deepEqual(run(pin, true).seen, ["main", ...newest, "--rehearsal", "--dev-commit", pin], `${name}: a DEV build`);
    assert.deepEqual(run(tagged, true).seen, ["tag", ...newest, "--rehearsal"], name);
    assert.deepEqual(run(unmerged, true).seen, ["tag", ...newest, "--rehearsal"], `${name}: a commit that is not on main is not accepted`);
    // A pilot branch that calls the workflow at @main or a commit gets that commit's tools; production never does.
    assert.deepEqual(run(tagged, true, unmerged).seen, ["feature", ...newest, "--rehearsal"], `${name}: the same commit as the workflow`);
    assert.deepEqual(run(tagged, false, unmerged).seen, ["tag", ...newest], name);
    // Production: never a commit, never main's tools, and a word when the workflow itself has no tag yet.
    const production = run(tip, false);
    assert.deepEqual(production.seen, ["tag", ...newest], name);
    assert.doesNotMatch(production.out, /::warning::/, name);
    assert.doesNotMatch(run(tagged, false, between).out, /::warning::/, `${name}: main moved, this workflow did not`);
    assert.match(run(tagged, false, tip).out, /::warning::This production run uses a release workflow that is not in ks-utility v0\.32\.0/, name);
  }
});

test("nothing here asks for a dev branch", () => {
  const root = fileURLToPath(new URL("../../", import.meta.url));
  const files = [".github/workflows", ".github/actions/tauri-dev-cache", ".github/actions/verify-installer", "typescript/tools", "scripts"].flatMap((d) => readdirSync(join(root, d), { withFileTypes: true }).filter((e) => e.isFile()).map((e) => join(d, e.name)));
  for (const f of files) assert.doesNotMatch(readFileSync(join(root, f), "utf8"), /origin\/dev\b|\[dev\]|@dev\b|branch dev\b|refs\/heads\/dev\b|ref: dev\b/, f);
});

test("a push to main is left out only when the pull request's run passed on the same tree", shell, () => {
  const tool = fileURLToPath(new URL("../../.github/tree-passed.sh", import.meta.url));
  const r = repo();
  r.commit("kotlin/a.kt");
  const before = r.git("rev-parse", "HEAD");
  r.git("checkout", "-q", "-b", "feat/x");
  r.commit("kotlin/b.kt");
  const head = r.commit("kotlin/c.kt");
  /** GitHub's squash of `from` onto main. */
  const squash = (from: string, onto = before) => r.git("commit-tree", `${from}^{tree}`, "-p", onto, "-m", "squash");
  const run = (sha: string, runs: object[] | null, env: Record<string, string> = {}) => {
    const temp = mkdtempSync(join(tmpdir(), "ks-trunk-"));
    writeFileSync(join(temp, "runs.json"), JSON.stringify({ workflow_runs: runs ?? [] }));
    writeFileSync(join(temp, "gh"), `#!/bin/sh\n${runs ? "" : "exit 1\n"}echo "$2" > "${temp}/asked"\njq -r "$4" "${temp}/runs.json"\n`);
    chmodSync(join(temp, "gh"), 0o755);
    const out = join(temp, "out");
    const p = spawnSync("bash", [tool, "ci.yml"], { cwd: r.dir, encoding: "utf8", env: { ...ID, PATH: `${temp}:${process.env.PATH}`, GITHUB_OUTPUT: out, GITHUB_REPOSITORY: "o/r", GITHUB_EVENT_NAME: "push", GITHUB_REF: "refs/heads/main", GITHUB_SHA: sha, BEFORE: before, ...env } });
    assert.equal(p.status, 0, p.stderr);
    return readFileSync(out, "utf8").trim();
  };
  const passed = (sha: string, conclusion = "success") => ({ conclusion, head_sha: sha, head_commit: { tree_id: r.git("rev-parse", `${sha}^{tree}`) } });
  const merged = squash(head);
  assert.equal(run(merged, [passed(head)]), "passed=true");
  assert.equal(run(head, [passed(head)]), "passed=true", "a fast-forward");
  assert.equal(run(merged, []), "passed=false", "no run");
  assert.equal(run(merged, [passed(head, "failure")]), "passed=false", "a failed run");
  assert.equal(run(merged, [passed(`${head}~1`)]), "passed=false", "another tree");
  assert.equal(run(merged, null), "passed=false", "an unreadable answer");
  assert.equal(run(merged, [passed(head)], { BEFORE: "0".repeat(40) }), "passed=false", "a rewritten main");
  assert.equal(run(merged, [passed(head)], { GITHUB_EVENT_NAME: "workflow_dispatch" }), "passed=false", "a run by hand");
  assert.equal(run(merged, [passed(head)], { GITHUB_EVENT_NAME: "pull_request", GITHUB_REF: "refs/pull/1/merge" }), "passed=false");
  // main moved after the branch left it: what the run tested was a merge, not this tree.
  const moved = r.git("commit-tree", `${before}^{tree}`, "-p", before, "-m", "main moved");
  assert.equal(run(squash(head, moved), [passed(head)], { BEFORE: moved }), "passed=false", "main had moved");
  // Only main writes the caches, so a change of the build files runs there.
  const deps = r.commit("rust/Cargo.lock");
  assert.equal(run(squash(deps), [passed(deps)]), "passed=false", "the caches' own files");
});

test("every engine workflow asks first, and runs on any answer but yes", () => {
  for (const name of ["app-update-ui", "applock-android", "archive-engine", "file-engine", "media-core", "playback-engine", "playback-ui"]) {
    const text = workflow(`${name}.yml`);
    assert.ok(text.includes(`\n  passed:\n    if: github.event_name == 'push'\n    permissions:\n      contents: read\n      actions: read\n    uses: ./.github/workflows/tree-passed.yml\n    with:\n      workflow: ${name}.yml\n`), name);
    for (const job of text.slice(text.indexOf("\njobs:\n")).split(/\n  (?=[\w-]+:\n)/).slice(1)) {
      if (/^(passed|macos|macos-runner):/.test(job)) continue;
      assert.match(job, /^[\w-]+:\n    needs: passed\n    if: \$\{\{ !cancelled\(\) && needs\.passed\.outputs\.passed != 'true' \}\}\n/, name);
    }
  }
  const ci = workflow("ci.yml");
  assert.ok(ci.indexOf("name: Commit identity") < ci.indexOf("tree-passed.sh ci.yml"), "main's own commits are always judged");
  assert.match(ci, /- id: what\n        if: steps\.tree\.outputs\.passed != 'true'\n/);
});
