// The push logic and the test runner of ks-utility-bump.yml (typescript/tools/bump-push.mjs,
// bump-test.sh, failure-class.mjs), run against disposable repositories that simulate what
// happens on a runner: main moving while the tests run, conflicts, identical updates.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { appendFileSync, chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
// @ts-ignore: a plain JavaScript module
import { bumpPush, moveWaits } from "../tools/bump-push.mjs";
// @ts-ignore: a plain JavaScript module
import { classify } from "../tools/failure-class.mjs";
import { fileURLToPath } from "node:url";

// bump-push.mjs runs git in this process's environment: give it a committer, as the workflow does
// with `git config user.name`, so the tests do not depend on the machine's own git identity.
Object.assign(process.env, {
  GIT_AUTHOR_NAME: "t", GIT_AUTHOR_EMAIL: "t@example.com", GIT_COMMITTER_NAME: "t", GIT_COMMITTER_EMAIL: "t@example.com",
  GIT_CONFIG_COUNT: "1", GIT_CONFIG_KEY_0: "protocol.file.allow", GIT_CONFIG_VALUE_0: "always",
});
const env = {
  ...process.env,
  GIT_AUTHOR_NAME: "t", GIT_AUTHOR_EMAIL: "t@example.com", GIT_COMMITTER_NAME: "t", GIT_COMMITTER_EMAIL: "t@example.com",
  GIT_CONFIG_COUNT: "1", GIT_CONFIG_KEY_0: "protocol.file.allow", GIT_CONFIG_VALUE_0: "always",
};
function git(cwd: string, ...args: string[]): string {
  const r = spawnSync("git", args, { cwd, env, encoding: "utf8" });
  assert.equal(r.status, 0, `git ${args.join(" ")}: ${r.stderr}`);
  return r.stdout.trim();
}
const tmp = () => mkdtempSync(join(tmpdir(), "ks-bump-"));
function put(dir: string, path: string, text: string) {
  mkdirSync(join(dir, path, ".."), { recursive: true });
  writeFileSync(join(dir, path), text);
}
const pin = (v: string) => `{"dependencies": {"ks-utility": "git+https://github.com/kslabs-apps/ks-utility.git#${v}"}}\n`;

/** A Tauri-style app: origin (bare) with main, the runner's clone, and a second clone that plays the app's other work. */
function tauriWorld() {
  const root = tmp();
  const origin = join(root, "origin.git");
  git(root, "init", "-q", "--bare", "-b", "main", origin);
  const seed = join(root, "seed");
  git(root, "clone", "-q", origin, seed);
  git(seed, "checkout", "-q", "-B", "main");
  put(seed, "package.json", pin("v0.29.0"));
  put(seed, "package-lock.json", '{"resolved": "v0.29.0"}\n');
  put(seed, "src/app.txt", "one\n");
  git(seed, "add", "."); git(seed, "commit", "-q", "-m", "init"); git(seed, "push", "-q", "origin", "main");
  const runner = join(root, "runner");
  git(root, "clone", "-q", "-b", "main", origin, runner);
  const other = join(root, "other");
  git(root, "clone", "-q", "-b", "main", origin, other);
  const record = join(root, "record.jsonl");
  const moveRunner = (v = "v0.30.0") => { put(runner, "package.json", pin(v)); put(runner, "package-lock.json", `{"resolved": "${v}"}\n`); };
  /** The app's own work lands on main meanwhile. */
  const concurrent = (file: string, text: string, msg = "work") => {
    git(other, "pull", "-q", "--rebase", "origin", "main");
    put(other, file, text);
    git(other, "add", "."); git(other, "commit", "-q", "-m", msg); git(other, "push", "-q", "origin", "main");
  };
  const at = (branch: string) => git(runner, "ls-remote", "origin", `refs/heads/${branch}`).split("\t")[0];
  /** main and the branch of the move on the server: what a refused move must leave alone. */
  const tip = () => `${at("main")} ${at("feat/ks-utility")}`;
  const treeOf = (rev: string) => git(runner, "rev-parse", `${rev}^{tree}`);
  const records = () => (existsSync(record) ? readFileSync(record, "utf8").trim().split("\n").filter(Boolean).map((l) => JSON.parse(l)) : []);
  return { root, origin, runner, other, record, moveRunner, concurrent, at, tip, treeOf, records };
}
const quiet = () => {};

/** A retest command that logs the tree it ran on and passes (or does what `then` says). */
function retestScript(root: string, extra = "") {
  const s = join(root, "retest.sh");
  writeFileSync(s, `#!/usr/bin/env bash\ncd "$1"\necho "$(git rev-parse HEAD^{tree})" >> "${root}/retests.log"\n${extra}\n`);
  chmodSync(s, 0o755);
  return s;
}
const retests = (root: string) => (existsSync(join(root, "retests.log")) ? readFileSync(join(root, "retests.log"), "utf8").trim().split("\n").filter(Boolean) : []);
const runWith = (script: string) => (_cmd: string, cwd: string) => spawnSync("bash", [script, cwd], { cwd, stdio: "inherit", env }).status ?? 1;

function push(w: ReturnType<typeof tauriWorld>, script: string | null, extra: Record<string, unknown> = {}) {
  return bumpPush({
    cwd: w.runner, kind: "tauri", message: "chore: move ks-utility to v0.30.0", retest: script ? "retest" : undefined,
    record: w.record, log: quiet, run: script ? runWith(script) : undefined, ...extra,
  });
}

// issue: KU-047
test("main has not moved: the tested tree is pushed and nothing is retested", () => {
  const w = tauriWorld();
  w.moveRunner();
  const script = retestScript(w.root);
  const r = push(w, script);
  assert.equal(r.result, "pushed");
  assert.equal(retests(w.root).length, 0);
  assert.equal(w.treeOf("origin/feat/ks-utility"), w.treeOf("HEAD"));
  assert.equal(w.at("main"), git(w.runner, "rev-parse", "HEAD~1"), "main itself is never pushed to");
  const rec = w.records();
  assert.deepEqual(rec.map((e: any) => e.event), ["tested", "pushed"]);
  assert.equal(rec[0].tree, rec[1].tree);
});

// issue: KU-047
test("main moved while the tests ran: the rebased tree is tested again and that tree is pushed", () => {
  const w = tauriWorld();
  w.moveRunner();
  w.concurrent("src/app.txt", "two\n");
  const script = retestScript(w.root);
  const r = push(w, script);
  assert.equal(r.result, "pushed");
  const seen = retests(w.root);
  assert.equal(seen.length, 1, "the rebased tree ran the tests once");
  const pushedTree = w.treeOf("origin/feat/ks-utility");
  assert.equal(seen[0], pushedTree, "the pushed tree is the tree the retest saw");
  assert.equal(git(w.runner, "show", "origin/feat/ks-utility:src/app.txt"), "two");
  assert.match(git(w.runner, "show", "origin/feat/ks-utility:package.json"), /v0\.30\.0/);
  assert.equal(git(w.runner, "rev-parse", "origin/feat/ks-utility~1"), git(w.other, "rev-parse", "HEAD"), "on top of the work that moved main");
  // every pushed tree has a passing test record
  const rec = w.records();
  const tested = new Set(rec.filter((e: any) => e.event === "tested").map((e: any) => e.tree));
  for (const e of rec.filter((x: any) => x.event === "pushed")) assert.ok(tested.has(e.tree), "pushed tree was tested");
  assert.notEqual(rec[0].tree, pushedTree, "the first tested tree was not the one pushed");
});

// issue: KU-047
test("main moves again while the rebased tree is tested: it is rebased and tested again", () => {
  const w = tauriWorld();
  w.moveRunner();
  w.concurrent("src/a.txt", "a\n");
  let n = 0;
  const script = retestScript(w.root);
  const run = (_c: string, cwd: string) => {
    if (++n === 1) w.concurrent("src/b.txt", "b\n", "more work"); // lands during the first retest
    return spawnSync("bash", [script, cwd], { cwd, stdio: "inherit", env }).status ?? 1;
  };
  const r = push(w, script, { run });
  assert.equal(r.result, "pushed");
  const seen = retests(w.root);
  assert.equal(seen.length, 2);
  assert.equal(seen[1], w.treeOf("origin/feat/ks-utility"), "the pushed tree is the last one tested");
  assert.equal(git(w.runner, "show", "origin/feat/ks-utility:src/b.txt"), "b");
});

// issue: KU-047
test("main that keeps moving is given up on: nothing is pushed", () => {
  const w = tauriWorld();
  w.moveRunner();
  w.concurrent("src/a.txt", "a\n");
  let n = 0;
  const script = retestScript(w.root);
  const run = (_c: string, cwd: string) => { w.concurrent(`src/m${++n}.txt`, "m\n", `work ${n}`); return spawnSync("bash", [script, cwd], { cwd, stdio: "inherit", env }).status ?? 1; };
  const r = push(w, script, { run, attempts: 2 });
  assert.equal(r.result, "failed");
  assert.equal(r.reason, "exhausted");
  assert.equal(n, 2);
  assert.equal(w.at("feat/ks-utility"), "", "the pin was never pushed");
});

// issue: KU-047
test("a conflict (main moved the pin elsewhere) pushes nothing and leaves a clean tree", () => {
  const w = tauriWorld();
  w.moveRunner("v0.30.0");
  git(w.other, "pull", "-q", "--rebase", "origin", "main");
  put(w.other, "package.json", pin("v0.29.5"));
  git(w.other, "add", "."); git(w.other, "commit", "-q", "-m", "someone moved the pin"); git(w.other, "push", "-q", "origin", "main");
  const before = w.tip();
  const script = retestScript(w.root);
  const r = push(w, script);
  assert.equal(r.result, "failed");
  assert.equal(r.reason, "conflict");
  assert.equal(w.tip(), before);
  assert.equal(retests(w.root).length, 0, "no tests on a tree that could not be made");
  assert.equal(git(w.runner, "status", "--porcelain"), "");
});

// issue: KU-047
test("an identical update is a no-op: main already has the pin, nothing is retested or pushed", () => {
  const w = tauriWorld();
  w.moveRunner();
  git(w.other, "pull", "-q", "--rebase", "origin", "main");
  put(w.other, "package.json", pin("v0.30.0")); put(w.other, "package-lock.json", '{"resolved": "v0.30.0"}\n');
  put(w.other, "src/app.txt", "later work\n");
  git(w.other, "add", "."); git(w.other, "commit", "-q", "-m", "the same move by hand, and work"); git(w.other, "push", "-q", "origin", "main");
  const before = w.tip();
  const script = retestScript(w.root);
  const r = push(w, script);
  assert.equal(r.result, "noop");
  assert.equal(w.tip(), before);
  assert.equal(retests(w.root).length, 0);
});

// issue: KU-047
test("a rebased tree that fails the tests is never pushed", () => {
  const w = tauriWorld();
  w.moveRunner();
  w.concurrent("src/app.txt", "breaks the pin\n");
  const before = w.tip();
  const script = retestScript(w.root, "exit 1");
  const r = push(w, script);
  assert.equal(r.result, "failed");
  assert.equal(r.reason, "retest-failed");
  assert.equal(w.tip(), before);
});

// issue: KU-047
test("without a way to retest, a moved main gets no push", () => {
  const w = tauriWorld();
  w.moveRunner();
  w.concurrent("src/a.txt", "a\n");
  const before = w.tip();
  const r = push(w, null);
  assert.equal(r.result, "failed");
  assert.equal(r.reason, "no-retest");
  assert.equal(w.tip(), before);
});

// issue: KU-047
test("lock files the retest rewrote are part of the tree that is pushed", () => {
  const w = tauriWorld();
  w.moveRunner();
  w.concurrent("src/a.txt", "a\n");
  const script = retestScript(w.root, `echo '{"resolved": "relocked"}' > package-lock.json`);
  const r = push(w, script);
  assert.equal(r.result, "pushed");
  assert.equal(git(w.runner, "show", "origin/feat/ks-utility:package-lock.json"), '{"resolved": "relocked"}');
  const rec = w.records();
  assert.equal(rec[rec.length - 1].tree, rec[rec.length - 2].tree, "pushed tree = last tested tree");
  assert.equal(git(w.runner, "status", "--porcelain"), "");
});

// issue: KU-047
test("a push that the server refuses is tried again from a fresh look", () => {
  const w = tauriWorld();
  w.moveRunner();
  const hook = join(w.origin, "hooks", "pre-receive");
  writeFileSync(hook, `#!/bin/sh\nf="${w.root}/refused"\nif [ ! -e "$f" ]; then : > "$f"; echo "simulated race" >&2; exit 1; fi\n`);
  chmodSync(hook, 0o755);
  const r = push(w, retestScript(w.root));
  assert.equal(r.result, "pushed");
  assert.match(git(w.runner, "show", "origin/feat/ks-utility:package.json"), /v0\.30\.0/);
});

// issue: KU-047
test("nothing to commit is refused, not pushed", () => {
  const w = tauriWorld();
  const r = push(w, retestScript(w.root));
  assert.equal(r.result, "failed");
  assert.equal(r.reason, "nothing-to-commit");
});

// issue: KU-047
test("a Kotlin app: a moved main is retested and the submodule pointer pushed", () => {
  const root = tmp();
  const lib = join(root, "lib");
  mkdirSync(lib);
  git(lib, "init", "-q", "-b", "main");
  put(lib, "a.txt", "1\n"); git(lib, "add", "."); git(lib, "commit", "-q", "-m", "v1");
  const v1 = git(lib, "rev-parse", "HEAD");
  put(lib, "a.txt", "2\n"); git(lib, "commit", "-q", "-am", "v2");
  const v2 = git(lib, "rev-parse", "HEAD");
  const origin = join(root, "origin.git");
  git(root, "init", "-q", "--bare", "-b", "main", origin);
  const seed = join(root, "seed");
  git(root, "clone", "-q", origin, seed);
  git(seed, "checkout", "-q", "-B", "main");
  git(seed, "submodule", "add", "-q", lib, "ks-utility");
  git(join(seed, "ks-utility"), "checkout", "-q", v1);
  put(seed, "src/app.txt", "one\n");
  git(seed, "add", "."); git(seed, "commit", "-q", "-m", "init"); git(seed, "push", "-q", "origin", "main");
  const runner = join(root, "runner");
  git(root, "clone", "-q", "--recurse-submodules", "-b", "main", origin, runner);
  const other = join(root, "other");
  git(root, "clone", "-q", "-b", "main", origin, other);
  git(join(runner, "ks-utility"), "checkout", "-q", v2); // the move
  put(other, "src/app.txt", "two\n"); git(other, "add", "."); git(other, "commit", "-q", "-m", "work"); git(other, "push", "-q", "origin", "main");
  const script = retestScript(root);
  const r = bumpPush({ cwd: runner, kind: "kotlin", message: "chore: move ks-utility to v2", retest: "x", log: quiet, run: runWith(script), record: join(root, "rec.jsonl") });
  assert.equal(r.result, "pushed");
  assert.equal(retests(root).length, 1);
  assert.match(git(runner, "ls-tree", "origin/feat/ks-utility", "ks-utility"), new RegExp(v2));
  assert.equal(git(runner, "show", "origin/feat/ks-utility:src/app.txt"), "two");
});

test("a newer tag replaces the branch of the move; someone's own commits on it are never overwritten", () => {
  const w = tauriWorld();
  w.moveRunner();
  assert.equal(push(w, retestScript(w.root)).result, "pushed");
  git(w.runner, "reset", "-q", "--hard", "origin/main");
  w.moveRunner("v0.31.0");
  assert.equal(push(w, retestScript(w.root), { message: "chore: move ks-utility to v0.31.0" }).result, "pushed");
  assert.match(git(w.runner, "show", "origin/feat/ks-utility:package.json"), /v0\.31\.0/);
  assert.equal(git(w.runner, "rev-list", "--count", "origin/main..origin/feat/ks-utility"), "1", "one commit, not a pile");

  git(w.other, "fetch", "-q", "origin"); git(w.other, "checkout", "-q", "feat/ks-utility");
  put(w.other, "src/app.txt", "what the new tag needs\n");
  git(w.other, "commit", "-q", "-am", "fix: use the new helper"); git(w.other, "push", "-q", "origin", "feat/ks-utility");
  const before = w.tip();
  git(w.runner, "reset", "-q", "--hard", "origin/main");
  w.moveRunner("v0.32.0");
  const r = push(w, retestScript(w.root), { message: "chore: move ks-utility to v0.32.0" });
  assert.deepEqual([r.result, r.reason], ["failed", "edited"]);
  assert.equal(w.tip(), before);
});

test("a move that already waits for its merge is not tested again, until main or the tag moves", () => {
  const w = tauriWorld();
  const waits = () => moveWaits({ cwd: w.runner, kind: "tauri", log: quiet });
  w.moveRunner();
  assert.equal(waits(), false, "no branch yet");
  push(w, retestScript(w.root));
  const again = (v?: string) => { git(w.runner, "fetch", "-q", "origin"); git(w.runner, "reset", "-q", "--hard", "origin/main"); w.moveRunner(v); };
  again();
  assert.equal(waits(), true);
  again("v0.31.0");
  assert.equal(waits(), false, "a newer tag");
  w.concurrent("src/app.txt", "two\n");
  again();
  assert.equal(waits(), false, "main moved: the branch is made again on its tip");
});

test("the tests never see the credentials of the push", () => {
  const w = tauriWorld();
  w.moveRunner();
  w.concurrent("src/a.txt", "a\n");
  const tool = fileURLToPath(new URL("../tools/bump-push.mjs", import.meta.url));
  const r = spawnSync(process.execPath, [tool, "push", "--kind", "tauri", "--message", "chore: move ks-utility to v0.30.0", "--retest", `env > "${w.root}/seen"`], { cwd: w.runner, encoding: "utf8", env: { ...env, PUSH_TOKEN: "secret-1", GH_TOKEN: "secret-2" } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const seen = readFileSync(join(w.root, "seen"), "utf8");
  assert.match(seen, /^PATH=/m);
  assert.doesNotMatch(seen, /secret-|GIT_CONFIG_/);
});

// --- the workflow around it -----------------------------------------------------------------

const bump = readFileSync(new URL("../../.github/workflows/ks-utility-bump.yml", import.meta.url), "utf8");
const part = (name: string) => bump.slice(bump.indexOf(`# ${name} script: begin`), bump.indexOf(`# ${name} script: end`));

test("the move goes through a pull request into main, and asks for no permission the callers do not give", () => {
  assert.match(bump, /ref: main\n/);
  assert.match(bump, /persist-credentials: false/);
  assert.match(bump, /\n    permissions:\n      contents: write\n      issues: write\n    env:\n/);
  assert.match(bump, /KS_APPS_DISPATCH_TOKEN:\n        description: [^\n]*\n        required: false/);
  // The owner's token is in the two steps that push and open the pull request, never where the app's code runs.
  for (const s of bump.slice(bump.indexOf("\njobs:")).split("\n      - ").filter((s) => /secrets\./.test(s))) assert.match(s, /^name: (Commit and push the branch|Open or update the pull request)\n/);
});

test("the pull request is the owner's; without a token that may open it, an issue gives the link", { skip: process.platform === "win32" }, () => {
  const run = (token: string, open = "", prFails = false) => {
    const dir = tmp();
    writeFileSync(join(dir, "gh"), `#!/bin/sh\necho "$GH_TOKEN $*" >> "${dir}/log"\ncase "$1 $2" in "pr list") echo "${open}";; "pr create"|"pr edit") exit ${prFails ? 1 : 0};; esac\n`);
    chmodSync(join(dir, "gh"), 0o755);
    const r = spawnSync("bash", ["-eo", "pipefail", "-c", part("pull-request")], { cwd: dir, encoding: "utf8", env: { PATH: `${dir}:${process.env.PATH}`, OWNER_TOKEN: token, GH_TOKEN: "bot", KS_TAG: "v0.32.0", KS_RUN: "https://run", GITHUB_SERVER_URL: "https://github.com", GITHUB_REPOSITORY: "o/app" } });
    assert.equal(r.status, 0, r.stdout + r.stderr);
    return readFileSync(join(dir, "log"), "utf8");
  };
  assert.match(run("owner"), /^owner pr create --base main --head feat\/ks-utility --title chore: move ks-utility to v0\.32\.0 /m);
  assert.doesNotMatch(run("owner"), /issue/);
  assert.match(run("owner", "7"), /^owner pr edit 7 /m);
  assert.doesNotMatch(run("owner", "7"), /pr create|issue/);
  const without = run("");
  assert.doesNotMatch(without, / pr /, "never a pull request by github-actions[bot]");
  assert.match(without, /^bot issue create [\s\S]*https:\/\/github\.com\/o\/app\/compare\/main\.\.\.feat\/ks-utility\?expand=1/m);
  assert.match(run("owner", "", true), /^bot issue create /m, "a token without the permission");
});

test("a Tauri app's commit pin becomes the tag that holds it; one ahead of the tag stays", { skip: process.platform === "win32" }, () => {
  const root = tmp();
  const tools = join(root, "ks-utility-tools");
  mkdirSync(tools);
  git(tools, "init", "-q", "-b", "main");
  const commit = (m: string) => { git(tools, "commit", "-q", "--allow-empty", "-m", m); return git(tools, "rev-parse", "HEAD"); };
  const held = commit("between two tags"); commit("release"); git(tools, "tag", "v0.32.0"); const ahead = commit("after the tag");
  mkdirSync(join(tools, "typescript/tools"), { recursive: true });
  writeFileSync(join(tools, "typescript/tools/bump-push.mjs"), "process.exit(1);\n"); // nothing waits
  const move = (npm: string, cargo: string) => {
    const app = mkdtempSync(join(root, "app-"));
    git(app, "init", "-q", "-b", "main");
    put(app, "package.json", pin(npm));
    put(app, "src-tauri/Cargo.toml", `[dependencies]\nks-utility = { git = "https://github.com/kslabs-apps/ks-utility", ${cargo} }\nserde = { git = "x", tag = "v1.0.0" }\n`);
    git(app, "add", "."); git(app, "commit", "-q", "-m", "init");
    const out = join(app, "../out"); writeFileSync(out, "");
    const r = spawnSync("bash", ["-eo", "pipefail", "-c", part("move")], { cwd: app, encoding: "utf8", env: { ...env, KS_KIND: "tauri", KS_TAG: "v0.32.0", RUNNER_TEMP: root, GITHUB_OUTPUT: out } });
    assert.equal(r.status, 0, r.stdout + r.stderr);
    return [readFileSync(out, "utf8").trim(), readFileSync(join(app, "package.json"), "utf8"), readFileSync(join(app, "src-tauri/Cargo.toml"), "utf8")];
  };
  for (const [npm, cargo] of [[held, `rev = "${held.slice(0, 7)}"`], ["v0.31.2", 'tag = "v0.31.2"']]) {
    const [out, pkg, toml] = move(npm, cargo);
    assert.equal(out, "changed=true");
    assert.equal(pkg, pin("v0.32.0"));
    assert.match(toml, /ks-utility = \{ git = "[^"]*", tag = "v0\.32\.0" \}\nserde = \{ git = "x", tag = "v1\.0\.0" \}/);
  }
  const [out, pkg] = move(ahead, `rev = "${ahead}"`);
  assert.equal(out, "changed=false");
  assert.equal(pkg, pin(ahead));
});

// --- the test runner and the classifier -----------------------------------------------------

const here = (p: string) => fileURLToPath(new URL(`../tools/${p}`, import.meta.url));
function runner(testCmd: string, extraEnv: Record<string, string> = {}, cwd = process.cwd()) {
  const dir = tmp();
  const out = join(dir, "output");
  writeFileSync(out, "");
  const r = spawnSync("bash", [here("bump-test.sh")], {
    cwd, encoding: "utf8",
    env: { ...process.env, KS_TEST: testCmd, KS_TEST_LOG: join(dir, "tests.log"), KS_RETRY_SLEEP: "0 0", GITHUB_OUTPUT: out, GRADLE_USER_HOME: join(dir, "gh"), ...extraEnv },
  });
  return { status: r.status, text: r.stdout + r.stderr, out: readFileSync(out, "utf8"), dir };
}
const countingTest = (dir0: string, failures: number, message: string) => {
  const c = join(dir0, "count");
  return `n=$(cat ${c} 2>/dev/null || echo 0); n=$((n+1)); echo $n > ${c}; if [ $n -le ${failures} ]; then echo '${message}'; exit 1; fi; echo passed`;
};

// issue: KU-047
test("a download failure is retried and the second run decides", () => {
  const d = tmp();
  const r = runner(countingTest(d, 1, "Could not resolve plugin artifact org.jetbrains.kotlin.jvm"));
  assert.equal(r.status, 0, r.text);
  assert.equal(readFileSync(join(d, "count"), "utf8").trim(), "2");
});

// issue: KU-047
test("a download failure that repeats is retried at most twice and named as a download", () => {
  const d = tmp();
  const r = runner(countingTest(d, 99, "Could not GET 'https://repo.maven.apache.org/x': Read timed out"));
  assert.equal(r.status, 1);
  assert.equal(readFileSync(join(d, "count"), "utf8").trim(), "3");
  assert.match(r.out, /download=true/);
});

// issue: KU-047
test("a failing test is not retried", () => {
  const d = tmp();
  const r = runner(countingTest(d, 99, "SomeTest > works() FAILED\n    java.lang.AssertionError: expected 1"));
  assert.equal(r.status, 1);
  assert.equal(readFileSync(join(d, "count"), "utf8").trim(), "1");
  assert.doesNotMatch(r.out, /download=true/);
});

// issue: KU-047
test("on a retry Gradle is asked for stack traces, so the cause of a resolution failure is in the log", () => {
  const d = tmp();
  const gh = join(d, "gh");
  mkdirSync(gh, { recursive: true });
  writeFileSync(join(gh, "gradle.properties"), "x=1\n");
  const r = runner(countingTest(d, 1, "Could not resolve plugin artifact"), { GRADLE_USER_HOME: gh });
  assert.equal(r.status, 0);
  assert.match(readFileSync(join(gh, "gradle.properties"), "utf8"), /org\.gradle\.logging\.stacktrace=all/);
});

// issue: KU-047
test("the classifier: dependency-resolution failures are eligible, anything the tree did is not", () => {
  const plugin = "Plugin [id: 'org.jetbrains.kotlin.jvm', version: '2.4.21', apply: false] was not found in any of the following sources:\n- Plugin Repositories (could not resolve plugin artifact 'org.jetbrains.kotlin.jvm:org.jetbrains.kotlin.jvm.gradle.plugin:2.4.21')";
  assert.equal(classify(plugin), "dependency-resolution", "ks-zipextractor run 49313746892 and ks-jaiplayer run 49228174241");
  assert.equal(classify("Could not GET 'https://plugins.gradle.org/m2/x'. Received status code 503 from server"), "dependency-resolution");
  assert.equal(classify("npm error code ECONNRESET"), "dependency-resolution");
  assert.equal(classify("error: failed to download from `https://index.crates.io/x`"), "dependency-resolution");
  // deterministic errors win, even when the log also mentions a timeout
  assert.equal(classify("e: file:///a/B.kt:3:5 Unresolved reference: foo\nRead timed out"), "deterministic");
  assert.equal(classify("FooTest > bar() FAILED\n java.lang.AssertionError\nConnection reset"), "deterministic");
  assert.equal(classify("error[E0425]: cannot find value `x`\nspurious network error"), "deterministic");
  assert.equal(classify("apksigner: Keystore was tampered with, or password was incorrect"), "deterministic");
  assert.equal(classify("SHA256SUMS verification failed for app.apk"), "deterministic");
  assert.equal(classify("Could not find com.example:missing:1.0.\nCould not resolve all files"), "deterministic", "an artifact that does not exist is not a network error");
  assert.equal(classify("Could not GET 'https://x'. Received status code 404 from server"), "deterministic");
  assert.equal(classify("something else went wrong"), "other");
  assert.equal(classify(""), "other");
});

// issue: KU-077
test("a retry starts a fresh Gradle, and a download that never works says what the repositories answered", () => {
  const app = tmp();
  writeFileSync(join(app, "gradlew"), `#!/usr/bin/env bash
echo "$*" >> "${app}/calls"
case "$*" in
  *--debug*) echo "noise"; echo "[DEBUG] HTTP 429: https://repo.maven.apache.org/maven2/x.pom"; echo "[DEBUG] HTTP 429: https://repo.maven.apache.org/maven2/x.pom"; exit 1 ;;
  --stop) exit 0 ;;
esac
echo "Plugin [id: 'org.jetbrains.kotlin.jvm', version: '2.4.21', apply: false] was not found in any of the following sources:"; exit 1
`);
  chmodSync(join(app, "gradlew"), 0o755);
  const r = runner(`./gradlew check`, {}, app);
  assert.equal(r.status, 1, r.text);
  assert.equal(readFileSync(join(app, "calls"), "utf8"), "check\n--stop\ncheck\n--stop\ncheck\n--no-daemon --debug help\n");
  assert.match(r.text, /What the repositories answered:\n\s+2 HTTP 429: https:\/\/repo\.maven\.apache\.org/);
  assert.doesNotMatch(r.text, /noise/);
  assert.match(r.out, /download=true/);
});

// issue: KU-047
test("the workflow hands the push to bump-push.mjs and the tests to bump-test.sh", () => {
  const wf = readFileSync(new URL("../../.github/workflows/ks-utility-bump.yml", import.meta.url), "utf8");
  assert.match(wf, /bump-push\.mjs" push/);
  assert.match(wf, /bump-test\.sh/);
  assert.match(wf, /--retest/);
  assert.doesNotMatch(wf, /git push origin HEAD:dev/, "no unretested push loop is left in the workflow");
  assert.doesNotMatch(wf, /rebase\.autoStash/);
});
