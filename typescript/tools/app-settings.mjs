#!/usr/bin/env node
// Compares the GitHub settings of every app with one list, shared/app-settings.json, and says in
// plain words what differs (specs/app-settings.md). Node's standard library and gh.
//
//   node typescript/tools/app-settings.mjs [--app <repo>]            reads only; exit 1 on a difference
//   node typescript/tools/app-settings.mjs --app <repo> --apply      changes that one app to the list
//
// --apply prints every old value before it changes it, so that it can be put back. Like
// solo-mode-switch.mjs, which it uses, it is refused to an AI tool and to a workflow (owner-only.mjs).
//
// The branches and tags of the environment "production", and the secrets, are in
// shared/release-secrets.json; the rules a release checks itself are in environment-check.mjs.

import { execFileSync } from "node:child_process";
import { readFileSync, realpathSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { coversReleaseTags, environmentProblems, soloProblems } from "./environment-check.mjs";
import { applyRefused } from "./owner-only.mjs";
import { runSoloModeSwitch } from "./solo-mode-switch.mjs";
import { ciPassProblems } from "./suite-check.mjs";

const shared = (name) => JSON.parse(readFileSync(new URL(`../../shared/${name}`, import.meta.url), "utf8"));
export const LIST = shared("app-settings.json");
const PRODUCTION = shared("release-secrets.json").environment;
const SOLO = "KS_RELEASE_MODE";
const CI = ".github/workflows/ci.yml";

/** What the list wants for one app: the common values with the app's own differences. */
export function wantedFor(repo, list = LIST) {
  const { common } = list, own = list.apps[repo];
  if (!own) throw new Error(`${repo} is not in shared/app-settings.json`);
  const solo = own.solo ?? common.solo;
  return {
    repo, solo, why: own.why ?? "", owner: list.owner,
    variables: { ...common.variables, ...own.variables, ...(solo ? { [SOLO]: "solo" } : {}) },
    main: { ...common.main, check: own.check === false ? null : common.main.check },
    tags: common.tags,
  };
}

/** What is wrong with the list itself. */
export function listProblems(list) {
  const problems = [];
  for (const [repo, own] of Object.entries(list.apps)) {
    for (const key of Object.keys(own)) if (!["solo", "check", "variables", "why"].includes(key)) problems.push(`${repo}: "${key}" is unknown`);
    if (SOLO in (own.variables ?? {})) problems.push(`${repo}: ${SOLO} follows from "solo"`);
    const { solo, main } = wantedFor(repo, list);
    if (solo && !main.check) problems.push(`${repo}: solo mode needs the check`);
    if ((!solo || !main.check) && !own.why) problems.push(`${repo}: a difference in "solo" or "check" needs its "why"`);
  }
  return problems;
}

const missing = (e) => /HTTP 404/.test(e.message);
function whole(answer, key) {
  const list = answer?.[key];
  if (!Array.isArray(list) || list.length !== answer.total_count) throw new Error(`an incomplete list of ${key}`);
  return list;
}

/** One app's settings as GitHub has them. It throws when one cannot be read. */
export function readLive(get) {
  const live = { variables: Object.fromEntries(whole(get("actions/variables?per_page=30"), "variables").map((v) => [v.name, v.value])) };
  try {
    const e = get(`environments/${PRODUCTION.name}`);
    const rules = e.protection_rules ?? [];
    live.environment = {
      limited: e.deployment_branch_policy?.custom_branch_policies === true,
      reviewers: rules.filter((r) => r.type === "required_reviewers").flatMap((r) => r.reviewers ?? []).map((r) => r.reviewer.login ?? r.reviewer.slug),
      wait: rules.find((r) => r.type === "wait_timer")?.wait_timer ?? 0,
    };
    live.environment.patterns = live.environment.limited ? whole(get(`environments/${PRODUCTION.name}/deployment-branch-policies?per_page=100`), "branch_policies").map(({ id, name, type = "branch" }) => ({ id, name, type })) : [];
  } catch (e) { if (!missing(e)) throw e; live.environment = null; }
  const rulesets = get("rulesets?per_page=100");
  if (!Array.isArray(rulesets) || rulesets.length === 100) throw new Error("an incomplete list of rulesets");
  live.rulesets = rulesets.map((r) => get(`rulesets/${r.id}`));
  for (const r of live.rulesets) if (!Array.isArray(r.bypass_actors) || !Array.isArray(r.rules)) throw new Error(`the ruleset "${r.name}" is not shown completely to this account`);
  try { live.ci = Buffer.from(get(`contents/${CI}?ref=main`).content, "base64").toString("utf8"); } catch (e) { if (!missing(e)) throw e; live.ci = null; }
  return live;
}

const coversMain = (r) => {
  const names = ["refs/heads/main", "~DEFAULT_BRANCH", "~ALL"];
  const { include = [], exclude = [] } = r.conditions?.ref_name ?? {};
  return include.some((n) => names.includes(n)) && !exclude.some((n) => names.includes(n));
};
const checksOf = (r) => r.rules.filter((x) => x.type === "required_status_checks").flatMap((x) => x.parameters?.required_status_checks ?? []);
const RULES = {
  deletion: "deleting", non_fast_forward: "force pushes", update: "moving",
};

/** The rulesets of one kind against the list: { say: [...], change: null | { old, body } }. */
function rulesetDifference(live, { target, covers, refs, name, rules, check }) {
  const all = live.rulesets.filter((r) => r.target === target && r.enforcement === "active" && covers(r));
  const what = target === "tag" ? "the release tags" : "main";
  const say = [], add = [];
  for (const type of rules) if (!all.some((r) => r.rules.some((x) => x.type === type))) { say.push(`${what}: nothing forbids ${RULES[type]}`); add.push({ type }); }
  const has = !check || all.some((r) => checksOf(r).some((c) => c.context === check.context && c.integration_id === check.integration_id));
  if (!has) {
    const other = all.flatMap(checksOf).some((c) => c.context === check.context);
    say.push(other ? `${what}: the check "${check.context}" is required, but not from GitHub Actions, so anything with write access could report it` : `${what}: the check "${check.context}" is not required`);
  }
  const bypassed = all.filter((r) => r.bypass_actors.length);
  for (const r of bypassed) say.push(`${what}: ${r.bypass_actors.length} actor(s) may bypass the ruleset "${r.name}"`);
  if (!say.length) return { say, change: [] };
  // One ruleset of the repository's own takes what is missing; a bypass is closed where it is.
  const mine = all.filter((r) => (r.source_type ?? "Repository") === "Repository");
  const home = mine[0] ?? { name, target, enforcement: "active", bypass_actors: [], conditions: { ref_name: { include: refs, exclude: [] } }, rules: [] };
  const change = [];
  for (const r of new Set([...(add.length || !has ? [home] : []), ...mine.filter((x) => x.bypass_actors.length)])) {
    const merged = r === home ? [...r.rules, ...add] : [...r.rules];
    if (r === home && !has) {
      const at = merged.findIndex((x) => x.type === "required_status_checks");
      const before = at < 0 ? { strict_required_status_checks_policy: false, do_not_enforce_on_create: false, required_status_checks: [] } : merged[at].parameters;
      const rule = { type: "required_status_checks", parameters: { ...before, required_status_checks: [...before.required_status_checks.filter((c) => c.context !== check.context), check] } };
      if (at < 0) merged.push(rule); else merged[at] = rule;
    }
    const plain = (x, list) => ({ name: x.name, target: x.target, enforcement: x.enforcement, bypass_actors: [], conditions: x.conditions, rules: list });
    change.push({ id: r.id, old: r.id ? { ...plain(r, r.rules), bypass_actors: r.bypass_actors } : null, body: plain(r, merged) });
  }
  return { say, change };
}

/**
 * What differs, and what would make it equal. `say`: one line each. `byHand`: those that this tool
 * does not change. `steps`: { what, old, run(request) }, in the order that never leaves a release
 * open: the rules first, the owner's click last.
 */
export function compare(wanted, live) {
  const say = [], byHand = [], steps = [];
  const hand = (line) => { say.push(line); byHand.push(line); };

  if (wanted.main.check && live.ci === null) hand(`it has no ${CI} on main, so ${wanted.main.check.context} never reports: a rule that requires it would stop every pull request`);
  else if (wanted.main.check) for (const p of ciPassProblems(CI, live.ci)) hand(p);

  const sets = [
    { target: "branch", covers: coversMain, refs: ["refs/heads/main"], ...wanted.main },
    { target: "tag", covers: (r) => coversReleaseTags(r.conditions?.ref_name, PRODUCTION.tags), refs: PRODUCTION.tags.map((t) => `refs/tags/${t}`), ...wanted.tags },
  ];
  for (const set of sets) {
    const d = rulesetDifference(live, set);
    say.push(...d.say);
    for (const { id, old, body } of d.change) steps.push({ what: `the ruleset "${body.name}"`, old, run: (request) => request(id ? "PUT" : "POST", id ? `rulesets/${id}` : "rulesets", body) });
  }
  const known = new Set([...wanted.main.rules, "required_status_checks"]);
  for (const r of live.rulesets.filter((x) => x.target === "branch" && x.enforcement === "active" && coversMain(x))) {
    for (const x of r.rules) if (!known.has(x.type)) hand(`main: the ruleset "${r.name}" has the rule "${x.type}", which is not on the list`);
    for (const c of checksOf(r)) if (c.context !== wanted.main.check?.context) hand(`main: the check "${c.context}" is required, which is not on the list`);
  }

  const env = live.environment;
  const sync = "scripts/sync-prod-secrets.sh of KS-Suite sets it up";
  if (!env) hand(`the environment ${PRODUCTION.name} does not exist; ${sync}`);
  else if (!env.limited) hand(`${PRODUCTION.name} may be used from any branch or tag; ${sync}`);
  else {
    const at = `environments/${PRODUCTION.name}/deployment-branch-policies`;
    const list = [...PRODUCTION.branches.map((name) => ({ type: "branch", name })), ...PRODUCTION.tags.map((name) => ({ type: "tag", name }))];
    const same = (a) => (b) => a.type === b.type && a.name === b.name;
    for (const p of list.filter((p) => !env.patterns.some(same(p)))) {
      say.push(`${PRODUCTION.name} does not allow the ${p.type} ${p.name}`);
      steps.push({ what: `${PRODUCTION.name}: the ${p.type} ${p.name}`, old: null, run: (request) => request("POST", at, p) });
    }
    for (const { id, ...p } of env.patterns.filter((p) => !list.some(same(p)))) {
      say.push(`${PRODUCTION.name} allows the ${p.type} ${p.name}, which is not a release`);
      steps.push({ what: `${PRODUCTION.name}: the ${p.type} ${p.name}`, old: p, run: (request) => request("DELETE", `${at}/${id}`) });
    }
  }
  if (env?.wait) hand(`${PRODUCTION.name} holds every release for ${env.wait} minute(s)`);

  for (const [name, value] of Object.entries(wanted.variables)) {
    const now = live.variables[name];
    if (name === SOLO || now === value) continue;
    say.push(`the variable ${name} is ${now === undefined ? "missing" : `"${now}"`}, not "${value}"`);
    steps.push({ what: `the variable ${name}`, old: now ?? null, run: (request) => now === undefined ? request("POST", "actions/variables", { name, value }) : request("PATCH", `actions/variables/${name}`, { name, value }) });
  }
  // By name only: what it holds is not known.
  for (const name of Object.keys(live.variables)) if (!(name in wanted.variables) && name !== SOLO) hand(`the variable ${name} is not on the list`);

  // Solo mode and the reviewer belong together, and the switch changes them in the right order.
  const mode = live.variables[SOLO], reviewers = env?.reviewers ?? [];
  const before = say.length;
  if (wanted.solo) {
    if (mode !== "solo") say.push(`solo mode is off (${SOLO} is ${mode === undefined ? "missing" : `"${mode}"`})`);
    if (reviewers.length) say.push(`${PRODUCTION.name} waits for ${reviewers.join(", ")}, so each release needs a click`);
  } else {
    if (mode !== undefined) say.push(`${SOLO} is "${mode}", but this app is not in solo mode`);
    if (env && !reviewers.includes(wanted.owner)) say.push(`${PRODUCTION.name} does not wait for the owner, and this app is not in solo mode`);
  }
  if (env && say.length > before) steps.push({ what: "solo mode", solo: wanted.solo, old: { [SOLO]: mode ?? null, reviewers }, run: null });
  return { say, byHand, steps };
}

/** Changes one app to the list. `get` and `request` are GitHub's. */
export function apply(wanted, { get, request, log = console.log }) {
  const { say, byHand, steps } = compare(wanted, readLive(get));
  if (!say.length) { log(`${wanted.repo}: nothing to change.`); return; }
  if (byHand.length) throw new Error(`nothing was changed; first by hand:\n${byHand.map((l) => `  - ${l}`).join("\n")}`);
  log(`${wanted.repo}: ${steps.length} change(s). To undo one, put its old value back.`);
  for (const step of steps) {
    log(`- ${step.what}; old value: ${step.old === null ? "none" : JSON.stringify(step.old)}`);
    if (step.run) { step.run(request); continue; }
    if (step.solo) {
      // The click goes only when GitHub, asked again, shows that the rules replace it.
      const open = soloProblems(get, PRODUCTION.branches[0]);
      if (open.length) throw new Error(`solo mode was not switched on: ${open.join("; ")}`);
    }
    runSoloModeSwitch({ repo: wanted.repo, action: step.solo ? "enable" : "undo", apply: true, reviewer: step.solo ? "" : wanted.owner, get, request, log: () => {} });
  }
  const left = compare(wanted, readLive(get)).say;
  if (left.length) throw new Error(`read again, it still differs:\n${left.map((l) => `  - ${l}`).join("\n")}`);
  log(`${wanted.repo}: read again, as on the list.`);
}

/** Every app (or the named ones) against the list. Answers how many differ or cannot be read. */
export function report(repos, getFor, { list = LIST, log = console.log } = {}) {
  let bad = 0;
  for (const repo of repos) {
    const wanted = wantedFor(repo, list), get = getFor(repo);
    const mode = wanted.solo ? "solo" : `not solo: ${wanted.why}`;
    try {
      const { say } = compare(wanted, readLive(get));
      // The same question a release asks before it builds.
      const stops = environmentProblems(get, false, () => {}, PRODUCTION, wanted.variables[SOLO] ?? "");
      if (!say.length && !stops.length) { log(`${repo}: as on the list (${mode})`); continue; }
      log(`${repo}: ${say.length} difference(s) (${mode})`);
      for (const line of say) log(`  - ${line}`);
      for (const line of stops) log(`  - a release would stop: the environment ${PRODUCTION.name}: ${line}`);
    } catch (e) { log(`${repo}: cannot be compared: ${e.message}`); }
    bad++;
  }
  return bad;
}

function github(repo) {
  const call = (method, path, body) => {
    const full = path.startsWith("../") ? path.slice(3) : `repos/${repo}/${path}`;
    let out;
    try {
      out = execFileSync("gh", ["api", "-X", method, full, ...(body === undefined ? [] : ["--input", "-"])], { encoding: "utf8", input: body === undefined ? undefined : JSON.stringify(body), stdio: ["pipe", "pipe", "pipe"], maxBuffer: 1 << 26 });
    } catch (e) { throw new Error(`${method} ${path}: ${String(e.stderr || e.message).trim().split("\n")[0]}`); }
    return out.trim() ? JSON.parse(out) : null;
  };
  return { get: (path) => call("GET", path), request: call };
}

function main(argv) {
  let app = "", change = false;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--app" && argv[i + 1] && !app) app = argv[++i];
    else if (argv[i] === "--apply") change = true;
    else { console.error("usage: app-settings.mjs [--app <repo>] | --app <repo> --apply"); return 2; }
  }
  const all = Object.keys(LIST.apps);
  const repo = all.find((r) => r === app || r.split("/")[1] === app);
  if (app && !repo) { console.error(`app-settings: ${app} is not on the list: ${all.map((r) => r.split("/")[1]).join(", ")}`); return 2; }
  if (change) {
    if (!repo) { console.error("app-settings: --apply needs --app <repo>: one app at a time"); return 2; }
    const refused = applyRefused();
    if (refused) { console.error(`app-settings: ${refused}`); return 2; }
    apply(wantedFor(repo), github(repo));
    return 0;
  }
  const bad = report(repo ? [repo] : all, (r) => github(r).get);
  console.log(bad ? `${bad} app(s) differ. Nothing was changed. One app is changed to the list with --app <repo> --apply, with the owner's yes.` : `${repo ? "" : "Every app is as on the list. "}Nothing was changed.`);
  return bad ? 1 : 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) {
  try { process.exit(main(process.argv.slice(2))); } catch (e) { console.error(`app-settings: ${e.message}`); process.exit(1); }
}
