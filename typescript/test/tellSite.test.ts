// "Tell the site" (typescript/tools/tell-site.mjs, specs/release-workflow.md): the only automatic
// way a release reaches the website, so a message that did not get through must be plainly visible.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { byHand, shown, tellSite } from "../tools/tell-site.mjs";

const KEY = "not-a-real-key";
const COMMAND = "gh workflow run pages.yml -R o/site";
const manifest = (tag: string) => JSON.stringify({ schema: 1, apps: { app: { app: { macos: { tag }, windows: { tag: "windows-v1.2.2" } } } } });

type Answer = { status?: number; body?: string } | Error;

/** Runs the step with these answers: first the messages', then updates.json's (the last one stays). */
async function tell(options: { sent?: Answer[]; pages?: Answer[]; check?: boolean; env?: Record<string, string> } = {}) {
  const summary = join(mkdtempSync(join(tmpdir(), "ks-tell-")), "summary");
  const sent = [...(options.sent ?? [{ status: 204 }])], pages = [...(options.pages ?? [])];
  const messages: { url: string; body: any; key: string }[] = [], lines: string[] = [], waits: number[] = [];
  let asked = 0;
  const request = async (url: string, init: any) => {
    const list = init.method === "POST" ? sent : pages;
    if (init.method === "POST") messages.push({ url, body: JSON.parse(init.body), key: init.headers.Authorization });
    else asked++;
    const answer = list.length > 1 ? list.shift()! : list[0];
    if (answer instanceof Error) throw answer;
    const status = answer.status ?? 200;
    return { ok: status < 300, status, text: async () => answer.body ?? "" };
  };
  const status = await tellSite(
    { GH_TOKEN: KEY, KS_SITE_REPO: "o/site", KS_REPO: "o/app", KS_TAG: "mac-v1.2.3", KS_SITE_WAIT_SECONDS: "30", GITHUB_STEP_SUMMARY: summary, ...options.env },
    { check: options.check ?? false },
    { request, wait: async (ms: number) => { waits.push(ms); }, log: (line: string) => lines.push(line) },
  );
  const out = lines.join("\n"), text = existsSync(summary) ? readFileSync(summary, "utf8") : "";
  assert.ok(!out.includes(KEY) && !text.includes(KEY), "the key is never shown");
  return { status, out, summary: text, messages, asked, waits };
}

/** Not told: the run fails red (exit 1), and its summary has a heading and the exact command. */
function needsAHand(r: Awaited<ReturnType<typeof tell>>, why: RegExp) {
  assert.equal(r.status, 1, "a failed site notification turns the run red");
  assert.match(r.out, /^::error title=The website does not show app mac-v1\.2\.3::/m);
  assert.ok(r.out.includes(COMMAND));
  assert.match(r.summary, /^## The website does not show app mac-v1\.2\.3: one command is needed\n/);
  assert.ok(r.summary.includes(`\n\`\`\`bash\n${COMMAND}\n\`\`\`\n`));
  assert.match(r.summary, why);
  assert.doesNotMatch(r.summary + r.out, /schedule/);
}

test("the site is told and shows the version", async () => {
  const r = await tell({ pages: [{ body: manifest("mac-v1.2.2") }, { body: manifest("mac-v1.2.3") }] });
  assert.equal(r.status, 0);
  assert.deepEqual(r.messages, [{
    url: "https://api.github.com/repos/o/site/dispatches",
    body: { event_type: "app-released", client_payload: { repo: "o/app", tag: "mac-v1.2.3" } },
    key: `Bearer ${KEY}`,
  }]);
  assert.equal(r.asked, 2);
  assert.match(r.out, /Verified: https:\/\/site\/updates\.json shows app mac-v1\.2\.3\./);
  assert.doesNotMatch(r.out + r.summary, /::warning|## /);
});

test("a missing key, a refusal and a site that does not follow each ask for the command by hand", async () => {
  const none = await tell({ env: { GH_TOKEN: "" } });
  needsAHand(none, /KS_SITE_DISPATCH_TOKEN is not set/);
  assert.equal(none.messages.length, 0);

  const refused = await tell({ sent: [{ status: 403, body: '{"message":"Resource not accessible by personal access token"}' }] });
  needsAHand(refused, /HTTP 403: Resource not accessible by personal access token/);
  assert.deepEqual([refused.messages.length, refused.asked], [1, 0], "a refusal is not asked again");

  const late = await tell({ pages: [{ body: manifest("mac-v1.2.2") }] });
  needsAHand(late, /did not show app mac-v1\.2\.3 within 30 s \(last seen: app\.macos=mac-v1\.2\.2,app\.windows=windows-v1\.2\.2\)/);
  assert.equal(late.asked, 3);

  needsAHand(await tell({ pages: [new Error("offline")] }), /last seen: fetch-failed/);
  needsAHand(await tell({ pages: [{ body: "<html>" }] }), /last seen: invalid-json/);
  needsAHand(await tell({ pages: [{ status: 404 }] }), /last seen: HTTP 404/);
});

test("GitHub's own trouble is tried again", async () => {
  const later = await tell({ sent: [{ status: 502 }, new Error("reset"), { status: 204 }], pages: [{ body: manifest("mac-v1.2.3") }] });
  assert.deepEqual([later.status, later.messages.length, later.waits.length], [0, 3, 2]);
  assert.match(later.out, /Verified/);
  const never = await tell({ sent: [{ status: 502 }] });
  needsAHand(never, /HTTP 502/);
  assert.equal(never.messages.length, 3);
});

test("a rehearsal starts nothing on the site, and fails when the site could not be told", async () => {
  const ok = await tell({ check: true });
  assert.deepEqual([ok.status, ok.asked, ok.summary], [0, 0, ""]);
  assert.equal(ok.messages[0].body.event_type, "release-rehearsal", "the site's workflow listens for app-released only");
  for (const bad of [await tell({ check: true, env: { GH_TOKEN: "" } }), await tell({ check: true, sent: [{ status: 404 }] })]) {
    assert.equal(bad.status, 1);
    assert.match(bad.out, /^::error title=The website cannot be told::/m);
    assert.match(bad.summary, /Nothing was published/);
  }
});

test("a platform's tag counts for its platform only, and a repository with client and server parts is read", () => {
  const apps = (entry: unknown) => ({ apps: { app: entry } });
  assert.equal(shown(apps({ app: { windows: { tag: "mac-v1.0.0" } } }), "app", "mac-v1.0.0").ok, false);
  assert.equal(shown(apps({ client: { android: { tag: "v1.14.0" } }, server: { macos: { tag: "v1.13.0" } } }), "app", "v1.14.0").ok, true);
  assert.deepEqual(shown({ apps: {} }, "app", "v1.0.0"), { ok: false, seen: "app-absent" });
  assert.deepEqual(shown(apps({}), "app", "v1.0.0"), { ok: false, seen: "no-tags" });
  assert.deepEqual(shown(null, "app", "v1.0.0"), { ok: false, seen: "app-absent" });
  assert.equal(byHand("o/site"), COMMAND);
});

test("the command line: unknown options and missing names stop it", () => {
  const tool = fileURLToPath(new URL("../tools/tell-site.mjs", import.meta.url));
  const cli = (...args: string[]) => spawnSync(process.execPath, [tool, ...args], { encoding: "utf8", env: { PATH: process.env.PATH } });
  assert.equal(cli("--send").status, 2);
  assert.equal(cli().status, 2);
});
