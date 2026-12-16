// The production secrets live in the environment "production" only (specs/release-workflow.md,
// "Secrets"): shared/release-secrets.json against the workflows, who may read them, how often the
// owner is asked, and that a missing one stops a production run by name.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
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
    assert.ok(s.kinds.length && s.kinds.every((k: string) => ["kotlin", "tauri", "ks-utility"].includes(k)), s.name);
    assert.equal(typeof s.required, "boolean", s.name);
    assert.equal(s.required, s.when === undefined, `${s.name}: an optional one says when it is needed`);
    assert.ok(s.environment === "production" || s.environment === "", s.name);
    assert.match(s.description, /^\S[^\n]+\.$/, s.name);
  }
  const used = new Set(names.flatMap((n) => [...code(workflow(n)).matchAll(/secrets\.([A-Z]\w+)/g)].map((m) => m[1])));
  // The Mac certificates are read by a Tauri app's own build job.
  assert.deepEqual([...used].sort(), listed.filter((n: string) => !/^(APPLE|KS_MAC_CERT)_/.test(n)).sort());
  // Ordinary: the DEV keys and what a build reads. Everything else is a production secret.
  for (const s of list.secrets) assert.equal(s.environment, /^(DEV_|TMDB_)/.test(s.name) ? "" : "production", s.name);
  const spec = readFileSync(new URL("../../specs/release-workflow.md", import.meta.url), "utf8");
  for (const n of listed) assert.match(spec, new RegExp(`^\\| .*\`${n}\``, "m"), `${n} is in the table of specs/release-workflow.md`);
});

test("only a job in the environment production reads a production secret, and a DEV build never enters it", () => {
  for (const name of names) {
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

test("an environment without a reviewer stops a production rehearsal, and one open to every branch is said", shell, () => {
  for (const name of ["kotlin-app-release.yml", "tauri-app-release-check.yml"]) {
    const check = (answer: object | null, release = "false") => {
      const dir = temp();
      writeFileSync(join(dir, "answer.json"), JSON.stringify(answer ?? { message: "Not Found" }));
      writeFileSync(join(dir, "gh"), `#!/bin/sh\n${answer ? `jq -r "$4" "${dir}/answer.json"` : `cat "${dir}/answer.json"; exit 1`}\n`);
      chmodSync(join(dir, "gh"), 0o755);
      return run(script(workflow(name), "environment"), { PATH: `${dir}:${process.env.PATH}`, GH_REPO: "o/r", RELEASE: release });
    };
    const good = { protection_rules: [{ type: "required_reviewers" }, { type: "branch_policy" }], deployment_branch_policy: { custom_branch_policies: true } };
    assert.deepEqual([check(good).status, check(good).out], [0, ""], name);
    for (const bad of [{ protection_rules: [], deployment_branch_policy: null }, null]) {
      assert.equal(check(bad).status, 1, name);
      assert.match(check(bad).out, /no required reviewer; a production rehearsal needs one/);
      const release = check(bad, "true");
      assert.equal(release.status, 0);
      assert.match(release.out, /held for no approval[\s\S]*open to every branch/);
    }
    assert.match(workflow(name), /- name: The environment production\n        if: steps\.variant\.outputs\.(prod == 'true'|variant == 'prod')\n/, name);
  }
});

test("suite-check: a production secret outside the environment, and pull_request_target, are refused", () => {
  const one = (text: string) => workflowSecretProblems("w.yml", text);
  const job = (body: string) => `on: push\njobs:\n  mac:\n${body}`;
  const reads = "    steps:\n      - env:\n          P: ${{ secrets.KS_MAC_CERT_PASSWORD }}\n        run: x\n";
  assert.match(one(job(reads)).join(), /w\.yml: the job mac names KS_MAC_CERT_PASSWORD without `environment: production`/);
  for (const environment of ["production", '"production"', "${{ needs.v.outputs.variant == 'prod' && 'production' || '' }}", "\n      name: production"]) assert.deepEqual(one(job(`    environment: ${environment}\n${reads}`)), [], environment);
  for (const environment of ["staging", "production-old", "${{ inputs.where }}", "\n      name: test\n      url: https://production"]) assert.equal(one(job(`    environment: ${environment}\n${reads}`)).length, 1, environment);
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
