#!/usr/bin/env node
// The push step of ks-utility-bump.yml (AST-024, KU-047): never offer a tree that did not pass the
// app's tests, and never push to main. Node's standard library and git only.
//
//   node bump-push.mjs push --kind kotlin|tauri --message "chore: move ks-utility to v0.31.0" \
//        --retest "bash tests.sh" [--remote origin] [--base main] [--branch feat/ks-utility] [--attempts 3] [--record file]
//   node bump-push.mjs waiting --kind kotlin|tauri [--remote origin] [--branch feat/ks-utility]
//
// `push` runs in the app's checkout after the pin was moved and the tests passed on the working
// tree. It commits only the pin and its lock files, and then:
//
//   * main is where the tests started (the commit's parent is the remote's tip): the commit becomes
//     the branch `feat/ks-utility`, the one branch of every move, for a pull request into main.
//   * main moved: when it already has the same pin, nothing is pushed (an identical update is a
//     no-op); otherwise the commit is rebased onto the new tip (a conflict stops, nothing is
//     pushed), the tests run again on the rebased tree (`--retest`; failing stops, nothing is
//     pushed), the lock files the tests touched are folded in, and only then the push is tried.
//
// So the pushed tree is always one a test run has seen: after every change of the base the tree
// is retested, and the push is made only from the tree the last passing run saw. `--record` keeps
// one JSON line per event (tested, pushed, noop) so a test can compare the two.
//
// The branch is replaced, with a lease, only while it holds nothing but such a move: commits someone
// added to it are never overwritten.
//
// `waiting`, after the pin was moved and before the tests: exit 0 when the branch already offers this
// very move on main's tip (or with commits of someone's own on top), so there is nothing to test.
//
// `push` exits 0: pushed, or nothing to push; 1: refused. With GITHUB_OUTPUT set it writes
// `result=pushed|noop|failed` and, when failed, `reason=conflict|retest-failed|exhausted|edited|nothing-to-commit|no-retest`.

import { spawnSync } from "node:child_process";
import { appendFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

function git(args, { cwd, allowFail = false, input } = {}) {
  const r = spawnSync("git", args, { cwd, encoding: "utf8", input, stdio: ["pipe", "pipe", "pipe"] });
  if (r.status !== 0 && !allowFail) {
    throw new Error(`git ${args.join(" ")} failed (${r.status}): ${(r.stderr || r.stdout).trim()}`);
  }
  return { ok: r.status === 0, out: (r.stdout ?? "").trim(), err: (r.stderr ?? "").trim() };
}

/** The files a pin move may change, staged: the submodule (Kotlin) or the manifests and locks (Tauri). */
export function stagePin(kind, cwd) {
  if (kind === "kotlin") {
    git(["add", "--", "ks-utility"], { cwd });
    return;
  }
  const listed = git(["ls-files", "-m", "--", "*package.json", "*package-lock.json", "*Cargo.toml", "*Cargo.lock"], { cwd }).out;
  const files = listed.split("\n").filter(Boolean);
  if (files.length) git(["add", "--", ...files], { cwd });
}

const MOVE = /^chore: move ks-(?:core|utility) to /;

/** Fetches the branch of the move: { tip } (empty when there is none) and whether someone else's commits are on it. */
function branchState(cwd, remote, base, branch) {
  const ref = `refs/remotes/${remote}/${branch}`;
  const there = git(["ls-remote", remote, `refs/heads/${branch}`], { cwd }).out;
  if (!there) return { tip: "", edited: false };
  git(["fetch", "-q", remote, `+refs/heads/${branch}:${ref}`], { cwd });
  const subjects = git(["log", "--no-merges", "--format=%s", `${base}..${ref}`], { cwd }).out.split("\n").filter(Boolean);
  return { tip: git(["rev-parse", ref], { cwd }).out, edited: subjects.some((s) => !MOVE.test(s)) };
}

/** Is the move in the working tree already offered by the branch? */
export function moveWaits({ cwd, kind, remote = "origin", branch = "feat/ks-utility", log = console.log }) {
  const { tip, edited } = branchState(cwd, remote, "HEAD", branch);
  if (!tip) return false;
  const files = kind === "kotlin" ? ["ks-utility"] : git(["ls-files", "-m", "--", "*package.json", "*Cargo.toml"], { cwd }).out.split("\n").filter(Boolean);
  const samePin = files.length > 0 && git(["diff", "--quiet", tip, "--", ...files], { cwd, allowFail: true }).ok;
  const current = git(["merge-base", "--is-ancestor", "HEAD", tip], { cwd, allowFail: true }).ok;
  if (!samePin || !(current || edited)) return false;
  log(`::notice::${branch} already offers this move${edited ? ", with commits of its own" : ""}; nothing to do until it is merged.`);
  return true;
}

function emit(record, event) {
  if (record) appendFileSync(record, JSON.stringify(event) + "\n");
}

function setOutput(kv) {
  const f = process.env.GITHUB_OUTPUT;
  if (!f) return;
  for (const [k, v] of Object.entries(kv)) appendFileSync(f, `${k}=${v}\n`);
}

/**
 * Commits the staged pin move and pushes it under the rule above. Returns
 * { result: "pushed" | "noop" | "failed", reason?, pushedTree?, attempts }.
 */
export function bumpPush({ cwd, kind, message, retest, remote = "origin", base = "main", branch = "feat/ks-utility", attempts = 3, record, log = console.log, run = defaultRun }) {
  const fail = (reason, text) => {
    log(`::error::${text}`);
    return { result: "failed", reason };
  };
  stagePin(kind, cwd);
  if (!git(["diff", "--cached", "--name-only"], { cwd }).out) {
    return fail("nothing-to-commit", "nothing to commit after the move");
  }
  git(["commit", "-q", "-m", message], { cwd });
  let tested = git(["rev-parse", "HEAD^{tree}"], { cwd }).out;
  emit(record, { event: "tested", tree: tested, by: "first run" });
  const changed = git(["diff", "--name-only", "HEAD~1", "HEAD"], { cwd }).out.split("\n").filter(Boolean);

  for (let attempt = 1; attempt <= attempts + 1; attempt++) {
    git(["fetch", "-q", remote, `+refs/heads/${base}:refs/remotes/${remote}/${base}`], { cwd });
    const tip = git(["rev-parse", `${remote}/${base}`], { cwd }).out;
    const parent = git(["rev-parse", "HEAD~1"], { cwd }).out;
    if (tip === parent) {
      // The tested tree is the tree to push: nothing changed under it since the tests ran.
      const tree = git(["rev-parse", "HEAD^{tree}"], { cwd }).out;
      if (tree !== tested) return fail("exhausted", "the tree to push is not the tree the tests saw; nothing was pushed");
      const old = branchState(cwd, remote, `${remote}/${base}`, branch);
      if (old.edited) return fail("edited", `${branch} holds commits that are not this move; merge it or delete it, then run the move again.`);
      if (git(["push", "-q", `--force-with-lease=refs/heads/${branch}:${old.tip}`, remote, `HEAD:refs/heads/${branch}`], { cwd, allowFail: true }).ok) {
        emit(record, { event: "pushed", tree, commit: git(["rev-parse", "HEAD"], { cwd }).out });
        log(`::notice::${message.replace(/^chore: /, "")} pushed to ${branch}.`);
        return { result: "pushed", pushedTree: tree, attempts: attempt };
      }
      log(`::warning::the push to ${branch} was refused; looking at ${base} and ${branch} again.`);
      continue;
    }
    // main moved while the tests ran.
    const same = changed.length > 0 && git(["diff", "--quiet", `${remote}/${base}`, "HEAD", "--", ...changed], { cwd, allowFail: true }).ok;
    if (same) {
      emit(record, { event: "noop", why: "the same pin is already on the base" });
      log(`::notice::${base} already has this move; nothing to push.`);
      return { result: "noop", attempts: attempt };
    }
    if (attempt > attempts) break;
    git(["reset", "-q", "--hard", "HEAD"], { cwd });
    if (!git(["rebase", "-q", `${remote}/${base}`], { cwd, allowFail: true }).ok) {
      git(["rebase", "--abort"], { cwd, allowFail: true });
      return fail("conflict", `${base} changed the ks-utility pin or its lock files while the tests ran; move it by hand.`);
    }
    if (git(["rev-parse", "HEAD"], { cwd }).out === git(["rev-parse", `${remote}/${base}`], { cwd }).out) {
      emit(record, { event: "noop", why: "the move is already in the base" });
      log(`::notice::${base} already has this move; nothing to push.`);
      return { result: "noop", attempts: attempt };
    }
    if (!retest) return fail("no-retest", `${base} moved while the tests ran and no retest command was given; nothing was pushed.`);
    log(`::notice::${base} moved while the tests ran: testing the rebased tree (attempt ${attempt} of ${attempts}).`);
    if (run(retest, cwd) !== 0) return fail("retest-failed", `the rebased tree failed the tests; nothing was pushed.`);
    // Lock files the tests rewrote belong to the tree they passed on.
    stagePin(kind, cwd);
    if (git(["diff", "--cached", "--name-only"], { cwd }).out) git(["commit", "-q", "--amend", "--no-edit"], { cwd });
    tested = git(["rev-parse", "HEAD^{tree}"], { cwd }).out;
    emit(record, { event: "tested", tree: tested, by: `retest ${attempt}` });
  }
  return fail("exhausted", `${base} kept moving; nothing was pushed.`);
}

function defaultRun(cmd, cwd) {
  // The tests run the app's and its dependencies' code: not with the credentials of the push.
  const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(GH_TOKEN|PUSH_TOKEN|GIT_CONFIG_)/.test(k)));
  return spawnSync("bash", ["-c", cmd], { cwd, env, stdio: "inherit" }).status ?? 1;
}

function main(argv) {
  const [command, ...rest] = argv;
  const opt = {};
  for (let i = 0; i < rest.length; i += 2) opt[rest[i].replace(/^--/, "")] = rest[i + 1];
  if (!(command === "push" && opt.message) && command !== "waiting") {
    console.error("usage: bump-push.mjs push --kind kotlin|tauri --message <commit message> [--retest <command>] [--remote origin] [--base main] [--branch feat/ks-utility] [--attempts 3] [--record file]\n       bump-push.mjs waiting --kind kotlin|tauri [--remote origin] [--branch feat/ks-utility]");
    return 2;
  }
  if (opt.kind !== "kotlin" && opt.kind !== "tauri") {
    console.error("kind must be kotlin or tauri");
    return 2;
  }
  if (command === "waiting") return moveWaits({ cwd: process.cwd(), kind: opt.kind, remote: opt.remote, branch: opt.branch }) ? 0 : 1;
  const r = bumpPush({
    cwd: process.cwd(),
    kind: opt.kind,
    message: opt.message,
    retest: opt.retest,
    remote: opt.remote,
    base: opt.base,
    branch: opt.branch,
    attempts: opt.attempts ? Number(opt.attempts) : undefined,
    record: opt.record,
  });
  setOutput({ result: r.result, ...(r.reason ? { reason: r.reason } : {}) });
  return r.result === "failed" ? 1 : 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
