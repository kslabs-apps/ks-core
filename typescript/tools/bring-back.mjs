#!/usr/bin/env node
// "Bring back the last good version" (Spec 12 §3a.4 step 1; Finding 3 of Spec 55).
// Withdraws a bad release (either the exact --tag, or the current "latest" when no newer
// platform-tag release exists), finds the previous non-draft, non-prerelease, non-withdrawn
// release with a STRICTLY LOWER semver (last good) for kslabs-apps/<app>, marks the good release
// make_latest="true" FIRST when the bad release was GitHub's "latest", marks the bad release
// withdrawn with the `<!-- ks-withdrawn -->` body marker (and make_latest="false" if it was
// "latest"), and dispatches a site rebuild.
//
// `collect-apps.mjs` honors `<!-- ks-withdrawn -->` when generating updates.json and site builds,
// so withdrawing a bad release immediately stops updates.json from offering it even when its
// semver is higher than the last good release.
//
// Node standard library + gh CLI only.
//
//   node typescript/tools/bring-back.mjs --app <repo-name> [--tag <exact-tag>] [--dry-run] [--skip-dispatch]
//                                        [--owner kslabs-apps] [--site-repo kslabs-apps/kslabs-apps.github.io]

import { execFileSync } from "node:child_process";
import { appendFileSync, realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";

export const APP_PATTERN = /^[a-z0-9-]+$/;
export const DEFAULT_OWNER = "kslabs-apps";
export const DEFAULT_SITE_REPO = "kslabs-apps/kslabs-apps.github.io";
export const PLATFORM_PREFIXES = ["google-tv", "android", "windows", "chrome", "mac"];
export const CACHE_NOTE = "updates.json is online in 1-2 min; cached copies may live up to 10 min longer (max-age=600).";
export const WITHDRAWN_MARKER = "<!-- ks-withdrawn -->";
export const WITHDRAWN_PATTERN = /<!--\s*ks-withdrawn\b[^>]*-->/i;
export const UPDATES_JSON_NOTE = "collect-apps.mjs excludes releases marked <!-- ks-withdrawn --> from updates.json and site builds.";

/** Whether a release is already marked withdrawn via body marker (or withdrawn flag). */
export function isWithdrawnRelease(release) {
  return Boolean(release && (release.withdrawn === true || WITHDRAWN_PATTERN.test(String(release.body ?? ""))));
}

/** Appends the withdrawn marker and plain explanation to a release body, idempotently. */
export function withWithdrawnNote(body, goodTag) {
  const existing = String(body ?? "").trimEnd();
  if (WITHDRAWN_PATTERN.test(existing)) return existing;
  const note = `${WITHDRAWN_MARKER}\n> **Withdrawn:** Replaced by \`${goodTag}\` (no longer offered by in-app updates).`;
  return existing ? `${existing}\n\n${note}` : note;
}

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

function isUsableGoodRelease(release) {
  return isStableRelease(release) && !isWithdrawnRelease(release);
}

function releaseTime(release) {
  const raw = release?.published_at || release?.created_at || "";
  const ms = Date.parse(raw);
  return Number.isFinite(ms) ? ms : 0;
}

/**
 * Selects `{ bad, good }` from the repository's release list and either an explicit `targetTag`
 * or the current `latest` release.
 * - Strictly lower semver than `bad` (so rolling back twice never brings a higher bad version back).
 * - Skips drafts, prereleases, withdrawn releases, and non-semver tags when picking `good`.
 * - A plain tag (`vX.Y.Z`) ONLY rolls back to a strictly lower plain tag; a single-platform tag
 *   (`android-v*`, `mac-v*`, `windows-v*`, `chrome-v*`, `google-tv-v*`) rolls back to the highest
 *   strictly lower release of its own platform (falling back to a strictly lower plain multi-platform
 *   tag when the repo has no older tag for that platform yet, e.g. Beam `mac-v1.9.0` -> `v1.8.1`).
 * - Without `targetTag`, refuses if a newer non-withdrawn single-platform release exists above
 *   `latest`, so `bring-back` never withdraws an older good release (e.g. `v1.8.1` instead of `1.9.0`).
 */
export function pickReleases(releases, latest, { targetTag = null } = {}) {
  if (!Array.isArray(releases)) {
    throw new Error("Release list could not be read.");
  }

  let bad;
  if (targetTag) {
    const wanted = String(targetTag).trim();
    bad = releases.find((r) => r && r.tag_name === wanted);
    if (!bad || bad.id == null) {
      throw new Error(`Release tag "${wanted}" was not found.`);
    }
    if (bad.draft) {
      throw new Error(`Release tag "${wanted}" is a draft; delete the draft instead of withdrawing it.`);
    }
    if (bad.prerelease) {
      throw new Error(`Release tag "${wanted}" is a prerelease; updates.json already skips prereleases.`);
    }
    if (!parseSemver(bad.tag_name)) {
      throw new Error(`Release tag "${wanted}" is not a valid semver version.`);
    }
  } else {
    if (!isStableRelease(latest)) {
      throw new Error('No current published "latest" release exists for this repository.');
    }
    const latestVer = parseSemver(latest.tag_name);
    if (!latestVer) {
      throw new Error(`Current "latest" release tag "${latest.tag_name}" is not a valid semver version.`);
    }
    const newerPlatform = releases.filter((r) =>
      isUsableGoodRelease(r) &&
      r.id !== latest.id &&
      r.tag_name !== latest.tag_name &&
      platformOfTag(r.tag_name) !== null &&
      parseSemver(r.tag_name) !== null &&
      compareSemver(parseSemver(r.tag_name), latestVer) > 0,
    );
    if (newerPlatform.length) {
      newerPlatform.sort((a, b) => compareSemver(parseSemver(b.tag_name), parseSemver(a.tag_name)));
      const tags = newerPlatform.map((r) => r.tag_name).join(", ");
      throw new Error(`Newer platform release(s) exist above ${latest.tag_name} (${tags}); pass --tag <exact-tag> so the older release is not withdrawn by mistake.`);
    }
    bad = latest;
  }

  const badVer = parseSemver(bad.tag_name);
  const stableGood = releases.filter((r) => isUsableGoodRelease(r) && parseSemver(r.tag_name) !== null);
  const lower = stableGood.filter((r) => {
    if (r.id === bad.id || r.tag_name === bad.tag_name) return false;
    return compareSemver(parseSemver(r.tag_name), badVer) < 0;
  });

  if (!lower.length) {
    throw new Error(`No previous non-draft, non-prerelease release with a lower version exists before ${bad.tag_name}.`);
  }

  const badPlatform = platformOfTag(bad.tag_name);
  let eligible = lower.filter((r) => platformOfTag(r.tag_name) === badPlatform);
  // For a platform's first platform-prefixed release (e.g. mac-v1.9.0 after v1.8.1), allow a strictly lower multi-platform tag.
  if (!eligible.length && badPlatform !== null) {
    eligible = lower.filter((r) => platformOfTag(r.tag_name) === null);
  }

  if (!eligible.length) {
    throw new Error(`No eligible previous release exists before ${bad.tag_name} (single-platform releases are not promoted for all platforms).`);
  }

  eligible.sort((a, b) => {
    const byVer = compareSemver(parseSemver(b.tag_name), parseSemver(a.tag_name));
    return byVer !== 0 ? byVer : releaseTime(b) - releaseTime(a);
  });

  return { bad, good: eligible[0] };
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
  const token = process.env.KS_SITE_DISPATCH_TOKEN || process.env.GH_TOKEN;
  if (!token) {
    throw new Error("KS_SITE_DISPATCH_TOKEN (or GH_TOKEN) is required to dispatch a site rebuild.");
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
  tag: targetTag = null,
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

  let latest = null;
  try {
    latest = api("GET", `repos/${repo}/releases/latest`);
  } catch (e) {
    if (!/HTTP 404|404/.test(String(e.message))) throw e;
    if (!targetTag) {
      throw new Error(`No current "latest" release exists for ${repo}.`);
    }
  }
  const releases = listAllReleases(api, repo);
  const { bad, good } = pickReleases(releases, latest, { targetTag });
  const badIsLatest = Boolean(latest && (latest.id === bad.id || latest.tag_name === bad.tag_name));
  const shouldFlipLatest = badIsLatest && platformOfTag(good.tag_name) === platformOfTag(bad.tag_name);
  const withdrawnBody = withWithdrawnNote(bad.body, good.tag_name);

  log(`Repository: ${repo}`);
  log(`Withdrawing (bad): ${bad.tag_name} (id ${bad.id})`);
  log(`Previous good release: ${good.tag_name} (id ${good.id})`);

  if (dryRun) {
    if (shouldFlipLatest) {
      log(`[dry-run] Would mark ${good.tag_name} make_latest="true" first, then mark ${bad.tag_name} make_latest="false" and add ${WITHDRAWN_MARKER}.`);
    } else {
      log(`[dry-run] Would mark ${bad.tag_name} with ${WITHDRAWN_MARKER} (leaving GitHub "latest" unchanged).`);
    }
    log(`[dry-run] Would dispatch ${siteRepo} (event_type=app-released, repo=${repo}, tag=${good.tag_name}).`);
    log("[dry-run] No changes made.");
    log(CACHE_NOTE);
    log(UPDATES_JSON_NOTE);
    return { repo, bad, good, dryRun: true, dispatched: false, flippedLatest: false };
  }

  // Flip good -> true FIRST so the repository is never left without a "latest" release.
  if (shouldFlipLatest) {
    api("PATCH", `repos/${repo}/releases/${good.id}`, { make_latest: "true" });
    api("PATCH", `repos/${repo}/releases/${bad.id}`, { make_latest: "false", body: withdrawnBody });
    log(`Marked ${good.tag_name} make_latest="true".`);
    log(`Marked ${bad.tag_name} make_latest="false" and withdrawn (${WITHDRAWN_MARKER}).`);
  } else {
    api("PATCH", `repos/${repo}/releases/${bad.id}`, { body: withdrawnBody });
    log(`Marked ${bad.tag_name} withdrawn (${WITHDRAWN_MARKER}); GitHub "latest" unchanged.`);
  }

  let dispatched = false;
  if (!skipDispatch) {
    dispatchSite({ siteRepo, repo, tag: good.tag_name });
    dispatched = true;
    log(`Dispatched site rebuild to ${siteRepo} for ${repo} ${good.tag_name}.`);
  }

  log(CACHE_NOTE);
  log(UPDATES_JSON_NOTE);
  return { repo, bad, good, dryRun: false, dispatched, flippedLatest: shouldFlipLatest };
}

export function parseArgs(argv) {
  const opts = {
    app: process.env.KS_APP || "",
    tag: process.env.KS_TAG || null,
    owner: process.env.KS_OWNER || DEFAULT_OWNER,
    siteRepo: process.env.KS_SITE_REPO || DEFAULT_SITE_REPO,
    dryRun: process.env.KS_DRY_RUN === "true",
    skipDispatch: false,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === "--app" && argv[i + 1] !== undefined) opts.app = argv[++i];
    else if (arg === "--tag" && argv[i + 1] !== undefined) opts.tag = argv[++i];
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
