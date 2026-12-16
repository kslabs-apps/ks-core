// The self-test gate of kotlin-app-release.yml (D61; specs/release-workflow.md, "Self-test gate").
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const text = readFileSync(new URL("../../.github/workflows/kotlin-app-release.yml", import.meta.url), "utf8");
const jobs = new Map(text.slice(text.indexOf("\njobs:\n")).split(/\n  (?=[\w-]+:\n)/).slice(1).map((p) => [p.slice(0, p.indexOf(":")), p]));
const script = (name: string, from = text) => from.slice(from.indexOf(`# ${name} script: begin`), from.indexOf(`# ${name} script: end`)).split("\n").map((l) => l.replace(/^ {10}/, "")).join("\n");
const temp = () => mkdtempSync(join(tmpdir(), "ks-self-test-"));
const bash = (code: string, cwd: string, env: Record<string, string>) => spawnSync("bash", ["-eo", "pipefail", "-c", code], { cwd, encoding: "utf8", env: { PATH: process.env.PATH, ...env } });
const skip = process.platform === "win32";

test("which platforms are gated, and what is missing stops the run", { skip }, () => {
  const run = (env: Record<string, string>) => {
    const dir = temp(), out = join(dir, "out");
    writeFileSync(out, "");
    writeFileSync(join(dir, "selftest-required.json"), "[\"a\"]");
    const r = bash(script("self-test"), dir, { GITHUB_OUTPUT: out, GITHUB_STEP_SUMMARY: join(dir, "summary"), REQUIRED: "selftest-required.json", ANDROID_TASKS: "", TV_TASKS: "", PHONE: "false", TV: "false", MAC: "true", WINDOWS: "true", DESKTOP_APPS: "", ...env });
    const got = readFileSync(out, "utf8");
    return { ok: r.status === 0, text: r.stdout + r.stderr, platforms: /^platforms=(.*)$/m.exec(got)?.[1], android: /^android=(.*)$/m.exec(got)?.[1] };
  };
  const desktop = run({ SELF_TEST: "mac windows" });
  assert.deepEqual([desktop.ok, desktop.platforms, desktop.android], [true, " mac windows ", "[]"], desktop.text);
  const mac = run({ SELF_TEST: "mac windows", WINDOWS: "false" });
  assert.equal(mac.platforms, " mac ", "only what this run builds");
  const some = run({ SELF_TEST: "mac" });
  assert.match(some.text, /::warning::windows is built without a self-test gate/);
  const phone = run({ SELF_TEST: "android google-tv", PHONE: "true", TV: "true", MAC: "false", WINDOWS: "false", ANDROID_TASKS: ":app:connectedDevDebugAndroidTest -Pks.selftest=true", TV_TASKS: ":tv:x" });
  assert.deepEqual(JSON.parse(phone.android!).map((e: { platform: string; tasks: string }) => [e.platform, e.tasks]), [["android", ":app:connectedDevDebugAndroidTest -Pks.selftest=true"], ["google-tv", ":tv:x"]]);
  for (const [env, why] of [
    [{ SELF_TEST: "linux" }, /unknown platform/],
    [{ SELF_TEST: "mac", REQUIRED: "missing.json" }, /there is no missing\.json/],
    [{ SELF_TEST: "android", PHONE: "true" }, /needs self-test-android-tasks/],
    [{ SELF_TEST: "google-tv", TV: "true" }, /needs self-test-tv-tasks/],
    [{ SELF_TEST: "mac", DESKTOP_APPS: "[{}]" }, /no app with mac-module has "self-test": true/],
    [{ SELF_TEST: "mac", DESKTOP_APPS: '[{"name":"S","file-infix":"server","mac-module":":desktop:mac","self-test":true,"self-test-required":"missing.json"}]' }, /there is no missing\.json/],
  ] as const) {
    const r = run(env);
    assert.equal(r.ok, false, JSON.stringify(env));
    assert.match(r.text, why);
  }
  const dir = temp();
  writeFileSync(join(dir, "server-req.json"), "[\"a\"]");
  const out = join(dir, "out");
  writeFileSync(out, "");
  const multi = bash(script("self-test"), dir, {
    GITHUB_OUTPUT: out,
    GITHUB_STEP_SUMMARY: join(dir, "summary"),
    REQUIRED: "missing-root.json",
    ANDROID_TASKS: "",
    TV_TASKS: "",
    PHONE: "false",
    TV: "false",
    MAC: "true",
    WINDOWS: "true",
    APPS: JSON.stringify([
      { name: "S", "file-infix": "server", "mac-module": ":desktop:mac", "windows-module": ":desktop:windows", "self-test": true, "self-test-required": "server-req.json" },
      { name: "C", "file-infix": "", "mac-module": ":desktop:mac:client", "windows-module": ":desktop:windows:client" },
    ]),
    DESKTOP_APPS: "",
    SELF_TEST: "mac windows",
  });
  assert.equal(multi.status, 0, multi.stdout + multi.stderr);
  assert.equal(/^platforms=(.*)$/m.exec(readFileSync(out, "utf8"))?.[1], " mac windows ");
});

test("the desktop jobs self-test the DEV build after the release's own checks, without a token, and a failure drafts nothing", () => {
  for (const job of ["mac", "windows"]) {
    const t = jobs.get(job)!;
    const at = ["actions/upload-artifact@", "verify start --only", "name: The DEV build for the self-test", "name: Self-test of the DEV build", "name: The self-test's log and screenshots"].map((x) => t.indexOf(x));
    assert.deepEqual(at, [...at].sort((a, b) => a - b), job);
    assert.ok(at[0] > 0);
    for (const s of t.split("\n      - ").filter((s) => /self-test script|selftest --dir|self-test-build script/.test(s))) {
      assert.match(s, new RegExp(`if: contains\\(needs\\.version\\.outputs\\.self_test, ' ${job} '\\)`));
      assert.doesNotMatch(s, /GH_TOKEN|github\.token|secrets\.|--report/, `${job}: no token, and no report-only mode`);
    }
    assert.match(t, /verify start --only "\$KS_ONLY" \$CLEAN_EXIT/);
  }
  const draft = jobs.get("draft")!;
  assert.match(draft, /needs: \[version, android, mac, windows, self-test-android\]/);
  assert.match(draft, /needs\.self-test-android\.result == 'success' \|\| \(needs\.self-test-android\.result == 'skipped' && \(needs\.version\.outputs\.self_test_android == '' \|\| needs\.version\.outputs\.self_test_android == '\[\]'\)\)/);
  assert.match(text, /\n      self-test:\n[\s\S]{0,700}?default: ""\n/, "off until an app adopts it");
});

test("a release builds the DEV variant for the test, a DEV build tests its own file", { skip }, () => {
  for (const [job, ext, file] of [["mac", "dmg", "macos-arm64.dmg"], ["windows", "msi", "windows-x64.msi"]]) {
    const code = script("self-test-build", jobs.get(job)!);
    const run = (PROD: string) => {
      const dir = temp();
      mkdirSync(join(dir, "dist"));
      writeFileSync(join(dir, `dist/release.${ext}`), "release");
      mkdirSync(join(dir, `desktop/app/build/compose/binaries/main-release/${ext}`), { recursive: true });
      writeFileSync(join(dir, `desktop/app/build/compose/binaries/main-release/${ext}/App.${ext}`), "the release's");
      // Stands in for Gradle: records the call and makes the DEV installer.
      writeFileSync(join(dir, "ks-gradle"), `#!/bin/sh\necho "$*" > "${dir}/call"\n[ ! -e desktop/app/build/compose/binaries ] || exit 9 # the release's installer must be gone\nmkdir -p desktop/app/build/compose/binaries/main-release/${ext}\necho dev > "desktop/app/build/compose/binaries/main-release/${ext}/App DEV.${ext}"\n`, { mode: 0o755 });
      for (const a of [["init", "-q"], ["-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "x"]]) assert.equal(spawnSync("git", a, { cwd: dir }).status, 0);
      const r = bash(code, dir, { RUNNER_TEMP: dir, GITHUB_JOB: job, PROD, MODULE: ":desktop:app", APP: "ks-app", VERSION: "1.2.0", CODE: "10200", KS_PROPS: "" });
      assert.equal(r.status, 0, r.stdout + r.stderr);
      const [made] = readdirSync(join(dir, "ks-self-test/dev/files"));
      return { dir, made, content: readFileSync(join(dir, "ks-self-test/dev/files", made), "utf8").trim() };
    };
    const release = run("true");
    assert.match(release.made, new RegExp(`^ks-app-dev-1\\.2\\.0-dev\\+[0-9a-f]{7}-${file.replace(".", "\\.")}$`));
    assert.equal(release.content, "dev", "never the release's own installer");
    assert.match(readFileSync(join(release.dir, "call"), "utf8"), /-PksVariant=dev -PksDevVersion=1\.2\.0-dev\+/);
    assert.equal(run("false").content, "release");

    // desktop-apps: only the self-tested app(s) are built in PROD and copied in DEV.
    const modKey = job === "mac" ? "mac-module" : "windows-module";
    const apps = JSON.stringify([
      { name: "Server", "file-infix": "server", [modKey]: ":desktop:app", "self-test": true },
      { name: "Client", "file-infix": "", [modKey]: ":desktop:client" },
    ]);
    const runMulti = (PROD: string) => {
      const dir = temp();
      mkdirSync(join(dir, "dist"));
      writeFileSync(join(dir, `dist/ks-app-dev-1.2.0-dev+1234567-server-${file}`), "server-dev");
      writeFileSync(join(dir, `dist/ks-app-dev-1.2.0-dev+1234567-${file}`), "client-dev");
      writeFileSync(join(dir, "ks-gradle"), `#!/bin/sh\necho "$*" > "${dir}/call"\nmkdir -p desktop/app/build/compose/binaries/main-release/${ext}\necho built-server > "desktop/app/build/compose/binaries/main-release/${ext}/Server DEV.${ext}"\n`, { mode: 0o755 });
      for (const a of [["init", "-q"], ["-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "x"]]) assert.equal(spawnSync("git", a, { cwd: dir }).status, 0);
      const r = bash(code, dir, { RUNNER_TEMP: dir, GITHUB_JOB: job, PROD, APPS: apps, HAS_DESKTOP_APPS: "true", MODULE: "", APP: "ks-app", DEV_NAME: "1.2.0-dev+1234567", VERSION: "1.2.0", CODE: "10200", KS_PROPS: "" });
      assert.equal(r.status, 0, r.stdout + r.stderr);
      return { dir, files: readdirSync(join(dir, "ks-self-test/dev/files")) };
    };
    const multiRelease = runMulti("true");
    assert.equal(multiRelease.files.length, 1);
    assert.match(multiRelease.files[0], new RegExp(`^ks-app-dev-1\\.2\\.0-dev\\+[0-9a-f]{7}-server-${file.replace(".", "\\.")}$`));
    assert.doesNotMatch(readFileSync(join(multiRelease.dir, "call"), "utf8"), /:desktop:client/);
    const multiDev = runMulti("false");
    assert.deepEqual(multiDev.files, [`ks-app-dev-1.2.0-dev+1234567-server-${file}`]);
  }
  assert.match(text, /\$\{KS_APPS:\+--apps "\$KS_APPS"\}/);
});

test("the emulator's result comes from the log and is judged by the runner", { skip }, () => {
  const run = (log: string, gradle = 0, judge = 0) => {
    const dir = temp(), tools = join(dir, "ks-utility-tools/typescript/tools"), sdk = join(dir, "sdk/platform-tools");
    mkdirSync(tools, { recursive: true });
    mkdirSync(sdk, { recursive: true });
    writeFileSync(join(dir, "log"), log);
    writeFileSync(join(sdk, "adb"), `#!/bin/sh\ncase "$*" in "logcat -d -v raw") cat "${dir}/log" ;; esac\n`, { mode: 0o755 });
    writeFileSync(join(tools, "gradle-retry.mjs"), `process.exit(${gradle})`);
    writeFileSync(join(tools, "run-selftest.mjs"), `process.exit(${judge})`);
    const r = bash(script("self-test-android"), dir, { RUNNER_TEMP: dir, ANDROID_HOME: join(dir, "sdk"), TASKS: ":app:x", KS_APP: "ks-app", KS_REQUIRED: "r.json", VERSION: "1.2.0", CODE: "10200", KS_PROPS: "" });
    return { ok: r.status === 0, result: readFileSync(join(dir, "ks-self-test/result.txt"), "utf8") };
  };
  const line = "KS_SELFTEST ks-app PASS platform=android version=1.2.0 dur=5ms steps=[a]";
  const good = run(`noise\n${line}\r\n${line}\nKS_SELFTEST_PROGRESS a\n`);
  assert.deepEqual(good, { ok: true, result: `${line}\n` }, "one line, though the log holds it twice");
  assert.equal(run(line, 1).ok, false, "a failed Gradle task");
  assert.equal(run(line, 0, 1).ok, false, "the runner says no");
  assert.equal(run("nothing").result, "", "no line: an empty file, which the runner fails");
});
