#!/usr/bin/env node
// The commit identity guard (D60): every commit is the owner's, and no message credits an AI tool.
// Node's standard library and git only.
//
//   node identity-check.mjs <range> [--email coding.kumarsumit@gmail.com]
//
// `range` is a git revision range of the NEW commits, such as `<base sha>..<head sha>`: older
// history is not judged. For a pull request give its base and head commits, not GitHub's merge ref,
// whose merge commit GitHub makes itself. It fails on a commit whose author or committer e-mail is
// not the allowed one, and on a message with a Co-Authored-By trailer or an AI tool's attribution.
// One exception: GitHub's merge button commits as `GitHub <noreply@github.com>`, so that exact
// committer is allowed; the author must still be the owner.
// Exit 0: all good (also an empty range); 1: a problem; 2: bad arguments or an unreadable range.

import { execFileSync } from "node:child_process";
import { realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

export const ALLOWED_EMAIL = "coding.kumarsumit@gmail.com";
/** The committer of a commit made by GitHub's merge button. Never allowed as an author. */
export const GITHUB_COMMITTER = "GitHub <noreply@github.com>";

const TOOL = "claude|anthropic|codex|chatgpt|openai|copilot|gemini|cursor|aider";
// The same patterns as the suite's commit-msg hook and its pr-check.yml; keep them in step.
const ATTRIBUTION = [
  [/^[\s>*-]*co-authored-by\s*:/im, "a Co-Authored-By trailer"],
  [/anthropic\.com|noreply@anthropic/i, "an Anthropic address"],
  [/claude\.(?:ai|com)\/(?:claude-)?code/i, "a Claude Code link"],
  [new RegExp(`^[\\s>*-]*(?:${TOOL})-(?:session|code|model|agent|run|author|co-author|generated|assisted)[a-z-]*\\s*:`, "im"), "an AI tool's trailer"],
  [new RegExp(`^[^a-z0-9\\n]*(?:generated|created|written|authored|assisted|made)[ \\t-]+(?:with|by|using)\\b[^a-z0-9\\n]*(?:${TOOL})\\b(?!\\.md)`, "im"), "an AI tool's attribution line"],
];

/** Why a commit message credits an AI tool; empty when it does not. */
export const messageProblems = (message) => ATTRIBUTION.filter(([re]) => re.test(message)).map(([, what]) => what);

/** The commits of `range`: {sha, author, committer, committerName, message}. */
export function commitsIn(range, cwd = process.cwd()) {
  const out = execFileSync("git", ["log", "-z", "--format=%H%n%ae%n%ce%n%cn%n%B", "--end-of-options", range, "--"], { cwd, encoding: "utf8", maxBuffer: 64 << 20, stdio: ["ignore", "pipe", "pipe"] });
  return out.split("\0").filter(Boolean).map((c) => {
    const [sha, author, committer, committerName, ...message] = c.split("\n");
    return { sha, author, committer, committerName, message: message.join("\n") };
  });
}

export function identityProblems(commits, email = ALLOWED_EMAIL) {
  const allowed = email.toLowerCase();
  return commits.flatMap((c) => [
    ...[["author", c.author], ...(`${c.committerName} <${c.committer}>` === GITHUB_COMMITTER ? [] : [["committer", c.committer]])].filter(([, e]) => e.toLowerCase() !== allowed).map(([who, e]) => `commit ${c.sha.slice(0, 9)}: the ${who} is ${e || "(none)"}, not ${email}`),
    ...messageProblems(c.message).map((what) => `commit ${c.sha.slice(0, 9)}: the message has ${what}`),
  ]);
}

function main(argv) {
  const at = argv.indexOf("--email");
  const email = at >= 0 ? argv[at + 1] : ALLOWED_EMAIL;
  const rest = at >= 0 ? argv.toSpliced(at, 2) : argv;
  // A single commit would judge all the history behind it.
  if (rest.length !== 1 || !/^[^-\s]\S*\.\.\S+$/.test(rest[0]) || !email?.includes("@")) {
    console.error("usage: identity-check.mjs <base>..<head> [--email <address>]");
    return 2;
  }
  let commits;
  try { commits = commitsIn(rest[0]); } catch (e) {
    console.log(`::error::identity-check: git cannot read ${rest[0]}: ${`${e.stderr ?? ""}`.trim() || e.message}`);
    return 2;
  }
  const problems = identityProblems(commits, email);
  for (const p of problems) console.log(`::error::identity-check: ${p}`);
  console.log(`identity-check: ${problems.length ? `${problems.length} problem(s) in` : "OK,"} ${commits.length} commit(s) of ${rest[0]}.`);
  return problems.length ? 1 : 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main(process.argv.slice(2)));
