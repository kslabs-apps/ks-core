// Spec 12 §3a.4 step 1: "Bring back the last good version" rollback tool and workflow checks.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import {
  CACHE_NOTE,
  UPDATES_JSON_NOTE,
  WITHDRAWN_MARKER,
  bringBack,
  compareSemver,
  isWithdrawnRelease,
  parseArgs,
  parseSemver,
  pickReleases,
  platformOfTag,
  validateApp,
  withWithdrawnNote,
} from "../tools/bring-back.mjs";

type Release = {
  id: number;
  tag_name: string;
  draft: boolean;
  prerelease: boolean;
  published_at: string;
  body?: string;
};

function makeApi(latest: Release | null, releases: Release[]) {
  const calls: Array<{ method: string; path: string; body: unknown }> = [];
  const api = (method: string, path: string, body?: unknown) => {
    calls.push({ method, path, body });
    if (method === "GET" && path.endsWith("/releases/latest")) {
      if (!latest) throw new Error("GitHub API GET .../releases/latest failed: HTTP 404 Not Found");
      return latest;
    }
    if (method === "GET" && path.includes("/releases?per_page=100&page=1")) {
      return releases;
    }
    if (method === "PATCH") {
      return { ok: true };
    }
    throw new Error(`Unexpected call: ${method} ${path}`);
  };
  return { api, calls };
}

test("normal rollback marks good true FIRST, then bad false, dispatches site rebuild, and prints notes", () => {
  const bad: Release = { id: 30, tag_name: "v1.4.0", draft: false, prerelease: false, published_at: "2026-12-24T10:00:00Z" };
  const good: Release = { id: 20, tag_name: "v1.3.1", draft: false, prerelease: false, published_at: "2026-12-20T10:00:00Z" };
  const older: Release = { id: 10, tag_name: "v1.3.0", draft: false, prerelease: false, published_at: "2026-12-10T10:00:00Z" };
  const { api, calls } = makeApi(bad, [bad, good, older]);
  const dispatches: Array<{ siteRepo: string; repo: string; tag: string }> = [];
  const logs: string[] = [];

  const result = bringBack({
    app: "karya-code",
    api,
    dispatchSite: (d) => dispatches.push(d),
    log: (line) => logs.push(line),
  });

  assert.equal(result.repo, "kslabs-apps/karya-code");
  assert.equal(result.bad.tag_name, "v1.4.0");
  assert.equal(result.good.tag_name, "v1.3.1");
  assert.equal(result.dryRun, false);
  assert.equal(result.dispatched, true);

  const patches = calls.filter((c) => c.method === "PATCH");
  assert.equal(patches.length, 2);
  assert.deepEqual(patches[0], { method: "PATCH", path: "repos/kslabs-apps/karya-code/releases/20", body: { make_latest: "true" } });
  assert.equal(patches[1].method, "PATCH");
  assert.equal(patches[1].path, "repos/kslabs-apps/karya-code/releases/30");
  assert.equal((patches[1].body as { make_latest: string; body: string }).make_latest, "false");
  assert.ok((patches[1].body as { make_latest: string; body: string }).body.includes(WITHDRAWN_MARKER));
  assert.ok((patches[1].body as { make_latest: string; body: string }).body.includes("v1.3.1"));
  assert.deepEqual(dispatches, [
    { siteRepo: "kslabs-apps/kslabs-apps.github.io", repo: "kslabs-apps/karya-code", tag: "v1.3.1" },
  ]);
  assert.ok(logs.includes(CACHE_NOTE));
  assert.ok(logs.includes(UPDATES_JSON_NOTE));
});

test("double rollback (1.5.0 -> 1.4.0 -> 1.3.2) picks strictly lower semver and never brings 1.5.0 back", () => {
  const v150: Release = { id: 50, tag_name: "v1.5.0", draft: false, prerelease: false, published_at: "2026-12-24T12:00:00Z" };
  const v140: Release = { id: 40, tag_name: "v1.4.0", draft: false, prerelease: false, published_at: "2026-12-20T12:00:00Z" };
  const v132: Release = { id: 32, tag_name: "v1.3.2", draft: false, prerelease: false, published_at: "2026-12-15T12:00:00Z" };
  const v131: Release = { id: 31, tag_name: "v1.3.1", draft: false, prerelease: false, published_at: "2026-12-10T12:00:00Z" };

  // First rollback: 1.5.0 -> 1.4.0
  const first = pickReleases([v150, v140, v132, v131], v150);
  assert.equal(first.bad.tag_name, "v1.5.0");
  assert.equal(first.good.tag_name, "v1.4.0");

  // Second rollback: 1.4.0 -> 1.3.2 (NOT 1.5.0 even though 1.5.0 has a newer published_at!)
  const second = pickReleases([v150, v140, v132, v131], v140);
  assert.equal(second.bad.tag_name, "v1.4.0");
  assert.equal(second.good.tag_name, "v1.3.2");
});

test("single-platform tags never become latest for all platforms unless only that platform exists", () => {
  // Without --tag, refuses to withdraw v1.4.0 when newer platform tags exist above it (e.g. Beam v1.8.1 vs 1.9.0)
  const v140: Release = { id: 40, tag_name: "v1.4.0", draft: false, prerelease: false, published_at: "2026-12-24T10:00:00Z" };
  const mac150: Release = { id: 50, tag_name: "mac-v1.5.0", draft: false, prerelease: false, published_at: "2026-12-25T10:00:00Z" };
  assert.throws(
    () => pickReleases([v140, mac150], v140),
    /Newer platform release\(s\) exist above v1\.4\.0 \(mac-v1\.5\.0\).*--tag/,
  );

  // Explicit --tag mac-v1.9.0 withdraws ONLY mac-v1.9.0 and leaves v1.8.1 untouched as latest
  const v181: Release = { id: 181, tag_name: "v1.8.1", draft: false, prerelease: false, published_at: "2026-12-20T10:00:00Z", body: "Good release" };
  const mac190: Release = { id: 190, tag_name: "mac-v1.9.0", draft: false, prerelease: false, published_at: "2026-12-27T10:00:00Z", body: "Bad Mac release" };
  const { api, calls } = makeApi(v181, [mac190, v181]);
  const res = bringBack({ app: "kiran-beam", tag: "mac-v1.9.0", api, dispatchSite: () => {}, log: () => {} });
  assert.equal(res.bad.tag_name, "mac-v1.9.0");
  assert.equal(res.good.tag_name, "v1.8.1");
  assert.equal(res.flippedLatest, false);
  const patches = calls.filter((c) => c.method === "PATCH");
  assert.equal(patches.length, 1);
  assert.equal(patches[0].path, "repos/kslabs-apps/kiran-beam/releases/190");
  assert.ok(!("make_latest" in (patches[0].body as object)), "must not touch make_latest on v1.8.1");
  const patchedBody = (patches[0].body as { body: string }).body;
  assert.ok(patchedBody.startsWith("Bad Mac release"));
  assert.ok(patchedBody.includes(WITHDRAWN_MARKER));
  assert.equal(isWithdrawnRelease({ body: patchedBody }), true);
  assert.equal(withWithdrawnNote(patchedBody, "v1.8.1"), patchedBody, "idempotent marker");

  // Single-platform tags below latest are skipped for multi-platform rollback
  const android139: Release = { id: 39, tag_name: "android-v1.3.9", draft: false, prerelease: false, published_at: "2026-12-23T10:00:00Z" };
  const mac139: Release = { id: 38, tag_name: "mac-v1.3.9", draft: false, prerelease: false, published_at: "2026-12-23T09:00:00Z" };
  const win139: Release = { id: 37, tag_name: "windows-v1.3.9", draft: false, prerelease: false, published_at: "2026-12-23T08:00:00Z" };
  const chrome139: Release = { id: 36, tag_name: "chrome-v1.3.9", draft: false, prerelease: false, published_at: "2026-12-23T07:00:00Z" };
  const tv139: Release = { id: 35, tag_name: "google-tv-v1.3.9", draft: false, prerelease: false, published_at: "2026-12-23T06:00:00Z" };
  const v131: Release = { id: 31, tag_name: "v1.3.1", draft: false, prerelease: false, published_at: "2026-12-20T10:00:00Z" };

  // Skips all 5 single-platform tags and picks multi-platform v1.3.1
  const picked = pickReleases([v140, android139, mac139, win139, chrome139, tv139, v131], v140);
  assert.equal(picked.good.tag_name, "v1.3.1");

  // Mixed single-platform tags with no multi-platform fallback -> refuses
  assert.throws(
    () => pickReleases([v140, android139, mac139], v140),
    /single-platform releases are not promoted/,
  );

  // Plain v1.0.0 with ONLY android-v0.9.0 below it -> MUST refuse (never promote single-platform tag for all platforms)
  const v100: Release = { id: 100, tag_name: "v1.0.0", draft: false, prerelease: false, published_at: "2026-12-24T10:00:00Z" };
  const android090: Release = { id: 90, tag_name: "android-v0.9.0", draft: false, prerelease: false, published_at: "2026-12-20T10:00:00Z" };
  assert.throws(
    () => pickReleases([v100, android090], v100),
    /single-platform releases are not promoted/,
  );

  // Single-platform latest rolls back within its own platform only (skipping withdrawn releases)
  const android140: Release = { id: 41, tag_name: "android-v1.4.0", draft: false, prerelease: false, published_at: "2026-12-24T11:00:00Z" };
  const android139Withdrawn: Release = { id: 39, tag_name: "android-v1.3.9", draft: false, prerelease: false, published_at: "2026-12-23T10:00:00Z", body: WITHDRAWN_MARKER };
  const android138: Release = { id: 38, tag_name: "android-v1.3.8", draft: false, prerelease: false, published_at: "2026-12-22T10:00:00Z" };
  const singlePicked = pickReleases([android140, mac139, android139], android140);
  assert.equal(singlePicked.good.tag_name, "android-v1.3.9");
  assert.equal(pickReleases([android140, android139Withdrawn, android138], android140).good.tag_name, "android-v1.3.8");
});

test("skips drafts and prereleases when selecting the previous good release", () => {
  const bad: Release = { id: 50, tag_name: "v2.0.0", draft: false, prerelease: false, published_at: "2026-12-24T12:00:00Z" };
  const draft: Release = { id: 40, tag_name: "v1.9.0", draft: true, prerelease: false, published_at: "2026-12-23T12:00:00Z" };
  const pre: Release = { id: 35, tag_name: "v1.9.0-rc.1", draft: false, prerelease: true, published_at: "2026-12-22T12:00:00Z" };
  const good: Release = { id: 25, tag_name: "v1.8.0", draft: false, prerelease: false, published_at: "2026-12-21T12:00:00Z" };

  const picked = pickReleases([bad, draft, pre, good], bad);
  assert.equal(picked.bad.tag_name, "v2.0.0");
  assert.equal(picked.good.tag_name, "v1.8.0");
});

test("refuses cleanly when no previous good release exists", () => {
  const only: Release = { id: 1, tag_name: "v1.0.0", draft: false, prerelease: false, published_at: "2026-12-24T10:00:00Z" };
  const draft: Release = { id: 2, tag_name: "v0.9.0", draft: true, prerelease: false, published_at: "2026-12-20T10:00:00Z" };
  const pre: Release = { id: 3, tag_name: "v0.9.1-beta", draft: false, prerelease: true, published_at: "2026-12-21T10:00:00Z" };
  const { api, calls } = makeApi(only, [only, draft, pre]);
  let dispatched = false;

  assert.throws(
    () => bringBack({ app: "potli-zip", api, dispatchSite: () => { dispatched = true; }, log: () => {} }),
    /No previous non-draft, non-prerelease release/,
  );
  assert.equal(dispatched, false);
  assert.equal(calls.filter((c) => c.method === "PATCH").length, 0);
});

test("refuses cleanly when no current latest release exists", () => {
  const good: Release = { id: 10, tag_name: "v1.0.0", draft: false, prerelease: false, published_at: "2026-12-20T10:00:00Z" };
  const { api, calls } = makeApi(null, [good]);
  let dispatched = false;

  assert.throws(
    () => bringBack({ app: "potli-zip", api, dispatchSite: () => { dispatched = true; }, log: () => {} }),
    /No current "latest" release/,
  );
  assert.equal(dispatched, false);
  assert.equal(calls.filter((c) => c.method === "PATCH").length, 0);
});

test("--dry-run performs zero writes and zero dispatches and prints max-age=600 and updates.json notes", () => {
  const bad: Release = { id: 2, tag_name: "v1.2.0", draft: false, prerelease: false, published_at: "2026-12-24T10:00:00Z" };
  const good: Release = { id: 1, tag_name: "v1.1.0", draft: false, prerelease: false, published_at: "2026-12-20T10:00:00Z" };
  const { api, calls } = makeApi(bad, [bad, good]);
  const logs: string[] = [];
  let dispatched = false;

  const opts = parseArgs(["--app", "griha-hub", "--dry-run"]);
  assert.equal(opts.dryRun, true);
  assert.equal(opts.app, "griha-hub");

  const result = bringBack({
    ...opts,
    api,
    dispatchSite: () => { dispatched = true; },
    log: (line) => logs.push(line),
  });
  assert.equal(result.dryRun, true);
  assert.equal(result.dispatched, false);
  assert.equal(dispatched, false);
  assert.equal(calls.filter((c) => c.method !== "GET").length, 0);
  assert.ok(logs.some((l) => l.includes("dry-run")));
  assert.ok(logs.some((l) => l.includes("max-age=600")));
  assert.ok(logs.some((l) => l.includes("collect-apps.mjs")));
});

test("rejects invalid app names and parses semver/platform tags strictly", () => {
  assert.equal(validateApp("karya-code"), "karya-code");
  assert.equal(validateApp("potli-zip"), "potli-zip");
  for (const invalid of ["", "   ", "Karya-Code", "kslabs-apps/karya-code", "../evil", "foo_bar", "foo bar", "a;rm -rf /"]) {
    assert.throws(() => validateApp(invalid), /Invalid app repository name/, `should reject ${JSON.stringify(invalid)}`);
  }
  assert.deepEqual(parseSemver("v1.4.0"), [1, 4, 0]);
  assert.deepEqual(parseSemver("google-tv-v2.10.3"), [2, 10, 3]);
  assert.equal(parseSemver("v1.4.0-rc.1"), null);
  assert.ok(compareSemver([1, 4, 0], [1, 5, 0]) < 0);
  assert.equal(platformOfTag("v1.4.0"), null);
  assert.equal(platformOfTag("google-tv-v1.4.0"), "google-tv");
  assert.equal(platformOfTag("android-v1.4.0"), "android");
  assert.equal(platformOfTag("mac-v1.4.0"), "mac");
  assert.equal(platformOfTag("windows-v1.4.0"), "windows");
  assert.equal(platformOfTag("chrome-v1.4.0"), "chrome");
});

test("bring-back.yml is a reusable workflow_call with KS_SITE_DISPATCH_TOKEN scoped only to dispatch-site", () => {
  const yaml = readFileSync(new URL("../../.github/workflows/bring-back.yml", import.meta.url), "utf8");
  assert.match(yaml, /workflow_call:/);
  assert.doesNotMatch(yaml, /on:\s*\n\s*workflow_dispatch:/);
  assert.match(yaml, /\n      tag:\n/);
  assert.match(yaml, /--tag "\$KS_TAG"/);
  assert.match(yaml, /dry-run:/);
  assert.match(yaml, /default:\s*false/);
  assert.match(yaml, /permissions:\s*\n\s*contents:\s*write/);
  assert.match(yaml, /\^\[a-z0-9-\]\+\$/);
  assert.match(yaml, /max-age=600/);
  assert.match(yaml, /collect-apps\.mjs/);
  assert.doesNotMatch(yaml, /ignoring make_latest/);
  assert.doesNotMatch(yaml, /Step 2/);
  const envRefs = yaml.match(/secrets\.KS_SITE_DISPATCH_TOKEN/g) ?? [];
  assert.equal(envRefs.length, 1, "KS_SITE_DISPATCH_TOKEN must be passed only to the dispatch step");
  assert.doesNotMatch(yaml, /scheduled run/, "the site has no timed update");
  assert.match(yaml, /by_hand="gh workflow run pages\.yml -R \$KS_SITE_REPO"/);
});
