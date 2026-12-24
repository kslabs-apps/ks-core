// The production secrets live in the environment "production" only (specs/release-workflow.md,
// "Secrets"): shared/release-secrets.json against the workflows, who may read them, how often the
// owner is asked, and that a missing one stops a production run by name.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, existsSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
// @ts-ignore - a plain .mjs tool
import { PRODUCTION_SECRETS, workflowSecretProblems } from "../tools/suite-check.mjs";

const folder = new URL("../../.github/workflows/", import.meta.url);
const names = readdirSync(folder).filter((f) => f.endsWith(".yml"));
const workflow = (name: string) => readFileSync(new URL(name, folder), "utf8");
const code = (text: string) => text.split("\n").filter((l) => !/^\s*#/.test(l)).join("\n");
const jobs = (name: string) => new Map(code(workflow(name)).split("\njobs:\n")[1].split(/\n(?=  [\w-]+:\n)/).map((p) => [/^\s*([\w-]+):/.exec(p)![1], p]));
const script = (text: string, name: string) => text.slice(text.indexOf(`# ${name} script: begin`), text.indexOf(`# ${name} script: end`));
const list = JSON.parse(readFileSync(new URL("../../shared/release-secrets.json", import.meta.url), "utf8"));
const shell = { skip: process.platform === "win32" };
const temp = () => mkdtempSync(join(tmpdir(), "ks-secrets-"));
const run = (text: string, env: Record<string, string>) => {
  const dir = temp();
  const r = spawnSync("bash", ["-eo", "pipefail", "-c", text], { cwd: dir, encoding: "utf8", env: { PATH: process.env.PATH, RUNNER_TEMP: dir, GITHUB_OUTPUT: join(dir, "out"), GITHUB_STEP_SUMMARY: join(dir, "summary"), ...env } });
  return { status: r.status, out: r.stdout + r.stderr, dir };
};

test("the list of secrets is the workflows' own, and well formed", () => {
  assert.deepEqual(list.environment, { name: "production", branches: ["main"], tags: ["v*", "android-v*", "google-tv-v*", "mac-v*", "windows-v*", "chrome-v*"] });
  const listed = list.secrets.map((s: { name: string }) => s.name);
  assert.equal(new Set(listed).size, listed.length);
  for (const s of list.secrets) {
    assert.match(s.name, /^[A-Z][A-Z0-9_]+$/);
    assert.ok(s.kinds.length && s.kinds.every((k: string) => ["kotlin", "tauri", "rust-native", "ks-utility"].includes(k)), s.name);
    assert.equal(typeof s.required, "boolean", s.name);
    assert.equal(s.required, s.when === undefined, `${s.name}: an optional one says when it is needed`);
    assert.ok(s.environment === "production" || s.environment === "organization" || s.environment === "", s.name);
    assert.match(s.description, /^\S[^\n]+\.$/, s.name);
  }
  const used = new Set(names.flatMap((n) => [...code(workflow(n)).matchAll(/secrets\.([A-Z]\w+)/g)].map((m) => m[1])));
  // The Mac certificates are read by a Tauri app's own build job.
  assert.deepEqual([...used].sort(), listed.filter((n: string) => !/^(APPLE|KS_MAC_CERT)_/.test(n)).sort());
  // Ordinary: the DEV keys and what a build reads. KS_SITE_DISPATCH_TOKEN is an organization secret. Everything else is production.
  for (const s of list.secrets) {
    const expected = s.name === "KS_SITE_DISPATCH_TOKEN" ? "organization" : /^(DEV_|TMDB_)/.test(s.name) ? "" : "production";
    assert.equal(s.environment, expected, s.name);
  }
  const spec = readFileSync(new URL("../../specs/release-workflow.md", import.meta.url), "utf8");
  const envCell = (env: string) => env === "organization" ? "`organization` (public repositories)" : env ? `\`${env}\`` : "none (the repository)";
  for (const s of list.secrets) {
    const row = `| \`${s.name}\` | ${s.kinds.join(", ")} | ${s.required ? "required" : `when ${s.when}`} | ${envCell(s.environment)} | `;
    assert.ok(spec.includes(`\n${row}`), `the table of specs/release-workflow.md has: ${row}`);
  }
  // Every app kind may use these: KS-Suite's templates read the token in an app's own jobs.
  const kinds = (name: string) => list.secrets.find((s: { name: string }) => s.name === name).kinds;
  assert.deepEqual(kinds("KS_UPDATE_KEY"), ["kotlin", "tauri", "rust-native"]);
  for (const name of ["KS_MAC_CERT_P12_BASE64", "KS_MAC_CERT_PASSWORD"]) assert.deepEqual(kinds(name), ["tauri", "rust-native"], name);
  assert.deepEqual(kinds("KS_APPS_DISPATCH_TOKEN"), ["ks-utility", "kotlin", "tauri", "rust-native"]);
  assert.deepEqual(kinds("KS_SITE_DISPATCH_TOKEN"), ["kotlin", "tauri", "rust-native"]);
});

test("only a job in the environment production reads a production secret, and a DEV build never enters it", () => {
  for (const name of names) {
    assert.deepEqual(workflowSecretProblems(name, workflow(name)), [], name);
    if (name === "notify-apps.yml" || name === "bring-back.yml") continue; // a tag of this repository, or a run by hand; never a DEV build
    for (const [id, job] of jobs(name)) {
      const environment = /\n    environment: (.*)/.exec(job)?.[1];
      if (!environment) continue;
      const expression = /^\$\{\{ (needs\.version\.outputs\.prod|inputs\.variant) == '(true|prod)' && 'production' \|\| '' \}\}$/.test(environment);
      const gated = environment === "production" && /\n    if: (>-\n[\s\S]*?)?.*(needs\.version\.outputs\.(prod|release) == 'true'|github\.ref_type == 'tag')/.test(job);
      assert.ok(expression || gated, `${name} ${id}: ${environment}`);
    }
  }
});

test("the owner is asked twice: once for every signing job together, once to publish", () => {
  const kotlin = jobs("kotlin-app-release.yml");
  assert.deepEqual([...kotlin].filter(([, j]) => /\n    environment:/.test(j)).map(([id]) => id), ["approve", "android", "publish"]);
  // They wait at the same moment: neither waits for the other.
  for (const id of ["approve", "android"]) assert.match(kotlin.get(id)!, /\n    needs: version\n/, id);
  assert.match(kotlin.get("approve")!, /\n    if: needs\.version\.outputs\.prod == 'true'\n/, "a release too");
  for (const id of ["mac", "windows"]) {
    assert.match(kotlin.get(id)!, /needs: \[version, approve\]/);
    assert.match(kotlin.get(id)!, /\(needs\.approve\.result == 'success' \|\| \(needs\.approve\.result == 'skipped' && needs\.version\.outputs\.prod != 'true'\)\) &&/, `${id}: nothing of a production run is built before the approval`);
  }
  // Tauri: approve runs beside the app's signing job, so neither the check nor the draft asks.
  const asks = (name: string) => [...jobs(name)].filter(([, j]) => /\n    environment:/.test(j)).map(([id]) => id);
  assert.deepEqual(asks("tauri-app-release-check.yml"), []);
  assert.deepEqual(asks("tauri-app-release-approve.yml"), ["approve"]);
  assert.deepEqual(asks("tauri-app-release-publish.yml"), ["publish"]);
  assert.deepEqual(asks("notify-apps.yml"), ["notify"]);
  assert.doesNotMatch(jobs("notify-apps.yml").get("notify")!, /matrix/, "one job, or every app would ask");
  assert.deepEqual(asks("ks-utility-bump.yml"), [], "the scheduled pin move waits for nobody");
});

test("a production build with a missing secret stops by name, and is never unsigned or DEV-signed", shell, () => {
  const kotlin = workflow("kotlin-app-release.yml");
  const keys = { KEYSTORE_BASE64: "k", KEYSTORE_PASSWORD: "p", KEY_ALIAS: "a", KEY_PASSWORD: "q" };
  const check = (env: Record<string, string>) => run(script(kotlin, "signing-secrets"), { ...keys, RELEASE: "true", REHEARSAL: "false", SEAL: "s", ...env });
  const all = check({});
  assert.equal(all.status, 0, all.out);
  assert.match(readFileSync(join(all.dir, "out"), "utf8"), /^signed=true$/m);
  for (const k of Object.keys(keys)) {
    const r = check({ [k]: "" });
    assert.equal(r.status, 1, k);
    assert.match(r.out, new RegExp(`::error::Missing signing secrets: ${k}\\.`));
  }
  assert.equal(check({ SEAL: "" }).status, 0, "a release seals nothing");
  assert.match(check({ SEAL: "", REHEARSAL: "true" }).out, /Missing signing secrets: DEV_KEYSTORE_BASE64\./);
  // The production value is never the DEV one, or the other way round.
  const values = [...code(kotlin).matchAll(/secrets\.(KEY\w+)/g)];
  assert.ok(values.length >= 12);
  for (const m of code(kotlin).matchAll(/^.*secrets\.(KEY\w+).*$/gm)) {
    assert.ok(m[0].includes(`needs.version.outputs.prod == 'true' && secrets.${m[1]} || (needs.version.outputs.prod != 'true' && secrets.DEV_${m[1]} || '')`), m[0].trim());
  }
  // The update key, before anything is built (and again where it is used).
  for (const name of ["kotlin-app-release.yml", "tauri-app-release-approve.yml"]) {
    const job = workflow(name).slice(workflow(name).indexOf("\n  approve:\n"));
    const step = job.slice(job.indexOf("- name: The update key signs"));
    const body = step.slice(step.indexOf("run: |\n") + 7).split("\n\n")[0];
    const r = run(body, { KS_UPDATE_KEY: "", KEYS: "" });
    assert.equal(r.status, 1, name);
    assert.match(r.out, /::error::Missing secret KS_UPDATE_KEY in the environment production/, name);
  }
});

test("no job passes a production secret on: later jobs get the certificate's digest, and files sealed with an ordinary one", () => {
  const kotlin = jobs("kotlin-app-release.yml");
  for (const id of ["draft", "verify-release", "verify-android"]) {
    for (const s of PRODUCTION_SECRETS) assert.doesNotMatch(kotlin.get(id)!, new RegExp(`secrets\\.${s}\\b`), `${id} ${s}`);
    assert.match(kotlin.get(id)!, /KS_SEAL: \$\{\{ secrets\.DEV_KEYSTORE_BASE64 \}\}/, id);
  }
  assert.match(kotlin.get("android")!, /\n      signed: \$\{\{ steps\.signing\.outputs\.signed \}\}\n      verified: \$\{\{ steps\.verify\.outputs\.verified \}\}\n      cert: \$\{\{ steps\.keystore\.outputs\.cert_sha256 \}\}\n/);
  assert.match(kotlin.get("draft")!, /needs\.android\.outputs\.signed == 'true' && needs\.android\.outputs\.verified == 'true'/);
  assert.match(kotlin.get("verify-android")!, /CERT: \$\{\{ needs\.android\.outputs\.cert \}\}[\s\S]*verify identity [^\n]*--cert "\$CERT"/);
});

test("every production run, Kotlin and Tauri, checks the environment before any job can wait for it", () => {
  for (const [name, job, condition] of [["kotlin-app-release.yml", "version", "prod == 'true'"], ["tauri-app-release-check.yml", "check", "variant == 'prod'"]]) {
    const text = jobs(name).get(job)!;
    assert.ok(text.includes(`- name: The environment production is protected\n        if: steps.variant.outputs.${condition}\n        env:\n          GH_TOKEN: \${{ github.token }}\n          GH_REPO: \${{ github.repository }}\n          KS_HANDS_FREE_RELEASE: \${{ vars.KS_HANDS_FREE_RELEASE }} # the app repository's variable\n          KS_RELEASE_MODE: \${{ vars.KS_RELEASE_MODE }} # optional repo variable ("solo" removes manual reviewer gate when ci-pass + tag rules hold)\n        run: node "$RUNNER_TEMP/ks-utility-newest/typescript/tools/environment-check.mjs"\n`), name);
    assert.ok(text.indexOf('fetch_at "$from"') < text.indexOf("environment-check.mjs"), `${name}: the tool is there by then`);
    assert.doesNotMatch(text, /\n    (environment|needs):|continue-on-error/, name);
    // Nothing starts beside it: every other job comes after it.
    for (const [id, other] of jobs(name)) if (id !== job) assert.match(other, new RegExp(`\\n    needs: (${job}\\n|\\[${job}\\b)`), `${name} ${id}`);
  }
});

test("the environment check: one good case, and each bad one named with its repair", shell, () => {
  const tool = fileURLToPath(new URL("../tools/environment-check.mjs", import.meta.url));
  const good = { protection_rules: [{ type: "required_reviewers", reviewers: [{ type: "User" }] }, { type: "branch_policy" }], deployment_branch_policy: { protected_branches: false, custom_branch_policies: true } };
  const patterns = [...list.environment.branches.map((name: string) => ({ name, type: "branch" })), ...list.environment.tags.map((name: string) => ({ name, type: "tag" }))];
  /** An answer of GitHub, or (text) gh's error. */
  const check = (environment: object | string, policies: object[] | string = patterns, total?: number) => {
    const dir = temp();
    const answer = (file: string, a: object | string) => {
      writeFileSync(join(dir, file), typeof a === "string" ? a : JSON.stringify(a));
      return typeof a === "string" ? `cat "${dir}/${file}" >&2; exit 1` : `cat "${dir}/${file}"`;
    };
    writeFileSync(join(dir, "gh"), `#!/bin/sh\ncase "$*" in\n"api repos/o/r/environments/production") ${answer("e", environment)};;\n"api repos/o/r/environments/production/deployment-branch-policies?per_page=100") ${answer("p", typeof policies === "string" ? policies : { total_count: total ?? policies.length, branch_policies: policies })};;\n*) echo "unexpected: $*" >&2; exit 1;;\nesac\n`);
    chmodSync(join(dir, "gh"), 0o755);
    const r = spawnSync(process.execPath, [tool], { encoding: "utf8", env: { PATH: `${dir}:${process.env.PATH}`, GH_REPO: "o/r" } });
    return { status: r.status, out: r.stdout + r.stderr };
  };
  const ok = check(good);
  assert.equal(ok.status, 0, ok.out);
  assert.doesNotMatch(ok.out, /::/);
  assert.equal(check(good, patterns.slice(0, 2)).status, 0, "an app without some platforms may allow less");

  const bad = (why: RegExp, ...a: Parameters<typeof check>) => {
    const r = check(...a);
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, why);
    assert.match(r.out, /::error::This production run stops before any approval or secret\. .*scripts\/sync-prod-secrets\.sh of KS-Suite/);
  };
  bad(/production of o\/r: it does not exist\./, "gh: Not Found (HTTP 404)\n");
  bad(/its rules cannot be read \(gh: Resource not accessible by integration \(HTTP 403\)\)/, "gh: Resource not accessible by integration (HTTP 403)\n");
  bad(/its rules cannot be read/, { message: "something else" });
  bad(/no required reviewer/, { ...good, protection_rules: [{ type: "branch_policy" }] });
  bad(/no required reviewer/, { ...good, protection_rules: [{ type: "required_reviewers", reviewers: [] }] });
  bad(/it allows every branch and tag/, { ...good, deployment_branch_policy: null });
  bad(/"protected branches only"/, { ...good, deployment_branch_policy: { protected_branches: true, custom_branch_policies: false } });
  bad(/the branch pattern "feat\/\*"/, good, [...patterns, { name: "feat/*", type: "branch" }]);
  bad(/the tag pattern "\*"/, good, [...patterns, { name: "*", type: "tag" }]);
  bad(/the branch pattern "v\*"/, good, [...patterns, { name: "v*", type: "branch" }]);
  bad(/names no branch or tag/, good, []);
  bad(/the branches and tags it allows cannot be read \(gh: HTTP 502\)/, good, "gh: HTTP 502\n");
  bad(/cannot be read \(an incomplete list\)/, good, patterns, 101);
  const both = check({ protection_rules: [], deployment_branch_policy: null });
  assert.match(both.out, /no required reviewer[\s\S]*every branch and tag/, "everything wrong is said at once");
});

test("suite-check: a production secret outside the environment, and pull_request_target, are refused", () => {
  const one = (text: string) => workflowSecretProblems("w.yml", text);
  const job = (body: string) => `on: push\njobs:\n  mac:\n${body}`;
  const reads = "    steps:\n      - env:\n          P: ${{ secrets.KS_MAC_CERT_PASSWORD }}\n        run: x\n";
  assert.match(one(job(reads)).join(), /w\.yml: the job mac names KS_MAC_CERT_PASSWORD without `environment: production`/);
  for (const environment of ["production", '"production"', "${{ needs.v.outputs.variant == 'prod' && 'production' || '' }}", "\n      name: production"]) assert.deepEqual(one(job(`    environment: ${environment}\n${reads}`)), [], environment);
  for (const environment of ["staging", "production-old", "${{ inputs.where }}", "\n      name: test\n      url: https://production"]) assert.equal(one(job(`    environment: ${environment}\n${reads}`)).length, 1, environment);
  for (const s of list.secrets) {
    const read = reads.replace("KS_MAC_CERT_PASSWORD", s.name);
    assert.equal(one(job(read)).length, s.environment === "production" ? 1 : 0, `${s.name} outside the environment`);
    assert.deepEqual(one(job(`    environment: production\n${read}`)), [], s.name);
  }
  assert.equal(one(job("    environment: production\n    steps: []\n  other:\n" + reads)).length, 1, "each job on its own");
  assert.equal(one(job(reads.replace("secrets.KS_MAC_CERT_PASSWORD", "secrets['KS_MAC_CERT_PASSWORD']"))).length, 1);
  assert.equal(one(job(reads.replace("secrets.KS_MAC_CERT_PASSWORD", "toJSON(secrets)"))).length, 1);
  assert.equal(one(`on: push\nenv:\n  P: \${{ secrets.KEY_PASSWORD }}\njobs:\n  a:\n    steps: []\n`).length, 1, "the workflow's own env");
  assert.deepEqual(one(job(reads.replace("KS_MAC_CERT_PASSWORD", "DEV_KEY_PASSWORD"))), [], "an ordinary one");
  assert.deepEqual(one(job("    steps: []\n    # secrets.KEY_PASSWORD, and pull_request_target\n")), [], "a comment");
  const call = "    uses: kslabs-apps/ks-utility/.github/workflows/kotlin-app-release.yml@release\n";
  assert.match(one(job(`${call}    secrets:\n      KEY_ALIAS: \${{ secrets.KEY_ALIAS }}\n`)).join(), /names KEY_ALIAS for a called workflow; pass `secrets: inherit`/);
  assert.deepEqual(one(job(`${call}    secrets: inherit\n`)), []);
  for (const on of ["on: pull_request_target", "on:\n  pull_request_target:\n    branches: [main]", "on: [push, pull_request_target]"]) assert.match(one(`${on}\njobs:\n  a:\n    steps: []\n`).join(), /pull_request_target/);
});

test("a production run without a reviewer passes only as a hands-free release with a guarded main", shell, () => {
  const tool = fileURLToPath(new URL("../tools/environment-check.mjs", import.meta.url));
  const environment = (reviewer: boolean) => ({ protection_rules: reviewer ? [{ type: "required_reviewers", reviewers: [{ type: "User" }] }] : [], deployment_branch_policy: { protected_branches: false, custom_branch_policies: true } });
  const pull = { type: "pull_request", ruleset_id: 1, parameters: { required_approving_review_count: 0 } };
  const status = { type: "required_status_checks", ruleset_id: 1, parameters: { required_status_checks: [{ context: "ci" }] } };
  const closed = { id: 1, bypass_actors: [] }, open = { id: 1, bypass_actors: [{ actor_type: "RepositoryRole", bypass_mode: "pull_request" }] }, hidden = { id: 1 };
  /** Each answer is GitHub's, or (text) gh's error; one that is left out is never asked for. */
  const check = (o: { on?: string; reviewer?: boolean; policies?: object[]; rules?: object | string; rulesets?: Record<number, object | string>; environment?: object }) => {
    const answers: Record<string, object | string | undefined> = {
      "environments/production": o.environment ?? environment(o.reviewer ?? false),
      "environments/production/deployment-branch-policies?per_page=100": { total_count: o.policies?.length ?? 1, branch_policies: o.policies ?? [{ name: "main", type: "branch" }] },
      "rules/branches/main?per_page=100": o.rules,
      ...Object.fromEntries(Object.entries(o.rulesets ?? {}).map(([id, a]) => [`rulesets/${id}`, a])),
    };
    const dir = temp();
    const cases = Object.entries(answers).filter(([, a]) => a !== undefined).map(([path, a], i) => {
      writeFileSync(join(dir, `a${i}`), typeof a === "string" ? a : JSON.stringify(a));
      return `"api repos/o/r/${path}") cat "${dir}/a${i}"${typeof a === "string" ? " >&2; exit 1" : ""};;\n`;
    });
    writeFileSync(join(dir, "gh"), `#!/bin/sh\ncase "$*" in\n${cases.join("")}*) echo "unexpected: $*" >&2; exit 1;;\nesac\n`);
    chmodSync(join(dir, "gh"), 0o755);
    const r = spawnSync(process.execPath, [tool], { encoding: "utf8", env: { PATH: `${dir}:${process.env.PATH}`, GH_REPO: "o/r", ...(o.on === undefined ? {} : { KS_HANDS_FREE_RELEASE: o.on }) } });
    return { status: r.status, out: r.stdout + r.stderr };
  };
  const guarded = { rules: [pull, status], rulesets: { 1: closed } };
  const passes = (o: Parameters<typeof check>[0]) => {
    const r = check(o);
    assert.equal(r.status, 0, r.out);
    return r.out;
  };
  const stops = (why: RegExp, o: Parameters<typeof check>[0]) => {
    const r = check(o);
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, why);
    assert.doesNotMatch(r.out, /is the gate/, r.out);
  };

  assert.match(passes({ on: "true", ...guarded }), /::notice::This release has no manual approval because main is the gate/);
  // Two rulesets may share the work, and one that can be bypassed beside a closed one takes nothing away.
  passes({ on: "true", rules: [pull, { ...status, ruleset_id: 2 }], rulesets: { 1: closed, 2: { id: 2, bypass_actors: [] } } });
  passes({ on: "true", rules: [{ ...pull, ruleset_id: 2 }, pull, status], rulesets: { 1: closed, 2: open } });

  // The variable must be exactly `true`; main is not even looked at.
  for (const on of [undefined, "", "false", "True", "TRUE", "1", "true "]) stops(/it has no required reviewer, so nothing waits/, { on, ...guarded });
  // With a reviewer nothing changes, whatever the variable says and whatever main is.
  for (const on of [undefined, "true"]) assert.doesNotMatch(passes({ on, reviewer: true }), /::/);

  stops(/but main does not require a pull request\./, { on: "true", rules: [status], rulesets: { 1: closed } });
  stops(/but main does not require a status check\./, { on: "true", rules: [pull], rulesets: { 1: closed } });
  stops(/but main does not require a status check\./, { on: "true", rules: [pull, { ...status, parameters: { required_status_checks: [] } }], rulesets: { 1: closed } });
  stops(/does not require a pull request[\s\S]*does not require a status check/, { on: "true", rules: [] });
  stops(/requires a pull request, but someone may bypass it \(ruleset 1\)/, { on: "true", rules: [pull, status], rulesets: { 1: open } });
  stops(/requires a status check, but someone may bypass it \(ruleset 2\)/, { on: "true", rules: [pull, { ...status, ruleset_id: 2 }], rulesets: { 1: closed, 2: open } });
  stops(/who may bypass it \(ruleset 1\) cannot be read \(GitHub does not show it to this token\)/, { on: "true", rules: [pull, status], rulesets: { 1: hidden } });
  stops(/who may bypass it \(ruleset 1\) cannot be read \(gh: HTTP 404\)/, { on: "true", rules: [pull, status], rulesets: { 1: "gh: HTTP 404\n" } });
  stops(/the rules of main cannot be read \(gh: HTTP 403\)/, { on: "true", rules: "gh: HTTP 403\n" });
  stops(/the rules of main cannot be read \(an incomplete list\)/, { on: "true", rules: { message: "x" } });
  stops(/the rules of main cannot be read \(an incomplete list\)/, { on: "true", rules: [...Array(98).fill({ type: "deletion", ruleset_id: 1 }), pull, status], rulesets: { 1: closed } });

  // The branch and tag policy is checked in every case.
  for (const o of [{ on: "true", ...guarded }, { on: "true", reviewer: true }, { reviewer: true }]) {
    const r = check({ ...o, policies: [{ name: "feat/*", type: "branch" }] });
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, /the branch pattern "feat\/\*"/);
  }
  const every = check({ on: "true", ...guarded, environment: { protection_rules: [], deployment_branch_policy: null } });
  assert.equal(every.status, 1, every.out);
  assert.match(every.out, /it allows every branch and tag/);
  assert.doesNotMatch(every.out, /is the gate/, "said only by a run that goes on");
});

test("publish tells the site last with KS_SITE_DISPATCH_TOKEN, checks updates.json (D95), and never fails the release", shell, () => {
  const steps = ["kotlin-app-release.yml", "tauri-app-release-publish.yml"].map((name) => {
    const text = workflow(name);
    assert.equal(text.match(/kslabs-apps\.github\.io/g)!.length, 1, `${name}: the address is one line`);
    assert.match(text, /\nenv:\n(  .*\n)*  KS_SITE_REPO: kslabs-apps\/kslabs-apps\.github\.io\n/, name);
    const job = jobs(name).get("publish")!;
    assert.match(job, /\n    environment: production\n/, name);
    assert.match(job, name.startsWith("kotlin") ? /needs\.version\.outputs\.release == 'true' &&/ : /github\.ref_type == 'tag' && inputs\.rehearsal != 'true' &&/, name);
    const last = job.split(/\n(?=      - )/).at(-1)!;
    assert.match(last, /^      - name: Tell the site\n        continue-on-error: true\n        env:\n          GH_TOKEN: \$\{\{ secrets\.KS_SITE_DISPATCH_TOKEN \}\}\n        run: /, name);
    assert.equal(code(text).match(/secrets\.KS_SITE_DISPATCH_TOKEN/g)!.length, 1, `${name}: only that step has the token`);
    return script(text, "site");
  });
  assert.equal(steps[0], steps[1], "both sides do the same");
  const tell = (opts: { token: string; ghStatus?: number; repo?: string; tag?: string; responses?: (string | null)[]; waitSecs?: number; pollSecs?: number }) => {
    const dir = temp();
    const responses = opts.responses ?? [];
    writeFileSync(join(dir, "gh"), `#!/bin/sh\necho "$*" > "${dir}/gh.log"\nexit ${opts.ghStatus ?? 0}\n`);
    writeFileSync(join(dir, "count"), "0");
    responses.forEach((body, idx) => {
      if (body !== null) writeFileSync(join(dir, `resp${idx}`), body);
    });
    writeFileSync(join(dir, "curl"), `#!/bin/sh
echo "$*" >> "${dir}/curl.log"
n=$(cat "${dir}/count")
echo $((n + 1)) > "${dir}/count"
if [ -f "${dir}/resp\${n}" ]; then cat "${dir}/resp\${n}"; exit 0; fi
exit 22
`);
    writeFileSync(join(dir, "sleep"), `#!/bin/sh\necho "$1" >> "${dir}/sleep.log"\n`);
    for (const f of ["gh", "curl", "sleep"]) chmodSync(join(dir, f), 0o755);
    writeFileSync(join(dir, "gh.log"), "");
    writeFileSync(join(dir, "curl.log"), "");
    const r = run(steps[0], {
      PATH: `${dir}:${process.env.PATH}`,
      GH_TOKEN: opts.token,
      KS_SITE_REPO: "o/site",
      KS_REPO: opts.repo ?? "o/app",
      KS_TAG: opts.tag ?? "mac-v1.2.3",
      KS_UPDATES_URL: "https://example.invalid/updates.json",
      KS_SITE_WAIT_SECONDS: String(opts.waitSecs ?? 30),
      KS_SITE_POLL_INTERVAL: String(opts.pollSecs ?? 15),
    });
    return {
      ...r,
      ghLog: readFileSync(join(dir, "gh.log"), "utf8").trim(),
      curlLog: readFileSync(join(dir, "curl.log"), "utf8").trim(),
      summary: existsSync(join(r.dir, "summary")) ? readFileSync(join(r.dir, "summary"), "utf8") : "",
    };
  };

  // 1. Missing token: warning + summary + exit 0, no gh or curl call.
  const without = tell({ token: "" });
  assert.deepEqual([without.status, without.ghLog, without.curlLog], [0, "", ""]);
  assert.match(without.out, /::warning::KS_SITE_DISPATCH_TOKEN is not set \(organisation secret for public repositories\): /);
  assert.match(without.summary, /KS_SITE_DISPATCH_TOKEN is not set \(organisation secret for public repositories\): /);

  // 2. Dispatch failure: warning + summary + exit 0, no curl call.
  const failed = tell({ token: "t", ghStatus: 1 });
  assert.deepEqual([failed.status, failed.curlLog], [0, ""]);
  assert.match(failed.out, /::warning::o\/site could not be told: the site shows mac-v1\.2\.3 after/);
  assert.match(failed.summary, /o\/site could not be told/);

  // 3. Stale then matching on platform-prefixed mac-v1.2.3.
  const stale = JSON.stringify({ schema: 1, apps: { app: { app: { macos: { tag: "mac-v1.2.2" }, windows: { tag: "windows-v1.2.2" } } } } });
  const freshMac = JSON.stringify({ schema: 1, apps: { app: { app: { macos: { tag: "mac-v1.2.3" }, windows: { tag: "windows-v1.2.2" } } } } });
  const okMac = tell({ token: "t", responses: [stale, freshMac] });
  assert.deepEqual([okMac.status, okMac.ghLog], [0, "api repos/o/site/dispatches -f event_type=app-released -f client_payload[repo]=o/app -f client_payload[tag]=mac-v1.2.3"]);
  assert.match(okMac.out, /Verified https:\/\/example\.invalid\/updates\.json shows app mac-v1\.2\.3\./);
  assert.doesNotMatch(okMac.out, /::warning::/);

  // 4. Multi-component griha-hub (client.* / server.*) with v* tag.
  const freshHub = JSON.stringify({ schema: 1, apps: { "griha-hub": { client: { android: { tag: "v1.14.0" } }, server: { macos: { tag: "v1.14.0" } } } } });
  const okHub = tell({ token: "t", repo: "o/griha-hub", tag: "v1.14.0", responses: [freshHub] });
  assert.equal(okHub.status, 0);
  assert.match(okHub.out, /Verified https:\/\/example\.invalid\/updates\.json shows griha-hub v1\.14\.0\./);

  // 5. Stale until timeout: clear warning + summary + exit 0 (never fails release).
  const timedOut = tell({ token: "t", responses: [stale, stale, stale], waitSecs: 30, pollSecs: 15 });
  assert.equal(timedOut.status, 0);
  assert.match(timedOut.out, /::warning::https:\/\/example\.invalid\/updates\.json did not show app mac-v1\.2\.3 within 30s \(last seen: app\.macos=mac-v1\.2\.2,app\.windows=windows-v1\.2\.2\)/);
  assert.match(timedOut.summary, /did not show app mac-v1\.2\.3 within 30s/);

  // 6. Fetch failure until timeout: clear warning + summary + exit 0.
  const fetchFail = tell({ token: "t", responses: [null, null], waitSecs: 15, pollSecs: 15 });
  assert.equal(fetchFail.status, 0);
  assert.match(fetchFail.out, /::warning::https:\/\/example\.invalid\/updates\.json did not show app mac-v1\.2\.3 within 15s \(last seen: fetch-failed\)/);
});

// issue: KU-077
test("the apps are told one after the other, a minute apart, and one failure does not stop the rest", shell, () => {
  const tell = (token: string, refuse = "") => {
    const dir = temp();
    writeFileSync(join(dir, "gh"), `#!/bin/sh\necho "$2" >> "${dir}/log"\n[ "$2" != "repos/${refuse}/dispatches" ] || { echo "HTTP 403"; exit 1; }\n`);
    writeFileSync(join(dir, "sleep"), `#!/bin/sh\necho "sleep $1" >> "${dir}/log"\n`);
    for (const f of ["gh", "sleep"]) chmodSync(join(dir, f), 0o755);
    writeFileSync(join(dir, "log"), "");
    const r = run(script(workflow("notify-apps.yml"), "notify"), { PATH: `${dir}:${process.env.PATH}`, GH_TOKEN: token, KS_APPS: '["a","b","c"]', KS_REPOS: '{"a":"o/first","c":"x/third"}', KS_TAG: "v1.0.0", KS_NEWEST: "v1.0.0", KS_MODE: "newest", GITHUB_REPOSITORY_OWNER: "o" });
    return { ...r, log: readFileSync(join(dir, "log"), "utf8").trim().split("\n") };
  };
  const all = ["repos/o/first/dispatches", "sleep 60", "repos/o/b/dispatches", "sleep 60", "repos/x/third/dispatches"];
  assert.deepEqual([tell("t").status, tell("t").log], [0, all]);
  assert.deepEqual([tell("t", "o/b").status, tell("t", "o/b").log], [1, all]);
  assert.equal(tell("t", "x/third").status, 0, "another owner's repository moves on its daily run");
  const without = tell("");
  assert.deepEqual([without.status, without.log], [0, [""]]);
  assert.match(without.out, /KS_APPS_DISPATCH_TOKEN is not set/);
});
