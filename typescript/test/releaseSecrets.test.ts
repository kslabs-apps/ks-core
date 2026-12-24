// The production secrets live in the environment "production" only (specs/release-workflow.md,
// "Secrets"): shared/release-secrets.json against the workflows, who may read them, how often the
// owner is asked, and that a missing one stops a production run by name.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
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
  assert.equal(list.publishEnvironment, undefined, "no publish environment");
  const listed = list.secrets.map((s: { name: string }) => s.name);
  assert.equal(new Set(listed).size, listed.length);
  for (const s of list.secrets) {
    assert.match(s.name, /^[A-Z][A-Z0-9_]+$/);
    assert.ok(s.kinds.length && s.kinds.every((k: string) => ["kotlin", "tauri", "rust-native", "ks-utility"].includes(k)), s.name);
    assert.equal(typeof s.required, "boolean", s.name);
    assert.equal(s.required, s.when === undefined, `${s.name}: an optional one says when it is needed`);
    assert.ok(["production", "organization", ""].includes(s.environment), s.name);
    assert.match(s.description, /^\S[^\n]+\.$/, s.name);
  }
  const used = new Set(names.flatMap((n) => [...code(workflow(n)).matchAll(/secrets\.([A-Z]\w+)/g)].map((m) => m[1])));
  // All listed secrets (including Mac signing secrets used by Tauri publish's mac-sign path) are referenced.
  assert.deepEqual([...used].sort(), listed.sort());
  // Ordinary: DEV keys and build inputs. Org: site dispatch token. Everything else (including KS_UPDATE_KEY): production.
  const expectedEnv = (name: string) =>
    /^(DEV_|TMDB_)/.test(name) ? "" : name === "KS_SITE_DISPATCH_TOKEN" ? "organization" : "production";
  for (const s of list.secrets) assert.equal(s.environment, expectedEnv(s.name), s.name);
  const spec = readFileSync(new URL("../../specs/release-workflow.md", import.meta.url), "utf8");
  const envCell = (env: string) =>
    env === "organization" ? "`organization` (public repositories)" : env ? `\`${env}\`` : "none (the repository)";
  for (const s of list.secrets) {
    const row = `| \`${s.name}\` | ${s.kinds.join(", ")} | ${s.required ? "required" : `when ${s.when}`} | ${envCell(s.environment)} | `;
    assert.ok(spec.includes(`\n${row}`), `the table of specs/release-workflow.md has: ${row}`);
  }
  // Every app kind may use these two: KS-Suite's templates read the token in an app's own jobs.
  const kinds = (name: string) => list.secrets.find((s: { name: string }) => s.name === name).kinds;
  assert.deepEqual(kinds("KS_UPDATE_KEY"), ["kotlin", "tauri", "rust-native"]);
  for (const name of ["KS_MAC_CERT_P12_BASE64", "KS_MAC_CERT_PASSWORD"]) assert.deepEqual(kinds(name), ["tauri", "rust-native"], name);
  assert.deepEqual(kinds("KS_APPS_DISPATCH_TOKEN"), ["ks-utility", "kotlin", "tauri", "rust-native"]);
});

test("only a job in production reads a protected secret, ZERO environment: publish, and a DEV build never enters it", () => {
  for (const name of names) {
    assert.doesNotMatch(workflow(name), /\benvironment:\s*["']?publish\b/, `${name}: must not use environment: publish`);
    assert.deepEqual(workflowSecretProblems(name, workflow(name)), [], name);
    if (name === "notify-apps.yml") continue; // a tag of this repository, or a run by hand; never a DEV build
    for (const [id, job] of jobs(name)) {
      const environment = /\n    environment: (.*)/.exec(job)?.[1];
      if (!environment) continue;
      const expression = /^\$\{\{ (needs\.version\.outputs\.prod|inputs\.variant) == '(true|prod)' && 'production' \|\| '' \}\}$/.test(environment);
      const gated = environment === "production" && /\n    if: (>-\n[\s\S]*?)?.*(needs\.version\.outputs\.(prod|release) == 'true'|github\.ref_type == 'tag')/.test(job);
      assert.ok(expression || gated, `${name} ${id}: ${environment}`);
    }
  }
});

test("Kotlin has ONE post-build environment: production job (publish); builds run without production secrets", () => {
  const kotlin = jobs("kotlin-app-release.yml");
  assert.deepEqual([...kotlin].filter(([, j]) => /\n    environment:/.test(j)).map(([id]) => id), ["publish"]);
  assert.equal(kotlin.has("approve"), false, "no pre-build approve job");
  assert.equal(kotlin.has("check-publish-key"), false, "no check-publish-key job");
  for (const id of ["android", "mac", "windows"]) {
    assert.match(kotlin.get(id)!, /\n    needs: version\n/, id);
    assert.doesNotMatch(kotlin.get(id)!, /\n    environment:/, id);
    for (const s of PRODUCTION_SECRETS) assert.doesNotMatch(kotlin.get(id)!, new RegExp(`secrets\\.${s}\\b`), `${id} must not read ${s}`);
    assert.match(kotlin.get(id)!, /\n    outputs:[\s\S]*?sums: \$\{\{ steps\.collect\.outputs\.sums \}\}/, `${id} emits artifact SHA-256 sums`);
  }
  const pub = kotlin.get("publish")!;
  assert.match(pub, /\n    needs: \[version, android, mac, windows, verify-android, self-test-android, sizes, ready\]\n/);
  assert.match(pub, /\n    environment: production\n/);
  assert.ok(pub.indexOf("- name: Check required production secrets") < pub.indexOf("- name: Create the draft release"), "fail fast before drafting");
  assert.ok(pub.indexOf("- name: Verify artifact digests from build jobs") < pub.indexOf("- name: Sign Android artifacts"), "verify SHA-256 before signing");
  assert.ok(pub.indexOf("- name: Verify artifact digests from build jobs") < pub.indexOf("- name: Sign SHA256SUMS"), "verify SHA-256 before update signing");
  assert.ok(pub.indexOf("- name: Remove keystore") > pub.indexOf("- name: Sign Android artifacts"), "keystore removed after signing");
  // Tauri: no check-publish-key; publish is in environment: production.
  const asks = (name: string) => [...jobs(name)].filter(([, j]) => /\n    environment:/.test(j)).map(([id]) => id);
  assert.deepEqual(asks("tauri-app-release-check.yml"), []);
  assert.deepEqual(asks("tauri-app-release-approve.yml"), ["approve"]);
  assert.deepEqual(asks("tauri-app-release-publish.yml"), ["publish"]);
  assert.match(jobs("tauri-app-release-publish.yml").get("publish")!, /\n    environment: production\n/);
  const tpub = jobs("tauri-app-release-publish.yml").get("publish")!;
  assert.ok(tpub.indexOf("- name: Check required production secrets") < tpub.indexOf("- name: Publish the draft"), "Tauri fail fast before publishing");
  assert.deepEqual(asks("notify-apps.yml"), ["notify"]);
  assert.doesNotMatch(jobs("notify-apps.yml").get("notify")!, /matrix/, "one job, or every app would ask");
  assert.deepEqual(asks("ks-utility-bump.yml"), [], "the scheduled pin move waits for nobody");
});

test("missing required production secret stops Kotlin publish and Tauri publish before drafting/publishing", shell, () => {
  const kotlin = workflow("kotlin-app-release.yml");
  const devCheck = (env: Record<string, string>) => run(script(kotlin, "signing-secrets"), { RELEASE: "false", KEYSTORE_BASE64: "k", KEYSTORE_PASSWORD: "p", KEY_ALIAS: "a", KEY_PASSWORD: "q", ...env });
  assert.equal(devCheck({}).status, 0);
  assert.match(readFileSync(join(devCheck({}).dir, "out"), "utf8"), /^signed=true$/m);
  assert.match(devCheck({ KEYSTORE_BASE64: "" }).out, /Missing DEV signing secrets: DEV_KEYSTORE_BASE64\./);
  const prodBuild = devCheck({ RELEASE: "true", KEYSTORE_BASE64: "", KEYSTORE_PASSWORD: "", KEY_ALIAS: "", KEY_PASSWORD: "" });
  assert.equal(prodBuild.status, 0, prodBuild.out);
  assert.match(readFileSync(join(prodBuild.dir, "out"), "utf8"), /^signed=false$/m);
  // No production KEYSTORE_* secret is referenced anywhere outside publish.
  for (const [id, text] of jobs("kotlin-app-release.yml")) {
    if (id === "publish") continue;
    for (const s of PRODUCTION_SECRETS) assert.doesNotMatch(text, new RegExp(`secrets\\.${s}\\b`), `${id} ${s}`);
  }
  // Fail-fast step in Kotlin publish checks KEYSTORE_* and KS_UPDATE_KEY.
  const kpub = jobs("kotlin-app-release.yml").get("publish")!;
  const kstep = kpub.slice(kpub.indexOf("- name: Check required production secrets"));
  const kbody = kstep.slice(kstep.indexOf("run: |\n") + 7).split("\n      - ")[0];
  const allKeys = { NEED_ANDROID: "true", NEED_UPDATE_KEY: "true", KEYSTORE_BASE64: "k", KEYSTORE_PASSWORD: "p", KEY_ALIAS: "a", KEY_PASSWORD: "q", KS_UPDATE_KEY: "u" };
  assert.equal(run(kbody, allKeys).status, 0);
  for (const k of ["KEYSTORE_BASE64", "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD", "KS_UPDATE_KEY"]) {
    const r = run(kbody, { ...allKeys, [k]: "" });
    assert.equal(r.status, 1, k);
    assert.match(r.out, new RegExp(`Missing required secret\\(s\\) in environment production: ${k}`));
  }
  // Fail-fast step in Tauri publish checks KS_UPDATE_KEY.
  const tpub = jobs("tauri-app-release-publish.yml").get("publish")!;
  const tstep = tpub.slice(tpub.indexOf("- name: Check required production secrets"));
  const tbody = tstep.slice(tstep.indexOf("run: |\n") + 7).split("\n      - ")[0];
  assert.equal(run(tbody, { KS_UPDATE_KEY: "u" }).status, 0);
  const tmiss = run(tbody, { KS_UPDATE_KEY: "" });
  assert.equal(tmiss.status, 1);
  assert.match(tmiss.out, /Missing secret KS_UPDATE_KEY in the environment production/);
});

test("no job outside publish reads a production secret, and build jobs pass only SHA-256 digests", () => {
  const kotlin = jobs("kotlin-app-release.yml");
  for (const [id, text] of kotlin) {
    if (id === "publish") continue;
    for (const s of PRODUCTION_SECRETS) assert.doesNotMatch(text, new RegExp(`secrets\\.${s}\\b`), `${id} ${s}`);
  }
  for (const id of ["android", "mac", "windows"]) {
    assert.match(kotlin.get(id)!, /sums: \$\{\{ steps\.collect\.outputs\.sums \}\}/, id);
  }
  assert.match(kotlin.get("publish")!, /ANDROID_SUMS: \$\{\{ needs\.android\.outputs\.sums \}\}/);
  assert.match(kotlin.get("publish")!, /MAC_SUMS: \$\{\{ needs\.mac\.outputs\.sums \}\}/);
  assert.match(kotlin.get("publish")!, /WINDOWS_SUMS: \$\{\{ needs\.windows\.outputs\.sums \}\}/);
});

test("every production run, Kotlin and Tauri, checks the environment before any job can wait for it", () => {
  for (const [name, job, condition] of [["kotlin-app-release.yml", "version", "prod == 'true'"], ["tauri-app-release-check.yml", "check", "variant == 'prod'"]]) {
    const text = jobs(name).get(job)!;
    assert.ok(text.includes(`- name: The environment production is protected\n        if: steps.variant.outputs.${condition}\n        env:\n          GH_TOKEN: \${{ github.token }}\n          GH_REPO: \${{ github.repository }}\n          KS_HANDS_FREE_RELEASE: \${{ vars.KS_HANDS_FREE_RELEASE }} # the app repository's variable\n        run: node "$RUNNER_TEMP/ks-utility-newest/typescript/tools/environment-check.mjs"\n`), name);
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

test("suite-check: a production secret outside production, and pull_request_target, are refused", () => {
  const one = (text: string) => workflowSecretProblems("w.yml", text);
  const job = (body: string) => `on: push\njobs:\n  mac:\n${body}`;
  const reads = "    steps:\n      - env:\n          P: ${{ secrets.KS_MAC_CERT_PASSWORD }}\n        run: x\n";
  assert.match(one(job(reads)).join(), /w\.yml: the job mac names KS_MAC_CERT_PASSWORD without `environment: production`/);
  for (const environment of ["production", '"production"', "${{ needs.v.outputs.variant == 'prod' && 'production' || '' }}", "\n      name: production"]) assert.deepEqual(one(job(`    environment: ${environment}\n${reads}`)), [], environment);
  for (const environment of ["staging", "production-old", "${{ inputs.where }}", "\n      name: test\n      url: https://production"]) assert.equal(one(job(`    environment: ${environment}\n${reads}`)).length, 1, environment);
  for (const s of list.secrets) {
    const read = reads.replace("KS_MAC_CERT_PASSWORD", s.name);
    if (s.environment === "production") {
      assert.equal(one(job(read)).length, 1, `${s.name} outside production`);
      assert.deepEqual(one(job(`    environment: production\n${read}`)), [], s.name);
      assert.equal(one(job(`    environment: publish\n${read}`)).length, 1, `${s.name} in publish`);
    } else {
      // "" (repo) and "organization" (public-repos org secret) are not restricted to an environment.
      assert.deepEqual(one(job(read)), [], `${s.name} (${s.environment || "repo"}) outside an environment`);
    }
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
  assert.deepEqual(one(job("    if: github.event_name != 'pull_request' && github.event_name != 'pull_request_target'\n    steps: []\n")), [], "a defensive event guard");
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
      "environments/publish": { protection_rules: [], deployment_branch_policy: { protected_branches: false, custom_branch_policies: true } },
      "environments/publish/deployment-branch-policies?per_page=100": { total_count: 1, branch_policies: [{ name: "v*", type: "tag" }] },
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

test("publish tells the site last, for a release only, and nothing there can fail the release", shell, () => {
  const steps = ["kotlin-app-release.yml", "tauri-app-release-publish.yml"].map((name) => {
    const text = workflow(name);
    assert.equal(text.match(/kslabs-apps\.github\.io/g)!.length, 1, `${name}: the address is one line`);
    assert.match(text, /\nenv:\n(  .*\n)*  KS_SITE_REPO: kslabs-apps\/kslabs-apps\.github\.io\n/, name);
    const job = jobs(name).get("publish")!;
    assert.match(job, /\n    environment: production\n/, name);
    assert.match(job, name.startsWith("kotlin") ? /needs\.version\.outputs\.prod == 'true' &&/ : /github\.ref_type == 'tag' && inputs\.rehearsal != 'true' &&/, name);
    const last = job.split(/\n(?=      - )/).at(-1)!;
    assert.match(last, /^      - name: Tell the site\n(?:        if: needs\.version\.outputs\.release == 'true'\n)?        continue-on-error: true\n        env:\n          GH_TOKEN: \$\{\{ secrets\.KS_SITE_DISPATCH_TOKEN \}\}\n        run: /, name);
    assert.equal(code(text).match(/secrets\.KS_SITE_DISPATCH_TOKEN/g)!.length, 1, `${name}: only that step has the token`);
    return script(text, "site");
  });
  assert.equal(steps[0], steps[1], "both sides do the same");
  const tell = (token: string, status = 0) => {
    const dir = temp();
    writeFileSync(join(dir, "gh"), `#!/bin/sh\necho "$*" > "${dir}/log"\nexit ${status}\n`);
    chmodSync(join(dir, "gh"), 0o755);
    writeFileSync(join(dir, "log"), "");
    const summaryPath = join(dir, "summary.md");
    writeFileSync(summaryPath, "");
    const r = run(steps[0], { PATH: `${dir}:${process.env.PATH}`, GH_TOKEN: token, KS_SITE_REPO: "o/site", KS_REPO: "o/app", KS_TAG: "mac-v1.2.3", GITHUB_STEP_SUMMARY: summaryPath });
    return { ...r, log: readFileSync(join(dir, "log"), "utf8").trim(), summary: readFileSync(summaryPath, "utf8").trim() };
  };
  const told = tell("t");
  assert.deepEqual([told.status, told.log], [0, "api repos/o/site/dispatches -f event_type=app-released -f client_payload[repo]=o/app -f client_payload[tag]=mac-v1.2.3"]);
  assert.doesNotMatch(told.out, /::/);
  assert.equal(told.summary, "");
  const without = tell("");
  assert.deepEqual([without.status, without.log], [0, ""]);
  assert.match(without.out, /::warning::KS_SITE_DISPATCH_TOKEN is not set \(organisation secret for public repositories\): /);
  assert.match(without.summary, /KS_SITE_DISPATCH_TOKEN is not set \(organisation secret for public repositories\): /);
  const failed = tell("t", 1);
  assert.equal(failed.status, 0);
  assert.match(failed.out, /::notice::o\/site could not be told: the site shows mac-v1\.2\.3 after/);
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

test("1a: verify-android runs on prod with throwaway keystore copy only, and publish requires it", () => {
  const kotlin = jobs("kotlin-app-release.yml");
  const va = kotlin.get("verify-android")!;
  const vaIf = /\n    if: >-\n([\s\S]*?)\n    runs-on:/.exec(va)?.[1] ?? "";
  assert.doesNotMatch(vaIf, /prod != 'true'/, "verify-android must run on prod too");
  assert.match(vaIf, /needs\.android\.result == 'success'/);
  assert.doesNotMatch(va, /\n    environment:/, "verify-android must not use any environment");
  for (const s of PRODUCTION_SECRETS) assert.doesNotMatch(va, new RegExp(`secrets\\.${s}\\b`), `verify-android must not read ${s}`);
  assert.doesNotMatch(va, /upload-artifact/, "verify-android must never upload throwaway-signed APKs");
  assert.match(va, /ANDROID_SUMS: \$\{\{ needs\.android\.outputs\.sums \}\}/, "verify-android checks unsigned APK digests first");
  assert.match(va, /\$RUNNER_TEMP\/throwaway\/release\/files/, "throwaway copy lives under $RUNNER_TEMP/throwaway/");
  assert.match(va, /keytool -genkeypair -v -keystore "\$keystore" -alias throwaway/, "generates ephemeral throwaway keystore");
  assert.match(va, /openssl rand -hex 24/, "random password per run");
  assert.match(va, /"\$apksigner" verify "\$apk"/, "verifies throwaway signature");
  assert.match(va, /steps\.throwaway\.outputs\.cert_sha256/, "uses throwaway cert SHA-256 on prod");
  assert.match(va, /- name: Remove throwaway keystore and copies\n        if: always\(\)\n        run: rm -rf "\$RUNNER_TEMP\/throwaway"/, "deletes throwaway dir in if: always()");

  const pub = kotlin.get("publish")!;
  assert.match(pub, /\n    needs: \[version, android, mac, windows, verify-android, self-test-android, sizes, ready\]\n/);
  assert.match(pub, /\(needs\.verify-android\.result == 'success' \|\| \(needs\.verify-android\.result == 'skipped' && needs\.version\.outputs\.phone != 'true' && needs\.version\.outputs\.tv != 'true'\)\)/);
  assert.doesNotMatch(pub, /verify-android\.outputs\.sums/, "publish must not consume APKs from verify-android");
});

test("1b: publish compares against previous release identity and cert after signing and before drafting", () => {
  const pub = jobs("kotlin-app-release.yml").get("publish")!;
  const signVerifyIdx = pub.indexOf("- name: Verify Android signatures and version");
  const prevIdx = pub.indexOf("- name: The previous release's files");
  const idIdx = pub.indexOf("- name: Verify previous release identity and certificate");
  const draftIdx = pub.indexOf("- name: Create the draft release");
  assert.ok(signVerifyIdx > 0 && prevIdx > signVerifyIdx && idIdx > prevIdx && draftIdx > idIdx, "order: verify signed -> previous -> identity -> create draft");
  const idStep = pub.slice(idIdx, draftIdx);
  assert.match(idStep, /release-verify\.mjs" identity --dir "\$RUNNER_TEMP\/prev-check" --previous "\$RUNNER_TEMP\/previous"/);
  assert.match(idStep, /--cert "\$CERT_SHA256"/);
  assert.match(idStep, /--renamed-from "\$KS_RENAMED_FROM"/);
  assert.match(idStep, /CERT_SHA256: \$\{\{ steps\.sign-android\.outputs\.cert_sha256 \}\}/);
  assert.match(idStep, /KS_RENAMED_FROM: \$\{\{ inputs\.renamed-from \}\}/);
  const prevStep = pub.slice(prevIdx, idIdx);
  assert.match(prevStep, /release-verify\.mjs" previous --dir "\$RUNNER_TEMP\/prev-check" --previous "\$RUNNER_TEMP\/previous"/);
  assert.doesNotMatch(prevStep, /--report/, "publish must fail hard on mismatch");
  assert.doesNotMatch(idStep, /--report/, "publish must fail hard on mismatch");
});

test("1c: ks-tools digest is computed in version/draft and verified before running any tool", shell, () => {
  const kVer = jobs("kotlin-app-release.yml").get("version")!;
  assert.match(kVer, /tools_sha256: \$\{\{ steps\.tools-digest\.outputs\.sha256 \}\}/);
  assert.match(kVer, /- name: Digest of ks-tools bundle\n        id: tools-digest/);
  assert.ok(kVer.indexOf("- name: Digest of ks-tools bundle") < kVer.indexOf("name: ${{ steps.variant.outputs.prefix }}ks-tools"));

  const kPub = jobs("kotlin-app-release.yml").get("publish")!;
  const kVa = jobs("kotlin-app-release.yml").get("verify-android")!;
  for (const [label, job] of [["kotlin publish", kPub], ["kotlin verify-android", kVa]] as const) {
    const vIdx = job.indexOf("- name: Verify ks-tools digest");
    const toolIdx = job.indexOf("- name: ks-utility's release tools");
    assert.ok(vIdx > 0 && toolIdx > vIdx, `${label}: verifies digest before running any ks-tools script`);
    assert.match(job, /EXPECTED_TOOLS_SHA256: \$\{\{ needs\.version\.outputs\.tools_sha256 \}\}/, label);
  }

  const tDraft = jobs("tauri-app-release-publish.yml").get("draft")!;
  const tPub = jobs("tauri-app-release-publish.yml").get("publish")!;
  assert.match(tDraft, /tools_sha256: \$\{\{ steps\.tools-digest\.outputs\.sha256 \}\}/);
  assert.ok(tPub.indexOf("- name: Verify ks-tools digest") > 0 && tPub.indexOf("- name: Verify ks-tools digest") < tPub.indexOf("- name: ks-utility's release tools"));
  assert.match(tPub, /EXPECTED_TOOLS_SHA256: \$\{\{ needs\.draft\.outputs\.tools_sha256 \}\}/);

  // Execute the actual # tools-digest script against valid, modified, added, missing, and empty cases.
  const verifyScript = script(workflow("kotlin-app-release.yml"), "tools-digest");
  const computeStep = kVer.slice(kVer.indexOf("- name: Digest of ks-tools bundle"));
  const computeScript = computeStep.slice(computeStep.indexOf("run: |\n") + 7).split("\n      - ")[0];
  const baseDir = temp();
  const bundleDir = join(baseDir, "ks-tools-bundle");
  const outFile = join(baseDir, "out");
  spawnSync("bash", ["-c", `mkdir -p "${bundleDir}/sub" && printf "hello\\n" > "${bundleDir}/a.txt" && printf "world\\n" > "${bundleDir}/sub/b.txt"`]);
  const comp = spawnSync("bash", ["-eo", "pipefail", "-c", computeScript], { encoding: "utf8", env: { PATH: process.env.PATH, RUNNER_TEMP: baseDir, GITHUB_OUTPUT: outFile } });
  assert.equal(comp.status, 0, comp.stderr);
  const digest = /^sha256=([0-9a-f]{64})$/m.exec(readFileSync(outFile, "utf8"))?.[1] ?? "";
  assert.match(digest, /^[0-9a-f]{64}$/);

  const check = (dir: string, expected: string) =>
    spawnSync("bash", ["-eo", "pipefail", "-c", verifyScript], { encoding: "utf8", env: { PATH: process.env.PATH, RUNNER_TEMP: baseDir, TOOLS_DIR: dir, EXPECTED_TOOLS_SHA256: expected } });

  assert.equal(check(bundleDir, digest).status, 0, "matching bundle passes");
  assert.equal(check(bundleDir, "").status, 1, "empty expected digest fails");
  assert.equal(check(bundleDir, "not-a-hash").status, 1, "invalid expected digest fails");

  // Modified file fails
  const modDir = join(baseDir, "mod");
  spawnSync("cp", ["-R", bundleDir, modDir]);
  writeFileSync(join(modDir, "a.txt"), "tampered\n");
  assert.equal(check(modDir, digest).status, 1, "modified file fails");

  // Added file fails
  const addDir = join(baseDir, "add");
  spawnSync("cp", ["-R", bundleDir, addDir]);
  writeFileSync(join(addDir, "extra.txt"), "sneaky\n");
  assert.equal(check(addDir, digest).status, 1, "added file fails");

  // Missing file fails
  const missDir = join(baseDir, "miss");
  spawnSync("cp", ["-R", bundleDir, missDir]);
  spawnSync("rm", [join(missDir, "sub/b.txt")]);
  assert.equal(check(missDir, digest).status, 1, "missing file fails");
});

test("w2b: Kotlin and Tauri publish support single post-build approval with mac-sign inside environment: production", () => {
  // Kotlin: already 1 environment: production job (publish), 0 approve jobs.
  const kotlin = jobs("kotlin-app-release.yml");
  assert.deepEqual([...kotlin].filter(([, j]) => /\n    environment:/.test(j)).map(([id]) => id), ["publish"]);
  assert.equal(kotlin.has("approve"), false);

  // Tauri publish: 1 environment: production job (publish), backward-compatible optional mac-sign inputs.
  const tRaw = workflow("tauri-app-release-publish.yml");
  const tJobs = jobs("tauri-app-release-publish.yml");
  assert.deepEqual([...tJobs].filter(([, j]) => /\n    environment:/.test(j)).map(([id]) => id), ["publish"]);
  assert.deepEqual(workflowSecretProblems("tauri-app-release-publish.yml", tRaw), []);

  for (const input of ["mac-sign", "unsigned-digests", "mac-sign-mode"]) {
    assert.match(tRaw, new RegExp(`\\n      ${input}:\\n[\\s\\S]{0,400}?type: string\\n        default: ""\\n`), input);
  }
  const macSecrets = [
    "KS_MAC_CERT_P12_BASE64",
    "KS_MAC_CERT_PASSWORD",
    "APPLE_CERTIFICATE",
    "APPLE_CERTIFICATE_PASSWORD",
    "APPLE_SIGNING_IDENTITY",
    "APPLE_ID",
    "APPLE_PASSWORD",
    "APPLE_TEAM_ID",
  ];
  for (const s of macSecrets) {
    assert.match(tRaw, new RegExp(`\\n      ${s}:\\n        required: false\\n`), `workflow_call.secrets declares ${s}`);
  }

  const pub = tJobs.get("publish")!;
  assert.match(
    pub,
    /\n    runs-on: \$\{\{ \(inputs\.mac-sign != '' && inputs\.platform != 'windows' && inputs\.platform != 'chrome'\) && \(inputs\.mac-runner \|\| 'macos-15'\) \|\| 'ubuntu-24\.04' \}\}\n/,
  );
  assert.match(pub, /\n    environment: production\n/);
  assert.match(pub, /permissions:\n      contents: write\n      id-token: write\n      attestations: write\n/);

  // Every Mac signing secret and KS_UPDATE_KEY is read ONLY inside publish (environment: production).
  for (const [id, text] of tJobs) {
    if (id === "publish") continue;
    for (const s of [...macSecrets, "KS_UPDATE_KEY"]) {
      assert.doesNotMatch(text, new RegExp(`secrets\\.${s}\\b`), `${id} must not read ${s}`);
    }
  }

  // Ordering & isolation inside publish.
  const idx = (s: string) => pub.indexOf(s);
  const iCheck = idx("- name: Check required production secrets");
  const iMacCheck = idx("- name: Check macOS signing secrets");
  const iUnchanged = idx("- name: The draft still holds the verified files");
  const iVerifyUnsigned = idx("- name: Verify unsigned artifact digests");
  const iMacSign = idx("- name: Sign macOS artifacts");
  const iRemoveKeychain = idx("- name: Remove macOS signing keychain");
  const iRehash = idx("- name: Recompute SHA256SUMS after macOS signing");
  const iAttest = idx("- name: Build provenance for newly signed files");
  const iUpload = idx("- name: Upload signed assets to the draft release");
  const iVerifySigned = idx("- name: Verify draft holds newly signed files");
  const iSignSums = idx("- name: Sign SHA256SUMS");
  assert.ok(iCheck > 0 && iMacCheck > iCheck && iUnchanged > iMacCheck);
  assert.ok(iVerifyUnsigned > iUnchanged && iMacSign > iVerifyUnsigned);
  assert.ok(iRemoveKeychain > iMacSign && iRehash > iRemoveKeychain);
  assert.ok(iAttest > iRehash && iUpload > iAttest && iVerifySigned > iUpload && iSignSums > iVerifySigned);

  // mac-sign step holds no GH_TOKEN or KS_UPDATE_KEY; keychain cleanup is always() and checks scripts/mac/remove-keychain.sh.
  const macSignStep = pub.slice(iMacSign, iRemoveKeychain);
  for (const s of macSecrets) assert.match(macSignStep, new RegExp(`${s}: \\$\\{\\{ secrets\\.${s} \\}\\}`), s);
  assert.doesNotMatch(macSignStep, /GH_TOKEN|github\.token|KS_UPDATE_KEY/);

  const removeStep = pub.slice(iRemoveKeychain, iRehash);
  assert.match(removeStep, /if: always\(\)/);
  assert.match(removeStep, /scripts\/mac\/remove-keychain\.sh/);

  // Checkout uses persist-credentials: false and production-commit ref.
  assert.match(pub, /uses: actions\/checkout@[0-9a-f]{40}[^\n]*\n[\s\S]{0,200}?ref: \$\{\{ inputs\.production-commit \}\}\n[\s\S]{0,120}?persist-credentials: false\n/);
  // Upload uses --clobber.
  assert.match(pub.slice(iUpload, iVerifySigned), /--clobber/);
  // macOS shasum fallback in unsigned-digests and mac-rehash.
  assert.match(pub.slice(iVerifyUnsigned, iMacSign), /shasum -a 256/);
  assert.match(pub.slice(iRehash, iAttest), /shasum -a 256/);

  // Backward-compatible approve workflow keeps environment: production and emits migration notice.
  const approve = workflow("tauri-app-release-approve.yml");
  assert.deepEqual([...jobs("tauri-app-release-approve.yml")].filter(([, j]) => /\n    environment:/.test(j)).map(([id]) => id), ["approve"]);
  assert.match(approve, /::notice::.*mac-sign.*tauri-app-release-publish\.yml/);
});

test("w2b: unsigned-digests and mac-rehash scripts verify digests and detect tampered/changed files", shell, () => {
  const tRaw = workflow("tauri-app-release-publish.yml");
  const digestScript = script(tRaw, "unsigned-digests");
  const rehashScript = script(tRaw, "mac-rehash");
  assert.ok(digestScript.length > 0, "unsigned-digests script markers present");
  assert.ok(rehashScript.length > 0, "mac-rehash script markers present");

  const dir = temp();
  const filesDir = join(dir, "release/files");
  const metaDir = join(dir, "release/meta");
  spawnSync("mkdir", ["-p", filesDir, metaDir]);
  writeFileSync(join(filesDir, "app-v1.0.0-macos-arm64.dmg"), "unsigned-dmg");
  writeFileSync(join(filesDir, "app-v1.0.0-windows-x64-setup.exe"), "unsigned-exe");

  const hasher = spawnSync("bash", ["-c", "if command -v sha256sum >/dev/null 2>&1; then sha256sum \"$1\"; else shasum -a 256 \"$1\"; fi", "--", join(filesDir, "app-v1.0.0-macos-arm64.dmg")], { encoding: "utf8" });
  const dmgSha = hasher.stdout.trim().split(/\s+/)[0];
  const exeHasher = spawnSync("bash", ["-c", "if command -v sha256sum >/dev/null 2>&1; then sha256sum \"$1\"; else shasum -a 256 \"$1\"; fi", "--", join(filesDir, "app-v1.0.0-windows-x64-setup.exe")], { encoding: "utf8" });
  const exeSha = exeHasher.stdout.trim().split(/\s+/)[0];
  writeFileSync(join(metaDir, "SHA256SUMS"), `${dmgSha}  app-v1.0.0-macos-arm64.dmg\n${exeSha}  app-v1.0.0-windows-x64-setup.exe\n`);

  const runIn = (body: string, extraEnv: Record<string, string>) => {
    const out = join(dir, "out");
    writeFileSync(out, "");
    const r = spawnSync("bash", ["-eo", "pipefail", "-c", body], { cwd: dir, encoding: "utf8", env: { PATH: process.env.PATH, RUNNER_TEMP: dir, GITHUB_OUTPUT: out, ...extraEnv } });
    return { status: r.status, out: r.stdout + r.stderr, ghOut: readFileSync(out, "utf8") };
  };

  // Valid newline, semicolon, and space-separated entries.
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: `${dmgSha}  app-v1.0.0-macos-arm64.dmg\n${exeSha}  app-v1.0.0-windows-x64-setup.exe\n` }).status, 0);
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: `${dmgSha} app-v1.0.0-macos-arm64.dmg;${exeSha} app-v1.0.0-windows-x64-setup.exe` }).status, 0);
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: `${dmgSha} app-v1.0.0-macos-arm64.dmg ${exeSha} app-v1.0.0-windows-x64-setup.exe` }).status, 0);

  // Invalid cases.
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: "" }).status, 1, "empty fails");
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: `${dmgSha}` }).status, 1, "odd token count fails");
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: `${"0".repeat(64)}  app-v1.0.0-macos-arm64.dmg` }).status, 1, "wrong digest fails");
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: `${dmgSha}  ../escape.dmg` }).status, 1, "path traversal fails");
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: `${dmgSha}  missing.dmg` }).status, 1, "missing file fails");
  assert.equal(runIn(digestScript, { KS_UNSIGNED_DIGESTS: `${dmgSha}  app-v1.0.0-macos-arm64.dmg\n${dmgSha}  app-v1.0.0-macos-arm64.dmg` }).status, 1, "duplicate file fails");

  // Rehash detects 0 changed when untouched, 1 changed when dmg signed, and rejects unexpected file.
  const none = runIn(rehashScript, {});
  assert.equal(none.status, 0, none.out);
  assert.match(none.ghOut, /^changed=0$/m);

  writeFileSync(join(filesDir, "app-v1.0.0-macos-arm64.dmg"), "signed-dmg");
  const one = runIn(rehashScript, {});
  assert.equal(one.status, 0, one.out);
  assert.match(one.ghOut, /^changed=1$/m);
  assert.equal(readFileSync(join(dir, "signed-files/app-v1.0.0-macos-arm64.dmg"), "utf8"), "signed-dmg");

  writeFileSync(join(filesDir, "extra.dmg"), "sneaky");
  assert.equal(runIn(rehashScript, {}).status, 1, "unexpected extra file rejected");
});
