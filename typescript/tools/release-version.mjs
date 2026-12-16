#!/usr/bin/env node
// The release version check: what each built file itself reports, run by
// kotlin-app-release.yml in every build job before anything is published
// (specs/release-workflow.md, "The built version"). Node's standard library, plus the
// platform's own tools: aapt2 (APK), hdiutil and plutil (dmg, Compose Desktop or Tauri),
// PowerShell (msi).
//
//   node release-version.mjs --expected <X.Y.Z> [--report] [--app-image <dir>] <file>...
//
// Fails when a file reports no version, a DEV version, or another version than expected.
// `--report` (a DEV build) prints what the files report. With the DEV build's own version in
// KS_DEV_VERSION it runs the same check as a release and fails on everything that version does not
// explain, so a release never meets a problem for the first time; without it (an older workflow)
// it never fails. `--app-image` is the
// folder the msi was packed from, whose launcher configuration and jars are read.

import { execFileSync } from "node:child_process";
import { existsSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { inflateRawSync } from "node:zlib";

/** Why `found` is wrong for a release of `expected`, or null. */
export function versionProblem(what, expected, found) {
  if (!found) return `${what} reports no version`;
  if (found.includes("-dev")) return `${what} reports the DEV version ${found}`;
  return found === expected ? null : `${what} reports ${found}, not ${expected}`;
}

/** jpackage needs MAJOR >= 1, so the installers of a 0.x app are numbered 1.0.0. */
export const installerVersion = (expected) => (expected.startsWith("0.") ? "1.0.0" : expected);

/** The number an installer should show: X.Y.Z (Tauri), or jpackage's 1.0.0 for a 0.x app. */
export const installerWant = (expected, found) => (found === expected ? expected : installerVersion(expected));

/** The entries of a zip (an AAB or a jar): name and a function giving the content. */
export function zipEntries(zip) {
  let end = zip.length - 22;
  while (end >= 0 && zip.readUInt32LE(end) !== 0x06054b50) end--;
  if (end < 0) throw new Error("not a zip file");
  const count = zip.readUInt16LE(end + 10);
  let at = zip.readUInt32LE(end + 16);
  if (count === 0xffff || at === 0xffffffff) throw new Error("a zip64 file is not read");
  const out = [];
  for (let i = 0; i < count; i++) {
    const method = zip.readUInt16LE(at + 10);
    const size = zip.readUInt32LE(at + 20);
    const nameLength = zip.readUInt16LE(at + 28);
    const local = zip.readUInt32LE(at + 42);
    const name = zip.toString("utf8", at + 46, at + 46 + nameLength);
    out.push({
      name,
      data: () => {
        const start = local + 30 + zip.readUInt16LE(local + 26) + zip.readUInt16LE(local + 28);
        const raw = zip.subarray(start, start + size);
        return method === 0 ? raw : inflateRawSync(raw);
      },
    });
    at += 46 + nameLength + zip.readUInt16LE(at + 30) + zip.readUInt16LE(at + 32);
  }
  return out;
}

/**
 * An attribute of an AAB's manifest, which is a protocol buffer: the attribute's name (field 2)
 * is followed by its value (field 3, tag 0x1a, one length byte, the text).
 */
export function aabAttribute(aab, attribute) {
  const manifest = zipEntries(aab).find((e) => e.name === "base/manifest/AndroidManifest.xml")?.data();
  if (!manifest) return null;
  for (let at = manifest.indexOf(attribute); at >= 0; at = manifest.indexOf(attribute, at + 1)) {
    const v = at + attribute.length;
    if (manifest[v] === 0x1a && manifest[v + 1] < 0x80) return manifest.toString("utf8", v + 2, v + 2 + manifest[v + 1]);
  }
  return null;
}

export const aabVersionName = (aab) => aabAttribute(aab, "versionName");

function walk(dir) {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const path = join(dir, e.name);
    return e.isDirectory() ? walk(path) : e.isFile() ? [path] : [];
  });
}

/**
 * What a desktop app (the folder holding its launcher configuration and jars) says about its
 * version: every `-D<name>.version=` the launcher passes (jpackage's own is the installer's), and
 * "<expected>-dev+" (the workflow's DEV version) written anywhere in the app's own files, which also finds a version compiled in.
 */
export function appProblems(what, dir, expected, dev = null) {
  const problems = [];
  const files = walk(dir);
  const configs = files.filter((f) => f.endsWith(".cfg"));
  if (configs.length === 0) return { found: [], problems: [`${what}: no launcher configuration (*.cfg) in the app`] };
  const found = [];
  for (const f of configs) {
    for (const m of readFileSync(f, "utf8").matchAll(/-D([\w.-]*version)=(\S*)/gi)) {
      const [, name, value] = m;
      found.push(`${name}=${value}`);
      const want = name === "jpackage.app-version" ? installerVersion(expected) : expected;
      const p = dev && value === dev ? null : versionProblem(`${what} (${basename(f)}, ${name})`, want, value);
      if (p) problems.push(p);
    }
  }
  const devMark = `${expected}-dev+`;
  // A DEV build writes its own version; only a release may not.
  for (const f of dev ? [] : files) {
    if (f.endsWith(".jar")) {
      for (const e of zipEntries(readFileSync(f))) {
        if (!e.name.endsWith("/") && e.data().includes(devMark)) problems.push(`${what}: ${basename(f)}!${e.name} contains ${devMark}`);
      }
    } else if (/\.(cfg|properties|json|txt|xml|plist)$/.test(f) && readFileSync(f).includes(devMark)) {
      problems.push(`${what}: ${basename(f)} contains ${devMark}`);
    }
  }
  return { found, problems };
}

/**
 * What the app inside a dmg says about its version, by what kind of app it is. A Compose Desktop
 * (jpackage) app keeps its launcher configuration and jars in Contents/app, read as above. Any
 * other app (a Tauri one) has neither that nor a Java runtime: its version is the Info.plist's
 * CFBundleShortVersionString, which the caller has already checked.
 */
export function bundleProblems(what, contents, expected, dev = null) {
  const jpackage = join(contents, "app");
  if (existsSync(jpackage)) return appProblems(what, jpackage, expected, dev);
  if (existsSync(join(contents, "runtime"))) return { found: [], problems: [`${what}: a Java app without its Contents/app folder`] };
  if (!existsSync(join(contents, "MacOS"))) return { found: [], problems: [`${what}: the app has no program (Contents/MacOS)`] };
  return { found: ["Info.plist only (not a Java app)"], problems: [] };
}

const run = (command, args) => execFileSync(command, args, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();

export function aapt2() {
  const sdk = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT;
  if (!sdk) throw new Error("ANDROID_HOME is not set");
  const tools = join(sdk, "build-tools");
  const newest = readdirSync(tools).sort((a, b) => a.localeCompare(b, "en", { numeric: true })).at(-1);
  return join(tools, newest, process.platform === "win32" ? "aapt2.exe" : "aapt2");
}

/** Runs a PowerShell script (passed encoded, so no quoting changes it) and returns its output. */
export function powershell(script, env = {}) {
  const encoded = Buffer.from(`$ErrorActionPreference = 'Stop'; $ProgressPreference = 'SilentlyContinue'; ${script}`, "utf16le").toString("base64");
  return execFileSync("powershell", ["-NoProfile", "-NonInteractive", "-EncodedCommand", encoded], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"], env: { ...process.env, ...env } }).trim();
}

/** A property of an msi (ProductVersion, ProductName, UpgradeCode). */
export function msiProperty(file, property) {
  if (!/^\w+$/.test(property)) throw new Error(`not an msi property: ${property}`);
  const script = [
    "$i = New-Object -ComObject WindowsInstaller.Installer",
    "$db = $i.GetType().InvokeMember('OpenDatabase', 'InvokeMethod', $null, $i, @($env:KS_MSI, 0))",
    `$v = $db.GetType().InvokeMember('OpenView', 'InvokeMethod', $null, $db, @("SELECT Value FROM Property WHERE Property='${property}'"))`,
    "$v.GetType().InvokeMember('Execute', 'InvokeMethod', $null, $v, $null) | Out-Null",
    "$r = $v.GetType().InvokeMember('Fetch', 'InvokeMethod', $null, $v, $null)",
    "$r.GetType().InvokeMember('StringData', 'GetProperty', $null, $r, 1)",
  ].join("; ");
  return powershell(script, { KS_MSI: resolve(file) });
}

/** Reads one built file: lines of what it reports, and the problems a release has with it. */
export function checkFile(file, expected, { appImage = null, dev = null } = {}) {
  const name = basename(file);
  const lines = [];
  const problems = [];
  const see = (what, found, want = () => expected) => {
    lines.push(`${what}: ${found || "none"}`);
    const p = dev && found === dev ? null : versionProblem(what, want(expected, found), found);
    if (p) problems.push(p);
  };
  const app = (dir) => {
    const a = appProblems(name, dir, expected, dev);
    lines.push(`${name} app: ${a.found.join(", ") || "no version property"}`);
    problems.push(...a.problems);
  };
  if (!dev && name.includes("-dev")) problems.push(`${name}: a DEV file name`);
  if (file.endsWith(".apk")) {
    see(`${name} versionName`, /versionName='([^']*)'/.exec(run(aapt2(), ["dump", "badging", file]))?.[1]);
  } else if (file.endsWith(".aab")) {
    see(`${name} versionName`, aabVersionName(readFileSync(file)));
  } else if (file.endsWith(".dmg")) {
    const mount = mkdtempSync(join(tmpdir(), "ks-dmg-"));
    run("hdiutil", ["attach", "-nobrowse", "-readonly", "-mountpoint", mount, file]);
    try {
      const bundle = readdirSync(mount).find((f) => f.endsWith(".app"));
      if (!bundle) throw new Error(`${name} holds no .app`);
      const contents = join(mount, bundle, "Contents");
      see(`${name} CFBundleShortVersionString`, run("plutil", ["-extract", "CFBundleShortVersionString", "raw", join(contents, "Info.plist")]), installerWant);
      const inside = bundleProblems(name, contents, expected, dev);
      lines.push(`${name} app: ${inside.found.join(", ") || "no version property"}`);
      problems.push(...inside.problems);
    } finally {
      run("hdiutil", ["detach", mount]);
      try { rmdirSync(mount); } catch { /* the runner is thrown away */ }
    }
  } else if (file.endsWith(".msi")) {
    see(`${name} ProductVersion`, msiProperty(file, "ProductVersion"), installerWant);
    if (appImage && existsSync(appImage)) app(appImage);
    else problems.push(`${name}: no app image to read the app's own version from (--app-image)`);
  } else {
    problems.push(`${name}: a file type the version check cannot read`);
  }
  return { lines, problems };
}

function main(argv) {
  let expected;
  let appImage = null;
  let report = false;
  const files = [];
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--expected") expected = argv[++i];
    else if (argv[i] === "--app-image") appImage = argv[++i];
    else if (argv[i] === "--report") report = true;
    else files.push(argv[i]);
  }
  if (!/^\d+\.\d+\.\d+$/.test(expected ?? "") || files.length === 0) {
    console.error("usage: release-version.mjs --expected <X.Y.Z> [--report] [--app-image <dir>] <file>...");
    return 2;
  }
  // A DEV build that says what its version is gets the release's check.
  const dev = (report && process.env.KS_DEV_VERSION) || null;
  const fails = !report || dev !== null;
  let bad = 0;
  for (const file of files) {
    let r;
    try { r = checkFile(file, expected, { appImage, dev }); } catch (e) {
      r = { lines: [], problems: [`${basename(file)} could not be read: ${e.message}`] };
      // Even a build that only reports says so loudly: it would stop the release.
      if (!fails) console.log(`::warning::release-version: ${r.problems[0]}`);
    }
    for (const l of r.lines) console.log(l);
    if (fails) for (const p of r.problems) { console.log(`::error::release-version: ${p}`); bad++; }
  }
  console.log(bad ? `release-version: ${bad} problem(s).` : dev ? "release-version: DEV build, the release's check passes." : report ? "release-version: DEV build, reported only." : `release-version: every file reports ${expected}.`);
  return bad ? 1 : 0;
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) process.exit(main(process.argv.slice(2)));
