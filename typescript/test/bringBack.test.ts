// Spec 12 §3a.4 step 1: "Bring back the last good version" rollback tool and workflow checks.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { CACHE_NOTE, bringBack, parseArgs, pickReleases, validateApp } from "../tools/bring-back.mjs";

type Release = {
  id: number;
  tag_name: string;
  draft: boolean;
  prerelease: boolean;
  published_at: string;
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

test("normal rollback flips make_latest, dispatches site rebuild, and prints max-age=600 note", () => {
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
  assert.deepEqual(patches, [
    { method: "PATCH", path: "repos/kslabs-apps/karya-code/releases/30", body: { make_latest: "false" } },
    { method: "PATCH", path: "repos/kslabs-apps/karya-code/releases/20", body: { make_latest: "true" } },
  ]);
  assert.deepEqual(dispatches, [
    { siteRepo: "kslabs-apps/kslabs-apps.github.io", repo: "kslabs-apps/karya-code", tag: "v1.3.1" },
  ]);
  assert.ok(logs.some((l) => l.includes("max-age=600")), `expected max-age=600 note in logs: ${logs.join("\n")}`);
  assert.ok(logs.includes(CACHE_NOTE));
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

test("--dry-run performs zero writes and zero dispatches and prints max-age=600 note", () => {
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
});

test("rejects invalid app names strictly", () => {
  assert.equal(validateApp("karya-code"), "karya-code");
  assert.equal(validateApp("potli-zip"), "potli-zip");
  for (const invalid of ["", "   ", "Karya-Code", "kslabs-apps/karya-code", "../evil", "foo_bar", "foo bar", "a;rm -rf /"]) {
    assert.throws(() => validateApp(invalid), /Invalid app repository name/, `should reject ${JSON.stringify(invalid)}`);
  }
});

test("bring-back.yml workflow validates app, passes KS_APPS_DISPATCH_TOKEN only to dispatch step", () => {
  const yaml = readFileSync(new URL("../../.github/workflows/bring-back.yml", import.meta.url), "utf8");
  assert.match(yaml, /workflow_dispatch:/);
  assert.match(yaml, /required:\s*true/);
  assert.match(yaml, /dry-run:/);
  assert.match(yaml, /default:\s*false/);
  assert.match(yaml, /permissions:\s*\n\s*contents:\s*write/);
  assert.match(yaml, /\^\[a-z0-9-\]\+\$/);
  assert.match(yaml, /max-age=600/);
  const secretRefs = yaml.match(/KS_APPS_DISPATCH_TOKEN/g) ?? [];
  const envRefs = yaml.match(/secrets\.KS_APPS_DISPATCH_TOKEN/g) ?? [];
  assert.equal(envRefs.length, 1, "KS_APPS_DISPATCH_TOKEN must be passed only to the dispatch step");
  assert.ok(secretRefs.length <= 3);
});
