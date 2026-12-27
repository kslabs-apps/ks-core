#!/usr/bin/env node
// "Tell the site": the last step of every release (specs/release-workflow.md, "Tell the site"). The
// website has no timed update, so this message is the only automatic way a new version reaches the
// site and its updates.json, which the in-app updaters read. Node's standard library only.
//
//   GH_TOKEN=<KS_SITE_DISPATCH_TOKEN> KS_SITE_REPO=<owner/repo> KS_REPO=<owner/app> KS_TAG=<tag> \
//     node tell-site.mjs            sends the message, then waits until updates.json shows the tag
//     node tell-site.mjs --check    a rehearsal: sends a message that starts nothing, only to see
//                                   that the key is there and allowed to send
//
// When the site was not told or does not show the version, the run's summary says so at its top
// level with the command to run by hand, and the exit code is 1 so the release run turns red
// instead of silently staying green (Spec 55 Finding 10). The release itself is already public.
// The key is never printed.

import { appendFileSync, realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

/** The message that makes the site rebuild (its pages.yml listens for exactly this one). */
export const RELEASED = "app-released";
/** The message of a rehearsal: the same request and the same right, and no workflow listens for it. */
export const REHEARSED = "release-rehearsal";

const PLATFORM_OF_PREFIX = { "android-v": "android", "google-tv-v": "google-tv", "mac-v": "macos", "windows-v": "windows", "chrome-v": "chrome" };

/** What a person runs when the message did not get through. */
export const byHand = (siteRepo) => `gh workflow run pages.yml -R ${siteRepo}`;

/** Whether updates.json shows `tag` for `app`, and what it shows instead. */
export function shown(manifest, app, tag) {
  const platform = Object.entries(PLATFORM_OF_PREFIX).find(([prefix]) => tag.startsWith(prefix))?.[1] ?? null;
  const entry = (manifest && typeof manifest === "object" ? manifest.apps ?? manifest : {})[app];
  if (!entry || typeof entry !== "object") return { ok: false, seen: "app-absent" };
  const found = [];
  let ok = false;
  for (const [part, platforms] of Object.entries(entry)) {
    if (!platforms || typeof platforms !== "object" || Array.isArray(platforms)) continue;
    for (const [name, release] of Object.entries(platforms)) {
      if (typeof release?.tag !== "string") continue;
      found.push(`${part}.${name}=${release.tag}`);
      if (release.tag === tag && (!platform || name === platform)) ok = true;
    }
  }
  return { ok, seen: found.join(",") || "no-tags" };
}

const sleep = (ms) => new Promise((done) => { setTimeout(done, ms); });

/** Sends one message to the site's repository; null when it was taken, else why not. */
async function send({ request, wait, api, token, siteRepo, event, payload }) {
  let why = "";
  for (let attempt = 1; attempt <= 3; attempt++) {
    try {
      const answer = await request(`${api}/repos/${siteRepo}/dispatches`, {
        method: "POST",
        headers: { Accept: "application/vnd.github+json", Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
        body: JSON.stringify({ event_type: event, client_payload: payload }),
        signal: AbortSignal.timeout(30_000),
      });
      if (answer.ok) return null;
      let message = "";
      try { message = JSON.parse(await answer.text()).message ?? ""; } catch { /* the status says enough */ }
      why = `HTTP ${answer.status}${message ? `: ${String(message).replace(/\s+/g, " ").slice(0, 200)}` : ""}`;
      // A refusal stays one; only GitHub's own trouble is asked again.
      if (answer.status < 500 && answer.status !== 429) return why;
    } catch (e) {
      why = `no answer (${e.cause?.code ?? e.name})`;
    }
    if (attempt < 3) await wait(5_000);
  }
  return why;
}

/** Runs the step; the exit code. `io` replaces the network, the clock and the output in tests. */
export async function tellSite(env, { check = false } = {}, io = {}) {
  const { request = fetch, wait = sleep, log = console.log } = io;
  const token = env.GH_TOKEN ?? "";
  const siteRepo = env.KS_SITE_REPO ?? "";
  const repo = env.KS_REPO ?? "";
  const tag = env.KS_TAG ?? "";
  if (!/^[^/\s]+\/[^/\s]+$/.test(siteRepo) || !/^[^/\s]+\/[^/\s]+$/.test(repo) || !tag) {
    log("::error::tell-site: KS_SITE_REPO, KS_REPO and KS_TAG are needed.");
    return 2;
  }
  const app = repo.split("/")[1];
  const manifestUrl = env.KS_UPDATES_URL || `https://${siteRepo.split("/")[1]}/updates.json`;
  const summary = (text) => { if (env.GITHUB_STEP_SUMMARY) appendFileSync(env.GITHUB_STEP_SUMMARY, text); };

  /** Says plainly what did not work and what to do about it. */
  const failed = (why) => {
    if (check) {
      log(`::error title=The website cannot be told::${why}. A release would not reach the website or the in-app updates by itself.`);
      summary(`## The website cannot be told about a release\n\n${why}.\n\nNothing was published. Repair this before the release: the website has no timed update.\n`);
      return 1;
    }
    log(`::error title=The website does not show ${app} ${tag}::${why}. ${tag} is public, but the website and the in-app updates do not offer it until you run: ${byHand(siteRepo)}`);
    summary([
      `## The website does not show ${app} ${tag}: one command is needed`,
      "",
      `${why}.`,
      "",
      `The release itself is public. The website has no timed update, so it and the in-app updates do not offer ${tag} until this is run by hand:`,
      "",
      "```bash",
      byHand(siteRepo),
      "```",
      "",
      `About a minute later ${manifestUrl} has to show ${tag}.`,
      "",
    ].join("\n"));
    return 1;
  };

  if (!token) return failed("The key KS_SITE_DISPATCH_TOKEN is not set (an organization secret for public repositories; the caller passes `secrets: inherit`)");
  const api = (env.GITHUB_API_URL || "https://api.github.com").replace(/\/+$/, "");
  const refused = await send({ request, wait, api, token, siteRepo, event: check ? REHEARSED : RELEASED, payload: { repo, tag } });
  if (refused) return failed(`${siteRepo} did not take the message (${refused}); the key KS_SITE_DISPATCH_TOKEN needs that repository with "Contents: Read and write"`);
  if (check) {
    log(`${siteRepo} takes messages with this key. Nothing was started there.`);
    return 0;
  }
  log(`Told ${siteRepo} about ${repo} ${tag}.`);

  const limit = Number(env.KS_SITE_WAIT_SECONDS || 300);
  const step = Math.max(1, Number(env.KS_SITE_POLL_INTERVAL || 15));
  let seen = "nothing";
  for (let elapsed = 0; ; elapsed += step) {
    try {
      const url = new URL(manifestUrl);
      url.searchParams.set("t", `${Date.now()}`);
      const answer = await request(url.href, { headers: { "Cache-Control": "no-cache" }, signal: AbortSignal.timeout(30_000) });
      if (!answer.ok) seen = `HTTP ${answer.status}`;
      else {
        const state = shown(JSON.parse(await answer.text()), app, tag);
        if (state.ok) {
          log(`Verified: ${manifestUrl} shows ${app} ${tag}.`);
          summary(`The website and the in-app updates show ${app} ${tag}.\n`);
          return 0;
        }
        seen = state.seen;
      }
    } catch (e) {
      seen = e instanceof SyntaxError ? "invalid-json" : "fetch-failed";
    }
    if (elapsed + step > limit) return failed(`The site took the message, but ${manifestUrl} did not show ${app} ${tag} within ${limit} s (last seen: ${seen})`);
    await wait(step * 1000);
  }
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) {
  const args = process.argv.slice(2);
  if (args.some((a) => a !== "--check")) {
    console.error("usage: tell-site.mjs [--check]");
    process.exit(2);
  }
  process.exit(await tellSite(process.env, { check: args.includes("--check") }));
}
