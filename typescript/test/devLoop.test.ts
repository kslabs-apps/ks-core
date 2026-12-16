// The shared DEV loop (typescript/tools/dev-loop.sh): what it picks, and one local round and one
// CI round with stand-ins for adb, Gradle and gh. Nothing real is installed.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const tool = fileURLToPath(new URL("../tools/dev-loop.sh", import.meta.url));
const posix = process.platform !== "win32";

function app(conf = "") {
  const dir = mkdtempSync(join(tmpdir(), "ks-loop-"));
  const root = join(dir, "app");
  const put = (path: string, text: string, run = false) => {
    mkdirSync(dirname(path), { recursive: true });
    writeFileSync(path, text);
    if (run) chmodSync(path, 0o755);
  };
  put(join(root, "scripts/dev-loop.conf"), `FILE_STEM=ks-app
APP_ID=com.ks.app.dev
PHONE_TASK=:mobile:android:assembleRelease
TV_TASK=:tv:google-tv:assembleRelease
WINDOWS_TASK=:desktop:windows:compileKotlin
ALL_TESTS=(check)
${conf}`);
  put(join(root, ".gitignore"), "build/\n");
  const log = join(dir, "log");
  writeFileSync(log, "");
  // One phone and one TV; every call is written down.
  put(join(dir, "adb"), `#!/bin/sh
echo "adb $*" >> "${log}"
case "$*" in
  devices) printf 'List\\nPHONE\\tdevice\\nTV\\tdevice\\n' ;;
  "-s TV shell pm list features") echo feature:android.software.leanback ;;
  *"dumpsys package"*) echo "versionCode=10300" ;;
esac
`, true);
  put(join(dir, "gradlew"), `#!/bin/sh
echo "gradle $* signed=\${SIGNING_KEY_ALIAS:-no}" >> "${log}"
for d in mobile/android tv/google-tv; do mkdir -p $d/build/outputs/apk/release; : > $d/build/outputs/apk/release/a.apk; done
`, true);
  const git = (...a: string[]) => assert.equal(spawnSync("git", ["-C", root, "-c", "user.name=t", "-c", "user.email=t@t", ...a]).status, 0, a.join(" "));
  spawnSync("git", ["init", "-q", root]);
  git("add", "-A");
  git("commit", "-qm", "x");
  git("tag", "v1.2.0");
  put(join(dir, "key"), "k");
  put(join(dir, "signing.properties"), `storeFile=${join(dir, "key")}\nstorePassword=SECRET1\nkeyAlias=devalias\nkeyPassword=SECRET2\n`);
  const runWithEnv = (extraEnv: Record<string, string>, ...args: string[]) => spawnSync("bash", [tool, ...args], {
    cwd: root, encoding: "utf8",
    env: { PATH: `${dir}:${process.env.PATH}`, HOME: dir, KS_BASE: "HEAD", KS_ADB: join(dir, "adb"), KS_GRADLEW: join(dir, "gradlew"), KS_DEV_SIGNING: join(dir, "signing.properties"), ...extraEnv },
  });
  const run = (...args: string[]) => runWithEnv({}, ...args);
  return { dir, root, put, run, runWithEnv, log: () => readFileSync(log, "utf8") };
}

test("the changes pick the targets by the platform folders", { skip: !posix }, () => {
  const a = app();
  assert.match(a.run("--plan").stdout, /Tests: +none\nInstall:\n/);
  a.put(join(a.root, "tv/google-tv/A.kt"), "x");
  assert.match(a.run("--plan").stdout, /Tests: +check\nInstall: tv\(TV\)\n/);
  a.put(join(a.root, "shared/B.kt"), "x");
  const all = a.run("--plan").stdout;
  assert.match(all, /Install: phone\(PHONE\) tv\(TV\)\n/);
  assert.match(all, /Windows compiles/);
  assert.match(a.run("--plan", "android").stdout, /Install: phone\(PHONE\)\n/);
  assert.equal(a.run("nonsense").status, 2);
});

test("a local round tests, builds the DEV build with the DEV key, and never prints it", { skip: !posix }, () => {
  const a = app();
  a.put(join(a.root, "shared/B.kt"), "x");
  const r = a.run("android", "tv");
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const log = a.log();
  assert.match(log, /gradle -q check signed=no/);
  assert.match(log, /assembleRelease :tv:google-tv:assembleRelease -PksVariant=dev -PksDevVersion=1\.3\.0-dev\+[0-9a-f]{7}local -PversionName=1\.3\.0 -PversionCode=10300 signed=devalias/);
  assert.match(log, /adb -s PHONE install -r mobile\/android/);
  assert.match(log, /adb -s TV install -r tv\/google-tv/);
  assert.doesNotMatch(log + r.stdout + r.stderr, /uninstall|SECRET/);
});

test("a CI round installs only files listed in SHA256SUMS", { skip: !posix }, () => {
  const a = app();
  const ci = join(a.root, "build/dev-loop/ci/7");
  a.put(join(ci, "files/ks-app-dev-1.2.0-dev+abc1234-android.apk"), "apk");
  a.put(join(ci, "meta/SHA256SUMS"), "0000000000000000000000000000000000000000000000000000000000000000  ks-app-dev-1.2.0-dev+abc1234-android.apk\n");
  a.put(join(a.dir, "gh"), "#!/bin/sh\nexit 0\n", true);
  const bad = a.run("--ci", "7", "android");
  assert.notEqual(bad.status, 0);
  assert.doesNotMatch(a.log(), /install/);
  const sum = spawnSync("shasum", ["-a", "256", "ks-app-dev-1.2.0-dev+abc1234-android.apk"], { cwd: join(ci, "files"), encoding: "utf8" }).stdout;
  writeFileSync(join(ci, "meta/SHA256SUMS"), sum);
  const good = a.run("--ci", "7", "android");
  assert.equal(good.status, 0, good.stdout + good.stderr);
  assert.match(a.log(), /monkey -p com\.ks\.app\.dev -c android\.intent\.category\.LAUNCHER/);
});

test("a production ID is refused", { skip: !posix }, () => {
  const a = app("APP_ID=com.ks.app");
  assert.match(a.run("--plan").stderr, /must be the DEV ID/);
});

test("macOS install root defaults to ~/Applications/aiDevTest and refuses /Applications or /System", { skip: !posix }, () => {
  const script = readFileSync(tool, "utf8");
  assert.match(script, /applications="\$\{KS_APPLICATIONS:-\$HOME\/Applications\/aiDevTest\}"/);
  const a = app();
  for (const bad of ["/Applications", "/Applications/KS.app", "/System", "/System/Applications", "/"]) {
    const r = a.runWithEnv({ KS_APPLICATIONS: bad }, "--plan");
    assert.notEqual(r.status, 0, bad);
    assert.match(r.stderr, /Refusing install target/, bad);
  }
  if (existsSync("/Applications")) {
    const link = join(a.dir, "apps-link");
    symlinkSync("/Applications", link);
    const r = a.runWithEnv({ KS_APPLICATIONS: link }, "--plan");
    assert.notEqual(r.status, 0);
    assert.match(r.stderr, /Refusing install target.*\/Applications/);
  }
});

test("macOS installs into $HOME/Applications/aiDevTest and safe_rm_rf refuses unsafe paths", { skip: !posix }, () => {
  const script = readFileSync(tool, "utf8");
  const block = script.slice(script.indexOf("# safe-rm script: begin"), script.indexOf("# safe-rm script: end"));
  const dir = mkdtempSync(join(tmpdir(), "ks-rm-"));
  const home = join(dir, "home");
  const outside = join(dir, "outside");
  mkdirSync(join(home, "Applications/aiDevTest/Dummy.app"), { recursive: true });
  mkdirSync(outside, { recursive: true });
  const call = (target: string) => spawnSync(
    "bash",
    ["-euo", "pipefail", "-c", `die() { echo "$*" >&2; exit 1; }\n${block}\nsafe_rm_rf "$1"`, "_", target],
    { encoding: "utf8", env: { PATH: process.env.PATH, HOME: home } },
  );
  for (const bad of ["", "/", "/Applications", "/Applications/Foo.app", "/System/Library", home, join(home, "Applications"), join(home, "Applications/aiDevTest"), outside]) {
    const r = call(bad);
    assert.notEqual(r.status, 0, `expected refusal for ${bad}`);
    assert.match(r.stderr, /Refusing rm -rf/, bad);
    assert.equal(existsSync(outside), true);
  }
  const ok = call(join(home, "Applications/aiDevTest/Dummy.app"));
  assert.equal(ok.status, 0, ok.stderr);
  assert.equal(existsSync(join(home, "Applications/aiDevTest/Dummy.app")), false);

  if (process.platform === "darwin") {
    const a = app('MAC_APPS=("com.ks.app.dev|KS App DEV|:desktop:mac:createDistributable|desktop/mac/build/compose/binaries/main/app/KS App DEV.app|")');
    a.put(join(a.root, "desktop/mac/build/compose/binaries/main/app/KS App DEV.app/Contents/Info.plist"),
      `<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">\n<plist version="1.0"><dict><key>CFBundleIdentifier</key><string>com.ks.app.dev</string></dict></plist>\n`);
    a.put(join(a.root, "desktop/mac/src/A.kt"), "x");
    const r = a.run("mac");
    assert.equal(r.status, 0, r.stdout + r.stderr);
    assert.equal(existsSync(join(a.dir, "Applications/aiDevTest/KS App DEV.app/Contents/Info.plist")), true);
  }
});
