// The release version check (typescript/tools/release-version.mjs) on small built files made in
// a temporary folder, and the release workflows' rules that keep the DEV version out of releases.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { deflateRawSync } from "node:zlib";
// @ts-ignore: a plain JavaScript module
import { aabVersionName, appProblems, bundleProblems, checkFile, installerVersion, versionProblem, zipEntries } from "../tools/release-version.mjs";

const tool = fileURLToPath(new URL("../tools/release-version.mjs", import.meta.url));
const workflow = (name: string) => readFileSync(new URL(`../../.github/workflows/${name}`, import.meta.url), "utf8");
const temp = () => mkdtempSync(join(tmpdir(), "ks-version-"));

/** A zip of deflated entries (no checksums: the check does not read them). */
function zip(files: Record<string, Buffer>): Buffer {
  const parts: Buffer[] = [];
  const central: Buffer[] = [];
  let at = 0;
  for (const [name, data] of Object.entries(files)) {
    const packed = deflateRawSync(data);
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(8, 8);
    local.writeUInt32LE(packed.length, 18);
    local.writeUInt16LE(name.length, 26);
    const entry = Buffer.alloc(46);
    entry.writeUInt32LE(0x02014b50, 0);
    entry.writeUInt16LE(8, 10);
    entry.writeUInt32LE(packed.length, 20);
    entry.writeUInt16LE(name.length, 28);
    entry.writeUInt32LE(at, 42);
    parts.push(local, Buffer.from(name), packed);
    central.push(entry, Buffer.from(name));
    at += 30 + name.length + packed.length;
  }
  const directory = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(Object.keys(files).length, 10);
  end.writeUInt32LE(directory.length, 12);
  end.writeUInt32LE(at, 16);
  return Buffer.concat([...parts, directory, end]);
}

const field = (tag: number, text: string) => Buffer.concat([Buffer.from([tag, text.length]), Buffer.from(text)]);
/** An AAB whose manifest has the attribute versionName as aapt2 writes it (protocol buffer). */
const aab = (version: string) =>
  zip({ "base/manifest/AndroidManifest.xml": Buffer.concat([field(0x12, "versionName"), field(0x1a, version)]) });

test("only the tag's own version is right", () => {
  assert.equal(versionProblem("f", "1.12.0", "1.12.0"), null);
  assert.match(versionProblem("f", "1.12.0", "1.12.0-dev+9d9a815")!, /DEV version/);
  assert.match(versionProblem("f", "1.12.0", "1.11.3")!, /not 1\.12\.0/);
  assert.match(versionProblem("f", "1.12.0", null)!, /no version/);
  assert.equal(installerVersion("0.5.4"), "1.0.0");
  assert.equal(installerVersion("1.12.0"), "1.12.0");
});

test("an AAB's versionName is read", () => {
  assert.equal(aabVersionName(aab("1.12.0")), "1.12.0");
  assert.equal(aabVersionName(aab("1.12.0-dev+9d9a815")), "1.12.0-dev+9d9a815");
  assert.equal(aabVersionName(zip({ other: Buffer.from("x") })), null);
  assert.deepEqual(zipEntries(zip({ a: Buffer.from("hello") })).map((e: any) => [e.name, e.data().toString()]), [["a", "hello"]]);
});

test("a release fails on a wrong file; a DEV build only reports", () => {
  const dir = temp();
  const good = join(dir, "app-v1.12.0.aab");
  const bad = join(dir, "app-v1.12.0-google-tv.aab");
  writeFileSync(good, aab("1.12.0"));
  writeFileSync(bad, aab("1.12.0-dev+9d9a815"));
  const run = (...args: string[]) => spawnSync(process.execPath, [tool, "--expected", "1.12.0", ...args], { encoding: "utf8" });
  assert.equal(run(good).status, 0, run(good).stdout);
  const failed = run(good, bad);
  assert.equal(failed.status, 1);
  assert.match(failed.stdout, /::error::release-version: app-v1\.12\.0-google-tv\.aab versionName reports the DEV version/);
  const dev = run("--report", bad);
  assert.equal(dev.status, 0);
  assert.match(dev.stdout, /versionName: 1\.12\.0-dev\+9d9a815/);
  // With its own version named, a DEV build gets the release's check.
  const strict = (version: string, file: string) => spawnSync(process.execPath, [tool, "--expected", "1.12.0", "--report", file], { encoding: "utf8", env: { ...process.env, KS_DEV_VERSION: version } });
  assert.equal(strict("1.12.0-dev+9d9a815", bad).status, 0, strict("1.12.0-dev+9d9a815", bad).stdout);
  const other = strict("1.12.0-dev+abc1234", bad);
  assert.equal(other.status, 1, "another commit's version");
  assert.match(other.stdout, /::error::release-version: /);
  const msi = join(dir, "app-dev-1.12.0-windows-x64.msi");
  writeFileSync(msi, "not an msi");
  assert.equal(strict("1.12.0-dev+9d9a815", msi).status, 1, "a file the release could not read stops a DEV build too");
  assert.equal(run("--report", msi).status, 0, "an older workflow, which names no DEV version, only reports");
  const unknown = join(dir, "app.zip");
  writeFileSync(unknown, "x");
  assert.equal(run(unknown).status, 1, "a file it cannot read stops a release");
  assert.equal(spawnSync(process.execPath, [tool, "--expected", "1.12.0"]).status, 2, "no files");
});

function desktopApp(cfgVersion: string, jarText = "1.12.0"): string {
  const dir = temp();
  mkdirSync(join(dir, "app"), { recursive: true });
  writeFileSync(join(dir, "app", "App.cfg"), `[JavaOptions]\njava-options=-Djpackage.app-version=1.12.0\njava-options=-Djaiplayer.version=${cfgVersion}\n`);
  writeFileSync(join(dir, "app", "shared.jar"), zip({ "com/ks/Version.class": Buffer.from(`\x01${jarText}\x00`) }));
  return dir;
}

test("a desktop app must report the tag's version", () => {
  assert.deepEqual(appProblems("x.dmg", desktopApp("1.12.0"), "1.12.0").problems, []);
  assert.match(appProblems("x.dmg", desktopApp("1.12.0-dev+9d9a815"), "1.12.0").problems.join(), /reports the DEV version/);
  assert.match(appProblems("x.dmg", desktopApp("1.11.3"), "1.12.0").problems.join(), /not 1\.12\.0/);
  assert.match(appProblems("x.dmg", desktopApp("1.12.0", "1.12.0-dev+9d9a815"), "1.12.0").problems.join(), /Version\.class contains 1\.12\.0-dev\+/);
  assert.match(appProblems("x.dmg", temp(), "1.12.0").problems.join(), /no launcher configuration/);
  const dev = "1.12.0-dev+9d9a815";
  assert.deepEqual(appProblems("x.dmg", desktopApp(dev, dev), "1.12.0", dev).problems, [], "a DEV build's own version");
  assert.match(appProblems("x.dmg", desktopApp("1.11.3"), "1.12.0", dev).problems.join(), /not 1\.12\.0/);
  assert.match(appProblems("x.dmg", temp(), "1.12.0", dev).problems.join(), /no launcher configuration/);
});

/** A .app folder's Contents: `folders` of it, with a program in MacOS. */
function bundle(...folders: string[]): string {
  const contents = join(temp(), "App.app", "Contents");
  for (const f of folders) mkdirSync(join(contents, f), { recursive: true });
  return contents;
}

test("a Tauri app has no Contents/app: its version is the Info.plist's", () => {
  const tauri = bundle("MacOS", "Resources");
  writeFileSync(join(tauri, "MacOS", "app"), "binary");
  assert.deepEqual(bundleProblems("x.dmg", tauri, "0.5.0"), { found: ["Info.plist only (not a Java app)"], problems: [] });
  assert.match(bundleProblems("x.dmg", bundle("MacOS", "runtime"), "1.0.0").problems.join(), /without its Contents\/app/);
  assert.match(bundleProblems("x.dmg", bundle("Resources"), "1.0.0").problems.join(), /no program/);
  const java = bundle("MacOS", "runtime", "app");
  writeFileSync(join(java, "app", "A.cfg"), "java-options=-Dks.version=1.0.0-dev+abc1234\n");
  assert.match(bundleProblems("x.dmg", java, "1.0.0").problems.join(), /DEV version/);
});

// The whole check on a real disk image, where there is hdiutil (a Mac).
test("a Tauri dmg passes with the tag's version and fails with another", { skip: process.platform !== "darwin" }, () => {
  const dir = temp();
  const contents = join(dir, "image", "KS App.app", "Contents");
  mkdirSync(join(contents, "MacOS"), { recursive: true });
  writeFileSync(join(contents, "MacOS", "ks-app"), "binary");
  writeFileSync(join(contents, "Info.plist"), '<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>CFBundleShortVersionString</key><string>0.5.0</string></dict></plist>');
  const dmg = join(dir, "ks-app-v0.5.0-macos-arm64.dmg");
  const made = spawnSync("hdiutil", ["create", "-quiet", "-srcfolder", join(dir, "image"), "-format", "UDZO", dmg], { encoding: "utf8" });
  assert.equal(made.status, 0, made.stderr);
  assert.deepEqual(checkFile(dmg, "0.5.0").problems, []);
  assert.match(checkFile(dmg, "0.5.1").problems.join(), /reports 0\.5\.0, not/);
});

test("the Kotlin release passes the DEV version to DEV builds only, and checks every build", () => {
  const w = workflow("kotlin-app-release.yml");
  assert.equal(w.match(/\$\{DEV_NAME:\+"-PksDevVersion=\$DEV_NAME"\}/g)?.length, 4);
  assert.equal(w.match(/-PksDevVersion=\$\{\{/g), null, "never passed unconditionally");
  assert.match(w, /echo "variant=prod"; echo "prod=true"; echo "dev_name="\n/);
  assert.equal(w.match(/name: Check the built version/g)?.length, 3, "Android, macOS, Windows");
  assert.equal(w.match(/KS_DEV_VERSION: \$\{\{ needs\.version\.outputs\.dev_name \}\}/g)?.length, 4, "and the DEV AAB: a DEV build gets the release's check");
  assert.match(workflow("tauri-app-release-check.yml"), /echo "variant=prod"; echo "dev_version="\n/);
});

test("a Tauri DEV build pinned at a commit of ks-utility takes the release tools from main", () => {
  const w = workflow("tauri-app-release-publish.yml");
  const script = w.slice(w.indexOf("# tools-ref script: begin"), w.indexOf("# tools-ref script: end"));
  const run = (pin: string, dev: string) => {
    const dir = temp();
    spawnSync("git", ["init", "-q", dir]);
    writeFileSync(join(dir, "Cargo.toml"), `ks-utility = { git = "https://github.com/kslabs-apps/ks-utility", ${pin} }\n`);
    spawnSync("git", ["-C", dir, "add", "-A"]);
    return spawnSync("bash", ["-eo", "pipefail", "-c", `ref=""\n${script}\necho "$ref"`], { cwd: dir, encoding: "utf8", env: { PATH: process.env.PATH, KS_DEV: dev } }).stdout.trim();
  };
  assert.equal(run('rev = "0c8913e"', "true"), "main");
  assert.equal(run('rev = "0c8913e"', "false"), "", "never in a production build");
  assert.match(w, /id: tools\n        env:\n          KS_DEV: \$\{\{ inputs\.rehearsal == 'true' && inputs\.production-commit == '' \}\}/, "a production rehearsal is no DEV build");
  assert.equal(run('tag = "v0.20.0"', "true"), "");
  assert.equal(w.match(/KS_TOOLS: \$\{\{ needs\.draft\.outputs\.tools_ref \}\}/g)?.length, w.match(/name: ks-utility's release tools/g)?.length);
});

test("a Tauri release refuses DEV and other versions' file names", () => {
  const w = workflow("tauri-app-release-publish.yml");
  const script = w.slice(w.indexOf("# release-names script: begin"), w.indexOf("# release-names script: end"));
  const run = (files: string, rehearsal = "false") =>
    spawnSync("bash", ["-eo", "pipefail", "-c", script], { env: { PATH: process.env.PATH, KS_FILES: files, KS_VERSION: "1.2.0", KS_REHEARSAL: rehearsal } }).status;
  assert.equal(run("a-v1.2.0-macos-arm64.dmg a-extension-v1.2.0.zip ffmpeg-7.1.tar.xz"), 0);
  assert.equal(run("a-v1.2.0-macos-arm64.dmg a-v1.2.0-macos-x64.dmg"), 1, "no Intel dmg");
  assert.equal(run("a-dev-v1.2.0-macos-x64.dmg", "true"), 1, "not in a DEV build either");
  assert.equal(run("a-dev-v1.2.0-macos-arm64.dmg"), 1);
  assert.equal(run("a-v1.1.0-windows-x64-setup.exe"), 1);
  assert.equal(run("a-dev-v1.2.0-macos-arm64.dmg", "true"), 0);
});
