// One list of GitHub settings for every app (typescript/tools/app-settings.mjs, specs/app-settings.md),
// against a stand-in for GitHub that keeps what it is told.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
// @ts-ignore: a plain JavaScript module
import { applyRefused } from "../tools/owner-only.mjs";
// @ts-ignore: a plain JavaScript module
import { LIST, apply, compare, listProblems, readLive, report, wantedFor } from "../tools/app-settings.mjs";

const TAGS = ["v*", "android-v*", "google-tv-v*", "mac-v*", "windows-v*", "chrome-v*"];
const CI = readFileSync(new URL("fixtures/ci/pachisi-ludo.yml", import.meta.url), "utf8");
const repo = "kslabs-apps/pachisi-ludo", kavach = "kslabs-apps/kavach-vault", karya = "kslabs-apps/karya-code";
/** The list with one app that still waits for the owner's click: today none does, and the tool still knows how. */
const WITH_CLICK = { ...LIST, apps: { ...LIST.apps, [kavach]: { solo: false, check: false, why: "a test" } } };
const check = { context: "ci-pass", integration_id: 15368 };
const required = (...checks: object[]) => ({ type: "required_status_checks", parameters: { strict_required_status_checks_policy: false, do_not_enforce_on_create: false, required_status_checks: checks } });
const rule = (type: string) => ({ type });

/** A repository's settings, as GitHub had them for a solo app on 2026-12-26. */
const solo = () => ({
  variables: { KS_RELEASE_MODE: "solo" } as Record<string, string>,
  env: { reviewers: [] as string[], wait: 0, limited: true, patterns: [{ id: 1, type: "branch", name: "main" }, ...TAGS.map((name, i) => ({ id: i + 2, type: "tag", name }))] } as any,
  rulesets: [
    { id: 1, name: "Protect main", target: "branch", enforcement: "active", bypass_actors: [], conditions: { ref_name: { include: ["refs/heads/main"], exclude: [] } }, rules: [rule("deletion"), rule("non_fast_forward"), required(check)] },
    { id: 2, name: "Protect release tags", target: "tag", enforcement: "active", bypass_actors: [], conditions: { ref_name: { include: TAGS.map((t) => `refs/tags/${t}`), exclude: [] } }, rules: [rule("deletion"), rule("update")] },
  ] as any[],
  ci: CI as string | null,
});
/** The same before solo mode: the owner's click, and no required check. */
const clicked = () => { const s = solo(); s.variables = {}; s.env.reviewers = [LIST.owner]; s.rulesets[0].rules.pop(); return s; };

function github(state: any) {
  const log: string[] = [];
  const no = (path: string) => { throw new Error(`gh: Not Found (HTTP 404) ${path}`); };
  const get = (path: string): any => {
    const p = path.replace(/\?.*/, "");
    const user = /^\.\.\/users\/(.*)$/.exec(p);
    if (user) return { id: 7, login: user[1] };
    if (p === "actions/variables") return { total_count: Object.keys(state.variables).length, variables: Object.entries(state.variables).map(([name, value]) => ({ name, value })) };
    if (p.startsWith("actions/variables/")) { const n = p.slice(18); return n in state.variables ? { name: n, value: state.variables[n] } : no(p); }
    if (p === "environments/production") return !state.env ? no(p) : { deployment_branch_policy: state.env.limited ? { protected_branches: false, custom_branch_policies: true } : null, protection_rules: [...(state.env.reviewers.length ? [{ type: "required_reviewers", reviewers: state.env.reviewers.map((login: string) => ({ type: "User", reviewer: { login } })) }] : []), ...(state.env.wait ? [{ type: "wait_timer", wait_timer: state.env.wait }] : [])] };
    if (p.endsWith("/deployment-branch-policies")) return { total_count: state.env.patterns.length, branch_policies: state.env.patterns };
    if (p === "rulesets") return state.rulesets.map(({ id, name, target }: any) => ({ id, name, target }));
    if (p.startsWith("rulesets/")) return structuredClone(state.rulesets.find((r: any) => `${r.id}` === p.slice(9)));
    if (p === "rules/branches/main") return state.rulesets.filter((r: any) => r.target === "branch" && r.enforcement === "active").flatMap((r: any) => r.rules.map((x: any) => ({ ...x, ruleset_id: r.id })));
    if (p === "contents/.github/workflows/ci.yml") return state.ci === null ? no(p) : { content: Buffer.from(state.ci).toString("base64") };
    return no(p);
  };
  const request = (method: string, path: string, body?: any) => {
    log.push(`${method} ${path}`);
    if (path === "actions/variables") state.variables[body.name] = body.value;
    else if (path.startsWith("actions/variables/")) { const n = path.slice(18); if (!(n in state.variables)) no(path); if (method === "DELETE") delete state.variables[n]; else state.variables[n] = body.value; }
    else if (path === "environments/production") state.env = { ...state.env, reviewers: body.reviewers.map(() => LIST.owner), wait: body.wait_timer };
    else if (path.endsWith("/deployment-branch-policies")) state.env.patterns.push({ id: 100 + state.env.patterns.length, ...body });
    else if (path.includes("/deployment-branch-policies/")) state.env.patterns = state.env.patterns.filter((x: any) => `${x.id}` !== path.split("/").at(-1));
    else if (path === "rulesets") state.rulesets.push({ id: 50 + state.rulesets.length, ...body });
    else if (path.startsWith("rulesets/")) state.rulesets = state.rulesets.map((r: any) => (`${r.id}` === path.slice(9) ? { id: r.id, ...body } : r));
    else assert.fail(`${method} ${path}`);
    return null;
  };
  return { get, request, log, state };
}
const differs = (state: any, app = repo) => compare(wantedFor(app, WITH_CLICK), readLive(github(state).get)).say;
function applied(state: any, app = repo) {
  const g = github(state), out: string[] = [];
  apply(wantedFor(app), { ...g, log: (l: string) => out.push(l) });
  return { ...g, out: out.join("\n") };
}

test("the list: common values once, a reason for each app that differs, and no secret", () => {
  assert.deepEqual(listProblems(LIST), []);
  assert.equal(Object.keys(LIST.apps).length, 11);
  for (const app of Object.keys(LIST.apps)) assert.equal(wantedFor(app).solo, true, `${app} waits for a click at GitHub (owner, 2026-12-27: none does)`);
  const text = readFileSync(new URL("../../shared/app-settings.json", import.meta.url), "utf8");
  for (const s of JSON.parse(readFileSync(new URL("../../shared/release-secrets.json", import.meta.url), "utf8")).secrets) assert.ok(!text.includes(s.name), `${s.name} is in release-secrets.json`);
  assert.deepEqual(wantedFor(karya).variables, { KS_BUILD_PLACE: "own", KS_RELEASE_MODE: "solo" });
  assert.throws(() => wantedFor("kslabs-apps/other"), /not in shared\/app-settings\.json/);
  const bad = (own: object) => listProblems({ ...LIST, apps: { "o/x": own } }).join();
  assert.match(bad({ solo: false }), /needs its "why"/);
  assert.match(bad({ check: false, why: "x" }), /solo mode needs the check/);
  assert.match(bad({ variables: { KS_RELEASE_MODE: "solo" } }), /follows from "solo"/);
  assert.match(bad({ sole: true }), /"sole" is unknown/);
});

test("an app as it is today does not differ, also when its rules are written in another way", () => {
  assert.deepEqual(differs(solo()), []);
  assert.deepEqual(differs(clicked(), kavach), []);
  const other = solo();
  other.rulesets[0].conditions.ref_name.include = ["~DEFAULT_BRANCH"];
  other.rulesets[1].conditions.ref_name.include = ["refs/tags/v*", "refs/tags/*-v*"];
  assert.deepEqual(differs(other), []);
});

test("each difference is one plain line", () => {
  const with_ = (change: (s: any) => void, app = repo) => { const s = solo(); change(s); return differs(s, app).join("; "); };
  for (const [change, why] of [
    [(s) => { s.variables = {}; }, /^solo mode is off \(KS_RELEASE_MODE is missing\)$/],
    [(s) => { s.env.reviewers = ["someone"]; }, /^production waits for someone, so each release needs a click$/],
    [(s) => { s.env.wait = 5; }, /holds every release for 5 minute/],
    [(s) => { s.env = null; }, /production does not exist/],
    [(s) => { s.env.limited = false; }, /from any branch or tag/],
    [(s) => { s.env.patterns.pop(); }, /^production does not allow the tag chrome-v\*$/],
    [(s) => { s.env.patterns.push({ id: 9, type: "branch", name: "*" }); }, /^production allows the branch \*, which is not a release$/],
    [(s) => { s.rulesets[0].rules.pop(); }, /^main: the check "ci-pass" is not required$/],
    [(s) => { s.rulesets[0].rules[2] = required({ context: "ci-pass" }); }, /not from GitHub Actions/],
    [(s) => { s.rulesets[0].rules[2] = required(check, { context: "old", integration_id: 15368 }); }, /^main: the check "old" is required, which is not on the list$/],
    [(s) => { s.rulesets[0].rules.push(rule("pull_request")); }, /has the rule "pull_request", which is not on the list/],
    [(s) => { s.rulesets[0].enforcement = "disabled"; }, /nothing forbids deleting; main: nothing forbids force pushes; main: the check/],
    [(s) => { s.rulesets[1].rules.pop(); }, /^the release tags: nothing forbids moving$/],
    [(s) => { s.rulesets[1].conditions.ref_name.exclude = ["refs/tags/v*"]; }, /the release tags: nothing forbids deleting/],
    [(s) => { s.rulesets[1].bypass_actors = [{ actor_id: 5 }]; }, /^the release tags: 1 actor\(s\) may bypass/],
    [(s) => { s.variables.OTHER = "do-not-show"; }, /^the variable OTHER is not on the list$/],
    [(s) => { s.ci = null; }, /has no \.github\/workflows\/ci\.yml on main/],
    [(s) => { s.ci = CI.replace("if: always()", "if: success()"); }, /needs "if: always\(\)"/],
  ] as [(s: any) => void, RegExp][]) assert.match(with_(change), why);
  assert.equal(with_(() => {}, karya), 'the variable KS_BUILD_PLACE is missing, not "own"');
  assert.match(with_(() => {}, kavach), /KS_RELEASE_MODE is "solo", but this app is not in solo mode; production does not wait for the owner/);
});

test("the report reads only, says what a release would do, and goes on after an app it cannot read", () => {
  const g = { [repo]: github({ ...solo(), variables: {}, env: { ...solo().env, patterns: [] } }), [karya]: github(solo()), [kavach]: github(clicked()) };
  const out: string[] = [];
  const getFor = (r: string) => (r === karya ? () => { throw new Error("HTTP 403"); } : g[r].get);
  assert.equal(report([repo, karya, kavach], getFor, { list: WITH_CLICK, log: (l: string) => out.push(l) }), 2);
  const text = out.join("\n");
  assert.match(text, /pachisi-ludo: 8 difference\(s\) \(solo\)/);
  assert.match(text, /a release would stop: the environment production: it names no branch or tag/);
  assert.match(text, /karya-code: cannot be compared: HTTP 403/);
  assert.match(text, /kavach-vault: as on the list \(not solo: /);
  for (const r of Object.values(g)) assert.deepEqual(r.log, []);
});

test("--apply: the rules first and the click last, each old value shown, and a second run changes nothing", () => {
  const r = applied(clicked());
  assert.deepEqual(r.log, ["PUT rulesets/1", "PATCH actions/variables/KS_RELEASE_MODE", "POST actions/variables", "PUT environments/production"]);
  assert.match(r.out, /- the ruleset "Protect main"; old value: \{"name":"Protect main".*"non_fast_forward"\}\]\}/);
  assert.match(r.out, /- solo mode; old value: \{"KS_RELEASE_MODE":null,"reviewers":\["\w+"\]\}/);
  assert.match(r.out, /read again, as on the list\.$/);
  assert.deepEqual(r.state, solo());
  assert.deepEqual(applied(r.state).log, []);

  const more = solo();
  more.rulesets = [];
  more.env.patterns = [...more.env.patterns.slice(0, 6), { id: 40, type: "branch", name: "*" }];
  const s = applied(more, karya);
  assert.deepEqual(s.log, ["POST rulesets", "POST rulesets", "POST environments/production/deployment-branch-policies", "DELETE environments/production/deployment-branch-policies/40", "POST actions/variables"]);
  assert.match(s.out, /the branch \*; old value: \{"name":"\*","type":"branch"\}/);

  const kept = solo();
  kept.rulesets[0].bypass_actors = [{ actor_id: 5 }];
  kept.rulesets[0].rules[2] = required({ context: "ci-pass" });
  assert.deepEqual(applied(kept).state, solo(), "a bypass is closed and the check is replaced, the rest stays");
});

test("--apply back to the owner's click", () => {
  const r = github(solo());
  apply(wantedFor(repo, { ...LIST, apps: { [repo]: { solo: false, why: "a test" } } }), { ...r, log: () => {} });
  assert.deepEqual(r.state.env.reviewers, [LIST.owner]);
  assert.deepEqual(r.log, ["PUT environments/production", "DELETE actions/variables/KS_RELEASE_MODE"], "the reviewer is back before solo mode ends");
});

test("--apply changes nothing while something needs a hand, and keeps the click when the rules are not seen", () => {
  const s = clicked();
  s.ci = null;
  const g = github(s);
  assert.throws(() => apply(wantedFor(repo), { ...g, log: () => {} }), /nothing was changed; first by hand:\n {2}- it has no \.github\/workflows\/ci\.yml/);
  assert.deepEqual(g.log, []);
  const h = github(clicked());
  const request = (m: string, p: string, b: any) => (p.startsWith("rulesets") ? null : h.request(m, p, b)); // GitHub accepted it, and did not do it
  assert.throws(() => apply(wantedFor(repo), { get: h.get, request, log: () => {} }), /solo mode was not switched on: main does not require the "ci-pass"/);
  assert.deepEqual(h.state.env.reviewers, [LIST.owner]);
});

test("the command line: one named app to change, and only by a person at a terminal", () => {
  const cli = (args: string[], env = {}) => spawnSync(process.execPath, [fileURLToPath(new URL("../tools/app-settings.mjs", import.meta.url)), ...args], { encoding: "utf8", env: { PATH: "/nonexistent", ...env } });
  for (const [args, env, why] of [
    [["--apply"], {}, /--apply needs --app <repo>: one app at a time/], [["--app", "other"], {}, /other is not on the list: agni-forge/],
    [["--all"], {}, /^usage/], [["--app"], {}, /^usage/], [["--app", "karya-code", "--apply"], { CI: "true" }, /automated session \(CI is set\)/],
    [["--app", "karya-code", "--apply"], { CLAUDECODE: "1" }, /automated session \(CLAUDECODE is set\)/], [["--app", "karya-code", "--apply"], {}, /the input is no terminal/],
  ] as [string[], object, RegExp][]) {
    const r = cli(args, env);
    assert.deepEqual([r.status, why.test(r.stderr)], [2, true], r.stderr);
  }
});

test("only a person at a terminal may change settings, also with solo-mode-switch.mjs", () => {
  assert.equal(applyRefused({}, true), null);
  assert.match(applyRefused({}, false)!, /no terminal/);
  for (const name of ["CI", "CLAUDECODE", "CODEX_SANDBOX", "GEMINI_CLI", "CURSOR_AGENT", "ANTIGRAVITY_AGENT", "AI_AGENT"]) assert.match(applyRefused({ [name]: "1" }, true)!, new RegExp(`${name} is set`));
  // No gh is on this PATH, so even a missing guard would change nothing here.
  const solo = (args: string[], env = {}) => spawnSync(process.execPath, [fileURLToPath(new URL("../tools/solo-mode-switch.mjs", import.meta.url)), "--repo", "o/none", "--enable", ...args], { encoding: "utf8", env: { PATH: "/nonexistent", ...env } });
  for (const env of [{}, { CLAUDECODE: "1" }]) {
    const r = solo(["--apply"], env);
    assert.deepEqual([r.status, /--apply is refused/.test(r.stderr)], [2, true], r.stderr);
  }
  assert.doesNotMatch(solo([]).stderr, /refused/, "the plan may be asked for anywhere");
});
