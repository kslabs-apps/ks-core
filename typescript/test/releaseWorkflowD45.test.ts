// kotlin-app-release.yml after D44/D45, AST-030 and AST-043: the Android emulator checks start when
// issue: KU-056
// issue: KU-055
// the Android build is done, every Gradle call has one bounded retry, a production build verifies
// its dependencies and reuses no compiled output, and every run ends with a ready-for-approval page.
import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { readFileSync } from "node:fs";

const text = readFileSync(new URL("../../.github/workflows/kotlin-app-release.yml", import.meta.url), "utf8");
const jobs = new Map(text.slice(text.indexOf("\njobs:\n")).split(/\n  (?=[\w-]+:\n)/).slice(1).map((p) => [p.slice(0, p.indexOf(":")), p]));
const job = (name: string) => jobs.get(name)!.split("\n\n  #")[0];
const script = (name: string) => {
  const from = text.indexOf(`# ${name} script: begin`);
  const body = text.slice(from, text.indexOf(`# ${name} script: end`, from));
  return body.split("\n").map((l) => l.replace(/^ {10}/, "")).join("\n");
};

test("the emulator checks need only the Android build, and the release files only the draft", () => {
  assert.match(job("verify-android"), /\n    needs: \[version, android\]\n/);
  assert.match(job("verify-release"), /\n    needs: \[version, draft\]\n/);
  assert.doesNotMatch(job("verify-release"), /emulator|verify start|verify identity/, "nothing Android is left waiting for the draft");
  for (const step of ["Android identity and signing", "Install and start on an emulator"]) assert.match(job("verify-android"), new RegExp(`name: ${step}`));
  assert.match(job("publish"), /name: The previous release's files/);
  // The emulator boots while the files download and are checked.
  const v = job("verify-android");
  assert.ok(v.indexOf("nohup emulator") < v.indexOf("pattern: ${{ needs.version.outputs.prefix }}android*"));
  assert.doesNotMatch(v, /: write\b/, "read-only");
});

test("publish waits for all builds, self-test, sizes, and ready, and verifies build-job SHA-256 digests", () => {
  const p = job("publish");
  assert.match(p, /needs: \[version, android, mac, windows, verify-android, self-test-android, sizes, ready\]/);
  assert.match(p, /needs\.sizes\.result == 'success' \|\| \(needs\.sizes\.result == 'skipped' && inputs\.size-budgets == ''\)/);
  assert.doesNotMatch(p, /needs\.ready\.result/, "a failed summary never blocks a release");
  assert.match(job("discard"), /needs: \[version, publish\]/);
});

test("the build-sums check: the exact same bytes pass; missing, extra, changed, or empty fails", { skip: process.platform === "win32" }, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-build-sums-"));
  mkdirSync(join(dir, "dist"), { recursive: true });
  writeFileSync(join(dir, "dist/a.apk"), "one");
  writeFileSync(join(dir, "dist/b.dmg"), "two");
  const h = (f: string) => spawnSync("sha256sum", [join(dir, "dist", f)], { encoding: "utf8" }).stdout.split(/\s+/)[0];
  const a = h("a.apk"), b = h("b.dmg");
  const run = (android: string, mac: string, win = "") =>
    spawnSync("bash", ["-eo", "pipefail", "-c", script("build-sums")], { cwd: dir, encoding: "utf8", env: { PATH: process.env.PATH, RUNNER_TEMP: dir, ANDROID_SUMS: android, MAC_SUMS: mac, WINDOWS_SUMS: win } });
  assert.equal(run(`${a} a.apk;`, `${b} b.dmg;`).status, 0);
  assert.notEqual(run(`${"c".repeat(64)} a.apk;`, `${b} b.dmg;`).status, 0, "tampered bytes");
  assert.notEqual(run(`${a} a.apk;`, "").status, 0, "extra file in dist/");
  assert.notEqual(run("", "").status, 0, "nothing recorded");
  assert.notEqual(run(`${a} a.apk;`, `${b} b.dmg;`, `${b} c.msi;`).status, 0, "missing file in dist/");
});

test("every Gradle call goes through ks-gradle (one bounded retry), with a label per job", () => {
  const calls = text.match(/^\s+(?:run: '?)?(?:"\$RUNNER_TEMP\/ks-gradle" \S+ )?\.\/gradlew /gm) ?? [];
  assert.ok(calls.length >= 8);
  for (const c of calls) assert.match(c, /"\$RUNNER_TEMP\/ks-gradle" /, c);
  assert.equal(text.match(/cat > "\$RUNNER_TEMP\/ks-gradle" <<'SHIM'/g)?.length, 3);
  assert.match(script("gradle-settings"), /gradle-retry\.mjs/);
});

test("the ks-gradle shim retries through gradle-retry.mjs and falls back to one plain run", { skip: process.platform === "win32" }, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-shim-"));
  const home = join(dir, "home");
  const env = { PATH: process.env.PATH, RUNNER_TEMP: dir, GITHUB_JOB: "windows", GITHUB_ENV: join(dir, "env"), HOME: home, PROD: "true", WRITE_METADATA: "false" };
  const settings = `d="$HOME/.gradle"; mkdir -p "$d"\n${script("gradle-settings")}`;
  const setup = spawnSync("bash", ["-eo", "pipefail", "-c", settings], { cwd: dir, encoding: "utf8", env });
  assert.equal(setup.status, 0, setup.stderr);
  const props = readFileSync(join(home, ".gradle/gradle.properties"), "utf8");
  assert.match(props, /^org\.gradle\.dependency\.verification=strict$/m);
  assert.match(props, /^org\.gradle\.caching=false$/m, "production: no build cache");
  assert.match(readFileSync(join(dir, "env"), "utf8"), /KS_EVIDENCE=.*ks-evidence\/windows/);
  // No tools: one plain run, its log kept.
  const plain = spawnSync(join(dir, "ks-gradle"), ["windows-build", "bash", "-c", "echo built; exit 3"], { cwd: dir, encoding: "utf8", env: { ...env, KS_EVIDENCE: join(dir, "ks-evidence/windows") } });
  assert.equal(plain.status, 3);
  assert.match(readFileSync(join(dir, "ks-evidence/windows/windows-build-attempt1.log"), "utf8"), /built/);
  // With the tool, through it.
  mkdirSync(join(dir, "ks-utility-tools/typescript/tools"), { recursive: true });
  writeFileSync(join(dir, "ks-utility-tools/typescript/tools/gradle-retry.mjs"), "console.log('retry tool', process.argv.slice(2).join(' '))");
  const viaTool = spawnSync(join(dir, "ks-gradle"), ["windows-build", "./gradlew", "x"], { cwd: dir, encoding: "utf8", env: { ...env, KS_EVIDENCE: "E", KS_WRITE_METADATA: "true" } });
  assert.match(viaTool.stdout, /retry tool --label windows-build --log-dir E -- \.\/gradlew x --write-verification-metadata sha256 --no-configuration-cache/);
  const dev = spawnSync("bash", ["-eo", "pipefail", "-c", settings], { cwd: dir, encoding: "utf8", env: { ...env, HOME: join(dir, "home2"), PROD: "false" } });
  assert.equal(dev.status, 0);
  assert.doesNotMatch(readFileSync(join(dir, "home2/.gradle/gradle.properties"), "utf8"), /caching=false/, "DEV keeps its build cache");
});

test("dependency verification: production fails without the checker; DEV warns; DEV-only metadata writing", () => {
  const v = job("version");
  assert.match(v, /- name: Dependency verification[\s\S]*if \[ "\$PROD" = true \]; then node "\$tool" check \.; else node "\$tool" check \. --dev; fi/);
  assert.match(v, /\[ "\$PROD" != true \] \|\| \{ echo "::error::this ks-utility has no dependency verification check/);
  assert.match(v, /write-verification-metadata is for DEV builds only/);
  assert.doesNotMatch(v, /submodules: true|--require-submodule/, "the version job stays a quick shallow checkout");
  assert.equal(text.match(/node "\$tool" \. \$SUITE_ARGS --require-submodule/g)?.length, 3, "each build job checks the submodule it checked out");
  // The D45 transition: a missing file warns until the switch is true; a file present is checked.
  assert.match(text, /^env:\n  KS_REQUIRE_VERIFICATION_METADATA: "false"\n/m);
  assert.match(v, /if \[ ! -f gradle\/verification-metadata\.xml \] && \[ "\$KS_REQUIRE_VERIFICATION_METADATA" != true \]; then/);
  assert.match(job("verification-metadata"), /if: \$\{\{ !cancelled\(\) && inputs\.write-verification-metadata && needs\.version\.outputs\.prod != 'true' \}\}/);
  assert.equal(text.match(/name: dev-verification-metadata-\$\{\{ github\.job \}\}/g)?.length, 3);
});

test("the tools a DEV build lacks come from ks-utility's main; a production build never uses an untagged one", { skip: process.platform === "win32" }, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-overlay-"));
  mkdirSync(join(dir, "ks-tools-bundle/typescript/tools"), { recursive: true });
  mkdirSync(join(dir, "ks-utility-main/typescript/tools"), { recursive: true });
  for (const t of ["failure-class.mjs", "gradle-retry.mjs", "build-evidence.mjs", "verification-metadata.mjs", "approval-summary.mjs"]) writeFileSync(join(dir, "ks-utility-main/typescript/tools", t), t);
  const run = (dev: string) => spawnSync("bash", ["-eo", "pipefail", "-c", `from=v0.30.0\n${script("tools-overlay")}`], { cwd: dir, encoding: "utf8", env: { PATH: process.env.PATH, RUNNER_TEMP: dir, KS_DEV: dev } });
  const tag = run("false");
  assert.equal(tag.status, 0);
  assert.match(tag.stdout, /has no failure-class\.mjs/);
  assert.equal(existsSync(join(dir, "ks-tools-bundle/typescript/tools/gradle-retry.mjs")), false);
  const dev = run("true");
  assert.equal(dev.status, 0, dev.stderr);
  assert.equal(readFileSync(join(dir, "ks-tools-bundle/typescript/tools/gradle-retry.mjs"), "utf8"), "gradle-retry.mjs");
});

test("build evidence after each upload, kept even after a failure; the ready summary for every run", () => {
  for (const name of ["android", "mac", "windows"]) {
    const j = job(name);
    const upload = j.indexOf("actions/upload-artifact@");
    assert.ok(upload > 0 && upload < j.indexOf("- name: Build evidence"), `${name}: evidence after the files are uploaded`);
    assert.match(j, /name: \$\{\{ needs\.version\.outputs\.prefix \}\}evidence-\$\{\{ github\.job \}\}/);
    assert.match(j, /if: \$\{\{ !cancelled\(\) \}\}\n\s+with:\n\s+name: \$\{\{ needs\.version\.outputs\.prefix \}\}evidence-/);
  }
  assert.match(text, /forbidden-modules:\n/);
  const r = job("ready");
  assert.match(r, /needs: \[version, android, mac, mac-runner, windows, self-test-android, draft, sizes, verify-release, verify-android\]/);
  assert.match(r, /if: \$\{\{ always\(\) && needs\.version\.result == .success. \}\}/);
  assert.match(r, /approval-summary\.mjs/);
  assert.doesNotMatch(r, /: write\b|environment:/);
});

test("a push to main is a DEV build of main under the newest release's version", { skip: process.platform === "win32" }, () => {
  const v = job("version");
  assert.match(v, /if \[ -z "\$REHEARSE" \] && \[ "\$GITHUB_EVENT_NAME" = push \] && \[ "\$GITHUB_REF" = refs\/heads\/main \]; then/);
  assert.match(v, /REHEARSE="\$\{REHEARSE:-v0\.0\.0\}"/);
});
