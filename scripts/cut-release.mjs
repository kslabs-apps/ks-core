#!/usr/bin/env node
// Cuts a ks-utility release: the annotated tag, and the branch `release` (which every app calls the
// shared workflows at) moved to the same commit, in one atomic push: both or neither.
//
//   node scripts/cut-release.mjs vX.Y.Z           checks, and says what would be pushed
//   node scripts/cut-release.mjs vX.Y.Z --push    the same checks, then tags and pushes
//
// Run it on main, after the owner approved the release. It refuses unless the checked-out commit is
// origin's main, CI is green on it, CHANGELOG.md there has the dated version, the tag is new and
// higher than every other, and `release` only moves forward. The first tag makes `release`.
// Needs git and gh. Tested in typescript/test/cutRelease.test.ts.

import { execFileSync } from "node:child_process";
import { realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

const git = (...a) => execFileSync("git", a, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
const ok = (...a) => { try { git(...a); return true; } catch { return false; } };
const VERSION = /^v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;
const parts = (tag) => VERSION.exec(tag)?.slice(1).map(Number);
const compare = (a, b) => a[0] - b[0] || a[1] - b[1] || a[2] - b[2];

/** Why CI is not green on `commit`, or "". `runs` is GitHub's list of the workflow runs on it. */
export function ciProblem(runs, commit) {
  const newest = new Map();
  for (const r of runs.filter((r) => r.head_sha === commit)) {
    const key = `${r.path} ${r.event}`;
    if (!newest.has(key) || newest.get(key).id < r.id) newest.set(key, r);
  }
  const all = [...newest.values()];
  const bad = all.filter((r) => r.status !== "completed" || !["success", "skipped", "neutral"].includes(r.conclusion));
  if (bad.length) return `not green: ${bad.map((r) => `${r.path} is ${r.status === "completed" ? r.conclusion : r.status}`).join(", ")}`;
  if (!all.some((r) => /(^|\/)ci\.yml$/.test(r.path) && r.conclusion === "success")) return "no successful run of ci.yml on this commit (a push of documents only starts none); run it: gh workflow run ci.yml --ref main";
  return "";
}

function main(argv) {
  const push = argv.includes("--push");
  const [tag, ...more] = argv.filter((a) => a !== "--push" && a !== "--dry-run");
  if (!tag || more.length || !parts(tag) || (push && argv.includes("--dry-run"))) { console.error("usage: cut-release.mjs vMAJOR.MINOR.PATCH [--push]"); return 2; }
  const problems = [];
  // The server's own refs: what is here may be old.
  const refs = new Map(git("ls-remote", "origin").split("\n").map((l) => l.split("\t")).map(([sha, ref]) => [ref, sha]));
  const commit = git("rev-parse", "HEAD");
  const main = refs.get("refs/heads/main");
  const release = refs.get("refs/heads/release");

  if (commit !== main) problems.push(`${commit.slice(0, 7)} is not the tip of origin's main (${main?.slice(0, 7) ?? "none"})`);
  const tags = [...refs.keys()].map((r) => r.replace("refs/tags/", "")).filter((t) => parts(t));
  if (tags.includes(tag) || ok("rev-parse", "-q", "--verify", `refs/tags/${tag}`)) problems.push(`the tag ${tag} exists already; tags are never moved`);
  const higher = tags.filter((t) => t !== tag && compare(parts(t), parts(tag)) >= 0);
  if (higher.length) problems.push(`${tag} is not higher than ${higher.sort((a, b) => compare(parts(a), parts(b))).at(-1)}`);
  const heading = new RegExp(`^## \\[${tag.slice(1).replaceAll(".", "\\.")}\\] - \\d{4}-\\d{2}-\\d{2}\\s*$`, "m");
  if (!heading.test(git("show", `${commit}:CHANGELOG.md`))) problems.push(`CHANGELOG.md has no line "## [${tag.slice(1)}] - YYYY-MM-DD" in this commit`);
  if (release) {
    if (!ok("cat-file", "-e", release)) ok("fetch", "-q", "origin", "refs/heads/release");
    if (!ok("merge-base", "--is-ancestor", release, commit)) problems.push(`origin's release (${release.slice(0, 7)}) is not an ancestor of this commit; it only fast-forwards`);
  }
  try {
    const answer = execFileSync("gh", ["api", `repos/{owner}/{repo}/actions/runs?head_sha=${commit}&per_page=100`], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
    const ci = ciProblem(JSON.parse(answer).workflow_runs, commit);
    if (ci) problems.push(`CI: ${ci}`);
  } catch (e) { problems.push(`CI: GitHub's answer could not be read (${String(e.stderr || e.message).trim().split("\n")[0]})`); }

  if (problems.length) { for (const p of problems) console.error(`refused: ${p}`); return 1; }
  const moves = `${tag} and release (${release ? `${release.slice(0, 7)} → ` : "new, "}${commit.slice(0, 7)})`;
  if (!push) { console.log(`Dry run: every check passed. With --push this pushes ${moves} in one atomic push.`); return 0; }
  git("tag", "-a", tag, "-m", tag, commit);
  try { git("push", "--atomic", "origin", `refs/tags/${tag}`, `${commit}:refs/heads/release`); } catch (e) {
    git("tag", "-d", tag); // only the one just made here; the server has none
    console.error(`refused by the server, nothing was pushed: ${String(e.stderr || e.message).trim()}`);
    return 1;
  }
  console.log(`Pushed ${moves}.`);
  return 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main(process.argv.slice(2)));
