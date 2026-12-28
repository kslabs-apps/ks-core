import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { generateKeyPairSync } from "node:crypto";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
// @ts-expect-error: a plain JavaScript tool
import { accepted, publicKeyText, signed, SUITE_PUBLIC_KEYS } from "../tools/update-sign.mjs";

const root = fileURLToPath(new URL("../../", import.meta.url));
const tool = fileURLToPath(new URL("../tools/update-sign.mjs", import.meta.url));
const pem = () => generateKeyPairSync("ed25519").privateKey.export({ type: "pkcs8", format: "pem" }) as string;
const throwaway = pem();
const data = Buffer.from("0".repeat(64) + "  app-v1.1.0-macos-arm64.dmg\n");

test("the signature the Kotlin updater is tested with is accepted here too", () => {
  assert.ok(accepted(data, "S6o+U7nXGylc93/t0kcNjWQ1c3hqsHATBnor6ZPN+5IL1SJP7NduI7ADDJ4mewxj/ckrncxIC/m1SRTGQ8hnBQ==", "MCowBQYDK2VwAyEAlFYTQacfaDH6y9oMzAmjE0HVBSCJtveKCUlU4FZmz6A="));
  assert.ok(!accepted(Buffer.from("other"), "S6o+U7nXGylc93/t0kcNjWQ1c3hqsHATBnor6ZPN+5IL1SJP7NduI7ADDJ4mewxj/ckrncxIC/m1SRTGQ8hnBQ==", "MCowBQYDK2VwAyEAlFYTQacfaDH6y9oMzAmjE0HVBSCJtveKCUlU4FZmz6A="));
});

test("a signature is made only when the apps' keys would accept it", () => {
  const key = pem();
  const spare = pem();
  const list = publicKeyText(key) + " " + publicKeyText(spare);
  assert.ok(accepted(data, signed(data, key, list), list));
  assert.ok(accepted(data, signed(data, spare, list), list));
  assert.throws(() => signed(data, pem(), list), /would refuse/);
  assert.throws(() => signed(data, key, ""), /no public key/);
  assert.throws(() => signed(data, "not a key", list), /not a private key/);
});

test("keygen writes a private file once and prints only the public key; sign reads the environment", () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-sign-"));
  try {
    const file = join(dir, "key.pem");
    const printed = execFileSync(process.execPath, [tool, "keygen", file], { encoding: "utf8" }).trim();
    const key = readFileSync(file, "utf8");
    assert.equal(printed, publicKeyText(key));
    assert.ok(!printed.includes("PRIVATE"));
    if (process.platform !== "win32") assert.equal(statSync(file).mode & 0o777, 0o600);
    assert.notEqual(spawnSync(process.execPath, [tool, "keygen", file]).status, 0);
    assert.equal(readFileSync(file, "utf8"), key);
    const sums = join(dir, "SHA256SUMS");
    writeFileSync(sums, data);
    const keys = ["--public-keys", printed];
    execFileSync(process.execPath, [tool, "sign", sums, sums + ".sig", ...keys], { env: { ...process.env, KS_UPDATE_KEY: key } });
    execFileSync(process.execPath, [tool, "verify", sums, sums + ".sig", ...keys]);
    const unset = spawnSync(process.execPath, [tool, "sign", sums, sums + ".sig", ...keys], { env: { ...process.env, KS_UPDATE_KEY: "" }, encoding: "utf8" });
    assert.equal(unset.status, 1);
    assert.match(unset.stderr, /KS_UPDATE_KEY is not set/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the tool and the Kotlin updater hold the same two suite keys", () => {
  const kotlin = readFileSync(join(root, "kotlin/utility-app-update/src/main/kotlin/com/ks/utility/appupdate/DesktopInstaller.kt"), "utf8");
  const held = [...kotlin.matchAll(/"(MCowBQYDK2VwAyEA[A-Za-z0-9+/]+=)"/g)].map((m) => m[1]);
  assert.deepEqual(held, SUITE_PUBLIC_KEYS.split(" "));
  assert.equal(held.length, 2);
  // Each is a readable Ed25519 key, and a stranger's signature is not accepted.
  assert.ok(!accepted(data, signed(data, throwaway, publicKeyText(throwaway)), SUITE_PUBLIC_KEYS));
});

/** The publishing job's signing step, run as the workflow would. */
function signingStep(env: Record<string, string>, tools = true, workflowFile = "kotlin-app-release.yml") {
  const workflow = readFileSync(join(root, ".github/workflows", workflowFile), "utf8");
  const step = workflow.slice(workflow.indexOf("      - name: Sign SHA256SUMS\n"), workflow.indexOf("      - name: Attach the signature\n"));
  const script = step.slice(step.indexOf("        run: |\n") + "        run: |\n".length).split("\n").map((line) => line.slice(10)).join("\n");
  const dir = mkdtempSync(join(tmpdir(), "ks-step-"));
  mkdirSync(join(dir, "release/meta"), { recursive: true });
  writeFileSync(join(dir, "release/meta/SHA256SUMS"), data);
  if (tools) symlinkSync(root, join(dir, "ks-utility-tools"));
  const summary = join(dir, "summary");
  const run = spawnSync("bash", ["-eo", "pipefail", "-c", script], {
    cwd: dir, encoding: "utf8", env: { PATH: process.env.PATH!, RUNNER_TEMP: dir, GITHUB_STEP_SUMMARY: summary, KS_UPDATE_KEY: "", KEYS: "", ...env },
  });
  const file = join(dir, "release/meta/SHA256SUMS.sig");
  const result = { status: run.status, out: run.stdout + run.stderr, signature: existsSync(file) ? readFileSync(file, "utf8") : null, summary: existsSync(summary) ? readFileSync(summary, "utf8") : "" };
  rmSync(dir, { recursive: true, force: true });
  return result;
}

for (const file of ["kotlin-app-release.yml", "tauri-app-release-publish.yml"]) {
test(`${file}: the publishing step signs with the key, and publishes nothing without it`, { skip: process.platform === "win32" }, () => {
  const keys = publicKeyText(throwaway);
  const done = signingStep({ KS_UPDATE_KEY: throwaway, KEYS: keys }, true, file);
  assert.equal(done.status, 0, done.out);
  assert.ok(accepted(data, done.signature!, keys));
  assert.ok(!done.out.includes("PRIVATE"));
  const missing = signingStep({}, true, file);
  assert.equal(missing.status, 1, missing.out);
  assert.equal(missing.signature, null);
  assert.match(missing.out, /::error::Missing secret KS_UPDATE_KEY .*nothing was published/);
  const old = signingStep({ KS_UPDATE_KEY: throwaway }, false, file);
  assert.equal(old.status, 1, old.out);
  assert.match(old.out, /cannot sign updates: nothing was published/);
  // A key the apps do not carry stops the publishing: here the suite's keys, by default.
  const foreign = signingStep({ KS_UPDATE_KEY: throwaway }, true, file);
  assert.notEqual(foreign.status, 0);
  assert.equal(foreign.signature, null);
  assert.ok(!foreign.out.includes("PRIVATE"));
});
}

test("the Kotlin workflow requires signing for desktop and signed-updates: true, and signs Android/TV-only whenever KS_UPDATE_KEY is present", () => {
  const w = readFileSync(join(root, ".github/workflows/kotlin-app-release.yml"), "utf8");
  assert.match(w, /\n      signed-updates:\n[^\n]*\n        type: boolean\n        default: false\n/);
  for (const name of ["The update key signs for the apps' public keys", "Sign SHA256SUMS", "Attach the signature"]) {
    const idx = w.indexOf(`- name: ${name}\n`);
    assert.ok(idx >= 0, `missing step: ${name}`);
    const nextLine = w.slice(idx + `- name: ${name}\n`.length).split("\n")[0];
    assert.match(nextLine, /^\s+env:/, `${name} must run unconditionally so Android/TV-only releases sign when KS_UPDATE_KEY is present, got: ${nextLine}`);
  }
  assert.doesNotMatch(w, /if: inputs\.signed-updates/);
  assert.match(w, /REQUIRE_SIG: \$\{\{ inputs\.signed-updates \|\| needs\.version\.outputs\.mac == 'true' \|\| needs\.version\.outputs\.windows == 'true' \}\}/);

  // Desktop / signed-updates: true hard-fails without KS_UPDATE_KEY.
  const required = signingStep({ REQUIRE_SIG: "true" }, true, "kotlin-app-release.yml");
  assert.equal(required.status, 1, required.out);
  assert.equal(required.signature, null);
  assert.match(required.out, /::error::Missing secret KS_UPDATE_KEY .*nothing was published/);

  // Android/TV-only without KS_UPDATE_KEY warns cleanly and continues so unmigrated apps still release.
  const warn = signingStep({ REQUIRE_SIG: "false" }, true, "kotlin-app-release.yml");
  assert.equal(warn.status, 0, warn.out);
  assert.equal(warn.signature, null);
  assert.match(warn.out, /::warning::KS_UPDATE_KEY is not set in the environment production: Android\/TV release published without SHA256SUMS\.sig/);

  // Android/TV-only WITH KS_UPDATE_KEY still signs SHA256SUMS.sig automatically.
  const keys = publicKeyText(throwaway);
  const signedOpt = signingStep({ REQUIRE_SIG: "false", KS_UPDATE_KEY: throwaway, KEYS: keys }, true, "kotlin-app-release.yml");
  assert.equal(signedOpt.status, 0, signedOpt.out);
  assert.ok(accepted(data, signedOpt.signature!, keys));
});

test("the Tauri workflow signs only after the approval, holds the key apart from the token, and never in a DEV build", () => {
  const w = readFileSync(join(root, ".github/workflows/tauri-app-release-publish.yml"), "utf8");
  const publish = w.slice(w.indexOf("\n  publish:\n"), w.indexOf("\n  discard:\n"));
  assert.match(publish, /environment: production/);
  const sign = publish.slice(publish.indexOf("- name: Sign SHA256SUMS"), publish.indexOf("- name: Attach the signature"));
  assert.match(sign, /KS_UPDATE_KEY: \$\{\{ secrets\.KS_UPDATE_KEY \}\}/);
  assert.doesNotMatch(sign, /GH_TOKEN|github\.token/, "the step that holds the key holds no token");
  const attach = publish.slice(publish.indexOf("- name: Attach the signature"), publish.indexOf("- name: Publish the draft"));
  assert.doesNotMatch(attach, /KS_UPDATE_KEY/);
  // After the draft is proven unchanged, before it is published.
  const at = (t: string) => publish.indexOf(t);
  assert.ok(at("verify unchanged") < at("- name: Sign SHA256SUMS") && at("- name: Attach the signature") < at("gh release edit"));
  // The key is read only there: a DEV build and a rehearsal's draft never reach it.
  assert.equal(w.split("secrets.KS_UPDATE_KEY").length - 1, 1, "read in the publishing step only");
  // Every production run, a rehearsal too, tries it right after the first approval.
  const approve = readFileSync(join(root, ".github/workflows/tauri-app-release-approve.yml"), "utf8");
  assert.match(approve, /environment: \$\{\{ inputs\.variant == 'prod' && 'production' \|\| '' \}\}/);
  assert.match(approve, /if: inputs\.variant == 'prod' && inputs\.platform != 'chrome'\n        env:\n          KS_UPDATE_KEY/);
  assert.match(w, /update-public-keys:/);
});

/** An openssl that makes Ed25519 keys (the Mac's own LibreSSL does not). */
const openssl = ["openssl", "/opt/homebrew/bin/openssl"].find((path) => spawnSync(path, ["genpkey", "-algorithm", "ed25519"]).status === 0);

// The suite's keys are made with openssl (ks-suite-private/scripts/make-update-keys.sh).
test("a key made by openssl signs, and its public key in base64 DER accepts the signature", { skip: openssl === undefined && process.platform !== "linux" }, () => {
  assert.ok(openssl, "no openssl with Ed25519");
  const dir = mkdtempSync(join(tmpdir(), "ks-openssl-"));
  try {
    const file = join(dir, "key.pem");
    execFileSync(openssl, ["genpkey", "-algorithm", "ed25519", "-out", file]);
    const der = execFileSync(openssl, ["pkey", "-in", file, "-pubout", "-outform", "DER"]);
    assert.equal(der.length, 44);
    const publicKey = der.toString("base64");
    const key = readFileSync(file, "utf8");
    assert.match(key, /^-----BEGIN PRIVATE KEY-----/);
    const sums = join(dir, "SHA256SUMS");
    writeFileSync(sums, data);
    execFileSync(process.execPath, [tool, "sign", sums, sums + ".sig", "--public-keys", publicKey], { env: { ...process.env, KS_UPDATE_KEY: key } });
    assert.ok(accepted(data, readFileSync(sums + ".sig", "utf8"), publicKey));
    // openssl agrees with the signature.
    writeFileSync(join(dir, "sig.bin"), Buffer.from(readFileSync(sums + ".sig", "utf8").trim(), "base64"));
    writeFileSync(join(dir, "pub.der"), der);
    execFileSync(openssl, ["pkeyutl", "-verify", "-rawin", "-pubin", "-keyform", "DER", "-inkey", join(dir, "pub.der"), "-in", sums, "-sigfile", join(dir, "sig.bin")]);
    // What keygen makes for a later rotation has the same two forms.
    const own = join(dir, "own.pem");
    const printed = execFileSync(process.execPath, [tool, "keygen", own], { encoding: "utf8" }).trim();
    assert.equal(execFileSync(openssl, ["pkey", "-in", own, "-pubout", "-outform", "DER"]).toString("base64"), printed);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
