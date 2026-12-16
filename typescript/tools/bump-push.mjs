#!/usr/bin/env node
// The push step of ks-utility-bump.yml (AST-024, KU-047): never push a tree that did not pass the
// app's tests. Node's standard library and git only.
//
//   node bump-push.mjs push --kind kotlin|tauri --message "chore: move ks-utility to v0.31.0" \
//        --retest "bash tests.sh" [--remote origin] [--branch dev] [--attempts 3] [--record file]
//
// Run in the app's checkout after the pin was moved and the tests passed on the working tree.
// It commits only the pin and its lock files, and then:
//
//   * dev is where the tests started (the commit's parent is the remote's tip): push. Git refuses
//     the push when dev moved in the meantime, and the loop goes round again.
//   * dev moved: when it already has the same pin, nothing is pushed (an identical update is a
//     no-op); otherwise the commit is rebased onto the new tip (a conflict stops, nothing is
//     pushed), the tests run again on the rebased tree (`--retest`; failing stops, nothing is
//     pushed), the lock files the tests touched are folded in, and only then the push is tried.
//
// So the pushed tree is always one a test run has seen: after every change of the base the tree
// is retested, and the push is made only from the tree the last passing run saw. `--record` keeps
// one JSON line per event (tested, pushed, noop) so a test can compare the two.
//
// Exit 0: pushed, or nothing to push. Exit 1: refused. With GITHUB_OUTPUT set it writes
// `result=pushed|noop|failed` and, when failed, `reason=conflict|retest-failed|exhausted|nothing-to-commit|no-retest`.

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
export function bumpPush({ cwd, kind, message, retest, remote = "origin", branch = "dev", attempts = 3, record, log = console.log, run = defaultRun }) {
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
    git(["fetch", "-q", remote, branch], { cwd });
    const tip = git(["rev-parse", `${remote}/${branch}`], { cwd }).out;
    const parent = git(["rev-parse", "HEAD~1"], { cwd }).out;
    if (tip === parent) {
      // The tested tree is the tree to push: nothing changed under it since the tests ran.
      const tree = git(["rev-parse", "HEAD^{tree}"], { cwd }).out;
      if (tree !== tested) return fail("exhausted", "the tree to push is not the tree the tests saw; nothing was pushed");
      if (git(["push", "-q", remote, `HEAD:${branch}`], { cwd, allowFail: true }).ok) {
        emit(record, { event: "pushed", tree, commit: git(["rev-parse", "HEAD"], { cwd }).out });
        log(`::notice::${message.replace(/^chore: /, "")} pushed to ${branch}.`);
        return { result: "pushed", pushedTree: tree, attempts: attempt };
      }
      log(`::warning::the push was refused (${branch} moved); looking at ${branch} again.`);
      continue;
    }
    // dev moved while the tests ran.
    const same = changed.length > 0 && git(["diff", "--quiet", `${remote}/${branch}`, "HEAD", "--", ...changed], { cwd, allowFail: true }).ok;
    if (same) {
      emit(record, { event: "noop", why: "the same pin is already on dev" });
      log(`::notice::${branch} already has this move; nothing to push.`);
      return { result: "noop", attempts: attempt };
    }
    if (attempt > attempts) break;
    git(["reset", "-q", "--hard", "HEAD"], { cwd });
    if (!git(["rebase", "-q", `${remote}/${branch}`], { cwd, allowFail: true }).ok) {
      git(["rebase", "--abort"], { cwd, allowFail: true });
      return fail("conflict", `${branch} changed the ks-utility pin or its lock files while the tests ran; move it by hand.`);
    }
    if (git(["rev-parse", "HEAD"], { cwd }).out === git(["rev-parse", `${remote}/${branch}`], { cwd }).out) {
      emit(record, { event: "noop", why: "the move is already in dev" });
      log(`::notice::${branch} already has this move; nothing to push.`);
      return { result: "noop", attempts: attempt };
    }
    if (!retest) return fail("no-retest", `${branch} moved while the tests ran and no retest command was given; nothing was pushed.`);
    log(`::notice::${branch} moved while the tests ran: testing the rebased tree (attempt ${attempt} of ${attempts}).`);
    if (run(retest, cwd) !== 0) return fail("retest-failed", `the rebased tree failed the tests; nothing was pushed.`);
    // Lock files the tests rewrote belong to the tree they passed on.
    stagePin(kind, cwd);
    if (git(["diff", "--cached", "--name-only"], { cwd }).out) git(["commit", "-q", "--amend", "--no-edit"], { cwd });
    tested = git(["rev-parse", "HEAD^{tree}"], { cwd }).out;
    emit(record, { event: "tested", tree: tested, by: `retest ${attempt}` });
  }
  return fail("exhausted", `${branch} kept moving; nothing was pushed.`);
}

function defaultRun(cmd, cwd) {
  return spawnSync("bash", ["-c", cmd], { cwd, stdio: "inherit" }).status ?? 1;
}

function main(argv) {
  const [command, ...rest] = argv;
  const opt = {};
  for (let i = 0; i < rest.length; i += 2) opt[rest[i].replace(/^--/, "")] = rest[i + 1];
  if (command !== "push" || !opt.kind || !opt.message) {
    console.error("usage: bump-push.mjs push --kind kotlin|tauri --message <commit message> [--retest <command>] [--remote origin] [--branch dev] [--attempts 3] [--record file]");
    return 2;
  }
  if (opt.kind !== "kotlin" && opt.kind !== "tauri") {
    console.error("kind must be kotlin or tauri");
    return 2;
  }
  const r = bumpPush({
    cwd: process.cwd(),
    kind: opt.kind,
    message: opt.message,
    retest: opt.retest,
    remote: opt.remote,
    branch: opt.branch,
    attempts: opt.attempts ? Number(opt.attempts) : undefined,
    record: opt.record,
  });
  setOutput({ result: r.result, ...(r.reason ? { reason: r.reason } : {}) });
  return r.result === "failed" ? 1 : 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
