#!/usr/bin/env node
// "Bring back the last good version" (Spec 12 §3a.4 step 1).
// Finds the current "latest" published release (bad) and the previous non-draft, non-prerelease
// release with a STRICTLY LOWER semver (last good) for kslabs-apps/<app>, marks the good release
// make_latest="true" FIRST, then marks the bad release make_latest="false", and dispatches a site
// rebuild. Single-platform tags (android-v*, mac-v*, windows-v*, chrome-v*, google-tv-v*) never
// become "latest" for all platforms unless the repository has only single-platform releases of
// that one platform.
//
// Important updates.json rule (verified in KS-Suite/.github/scripts/collect-apps.mjs):
// buildUpdates() sorts non-draft, non-prerelease releases by highest semver (newerFirst) and does
// NOT read GitHub's make_latest flag. Flipping make_latest updates GitHub /releases/latest (used
// as the in-app updater's fallback) immediately; Step 2 aligns updates.json.
//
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
export const PLATFORM_PREFIXES = ["google-tv", "android", "windows", "chrome", "mac"];
export const CACHE_NOTE = "updates.json is online in 1-2 min; cached copies may live up to 10 min longer (max-age=600).";
export const UPDATES_JSON_NOTE = "Note: collect-apps.mjs builds updates.json by highest semver (ignoring make_latest); flipping make_latest updates GitHub /releases/latest immediately.";

export function validateApp(raw) {
  const app = String(raw ?? "").trim();
  if (!APP_PATTERN.test(app)) {
    throw new Error(`Invalid app repository name "${app}": must match ${APP_PATTERN}.`);
  }
  return app;
}

/**
 * Returns the platform prefix of a single-platform tag (e.g. `android-v1.2.3` -> `"android"`),
 * or `null` for a multi-platform tag (e.g. `v1.2.3`).
 */
export function platformOfTag(tag) {
  const text = String(tag ?? "").trim();
  for (const platform of PLATFORM_PREFIXES) {
    if (text.startsWith(`${platform}-`)) return platform;
  }
  return null;
}

/**
 * Parses `major.minor.patch` from a tag with optional platform prefix and leading `v`.
 * Returns `[major, minor, patch]` or `null` when not a plain release semver.
 */
export function parseSemver(tag) {
  let text = String(tag ?? "").trim();
  const platform = platformOfTag(text);
  if (platform) text = text.slice(platform.length + 1);
  if (text.startsWith("v")) text = text.slice(1);
  const match = /^(\d+)\.(\d+)\.(\d+)$/.exec(text);
  if (!match) return null;
  return [Number(match[1]), Number(match[2]), Number(match[3])];
}

/** Compares two `[major, minor, patch]` tuples. */
export function compareSemver(a, b) {
  for (let i = 0; i < 3; i += 1) {
    if (a[i] !== b[i]) return a[i] - b[i];
  }
  return 0;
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
 * - Strictly lower semver than `latest` (so rolling back twice never brings a higher bad version back).
 * - Skips drafts, prereleases, and non-semver tags.
 * - Single-platform tags never become "latest" for all platforms unless the repository has only
 *   single-platform releases of that one platform.
 */
export function pickReleases(releases, latest) {
  if (!isStableRelease(latest)) {
    throw new Error('No current published "latest" release exists for this repository.');
  }
  const latestVer = parseSemver(latest.tag_name);
  if (!latestVer) {
    throw new Error(`Current "latest" release tag "${latest.tag_name}" is not a valid semver version.`);
  }
  if (!Array.isArray(releases)) {
    throw new Error("Release list could not be read.");
  }

  const stable = releases.filter((r) => isStableRelease(r) && parseSemver(r.tag_name) !== null);
  const lower = stable.filter((r) => {
    if (r.id === latest.id || r.tag_name === latest.tag_name) return false;
    return compareSemver(parseSemver(r.tag_name), latestVer) < 0;
  });

  if (!lower.length) {
    throw new Error(`No previous non-draft, non-prerelease release with a lower version exists before ${latest.tag_name}.`);
  }

  const latestPlatform = platformOfTag(latest.tag_name);
  let eligible;
  if (latestPlatform !== null) {
    eligible = lower.filter((r) => platformOfTag(r.tag_name) === latestPlatform);
  } else {
    const multiPlatform = lower.filter((r) => platformOfTag(r.tag_name) === null);
    if (multiPlatform.length > 0) {
      eligible = multiPlatform;
    } else {
      const allPlatforms = new Set(stable.map((r) => platformOfTag(r.tag_name)));
      const lowerPlatforms = new Set(lower.map((r) => platformOfTag(r.tag_name)));
      if (lowerPlatforms.size === 1 && !lowerPlatforms.has(null) && allPlatforms.size <= 2) {
        // Only allow a single-platform fallback when lower releases are strictly one platform
        // and there are no multi-platform releases mixed in below it.
        const onlyPlatform = [...lowerPlatforms][0];
        const hasOtherSinglePlatform = [...allPlatforms].some((p) => p !== null && p !== onlyPlatform);
        eligible = hasOtherSinglePlatform ? [] : lower;
      } else {
        eligible = [];
      }
    }
  }

  if (!eligible.length) {
    throw new Error(`No eligible previous release exists before ${latest.tag_name} (single-platform releases are not promoted for all platforms).`);
  }

  eligible.sort((a, b) => {
    const byVer = compareSemver(parseSemver(b.tag_name), parseSemver(a.tag_name));
    return byVer !== 0 ? byVer : releaseTime(b) - releaseTime(a);
  });

  return { bad: latest, good: eligible[0] };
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
    log(`[dry-run] Would mark ${good.tag_name} make_latest="true" first, then ${bad.tag_name} make_latest="false".`);
    log(`[dry-run] Would dispatch ${siteRepo} (event_type=app-released, repo=${repo}, tag=${good.tag_name}).`);
    log("[dry-run] No changes made.");
    log(CACHE_NOTE);
    log(UPDATES_JSON_NOTE);
    return { repo, bad, good, dryRun: true, dispatched: false };
  }

  // Flip good -> true FIRST so the repository is never left without a "latest" release.
  api("PATCH", `repos/${repo}/releases/${good.id}`, { make_latest: "true" });
  api("PATCH", `repos/${repo}/releases/${bad.id}`, { make_latest: "false" });
  log(`Marked ${good.tag_name} make_latest="true".`);
  log(`Marked ${bad.tag_name} make_latest="false".`);

  let dispatched = false;
  if (!skipDispatch) {
    dispatchSite({ siteRepo, repo, tag: good.tag_name });
    dispatched = true;
    log(`Dispatched site rebuild to ${siteRepo} for ${repo} ${good.tag_name}.`);
  }

  log(CACHE_NOTE);
  log(UPDATES_JSON_NOTE);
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
