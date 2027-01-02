// The faster DEV builds of kotlin-app-release.yml (specs/release-workflow.md, "Faster DEV
// builds"): every shortcut is for a DEV build only, and none of them touches a check.
import { test } from "node:test";
import assert from "node:assert/strict";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { tmpdir } from "node:os";
import { join } from "node:path";

const text = readFileSync(new URL("../../.github/workflows/kotlin-app-release.yml", import.meta.url), "utf8");
const count = (re: RegExp) => text.match(re)?.length ?? 0;

// issue: KU-055
test("production builds reuse no compiled output and only verified downloads; DEV writes Gradle's cache only when the build files change (D44, D45)", () => {
  assert.equal(count(/uses: gradle\/actions\/setup-gradle@/g), 4);
  // The emulator self-test's: never written, and not read by a production run.
  assert.equal(count(/cache-read-only: true\n\s+cache-disabled: \$\{\{ needs\.version\.outputs\.prod == 'true' \}\}/g), 1);
  assert.equal(count(/cache-disabled: \$\{\{ needs\.version\.outputs\.prod == 'true' \|\| inputs\.write-verification-metadata \}\}/g), 3);
  assert.equal(count(/cache-read-only: \$\{\{ github\.ref != 'refs\/heads\/main' \|\| steps\.gradle-home\.outputs\.cache-hit == 'true' \|\| job\.status != 'success' \}\}/g), 3);
  assert.equal(count(/key: ks-gradle-home-kept-\$\{\{ github\.job \}\}-[^\n]*steps\.gradle-inputs\.outputs\.pin[^\n]*verification-metadata\.xml/g), 3, "a new pin or build file writes it again");
  assert.equal(count(/if: needs\.version\.outputs\.prod != 'true' && \(inputs\.native-cache-paths != '' \|\| inputs\.native-cache-env != ''\)/g), 3);
  assert.equal(count(/if: needs\.version\.outputs\.prod != 'true' && inputs\.native-cache-env != ''/g), 3, "the variable too is for DEV builds only");
  assert.equal(count(/if: needs\.version\.outputs\.prod != 'true' && github\.ref == 'refs\/heads\/main' && steps\.native\.outcome == 'success'/g), 3);
  // Release jobs clear shared compiler/native caches (D45, ARC-007).
  // Job-level env: must never reference the runner context (GitHub Actions rejects it as a workflow file issue).
  assert.equal(count(/GRADLE_USER_HOME: \$\{\{ runner\.temp \}\}/g), 0);
  const jobEnvBlocks = [...text.matchAll(/^  [a-zA-Z0-9_-]+:\n(?:    .*\n)*?    env:\n((?:      .*\n)+)/gm)].map((m) => m[1]);
  assert.ok(jobEnvBlocks.length >= 4, "expected job-level env blocks");
  for (const block of jobEnvBlocks) {
    assert.doesNotMatch(block, /\brunner\./, `job-level env block must not reference runner context:\n${block}`);
  }
  assert.equal(count(/RUSTC_WRAPPER: ""/g), 4);
  assert.equal(count(/SCCACHE_DIR: ""/g), 4);
  assert.equal(count(/STREAMFLIX_FFMPEG_CACHE: ""/g), 4);
  // Every Gradle call: strict dependency verification; a production one: no build cache at all.
  assert.equal(count(/echo "org\.gradle\.dependency\.verification=strict" >> "\$d\/gradle\.properties"/g), 3);
  assert.equal(count(/\[ "\$PROD" != true \] \|\| echo "org\.gradle\.caching=false" >> "\$d\/gradle\.properties"/g), 3);
  // The production restore: downloaded modules only (no wrapper, no transforms), read-only.
  const restores = text.split("- name: Restore Gradle dependency downloads (read-only, PROD)").slice(1).map((s) => s.slice(0, s.indexOf("\n      - ")));
  assert.equal(restores.length, 3);
  for (const r of restores) {
    assert.match(r, /uses: actions\/cache\/restore@/);
    assert.match(r, /path: ~\/\.gradle\/caches\/modules-2\n/);
    assert.doesNotMatch(r.replace(/key:[^\n]*/g, ""), /wrapper|transforms|build-cache/);
  }
  // Saved only by a DEV build of main (a tag reads its default branch's caches), never by a tag.
  assert.equal(count(/name: Check Gradle dependency downloads cache \(DEV\)\n\s+id: gradle-deps\n\s+if: needs\.version\.outputs\.prod != 'true' && github\.ref == 'refs\/heads\/main' && !inputs\.write-verification-metadata/g), 3);
  assert.equal(count(/name: Save Gradle dependency downloads \(for PROD read-only restore\)\n\s+if: needs\.version\.outputs\.prod != 'true' && github\.ref == 'refs\/heads\/main' && steps\.gradle-deps\.outcome == 'success'[^\n]*\n\s+uses: actions\/cache\/save@/g), 3);
  // No cache is saved by a production run, and none under a tag: nor from a feature branch: every save is gated on main.
  for (const save of text.split(/uses: actions\/cache\/save@/).slice(0, -1)) {
    const ifLine = save.slice(save.lastIndexOf("if:"));
    assert.match(ifLine, /prod != 'true'/, ifLine);
    assert.match(ifLine, /github\.ref == 'refs\/heads\/main'/, ifLine);
  }
  assert.doesNotMatch(text, /uses: actions\/cache@/, "no restore-and-save action: saves are explicit");
});

test("build and size jobs use shallow checkouts (and sparse-checkout in sizes)", () => {
  for (const job of ["android", "mac", "windows", "sizes"]) {
    const j = steps(job);
    const co = j.find((s) => s.name.startsWith("actions/checkout@"))!;
    assert.ok(co, job);
    assert.match(co.text, /fetch-depth: 1/, job);
    assert.doesNotMatch(co.text, /fetch-depth: 0/, job);
    if (job === "sizes") assert.match(co.text, /sparse-checkout: specs\//);
  }
});

// issue: KU-092
test("exact-SHA green CI is reused for DEV and PROD builds; docs-only fallback stays DEV-only", () => {
  assert.match(text, /id: ci\n\s+if: inputs\.ci-workflow != '' && inputs\.ci-tested != ''/);
  assert.doesNotMatch(text, /id: ci\n\s+if:[^\n]*prod != 'true'/);
  assert.match(text, /head_sha=\$GITHUB_SHA&status=success/);
  assert.match(text, /if \[\[ "\$runs" != https:\/\/\* \]\] && \[ "\$\{PROD:-false\}" != true \]; then/);
  for (const [job, times] of [["android", 2], ["mac", 2], ["windows", 2]] as const) {
    assert.equal(count(new RegExp(`!\\(needs\\.version\\.outputs\\.${job === "mac" ? "ci_passed_mac" : "ci_passed"} == 'true' && contains\\(inputs\\.ci-tested, '${job}'\\)\\)`, "g")), times, job);
  }
  assert.equal(count(/echo "passed=true"/g), 1, "nothing else sets it");
});

test("ci-passed accepts green CI on the previous non-docs commit when only docs/specs changed since", { skip: process.platform === "win32" }, () => {
  const ciScript = text.slice(text.indexOf("# ci-passed script: begin"), text.indexOf("# ci-passed script: end"));
  const runCase = (setup: (dir: string, git: (...a: string[]) => string) => { greenSha?: string; ghFail?: boolean; prod?: boolean; jobs?: { conclusion: string; labels: string[] }[] }) => {
    const dir = mkdtempSync(join(tmpdir(), "ks-cipass-"));
    const git = (...a: string[]) => {
      const r = spawnSync("git", ["-C", dir, "-c", "user.name=t", "-c", "user.email=t@t", ...a], { encoding: "utf8" });
      assert.equal(r.status, 0, r.stderr);
      return r.stdout.trim();
    };
    git("init", "-q");
    const { greenSha, ghFail, prod = false, jobs = [] } = setup(dir, git);
    writeFileSync(join(dir, "jobs.json"), JSON.stringify({ jobs }));
    const gh = join(dir, "gh");
    writeFileSync(gh, `#!/bin/sh
if [ "${ghFail ? 1 : 0}" = 1 ]; then exit 1; fi
case "$*" in
  *"head_sha=${greenSha ?? "NONE"}&"*) echo "https://github.com/kumasumit/app/actions/runs/99" ;;
  *"runs/99/jobs"*) jq -r "$4" "${join(dir, "jobs.json")}" ;;
  *) echo "" ;;
esac
`);
    chmodSync(gh, 0o755);
    const out = join(dir, "out");
    writeFileSync(out, "");
    const head = git("rev-parse", "HEAD");
    const r = spawnSync("bash", ["-euo", "pipefail", "-c", ciScript], {
      cwd: dir,
      encoding: "utf8",
      env: {
        PATH: `${dir}:${process.env.PATH}`,
        GITHUB_REPOSITORY: "kumasumit/app",
        GITHUB_SHA: head,
        GITHUB_OUTPUT: out,
        GH_TOKEN: "t",
        CI: "ci.yml",
        TESTED: "android mac",
        PROD: prod ? "true" : "false",
      },
    });
    assert.equal(r.status, 0, r.stdout + r.stderr);
    return { passed: /passed=true/.test(readFileSync(out, "utf8")), mac: /passed_mac=true/.test(readFileSync(out, "utf8")), out: r.stdout };
  };

  // Direct hit on HEAD (both DEV and PROD).
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "a.kt"), "1");
    git("add", "-A"); git("commit", "-qm", "code");
    return { greenSha: git("rev-parse", "HEAD") };
  }).passed, true);
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "a.kt"), "1");
    git("add", "-A"); git("commit", "-qm", "code");
    return { greenSha: git("rev-parse", "HEAD"), prod: true };
  }).passed, true);

  // PROD rejects docs-only fallback when green CI is only on an earlier commit.
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "a.kt"), "1");
    git("add", "-A"); git("commit", "-qm", "code");
    const code = git("rev-parse", "HEAD");
    writeFileSync(join(d, "README.md"), "doc");
    git("add", "-A"); git("commit", "-qm", "doc");
    return { greenSha: code, prod: true };
  }).passed, false);

  // The macOS tests are left out only when a macOS job of that run passed (D62: routine CI uses no Mac).
  for (const [jobs, mac] of [
    [[], false],
    [[{ conclusion: "success", labels: ["ubuntu-24.04"] }], false],
    [[{ conclusion: "skipped", labels: ["macos-15"] }], false],
    [[{ conclusion: "success", labels: ["ubuntu-24.04"] }, { conclusion: "success", labels: ["macos-15"] }], true],
  ] as const) {
    const r = runCase((d, git) => {
      writeFileSync(join(d, "a.kt"), "1");
      git("add", "-A"); git("commit", "-qm", "code");
      return { greenSha: git("rev-parse", "HEAD"), jobs: jobs as unknown as { conclusion: string; labels: string[] }[] };
    });
    assert.deepEqual([r.passed, r.mac], [true, mac], JSON.stringify(jobs));
  }

  // Docs-only trailing commits (root .md, nested .md, specs/, docs/) after green code commit.
  const trailing = runCase((d, git) => {
    writeFileSync(join(d, "a.kt"), "1");
    git("add", "-A"); git("commit", "-qm", "code");
    const code = git("rev-parse", "HEAD");
    writeFileSync(join(d, "README.md"), "doc");
    git("add", "-A"); git("commit", "-qm", "root md");
    mkdirSync(join(d, "specs/sub"), { recursive: true });
    mkdirSync(join(d, "docs/sub"), { recursive: true });
    mkdirSync(join(d, "nested"), { recursive: true });
    writeFileSync(join(d, "specs/sub/x.txt"), "s");
    writeFileSync(join(d, "docs/sub/y.txt"), "d");
    writeFileSync(join(d, "nested/notes.md"), "m");
    git("add", "-A"); git("commit", "-qm", "docs and specs");
    return { greenSha: code };
  });
  assert.equal(trailing.passed, true);
  assert.match(trailing.out, /only docs\/specs changed since/);

  // Trailing commit touches code alongside docs -> must not pass.
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "a.kt"), "1");
    git("add", "-A"); git("commit", "-qm", "code");
    const code = git("rev-parse", "HEAD");
    writeFileSync(join(d, "README.md"), "doc");
    writeFileSync(join(d, "b.kt"), "2");
    git("add", "-A"); git("commit", "-qm", "mixed");
    return { greenSha: code };
  }).passed, false);

  // Trailing commit deletes code alongside docs -> must not pass.
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "a.kt"), "1");
    git("add", "-A"); git("commit", "-qm", "code");
    const code = git("rev-parse", "HEAD");
    git("rm", "-q", "a.kt");
    writeFileSync(join(d, "README.md"), "doc");
    git("add", "-A"); git("commit", "-qm", "delete code");
    return { greenSha: code };
  }).passed, false);

  // Code commit has no green CI -> must not pass.
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "a.kt"), "1");
    git("add", "-A"); git("commit", "-qm", "code");
    writeFileSync(join(d, "README.md"), "doc");
    git("add", "-A"); git("commit", "-qm", "doc");
    return {};
  }).passed, false);

  // Docs-only repo: passes when HEAD has a green CI run, fails when it does not.
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "README.md"), "doc");
    git("add", "-A"); git("commit", "-qm", "doc only");
    return { greenSha: git("rev-parse", "HEAD") };
  }).passed, true);
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "README.md"), "doc");
    git("add", "-A"); git("commit", "-qm", "doc only");
    return {};
  }).passed, false);

  // Unreadable gh answer -> must not pass.
  assert.equal(runCase((d, git) => {
    writeFileSync(join(d, "a.kt"), "1");
    git("add", "-A"); git("commit", "-qm", "code");
    return { greenSha: git("rev-parse", "HEAD"), ghFail: true };
  }).passed, false);
});

/** The steps of one job, by name (an unnamed step by its action). */
const steps = (job: string) => {
  const from = text.indexOf(`\n  ${job}:\n`);
  const rest = text.slice(from + 1).split("\n");
  const end = rest.findIndex((l, i) => i > 0 && /^  \S/.test(l));
  return rest.slice(0, end).join("\n").split(/^(?=      - )/m).slice(1).map((s) => ({ name: /(?:name|uses): (.*)/.exec(s)![1], text: s }));
};

test("a release tests before it builds; a DEV build tests after its files are uploaded", () => {
  for (const [job, build] of [["android", "Build release APK"], ["mac", "Build the dmg"], ["windows", "Build the msi"]]) {
    const all = steps(job);
    const at = (name: string) => all.findIndex((s) => s.name === name);
    const upload = all.findIndex((s) => s.name.startsWith("actions/upload-artifact@"));
    const first = at("Tests");
    const after = at("Tests after the upload (DEV)");
    assert.ok(first >= 0 && first < at(build) && at(build) < at("Check the built version") && at("Check the built version") < upload && upload < after, job);
    assert.match(all[first].text, /if: needs\.version\.outputs\.prod == 'true' && /, job);
    assert.match(all[after].text, /if: needs\.version\.outputs\.prod != 'true' && /, job);
    // The two run the same tests on the same condition, and neither may fail quietly.
    const rest = (s: string) => s.slice(s.indexOf(" && ")).split("\n      #")[0].trim();
    assert.equal(rest(all[first].text.slice(all[first].text.indexOf("if:"))), rest(all[after].text.slice(all[after].text.indexOf("if:"))), job);
    assert.doesNotMatch(all[after].text, /continue-on-error|always\(\)|cancelled\(\)|\|\| true/, job);
  }
  // Only the notice to the site, after everything is published, may fail (releaseSecrets.test.ts).
  assert.doesNotMatch(text.replace("      - name: Tell the site\n        if: always() && steps.public.outputs.yes == 'true'\n        continue-on-error: true\n", ""), /continue-on-error/);
  // The keystore is gone before a DEV build's tests run.
  const android = steps("android").map((s) => s.name);
  assert.ok(android.indexOf("Remove keystore") < android.indexOf("Tests after the upload (DEV)"));
});

test("an AAB is built only with build-aab, and in a DEV build after the APKs are uploaded", () => {
  assert.match(text, /\n      build-aab:\n(?:        .*\n)*?        default: false\n/);
  assert.equal(text.match(/BUNDLE: \$\{\{ inputs\.build-aab && needs\.version\.outputs\.prod == 'true' \}\}/g)?.length, 5);
  const all = steps("android");
  const upload = all.findIndex((s) => s.name.startsWith("actions/upload-artifact@"));
  const aab = all.slice(upload + 1, upload + 4);
  assert.deepEqual(aab.map((s) => s.name.split("@")[0]), ["Build the AAB (DEV)", "Verify and collect the AAB (DEV)", "actions/upload-artifact"]);
  for (const s of aab) assert.match(s.text, /if: inputs\.build-aab && needs\.version\.outputs\.prod != 'true'/);
  assert.match(aab[1].text, /verify-release-signing\.sh" "\$mode" "\$2" "\$aab"/);
  assert.match(text, /pattern: "\{,dev-,rehearsal-\}\{android,android-aab,macos-\*,windows\}"/);
});

test("the signing check takes - for no AAB, never an empty argument, and still judges the APK", () => {
  const body = text.slice(text.indexOf("<<'VERIFY_SCRIPT'\n") + "<<'VERIFY_SCRIPT'\n".length, text.indexOf("\n          VERIFY_SCRIPT"));
  const dir = mkdtempSync(join(tmpdir(), "ks-sign-"));
  const tool = (name: string, script: string) => {
    writeFileSync(join(dir, name), `#!/bin/sh\n${script}\n`);
    chmodSync(join(dir, name), 0o755);
  };
  writeFileSync(join(dir, "check.sh"), body.split("\n").map((l) => l.slice(10)).join("\n"));
  writeFileSync(join(dir, "a.apk"), "apk");
  const sha = "ab".repeat(32);
  tool("apksigner", `echo Verifies; echo "Signer #1 certificate SHA-256 digest: ${sha}"; echo "Signer #1 certificate DN: CN=KS"`);
  tool("jarsigner", "exit 1");
  tool("keytool", "exit 1");
  const run = (...args: string[]) =>
    spawnSync("bash", [join(dir, "check.sh"), ...args], { cwd: dir, encoding: "utf8", env: { PATH: `${dir}:${process.env.PATH}`, APKSIGNER: join(dir, "apksigner") } });
  const ok = run("signed", "a.apk", "-", sha);
  assert.equal(ok.status, 0, ok.stdout + ok.stderr);
  assert.notEqual(run("signed", "a.apk", "-", "cd".repeat(32)).status, 0, "another certificate");
  assert.notEqual(run("signed", "a.apk", "").status, 0, "an empty AAB argument");
  assert.notEqual(run("signed", "a.apk", "missing.aab").status, 0);
  assert.notEqual(run("unsigned", "a.apk", "-").status, 0, "a signed APK is not unsigned");
});
