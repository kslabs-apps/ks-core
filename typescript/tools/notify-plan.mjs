#!/usr/bin/env node
// Which tag notify-apps.yml announces, which release it is compared with, and which apps it tells
// (AST-028, KU-049). Node's standard library and git only.
//
//   KS_EVENT=push|workflow_dispatch KS_REF=<tag> KS_INPUT_TAG=<tag or empty> KS_ALL=true|false \
//     node typescript/tools/notify-plan.mjs        (in a clone with all tags)
//
// Rules:
//   * Only stable tags count (vMAJOR.MINOR.PATCH), ordered by version, not by name or date.
//   * The release a tag is compared with is the highest stable tag BELOW it, whatever newer tags
//     exist: a retry for an old tag looks at what that old tag changed, never at what a newer one did.
//   * The first tag has nothing below it: every app.
//   * mode "newest" is the newest tag; mode "historical" is any older one. A historical notification
//     is an announcement of an old release: the apps are chosen by that release's own changes and
//     the dispatch says `historical`, so nobody reads it as "move to this tag". The apps always move
//     to the newest tag (ks-utility-bump.yml asks for it, and never takes a tag from the payload).
//   * A manual run with `all` tells every app; an empty manual tag means the newest.

import { spawnSync } from "node:child_process";
import { appendFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { ALL_APPS, affectedApps, moduleGraphAtRev, repoFullName } from "./affected-apps.mjs";

const STABLE = /^v(\d+)\.(\d+)\.(\d+)$/;

/** Version order of two stable tags. */
export function compareTags(a, b) {
  const x = STABLE.exec(a), y = STABLE.exec(b);
  for (let i = 1; i <= 3; i++) if (Number(x[i]) !== Number(y[i])) return Number(x[i]) - Number(y[i]);
  return 0;
}

export const stableTags = (tags) => [...new Set(tags)].filter((t) => STABLE.test(t)).sort(compareTags);

/**
 * Plans a notification. `tags`: every tag of the repository. `changed(prev, tag)`: the changed file
 * paths between two tags. `graph(tag)`: the module graph at a tag (optional).
 * Returns { tag, prev, newest, mode, apps, repos, reason }.
 */
export function planNotification({ event, ref = "", inputTag = "", all = false, tags, changed, graph }) {
  const stable = stableTags(tags);
  const newest = stable.at(-1) ?? "";
  const manual = event === "workflow_dispatch";
  const tag = manual ? inputTag.trim() || newest : ref.trim();
  const none = (reason) => ({ tag, prev: "", newest, mode: "none", apps: [], repos: {}, reason });
  if (!tag) return none("no tag to announce");
  if (!STABLE.test(tag)) return none(`${tag} is not a stable vMAJOR.MINOR.PATCH tag`);
  if (!stable.includes(tag)) return none(`${tag} does not exist in the repository`);
  const prev = stable.filter((t) => compareTags(t, tag) < 0).at(-1) ?? "";
  const mode = tag === newest ? "newest" : "historical";
  let apps, reason;
  if (manual && all) {
    apps = [...ALL_APPS];
    reason = "a manual run for every app";
  } else if (!prev) {
    apps = [...ALL_APPS];
    reason = `${tag} is the first tag: every app`;
  } else {
    apps = affectedApps(changed(prev, tag), graph ? graph(tag) : undefined);
    reason = `${prev}..${tag}`;
  }
  return { tag, prev, newest, mode, apps, repos: Object.fromEntries(apps.map((a) => [a, repoFullName(a)])), reason };
}

function main() {
  const git = (...args) => {
    const r = spawnSync("git", args, { encoding: "utf8", maxBuffer: 1 << 26 });
    if (r.status !== 0) throw new Error(`git ${args.join(" ")}: ${r.stderr}`);
    return r.stdout;
  };
  const plan = planNotification({
    event: process.env.KS_EVENT ?? "push",
    ref: process.env.KS_REF ?? "",
    inputTag: process.env.KS_INPUT_TAG ?? "",
    all: process.env.KS_ALL === "true",
    tags: git("tag", "-l").split("\n").filter(Boolean),
    changed: (prev, tag) => {
      const out = git("diff", "--name-only", prev, tag).split("\n").filter(Boolean);
      console.log(`Diff ${prev}..${tag}:\n${out.join("\n")}`);
      return out;
    },
    graph: (tag) => moduleGraphAtRev(process.cwd(), tag),
  });
  if (plan.mode === "none") {
    console.log(`::warning::${plan.reason}; nobody is notified.`);
  }
  console.log(`Notifying for ${plan.tag || "(none)"} (${plan.mode}, ${plan.reason}; newest ${plan.newest}): ${JSON.stringify(plan.apps)}`);
  const out = process.env.GITHUB_OUTPUT;
  const lines = [`tag=${plan.tag}`, `prev=${plan.prev}`, `newest=${plan.newest}`, `mode=${plan.mode}`, `apps=${JSON.stringify(plan.apps)}`, `repos=${JSON.stringify(plan.repos)}`];
  if (out) appendFileSync(out, lines.join("\n") + "\n");
  else console.log(lines.join("\n"));
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main());
