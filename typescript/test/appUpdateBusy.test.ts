// D73: zero-403 updater. The manifest, its CDN copy and the rate-limit wait, against a real HTTP server on 127.0.0.1.
import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer, type Server } from "node:http";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  BUSY_BACKOFF_FIRST_MS,
  BUSY_BACKOFF_MAX_MS,
  MANIFEST_FALLBACK_URL,
  MANIFEST_URL,
  UpdateCheckBusy,
  busyBackoffMs,
  createUpdateStore,
  isBusyError,
  isRateLimited,
  parseRetryAfter,
} from "../src/index.ts";

const MIN = 60_000;

test("the addresses: the manifest, then its CDN copy, never GitHub's API", () => {
  assert.equal(MANIFEST_URL, "https://kslabs-apps.github.io/updates.json");
  assert.equal(MANIFEST_FALLBACK_URL, "https://raw.githubusercontent.com/kslabs-apps/kslabs-apps.github.io/main/site/updates.json");
  assert.ok(!MANIFEST_FALLBACK_URL.includes("api.github.com"));
});

test("the wait after a rate limit equals the shared fixture", () => {
  const f = JSON.parse(readFileSync(join(dirname(fileURLToPath(import.meta.url)), "../../shared/update-timing.json"), "utf8"));
  assert.equal(BUSY_BACKOFF_FIRST_MS, f.busyBackoffFirstMs);
  assert.equal(BUSY_BACKOFF_MAX_MS, f.busyBackoffMaxMs);
  assert.ok(f.busyCases.length >= 10);
  for (const c of f.busyCases) assert.equal(busyBackoffMs(c.refusals, c.retryAfterSeconds), c.waitMs, JSON.stringify(c));
  assert.deepEqual([1, 2, 3, 4, 5, 6, 7].map((n) => busyBackoffMs(n, null) / MIN), [2, 4, 8, 16, 32, 60, 60]);
});

test("only 403 and 429 are a rate limit; Retry-After is read as seconds only", () => {
  assert.deepEqual([200, 304, 403, 404, 429, 500, 503].map(isRateLimited), [false, false, true, false, true, false, false]);
  assert.equal(parseRetryAfter(" 120 "), 120);
  assert.equal(parseRetryAfter("Wed, 21 Oct 2026 07:28:00 GMT"), null);
  assert.equal(parseRetryAfter("-5"), null);
  assert.equal(parseRetryAfter(null), null);
});

test("the store never shows HTTP 403 or 429, also when the app's own note would", async () => {
  for (const error of [new UpdateCheckBusy(1), new Error("HTTP 403"), new Error("status 429 Too Many Requests"), "GitHub said 403"]) {
    const store = createUpdateStore({ check: async () => { throw error; }, errorNote: () => ({ key: "app.raw", params: { detail: String(error) } }) }, "KS App");
    await store.checkNow();
    assert.deepEqual(store.getState().note, { key: "common.appUpdate.checkBusy" }, String(error));
  }
  const other = createUpdateStore({ check: async () => { throw new Error("offline"); } }, "KS App");
  await other.checkNow();
  assert.equal(other.getState().note?.key, "common.appUpdate.checkFailed");
  assert.ok(!isBusyError(new Error("version 1.4030.0")), "a number inside another one is not a status");
});

test("the English and Hindi texts exist and name no number", () => {
  const root = join(dirname(fileURLToPath(import.meta.url)), "../../lang/common");
  for (const lang of ["en", "hi"]) {
    const text = JSON.parse(readFileSync(join(root, `${lang}.json`), "utf8"))["common.appUpdate.checkBusy"];
    assert.ok(typeof text === "string" && text.length > 10, lang);
    assert.doesNotMatch(text, /403|429|HTTP/);
  }
});

// A small driver as a Tauri app would write it: manifest, then the CDN copy after a press, and the wait.
async function serve(routes: Record<string, { status: number; body?: string; headers?: Record<string, string> }>) {
  const seen: { path: string; etag: string | undefined }[] = [];
  const server: Server = createServer((req, res) => {
    seen.push({ path: req.url ?? "", etag: req.headers["if-none-match"] as string | undefined });
    const r = routes[req.url ?? ""] ?? { status: 404 };
    res.writeHead(r.status, r.headers ?? {});
    res.end(r.status === 304 ? undefined : r.body ?? "");
  });
  await new Promise<void>((ok) => server.listen(0, "127.0.0.1", ok));
  const port = (server.address() as { port: number }).port;
  return { seen, routes, base: `http://127.0.0.1:${port}`, close: () => new Promise((ok) => server.close(ok)) };
}

function driver(base: string, clock: { now: number }) {
  const state = { etag: null as string | null, busyUntil: 0, refusals: 0 };
  const local = (url: string) => base + (url === MANIFEST_URL ? "/primary" : url === MANIFEST_FALLBACK_URL ? "/cdn" : "/elsewhere");
  async function ask(url: string, primary: boolean): Promise<{ ok: true; status: number } | { ok: false; busy: number | null }> {
    const res = await fetch(local(url), { headers: primary && state.etag ? { "If-None-Match": state.etag } : {} });
    if (isRateLimited(res.status)) return { ok: false, busy: parseRetryAfter(res.headers.get("retry-after")) ?? 0 };
    if (res.status === 200 || (res.status === 304 && primary && state.etag)) {
      if (primary) state.etag = res.headers.get("etag") ?? state.etag;
      return { ok: true, status: res.status };
    }
    return { ok: false, busy: null };
  }
  return {
    state,
    async checkNow(): Promise<number> {
      if (state.busyUntil > clock.now) throw new UpdateCheckBusy(state.busyUntil);
      const first = await ask(MANIFEST_URL, true);
      if (first.ok) return first.status;
      const second = await ask(MANIFEST_FALLBACK_URL, false);
      if (second.ok) return second.status;
      const busy = [first, second].filter((r) => !r.ok && r.busy !== null) as { busy: number }[];
      if (busy.length === 0) throw new Error("offline");
      state.refusals += 1;
      state.busyUntil = clock.now + busyBackoffMs(state.refusals, Math.max(...busy.map((b) => b.busy)));
      throw new UpdateCheckBusy(state.busyUntil);
    },
  };
}

test("loopback: 200, then 304 with the ETag", async () => {
  const s = await serve({ "/primary": { status: 200, body: "{}", headers: { ETag: '"m1"' } } });
  try {
    const d = driver(s.base, { now: 0 });
    assert.equal(await d.checkNow(), 200);
    s.routes["/primary"] = { status: 304 };
    assert.equal(await d.checkNow(), 304);
    assert.deepEqual(s.seen, [{ path: "/primary", etag: undefined }, { path: "/primary", etag: '"m1"' }]);
  } finally { await s.close(); }
});

test("loopback: a failed manifest is answered by the CDN copy, without the ETag", async () => {
  const s = await serve({ "/primary": { status: 503 }, "/cdn": { status: 200, body: "{}", headers: { ETag: '"cdn"' } } });
  try {
    const d = driver(s.base, { now: 0 });
    d.state.etag = '"m1"';
    assert.equal(await d.checkNow(), 200);
    assert.deepEqual(s.seen.map((x) => [x.path, x.etag]), [["/primary", '"m1"'], ["/cdn", undefined]]);
    assert.equal(d.state.etag, '"m1"', "the CDN's ETag is not kept");
  } finally { await s.close(); }
});

test("loopback: 403 and 429 become the busy note, with a wait and no request during it", async () => {
  for (const status of [403, 429]) {
    const s = await serve({ "/primary": { status, headers: { "Retry-After": "300" } }, "/cdn": { status } });
    try {
      const clock = { now: 1_000_000 };
      const d = driver(s.base, clock);
      const store = createUpdateStore({ check: async () => { await d.checkNow(); return { result: "upToDate", version: "1.0.0" }; } }, "KS App");
      await store.checkNow();
      assert.deepEqual(store.getState().note, { key: "common.appUpdate.checkBusy" }, `HTTP ${status}`);
      assert.equal(d.state.busyUntil, clock.now + 5 * MIN);
      await store.checkNow();
      assert.equal(s.seen.length, 2, "no request while it waits");
      clock.now += 5 * MIN;
      s.routes["/primary"] = { status: 200, body: "{}" };
      await store.checkNow();
      assert.equal(store.getState().note?.key, "common.appUpdate.upToDate");
    } finally { await s.close(); }
  }
});
