#!/usr/bin/env node
// "Bring back the last good version" (Spec 12 §3a.4 step 1).
// Finds the current "latest" published release (bad) and the previous non-draft, non-prerelease
// release (last good) for kslabs-apps/<app>, flips make_latest via the GitHub API, and dispatches
// a site rebuild so updates.json serves the last good version again.
// Node standard library + gh CLI only.
//
//   node typescript/tools/bring-back.mjs --app <repo-name> [--dry-run] [--skip-dispatch]
//                                        [--owner kslabs-apps] [--site-repo kslabs-apps/kslabs-apps.github.io]

import { execFileSync } from "node:child_process";
import { appendFileSync, realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

export const APP_PATTERN = /^[a-z0-9-]+$/;
export const DEFAULT_OWNER = "kslabs-apps";
export const DEFAULT_SITE_REPO = "kslabs-apps/kslabs-apps.github.io";
export const CACHE_NOTE = "updates.json is online in 1-2 min; cached copies may live up to 10 min longer (max-age=600).";

export function validateApp(raw) {
  const app = String(raw ?? "").trim();
  if (!APP_PATTERN.test(app)) {
    throw new Error(`Invalid app repository name "${app}": must match ${APP_PATTERN}.`);
  }
  return app;
}

function isStableRelease(release) {
  return Boolean(release && release.id != null && release.tag_name && !release.draft && !release.prerelease);
}

function releaseTime(release) {
  const raw = release?.published_at || release?.created_at || "";
  const ms = Date.parse(raw);
  return Number.isFinite(ms) ? ms : 0;
}

/**
 * Selects `{ bad, good }` from the repository's current latest release and full release list.
 * Refuses cleanly if there is no current latest release or no previous non-draft, non-prerelease release.
 */
export function pickReleases(releases, latest) {
  if (!isStableRelease(latest)) {
    throw new Error("No current published \"latest\" release exists for this repository.");
  }
  if (!Array.isArray(releases)) {
    throw new Error("Release list could not be read.");
  }
  const candidates = releases
    .filter((r) => isStableRelease(r) && r.id !== latest.id && r.tag_name !== latest.tag_name)
    .sort((a, b) => releaseTime(b) - releaseTime(a));
  if (!candidates.length) {
    throw new Error(`No previous non-draft, non-prerelease release exists before ${latest.tag_name}.`);
  }
  return { bad: latest, good: candidates[0] };
}

function defaultApi(method, path, body, token) {
  const args = ["api", "-X", method, path];
  if (body !== undefined) {
    for (const [k, v] of Object.entries(body)) {
      args.push("-f", `${k}=${String(v)}`);
    }
  }
  const env = token ? { ...process.env, GH_TOKEN: token } : process.env;
  try {
    const out = execFileSync("gh", args, { encoding: "utf8", env, stdio: ["ignore", "pipe", "pipe"] });
    return out.trim() ? JSON.parse(out) : null;
  } catch (e) {
    const msg = String(e.stderr || e.message).trim().split("\n")[0];
    throw new Error(`GitHub API ${method} ${path} failed: ${msg}`);
  }
}

function defaultDispatchSite({ siteRepo, repo, tag }) {
  const token = process.env.KS_APPS_DISPATCH_TOKEN || process.env.GH_TOKEN;
  if (!token) {
    throw new Error("KS_APPS_DISPATCH_TOKEN (or GH_TOKEN) is required to dispatch a site rebuild.");
  }
  defaultApi(
    "POST",
    `repos/${siteRepo}/dispatches`,
    {
      event_type: "app-released",
      "client_payload[repo]": repo,
      "client_payload[tag]": tag,
    },
    token,
  );
}

function listAllReleases(api, repo) {
  const all = [];
  for (let page = 1; page <= 10; page += 1) {
    const batch = api("GET", `repos/${repo}/releases?per_page=100&page=${page}`);
    if (!Array.isArray(batch)) throw new Error(`Unexpected response listing releases for ${repo}.`);
    all.push(...batch);
    if (batch.length < 100) break;
  }
  return all;
}

export function bringBack({
  app: rawApp,
  owner = DEFAULT_OWNER,
  siteRepo = DEFAULT_SITE_REPO,
  dryRun = false,
  skipDispatch = false,
  api = defaultApi,
  dispatchSite = defaultDispatchSite,
  log = (line) => console.log(line),
} = {}) {
  const app = validateApp(rawApp);
  const repo = `${owner}/${app}`;

  let latest;
  try {
    latest = api("GET", `repos/${repo}/releases/latest`);
  } catch (e) {
    if (/HTTP 404|404/.test(String(e.message))) {
      throw new Error(`No current "latest" release exists for ${repo}.`);
    }
    throw e;
  }
  const releases = listAllReleases(api, repo);
  const { bad, good } = pickReleases(releases, latest);

  log(`Repository: ${repo}`);
  log(`Current latest (bad): ${bad.tag_name} (id ${bad.id})`);
  log(`Previous good release: ${good.tag_name} (id ${good.id})`);

  if (dryRun) {
    log(`[dry-run] Would set ${bad.tag_name} make_latest="false" and ${good.tag_name} make_latest="true".`);
    log(`[dry-run] Would dispatch ${siteRepo} (event_type=app-released, repo=${repo}, tag=${good.tag_name}).`);
    log(`[dry-run] No changes made.`);
    log(CACHE_NOTE);
    return { repo, bad, good, dryRun: true, dispatched: false };
  }

  api("PATCH", `repos/${repo}/releases/${bad.id}`, { make_latest: "false" });
  api("PATCH", `repos/${repo}/releases/${good.id}`, { make_latest: "true" });
  log(`Marked ${bad.tag_name} make_latest="false".`);
  log(`Marked ${good.tag_name} make_latest="true".`);

  let dispatched = false;
  if (!skipDispatch) {
    dispatchSite({ siteRepo, repo, tag: good.tag_name });
    dispatched = true;
    log(`Dispatched site rebuild to ${siteRepo} for ${repo} ${good.tag_name}.`);
  }

  log(CACHE_NOTE);
  return { repo, bad, good, dryRun: false, dispatched };
}

export function parseArgs(argv) {
  const opts = {
    app: process.env.KS_APP || "",
    owner: process.env.KS_OWNER || DEFAULT_OWNER,
    siteRepo: process.env.KS_SITE_REPO || DEFAULT_SITE_REPO,
    dryRun: process.env.KS_DRY_RUN === "true",
    skipDispatch: false,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--app" && argv[i + 1] !== undefined) opts.app = argv[++i];
    else if (arg === "--owner" && argv[i + 1] !== undefined) opts.owner = argv[++i];
    else if (arg === "--site-repo" && argv[i + 1] !== undefined) opts.siteRepo = argv[++i];
    else if (arg === "--dry-run") opts.dryRun = true;
    else if (arg === "--skip-dispatch") opts.skipDispatch = true;
    else throw new Error(`Unknown argument: ${arg}`);
  }
  return opts;
}

function main(argv = process.argv.slice(2)) {
  try {
    const opts = parseArgs(argv);
    const result = bringBack(opts);
    const ghOutput = process.env.GITHUB_OUTPUT;
    if (ghOutput) {
      appendFileSync(
        ghOutput,
        `repo=${result.repo}\nbad_tag=${result.bad.tag_name}\ngood_tag=${result.good.tag_name}\n`,
        "utf8",
      );
    }
    return 0;
  } catch (e) {
    console.error(`bring-back: ${e.message}`);
    return 1;
  }
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) {
  process.exit(main());
}
